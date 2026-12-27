package dev.pitayaflow.backend.assistant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Runs deterministic assistant preparation branches against one immutable request snapshot. */
@Service
public final class PreparationCoordinator implements AutoCloseable {
    public enum MoodStatus {
        OK,
        TIMEOUT_DEGRADED
    }

    public record RequestSnapshot(
            long ownerId,
            String videoId,
            Long sourceVersion,
            String mediaId,
            String sessionId,
            String message,
            List<Map<String, String>> recentHistory,
            String timeWindow,
            String snapshotHash) {
        public RequestSnapshot {
            videoId = normalize(videoId);
            mediaId = normalize(mediaId);
            sessionId = normalize(sessionId);
            message = normalize(message);
            timeWindow = normalize(timeWindow);
            List<Map<String, String>> history = new ArrayList<>();
            if (recentHistory != null) {
                for (Map<String, String> item : recentHistory) {
                    if (item == null) continue;
                    Map<String, String> copy = new LinkedHashMap<>();
                    item.forEach((key, value) -> {
                        if (key != null && value != null) copy.put(key, value);
                    });
                    history.add(Collections.unmodifiableMap(copy));
                }
            }
            recentHistory = Collections.unmodifiableList(history);
            snapshotHash = snapshotHash == null || snapshotHash.isBlank()
                    ? hash(ownerId, videoId, sourceVersion, mediaId, sessionId, message, recentHistory, timeWindow)
                    : snapshotHash.trim();
        }

        public RequestSnapshot(
                long ownerId,
                String videoId,
                Long sourceVersion,
                String mediaId,
                String sessionId,
                String message,
                List<Map<String, String>> recentHistory,
                String timeWindow) {
            this(ownerId, videoId, sourceVersion, mediaId, sessionId, message, recentHistory, timeWindow, null);
        }
    }

    public record PreparationResult(
            String snapshotHash,
            String intent,
            String mood,
            MoodStatus moodStatus,
            boolean needsClarification,
            List<Map<String, Object>> clarificationOptions,
            List<String> degradedBranches,
            long parallelElapsedMs) {
        public PreparationResult {
            clarificationOptions = clarificationOptions == null
                    ? List.of() : List.copyOf(clarificationOptions);
            degradedBranches = degradedBranches == null ? List.of() : List.copyOf(degradedBranches);
        }
    }

    @FunctionalInterface
    public interface IntentBranch extends Function<RequestSnapshot, String> {}

    @FunctionalInterface
    public interface MoodBranch extends Function<RequestSnapshot, String> {}

    @FunctionalInterface
    public interface ClarificationBranch extends Function<RequestSnapshot, ClarificationDecision> {}

    public record ClarificationDecision(boolean needsClarification, List<Map<String, Object>> options) {
        public ClarificationDecision {
            options = options == null ? List.of() : List.copyOf(options);
        }
    }

    private final long moodTimeoutMs;
    private final ExecutorService executor;
    private final IntentBranch intentBranch;
    private final MoodBranch moodBranch;
    private final ClarificationBranch clarificationBranch;

    @Autowired
    public PreparationCoordinator(@Value("${pf.companion.mood-timeout-ms:120}") long moodTimeoutMs) {
        this(moodTimeoutMs,
                snapshot -> CompanionAssistantService.classifyIntent(
                        snapshot.message(), !snapshot.videoId().isBlank(), !snapshot.mediaId().isBlank(),
                        !snapshot.recentHistory().isEmpty()),
                snapshot -> CompanionAssistantService.detectMood(snapshot.message()),
                PreparationCoordinator::defaultClarificationDecision);
    }

    public PreparationCoordinator() {
        this(120L);
    }

    public PreparationCoordinator(
            long moodTimeoutMs,
            IntentBranch intentBranch,
            MoodBranch moodBranch,
            ClarificationBranch clarificationBranch) {
        this.moodTimeoutMs = Math.max(1L, moodTimeoutMs);
        this.intentBranch = Objects.requireNonNull(intentBranch, "intentBranch");
        this.moodBranch = Objects.requireNonNull(moodBranch, "moodBranch");
        this.clarificationBranch = Objects.requireNonNull(clarificationBranch, "clarificationBranch");
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    public PreparationResult prepare(RequestSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        long started = System.nanoTime();
        Future<String> intentFuture = executor.submit(() -> intentBranch.apply(snapshot));
        Future<String> moodFuture = executor.submit(() -> moodBranch.apply(snapshot));
        Future<ClarificationDecision> clarificationFuture = executor.submit(() -> clarificationBranch.apply(snapshot));
        String intent = readIntent(intentFuture);
        ClarificationDecision clarification = readClarification(clarificationFuture);
        String mood = "UNKNOWN";
        MoodStatus moodStatus = MoodStatus.OK;
        List<String> degraded = new ArrayList<>();
        try {
            mood = clean(moodFuture.get(moodTimeoutMs, TimeUnit.MILLISECONDS));
            if (mood.isBlank()) mood = "UNKNOWN";
        } catch (TimeoutException timeout) {
            moodFuture.cancel(true);
            moodStatus = MoodStatus.TIMEOUT_DEGRADED;
            degraded.add("MOOD");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            moodStatus = MoodStatus.TIMEOUT_DEGRADED;
            degraded.add("MOOD");
        } catch (ExecutionException failed) {
            moodStatus = MoodStatus.TIMEOUT_DEGRADED;
            degraded.add("MOOD");
        }
        long elapsed = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
        return new PreparationResult(snapshot.snapshotHash(), intent, mood, moodStatus,
                clarification.needsClarification(), clarification.options(), degraded, elapsed);
    }

    private static String readIntent(Future<String> future) {
        try {
            String value = clean(future.get());
            return value.isBlank() ? "GENERAL" : value;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "GENERAL";
        } catch (ExecutionException failed) {
            return "GENERAL";
        }
    }

    private static ClarificationDecision readClarification(Future<ClarificationDecision> future) {
        try {
            ClarificationDecision result = future.get();
            return result == null ? new ClarificationDecision(false, List.of()) : result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new ClarificationDecision(false, List.of());
        } catch (ExecutionException failed) {
            return new ClarificationDecision(false, List.of());
        }
    }

    private static ClarificationDecision defaultClarificationDecision(RequestSnapshot snapshot) {
        String intent = CompanionAssistantService.classifyIntent(
                snapshot.message(), !snapshot.videoId().isBlank(), !snapshot.mediaId().isBlank(),
                !snapshot.recentHistory().isEmpty());
        if (!"CLARIFICATION_REQUIRED".equals(intent)) {
            return new ClarificationDecision(false, List.of());
        }
        return new ClarificationDecision(true, List.of(
                Map.of("label", "对比热门公开课程数据", "prompt", "帮我对比热门公开课程的播放与弹幕热度"),
                Map.of("label", "查看我的今日学习卡计划", "prompt", "查看我今天到期的学习卡复习计划"),
                Map.of("label", "按面试薄弱点推荐补强课程", "prompt", "针对我的面试薄弱点推荐补强课程片段"),
                Map.of("label", "查看我的个人记忆", "prompt", "你记得我的哪些学习偏好和目标？")));
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    private static String hash(
            long ownerId, String videoId, Long sourceVersion, String mediaId, String sessionId, String message,
            List<Map<String, String>> history, String timeWindow) {
        StringBuilder canonical = new StringBuilder();
        append(canonical, String.valueOf(ownerId));
        append(canonical, videoId);
        append(canonical, sourceVersion == null ? "" : String.valueOf(sourceVersion));
        append(canonical, mediaId);
        append(canonical, sessionId);
        append(canonical, message);
        for (Map<String, String> item : history) {
            item.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> { append(canonical, entry.getKey()); append(canonical, entry.getValue()); });
        }
        append(canonical, timeWindow);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (Exception ex) {
            throw new IllegalStateException("snapshot hash unavailable", ex);
        }
    }

    private static void append(StringBuilder target, String value) {
        String safe = value == null ? "" : value;
        target.append(safe.length()).append(':').append(safe).append('|');
    }
}
