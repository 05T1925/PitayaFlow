package dev.pitayaflow.backend.narration;

import dev.pitayaflow.backend.ApiError;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Dual-track transcription window planner enforcing the PF-028 duration contract:
 * <ul>
 *   <li>{@link Track#PRIVATE_INTERVIEW}: strictly keeps the 40-minute (2,400,000 ms) single-pass
 *       direct transcription boundary unchanged.</li>
 *   <li>{@link Track#PUBLIC_COURSE}: supports public/learning long courses up to 120 minutes
 *       (7,200,000 ms) by partitioning into ordered overlapping windows (default 20 min + 5 s
 *       overlap), supporting exact failed-window retries and overlap-zone sentence-level timestamp
 *       deduplication and merge.</li>
 * </ul>
 */
@Service
public final class SegmentedNarrationPlanner {
    public static final long INTERVIEW_MAX_DURATION_MS = 2_400_000L;
    public static final long COURSE_MAX_DURATION_MS = 7_200_000L;
    public static final long DEFAULT_WINDOW_MS = 1_200_000L;
    public static final long DEFAULT_OVERLAP_MS = 5_000L;
    public static final long MIN_WINDOW_MS = 60_000L;
    public static final long MAX_OVERLAP_MS = 30_000L;

    private static final Pattern NON_WORD_OR_PUNCT = Pattern.compile("[\\s\\p{P}\\p{S}]+");
    private static final long BOUNDARY_EDGE_TOLERANCE_MS = 750L;

    public enum Track {
        PRIVATE_INTERVIEW,
        PUBLIC_COURSE
    }

    public record TranscriptionWindow(
            int index,
            long startMs,
            long endMs,
            long overlapMs) {}

    public record NarrationPlan(
            Track track,
            long durationMs,
            long maxAllowedDurationMs,
            boolean segmented,
            long windowMs,
            long overlapMs,
            List<TranscriptionWindow> windows) {}

    public record TimedUtterance(
            int windowIndex,
            long startMs,
            long endMs,
            String text) {}

    public record MergedSegment(
            String unitKey,
            long startMs,
            long endMs,
            String text,
            int sourceWindowIndex) {}

    @Nullable
    private final JdbcTemplate db;

    @Autowired
    public SegmentedNarrationPlanner(@Nullable JdbcTemplate db) {
        this.db = db;
    }

    public SegmentedNarrationPlanner() {
        this(null);
    }

    public NarrationPlan plan(Track track, long durationMs) {
        return plan(track, durationMs, DEFAULT_WINDOW_MS, DEFAULT_OVERLAP_MS);
    }

    public NarrationPlan plan(Track track, long durationMs, long requestedWindowMs, long requestedOverlapMs) {
        if (track == null) {
            throw ApiError.bad("narration track is required");
        }
        if (durationMs <= 0) {
            throw ApiError.bad("invalid video duration");
        }

        if (track == Track.PRIVATE_INTERVIEW) {
            if (durationMs > INTERVIEW_MAX_DURATION_MS) {
                throw ApiError.conflict("ASR_DURATION_LIMIT");
            }
            TranscriptionWindow single = new TranscriptionWindow(0, 0L, durationMs, 0L);
            return new NarrationPlan(
                    Track.PRIVATE_INTERVIEW,
                    durationMs,
                    INTERVIEW_MAX_DURATION_MS,
                    false,
                    durationMs,
                    0L,
                    List.of(single));
        }

        if (durationMs > COURSE_MAX_DURATION_MS) {
            throw ApiError.conflict("ASR_DURATION_LIMIT");
        }
        long windowMs = requestedWindowMs <= 0 ? DEFAULT_WINDOW_MS : requestedWindowMs;
        long overlapMs = requestedOverlapMs < 0 ? DEFAULT_OVERLAP_MS : requestedOverlapMs;
        if (windowMs < MIN_WINDOW_MS || windowMs > INTERVIEW_MAX_DURATION_MS) {
            throw ApiError.bad("window_ms must be between " + MIN_WINDOW_MS + " and " + INTERVIEW_MAX_DURATION_MS);
        }
        if (overlapMs > MAX_OVERLAP_MS || overlapMs >= windowMs / 2) {
            throw ApiError.bad("overlap_ms exceeds allowed boundary");
        }

        if (durationMs <= windowMs) {
            TranscriptionWindow single = new TranscriptionWindow(0, 0L, durationMs, 0L);
            return new NarrationPlan(
                    Track.PUBLIC_COURSE,
                    durationMs,
                    COURSE_MAX_DURATION_MS,
                    false,
                    windowMs,
                    overlapMs,
                    List.of(single));
        }

        List<TranscriptionWindow> windows = new ArrayList<>();
        int index = 0;
        long cursorEnd = 0L;
        while (cursorEnd < durationMs) {
            long effectiveOverlap = index == 0 ? 0L : overlapMs;
            long start = index == 0 ? 0L : Math.max(0L, cursorEnd - effectiveOverlap);
            long end = Math.min(durationMs, cursorEnd + windowMs);
            windows.add(new TranscriptionWindow(index, start, end, effectiveOverlap));
            cursorEnd = end;
            index++;
        }
        return new NarrationPlan(
                Track.PUBLIC_COURSE,
                durationMs,
                COURSE_MAX_DURATION_MS,
                windows.size() > 1,
                windowMs,
                overlapMs,
                List.copyOf(windows));
    }

    /** Compute the exact subset of windows still needing transcription/retry given already-completed indices. */
    public List<TranscriptionWindow> planRetryWindows(
            NarrationPlan plan,
            @Nullable Collection<Integer> completedIndices) {
        if (plan == null) {
            throw ApiError.bad("narration plan is required");
        }
        return planRetryWindows(plan.windows(), completedIndices);
    }

    /** Compute the exact subset of windows not present in {@code completedIndices}, preserving window order. */
    public List<TranscriptionWindow> planRetryWindows(
            List<TranscriptionWindow> allWindows,
            @Nullable Collection<Integer> completedIndices) {
        if (allWindows == null || allWindows.isEmpty()) {
            return List.of();
        }
        Set<Integer> validIndices = new HashSet<>(allWindows.size());
        for (TranscriptionWindow w : allWindows) {
            validIndices.add(w.index());
        }
        Set<Integer> completed = new HashSet<>();
        if (completedIndices != null) {
            for (Integer idx : completedIndices) {
                if (idx == null || !validIndices.contains(idx)) {
                    throw ApiError.bad("invalid completed window index");
                }
                completed.add(idx);
            }
        }
        List<TranscriptionWindow> pending = new ArrayList<>();
        for (TranscriptionWindow window : allWindows) {
            if (!completed.contains(window.index())) {
                pending.add(window);
            }
        }
        return List.copyOf(pending);
    }

    /** Helper converting a window-local utterance timestamp into a global video timeline utterance. */
    public static TimedUtterance toGlobalUtterance(
            TranscriptionWindow window,
            long localStartMs,
            long localEndMs,
            String text) {
        long globalStart = Math.max(0L, window.startMs() + localStartMs);
        long globalEnd = Math.min(window.endMs(), window.startMs() + localEndMs);
        return new TimedUtterance(window.index(), globalStart, globalEnd, text);
    }

    /**
     * Merge utterances returned from overlapping course windows into a strictly monotonic,
     * deduplicated global segment timeline. Duplicate sentences captured inside the overlap zone
     * prefer the fuller, non-boundary-clipped sentence.
     */
    public List<MergedSegment> mergeWindowSegments(
            List<TranscriptionWindow> windows,
            List<TimedUtterance> rawUtterances) {
        if (rawUtterances == null || rawUtterances.isEmpty()) {
            return List.of();
        }
        Map<Integer, TranscriptionWindow> windowByIndex = new HashMap<>();
        if (windows != null) {
            for (TranscriptionWindow w : windows) {
                windowByIndex.put(w.index(), w);
            }
        }

        List<TimedUtterance> valid = new ArrayList<>(rawUtterances.size());
        for (TimedUtterance u : rawUtterances) {
            if (u == null || u.text() == null || u.text().isBlank()) continue;
            if (u.startMs() < 0 || u.endMs() <= u.startMs()) continue;
            valid.add(new TimedUtterance(u.windowIndex(), u.startMs(), u.endMs(), u.text().strip()));
        }
        valid.sort(Comparator
                .comparingLong(TimedUtterance::startMs)
                .thenComparingLong(TimedUtterance::endMs)
                .thenComparingInt(TimedUtterance::windowIndex));

        List<TimedUtterance> accepted = new ArrayList<>();
        for (TimedUtterance candidate : valid) {
            if (accepted.isEmpty()) {
                accepted.add(candidate);
                continue;
            }
            TimedUtterance prev = accepted.getLast();
            if (isOverlapDuplicate(prev, candidate, windowByIndex)) {
                if (preferCandidate(prev, candidate, windowByIndex)) {
                    accepted.set(accepted.size() - 1, candidate);
                }
                continue;
            }
            if (candidate.windowIndex() != prev.windowIndex() && candidate.startMs() < prev.endMs()) {
                long clampedStart = prev.endMs();
                if (candidate.endMs() <= clampedStart) {
                    continue;
                }
                accepted.add(new TimedUtterance(
                        candidate.windowIndex(), clampedStart, candidate.endMs(), candidate.text()));
                continue;
            }
            accepted.add(candidate);
        }

        List<MergedSegment> merged = new ArrayList<>(accepted.size());
        for (int i = 0; i < accepted.size(); i++) {
            TimedUtterance item = accepted.get(i);
            String key = "asr:seg-" + String.format(Locale.ROOT, "%05d", i + 1);
            merged.add(new MergedSegment(key, item.startMs(), item.endMs(), item.text(), item.windowIndex()));
        }
        return List.copyOf(merged);
    }

    /**
     * Author-only read-only planning helper for {@code POST /api/v1/videos/{videoId}/narration-plan}.
     */
    public Map<String, Object> planForOwnedVideo(
            long ownerId,
            String videoId,
            @Nullable Long requestedWindowMs,
            @Nullable Long requestedOverlapMs,
            @Nullable List<Integer> completedIndices) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        if (videoId == null || videoId.isBlank() || videoId.trim().length() > 64) {
            throw ApiError.missing();
        }
        if (db == null) {
            throw new IllegalStateException("database is required to plan owned video narration");
        }
        String cleanVideoId = videoId.trim();
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, owner_id, duration_ms, source_version, status FROM pf_public_video "
                        + "WHERE id=? AND owner_id=?",
                cleanVideoId, ownerId);
        if (rows.size() != 1) {
            throw ApiError.missing();
        }
        Map<String, Object> row = rows.getFirst();
        String status = String.valueOf(row.get("status"));
        if ("WITHDRAWN".equals(status)) {
            throw ApiError.missing();
        }
        long sourceVersion = ((Number) row.get("source_version")).longValue();
        long durationMs = ((Number) row.get("duration_ms")).longValue();

        long effectiveWindowMs = requestedWindowMs == null ? DEFAULT_WINDOW_MS : requestedWindowMs;
        long effectiveOverlapMs = requestedOverlapMs == null ? DEFAULT_OVERLAP_MS : requestedOverlapMs;
        NarrationPlan plan = plan(Track.PUBLIC_COURSE, durationMs, effectiveWindowMs, effectiveOverlapMs);
        List<TranscriptionWindow> pending = planRetryWindows(plan, completedIndices);

        List<Integer> normalizedCompleted = completedIndices == null
                ? List.of()
                : List.copyOf(new LinkedHashSet<>(completedIndices));

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("video_id", cleanVideoId);
        response.put("source_version", sourceVersion);
        response.put("status", status);
        response.put("track", plan.track().name());
        response.put("duration_ms", plan.durationMs());
        response.put("max_allowed_duration_ms", plan.maxAllowedDurationMs());
        response.put("interview_single_pass_limit_ms", INTERVIEW_MAX_DURATION_MS);
        response.put("within_course_limit", plan.durationMs() <= COURSE_MAX_DURATION_MS);
        response.put("requires_segmented_track", plan.durationMs() > INTERVIEW_MAX_DURATION_MS);
        response.put("segmented", plan.segmented());
        response.put("window_ms", plan.windowMs());
        response.put("overlap_ms", plan.overlapMs());
        response.put("total_windows", plan.windows().size());
        response.put("windows", toWindowViews(plan.windows()));
        response.put("completed_indices", normalizedCompleted);
        response.put("pending_window_count", pending.size());
        response.put("pending_windows", toWindowViews(pending));
        return response;
    }

    private static List<Map<String, Object>> toWindowViews(List<TranscriptionWindow> windows) {
        List<Map<String, Object>> list = new ArrayList<>(windows.size());
        for (TranscriptionWindow w : windows) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("index", w.index());
            view.put("start_ms", w.startMs());
            view.put("end_ms", w.endMs());
            view.put("overlap_ms", w.overlapMs());
            list.add(view);
        }
        return list;
    }

    private static boolean isOverlapDuplicate(
            TimedUtterance prev,
            TimedUtterance cur,
            Map<Integer, TranscriptionWindow> windows) {
        String normPrev = normalizeForCompare(prev.text());
        String normCur = normalizeForCompare(cur.text());
        if (prev.startMs() == cur.startMs() && prev.endMs() == cur.endMs() && normPrev.equals(normCur)) {
            return true;
        }
        if (prev.windowIndex() == cur.windowIndex()) {
            return false;
        }
        if (!inWindowOverlapZone(prev, cur, windows)) {
            return false;
        }
        long overlap = Math.min(prev.endMs(), cur.endMs()) - Math.max(prev.startMs(), cur.startMs());
        long minSpan = Math.max(1L, Math.min(prev.endMs() - prev.startMs(), cur.endMs() - cur.startMs()));
        double timeOverlapRatio = (double) overlap / minSpan;
        boolean nearInTime = overlap > 0
                || (Math.abs(cur.startMs() - prev.startMs()) <= 500L && cur.startMs() < prev.endMs() + 250L);
        if (!nearInTime) {
            return false;
        }
        if (normPrev.equals(normCur)) {
            return true;
        }
        if (overlap > 0 && bigramSimilar(normPrev, normCur)) {
            return true;
        }
        return timeOverlapRatio >= 0.65 && containmentSimilar(normPrev, normCur);
    }

    private static boolean inWindowOverlapZone(
            TimedUtterance prev,
            TimedUtterance cur,
            Map<Integer, TranscriptionWindow> windows) {
        TranscriptionWindow prevWin = windows.get(prev.windowIndex());
        TranscriptionWindow curWin = windows.get(cur.windowIndex());
        if (prevWin == null || curWin == null) {
            return true;
        }
        long zoneStart = Math.max(prevWin.startMs(), curWin.startMs());
        long zoneEnd = Math.min(prevWin.endMs(), curWin.endMs());
        if (zoneStart >= zoneEnd) {
            return false;
        }
        return prev.endMs() > zoneStart && prev.startMs() < zoneEnd
                && cur.endMs() > zoneStart && cur.startMs() < zoneEnd;
    }

    private static boolean containmentSimilar(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        if (!(a.contains(b) || b.contains(a))) {
            return false;
        }
        int shorter = Math.min(a.length(), b.length());
        int longer = Math.max(a.length(), b.length());
        return shorter >= 4 && ((double) shorter / longer) >= 0.6;
    }

    private static boolean preferCandidate(
            TimedUtterance prev,
            TimedUtterance cur,
            Map<Integer, TranscriptionWindow> windows) {
        TranscriptionWindow prevWin = windows.get(prev.windowIndex());
        TranscriptionWindow curWin = windows.get(cur.windowIndex());
        boolean prevClippedAtEnd = prevWin != null && Math.abs(prevWin.endMs() - prev.endMs()) <= BOUNDARY_EDGE_TOLERANCE_MS;
        boolean curClippedAtStart = curWin != null && Math.abs(cur.startMs() - curWin.startMs()) <= BOUNDARY_EDGE_TOLERANCE_MS;
        if (prevClippedAtEnd && !curClippedAtStart) {
            return true;
        }
        if (!prevClippedAtEnd && curClippedAtStart) {
            return false;
        }
        String normPrev = normalizeForCompare(prev.text());
        String normCur = normalizeForCompare(cur.text());
        return normCur.length() > normPrev.length();
    }

    private static String normalizeForCompare(String text) {
        String nfkc = Normalizer.normalize(text == null ? "" : text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return NON_WORD_OR_PUNCT.matcher(nfkc).replaceAll("");
    }

    private static boolean bigramSimilar(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        if (a.equals(b)) {
            return true;
        }
        Set<String> gramsA = charBigrams(a);
        Set<String> gramsB = charBigrams(b);
        if (gramsA.isEmpty() || gramsB.isEmpty()) {
            return false;
        }
        int inter = 0;
        for (String g : gramsA) {
            if (gramsB.contains(g)) inter++;
        }
        int union = gramsA.size() + gramsB.size() - inter;
        return union > 0 && ((double) inter / union) >= 0.55;
    }

    private static Set<String> charBigrams(String text) {
        Set<String> grams = new HashSet<>();
        int[] cp = text.codePoints().toArray();
        if (cp.length == 1) {
            grams.add(new String(cp, 0, 1));
            return grams;
        }
        for (int i = 0; i + 1 < cp.length; i++) {
            grams.add(new String(cp, i, 2));
        }
        return grams;
    }
}
