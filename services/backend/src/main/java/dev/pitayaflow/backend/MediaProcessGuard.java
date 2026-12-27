package dev.pitayaflow.backend;

import dev.pitayaflow.backend.observability.PitayaMetrics;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * Bounded process-level concurrency guard for native media binaries ({@code ffmpeg} / {@code ffprobe})
 * plus per-video single-flight deduplication for expensive {@code visual-index} jobs so concurrent
 * uploads or keyframe indexing requests cannot saturate CPU, RAM, or Tomcat worker threads.
 */
@Component
public final class MediaProcessGuard {
    private static final long DEFAULT_ACQUIRE_WAIT_MS = 3_000L;

    private final Semaphore ffmpegPermits;
    private final Semaphore ffprobePermits;
    private final long acquireWaitMs;
    private final Set<String> activeVisualJobs = ConcurrentHashMap.newKeySet();
    @Nullable
    private final PitayaMetrics metrics;

    @Autowired
    public MediaProcessGuard(
            @Value("${pf.media.ffmpeg-max-concurrent:2}") int maxFfmpeg,
            @Value("${pf.media.ffprobe-max-concurrent:4}") int maxFfprobe,
            @Nullable PitayaMetrics metrics) {
        this(maxFfmpeg, maxFfprobe, DEFAULT_ACQUIRE_WAIT_MS, metrics);
    }

    MediaProcessGuard(int maxFfmpeg, int maxFfprobe, long acquireWaitMs, @Nullable PitayaMetrics metrics) {
        this.ffmpegPermits = new Semaphore(Math.clamp(maxFfmpeg, 1, 16), true);
        this.ffprobePermits = new Semaphore(Math.clamp(maxFfprobe, 1, 32), true);
        this.acquireWaitMs = Math.max(10L, acquireWaitMs);
        this.metrics = metrics;
    }

    @FunctionalInterface
    public interface CheckedSupplier<T> {
        T get() throws Exception;
    }

    public <T> T withFfmpegPermit(CheckedSupplier<T> action) throws Exception {
        return runWithPermit("ffmpeg", ffmpegPermits, action);
    }

    public <T> T withFfprobePermit(CheckedSupplier<T> action) throws Exception {
        return runWithPermit("ffprobe", ffprobePermits, action);
    }

    /** Prevents duplicate concurrent visual-index extraction on the same (videoId, sourceVersion). */
    public <T> T withVisualIndexSingleFlight(String videoId, long sourceVersion, CheckedSupplier<T> action) throws Exception {
        String key = videoId + ":v" + sourceVersion;
        if (!activeVisualJobs.add(key)) {
            if (metrics != null) {
                metrics.recordRateLimited("visual_index_duplicate");
            }
            throw ApiError.conflict("CONFLICT");
        }
        try {
            return action.get();
        } finally {
            activeVisualJobs.remove(key);
        }
    }

    private <T> T runWithPermit(String tool, Semaphore sem, CheckedSupplier<T> action) throws Exception {
        long t0 = System.nanoTime();
        boolean acquired = sem.tryAcquire(acquireWaitMs, TimeUnit.MILLISECONDS);
        if (!acquired) {
            if (metrics != null) {
                metrics.recordRateLimited("media_process_" + tool);
                metrics.recordMediaProcess(tool, "rejected_busy", System.nanoTime() - t0);
            }
            throw new ApiError(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS");
        }
        try {
            T result = action.get();
            if (metrics != null) {
                metrics.recordMediaProcess(tool, "ok", System.nanoTime() - t0);
            }
            return result;
        } catch (Exception ex) {
            if (metrics != null) {
                metrics.recordMediaProcess(tool, "error", System.nanoTime() - t0);
            }
            throw ex;
        } finally {
            sem.release();
        }
    }
}
