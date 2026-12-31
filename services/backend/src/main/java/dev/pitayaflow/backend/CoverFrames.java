package dev.pitayaflow.backend;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * PF-MEDIA-03: one-frame cover extraction for *published public* videos only.
 *
 * <p>This component never touches private media: callers pass a temp copy of an already
 * published public object. Extraction is best-effort — any failure returns {@code false}
 * and the caller stores NULL, so publishing is never blocked by a missing cover.</p>
 */
@Component
final class CoverFrames {
    private static final Logger log = LoggerFactory.getLogger(CoverFrames.class);
    private static final int DEFAULT_MAX_WIDTH = 1280;
    private final String executable;
    private final int timeoutSeconds;
    private final int maxWidth;
    private final boolean disabled;

    @Autowired
    CoverFrames(@Value("${pf.cover.ffmpeg:${pf.asr.ffmpeg:ffmpeg}}") String executable,
                @Value("${pf.cover.timeout-seconds:15}") int timeoutSeconds,
                @Value("${pf.cover.max-width:1280}") int maxWidth) {
        this(executable, timeoutSeconds, maxWidth, false);
    }

    CoverFrames(String executable, int timeoutSeconds) {
        this(executable, timeoutSeconds, DEFAULT_MAX_WIDTH);
    }

    private CoverFrames(String executable, int timeoutSeconds, int maxWidth, boolean disabled) {
        this.executable = executable;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.maxWidth = Math.clamp(maxWidth, 320, 1920);
        this.disabled = disabled;
    }

    /** Test seam: a disabled extractor that always reports failure without spawning a process. */
    static CoverFrames disabled() {
        return new CoverFrames("", 1, DEFAULT_MAX_WIDTH, true);
    }

    boolean enabled() {
        return !disabled;
    }

    int maxWidth() {
        return maxWidth;
    }

    List<String> command(Path video, Path target, long atMs) {
        double seconds = Math.max(0d, atMs / 1000d);
        return List.of(executable, "-nostdin", "-v", "error",
                "-ss", String.format(java.util.Locale.ROOT, "%.3f", seconds),
                "-i", video.toString(), "-frames:v", "1",
                "-vf", "scale='min(" + maxWidth + ",iw)':-2", "-q:v", "3", "-y", target.toString());
    }

    /** Writes one JPEG frame at {@code atMs} without upscaling the source. */
    boolean render(Path video, Path target, long atMs) {
        if (disabled) return false;
        List<String> command = command(video, target, atMs);
        Process process = null;
        try {
            process = MediaProcessEnv.applyMinimal(new ProcessBuilder(command).redirectErrorStream(true)).start();
            Thread drain = MediaProcessEnv.drainQuietly(process.getInputStream());
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                terminate(process);
                log.warn("cover_frame_timeout at_ms={}", atMs);
                return false;
            }
            drain.join(1000);
            if (process.exitValue() != 0) {
                log.warn("cover_frame_failed exit={} at_ms={}", process.exitValue(), atMs);
                return false;
            }
            return Files.isRegularFile(target) && Files.size(target) > 0;
        } catch (Exception error) {
            log.warn("cover_frame_error type={}", error.getClass().getSimpleName());
            return false;
        } finally {
            if (process != null && process.isAlive()) terminate(process);
        }
    }

    private static void terminate(Process process) {
        for (var child : process.toHandle().descendants().toList()) child.destroyForcibly();
        process.destroyForcibly();
    }
}
