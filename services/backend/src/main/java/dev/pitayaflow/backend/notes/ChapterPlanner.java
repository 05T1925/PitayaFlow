package dev.pitayaflow.backend.notes;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.VideoSegmentOrigin;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import org.springframework.lang.Nullable;

/**
 * Pure deterministic chapter planner ({@code chapter-plan-1}) for public course videos.
 *
 * <p>Invariants:
 * <ul>
 *   <li>Input order independence: narration units are canonically sorted by {@code (startMs, segmentId)}
 *       before planning and digesting, so shuffled input rows always yield the exact same plan and
 *       {@code planDigest}.</li>
 *   <li>Full non-overlapping coverage: chapter half-open spans {@code [startMs, endMs)} tile
 *       {@code [0, durationMs)} with zero gaps and zero overlaps.</li>
 *   <li>Boundary integrity: cuts only occur at pause midpoints ({@code gap >= minGapMs}) or exact unit
 *       boundaries — never inside a narration utterance. Short trailing tails are merged back.</li>
 *   <li>Zero-unit videos produce an empty chapter list so callers can record {@code NO_EVIDENCE}
 *       with zero model calls.</li>
 * </ul>
 */
public final class ChapterPlanner {
    public static final String PLAN_RULE = "chapter-plan-1";
    public static final long DEFAULT_MIN_CHAPTER_MS = 240_000L;
    public static final long DEFAULT_TARGET_CHAPTER_MS = 480_000L;
    public static final long DEFAULT_MAX_CHAPTER_MS = 900_000L;
    public static final long DEFAULT_MIN_GAP_MS = 3_000L;
    public static final int DEFAULT_MAX_CHAPTERS = 12;

    public record Params(
            long minChapterMs,
            long targetChapterMs,
            long maxChapterMs,
            long minGapMs,
            int maxChapters) {
        public static Params defaults() {
            return new Params(
                    DEFAULT_MIN_CHAPTER_MS,
                    DEFAULT_TARGET_CHAPTER_MS,
                    DEFAULT_MAX_CHAPTER_MS,
                    DEFAULT_MIN_GAP_MS,
                    DEFAULT_MAX_CHAPTERS);
        }
    }

    public record NarrationUnit(
            long segmentId,
            long startMs,
            long endMs,
            String origin,
            String text,
            String textSha256,
            @Nullable String timePrecision) {
        public NarrationUnit(
                long segmentId,
                long startMs,
                long endMs,
                String origin,
                String text,
                String textSha256) {
            this(segmentId, startMs, endMs, origin, text, textSha256,
                    VideoSegmentOrigin.defaultTimePrecision(origin));
        }
    }

    public record PlannedChapter(
            int chapterNo,
            long startMs,
            long endMs,
            List<NarrationUnit> units,
            String unitsDigest) {}

    public record Plan(
            String planRule,
            String planDigest,
            long durationMs,
            List<PlannedChapter> chapters) {}

    private ChapterPlanner() {}

    public static Plan plan(
            String videoId,
            long sourceVersion,
            String contentSha256,
            long durationMs,
            List<NarrationUnit> rawUnits) {
        return plan(videoId, sourceVersion, contentSha256, durationMs, rawUnits, Params.defaults());
    }

    public static Plan plan(
            String videoId,
            long sourceVersion,
            String contentSha256,
            long durationMs,
            List<NarrationUnit> rawUnits,
            Params params) {
        if (durationMs <= 0) {
            throw ApiError.bad("invalid video duration");
        }
        Params effective = params == null ? Params.defaults() : params;
        List<NarrationUnit> sorted = new ArrayList<>(rawUnits == null ? List.of() : rawUnits);
        sorted.sort(Comparator.comparingLong(NarrationUnit::startMs).thenComparingLong(NarrationUnit::segmentId));

        String planDigest = computePlanDigest(videoId, sourceVersion, contentSha256, durationMs, effective, sorted);
        if (sorted.isEmpty()) {
            return new Plan(PLAN_RULE, planDigest, durationMs, List.of());
        }

        // Precompute candidate boundaries: every inter-unit boundary, marking pause gaps >= minGapMs.
        record CutCandidate(long atMs, long gapMs, boolean isPause) {}
        List<CutCandidate> candidates = new ArrayList<>();
        for (int i = 0; i < sorted.size() - 1; i++) {
            NarrationUnit left = sorted.get(i);
            NarrationUnit right = sorted.get(i + 1);
            long gap = right.startMs() - left.endMs();
            if (gap >= effective.minGapMs()) {
                long mid = left.endMs() + (gap / 2L);
                candidates.add(new CutCandidate(mid, gap, true));
            } else if (right.startMs() > left.startMs()) {
                long boundary = Math.max(left.endMs(), right.startMs());
                candidates.add(new CutCandidate(Math.min(boundary, durationMs), Math.max(0L, gap), false));
            }
        }

        List<Long> cutPoints = new ArrayList<>();
        cutPoints.add(0L);
        long start = 0L;
        while (start + effective.maxChapterMs() < durationMs) {
            long windowMin = start + effective.minChapterMs();
            long windowTarget = start + effective.targetChapterMs();
            long windowMax = Math.min(durationMs, start + effective.maxChapterMs());

            CutCandidate bestPause = null;
            CutCandidate bestBoundary = null;
            for (CutCandidate cand : candidates) {
                if (cand.atMs() < windowMin || cand.atMs() > windowMax) {
                    continue;
                }
                if (cand.isPause()) {
                    if (bestPause == null
                            || cand.gapMs() > bestPause.gapMs()
                            || (cand.gapMs() == bestPause.gapMs()
                                    && Math.abs(cand.atMs() - windowTarget) < Math.abs(bestPause.atMs() - windowTarget))
                            || (cand.gapMs() == bestPause.gapMs()
                                    && Math.abs(cand.atMs() - windowTarget) == Math.abs(bestPause.atMs() - windowTarget)
                                    && cand.atMs() < bestPause.atMs())) {
                        bestPause = cand;
                    }
                }
                if (bestBoundary == null
                        || Math.abs(cand.atMs() - windowTarget) < Math.abs(bestBoundary.atMs() - windowTarget)
                        || (Math.abs(cand.atMs() - windowTarget) == Math.abs(bestBoundary.atMs() - windowTarget)
                                && cand.atMs() < bestBoundary.atMs())) {
                    bestBoundary = cand;
                }
            }

            CutCandidate chosen = bestPause != null ? bestPause : bestBoundary;
            if (chosen == null || chosen.atMs() <= start || chosen.atMs() >= durationMs) {
                break;
            }
            cutPoints.add(chosen.atMs());
            start = chosen.atMs();
            if (cutPoints.size() > effective.maxChapters() + 2) {
                throw ApiError.conflict("NOTES_TOO_LONG");
            }
        }
        cutPoints.add(durationMs);

        // Merge short trailing chapter back into previous chapter if shorter than minChapterMs.
        if (cutPoints.size() >= 3) {
            long lastSpan = cutPoints.getLast() - cutPoints.get(cutPoints.size() - 2);
            if (lastSpan < effective.minChapterMs()) {
                cutPoints.remove(cutPoints.size() - 2);
            }
        }

        int chapterCount = cutPoints.size() - 1;
        if (chapterCount > effective.maxChapters()) {
            throw ApiError.conflict("NOTES_TOO_LONG");
        }

        List<PlannedChapter> chapters = new ArrayList<>(chapterCount);
        for (int idx = 0; idx < chapterCount; idx++) {
            long cStart = cutPoints.get(idx);
            long cEnd = cutPoints.get(idx + 1);
            boolean isLast = idx == chapterCount - 1;
            List<NarrationUnit> memberUnits = new ArrayList<>();
            for (NarrationUnit u : sorted) {
                if (u.startMs() >= cStart && (isLast ? u.startMs() <= cEnd : u.startMs() < cEnd)) {
                    memberUnits.add(u);
                }
            }
            chapters.add(new PlannedChapter(
                    idx + 1,
                    cStart,
                    cEnd,
                    List.copyOf(memberUnits),
                    computeUnitsDigest(memberUnits)));
        }
        return new Plan(PLAN_RULE, planDigest, durationMs, List.copyOf(chapters));
    }

    public static String sha256(String text) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String computePlanDigest(
            String videoId,
            long sourceVersion,
            String contentSha256,
            long durationMs,
            Params params,
            List<NarrationUnit> sorted) {
        StringBuilder sb = new StringBuilder();
        appendField(sb, PLAN_RULE);
        appendField(sb, String.valueOf(params.minChapterMs()));
        appendField(sb, String.valueOf(params.targetChapterMs()));
        appendField(sb, String.valueOf(params.maxChapterMs()));
        appendField(sb, String.valueOf(params.minGapMs()));
        appendField(sb, String.valueOf(params.maxChapters()));
        appendField(sb, videoId == null ? "" : videoId);
        appendField(sb, String.valueOf(sourceVersion));
        appendField(sb, contentSha256 == null ? "" : contentSha256);
        appendField(sb, String.valueOf(durationMs));
        for (NarrationUnit u : sorted) {
            appendField(sb, String.valueOf(u.segmentId()));
            appendField(sb, String.valueOf(u.startMs()));
            appendField(sb, String.valueOf(u.endMs()));
            appendField(sb, u.textSha256() == null || u.textSha256().isBlank() ? sha256(u.text()) : u.textSha256());
        }
        return sha256(sb.toString());
    }

    private static String computeUnitsDigest(List<NarrationUnit> units) {
        StringBuilder sb = new StringBuilder();
        for (NarrationUnit u : units) {
            appendField(sb, String.valueOf(u.segmentId()));
            appendField(sb, String.valueOf(u.startMs()));
            appendField(sb, String.valueOf(u.endMs()));
            appendField(sb, u.textSha256() == null || u.textSha256().isBlank() ? sha256(u.text()) : u.textSha256());
        }
        return sha256(sb.toString());
    }

    private static void appendField(StringBuilder sb, String value) {
        String safe = value == null ? "" : value;
        sb.append(safe.length()).append(':').append(safe).append('|');
    }
}
