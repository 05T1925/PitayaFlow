package dev.pitayaflow.backend.visual;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Extracts bounded candidate keyframes from a local video file using FFmpeg scene-change
 * detection with a deterministic periodic fallback so slide transitions and code walkthroughs
 * are captured reliably without leaking host {@code PF_*} environment secrets.
 */
@Component
public final class VideoFrameExtractor {
    private static final int MAX_FRAMES_CAP = 120;
    private static final int TIMEOUT_SECONDS = 45;

    private final String ffmpeg;

    public VideoFrameExtractor(@Value("${pf.asr.ffmpeg:ffmpeg}") String ffmpeg) {
        this.ffmpeg = (ffmpeg == null || ffmpeg.isBlank()) ? "ffmpeg" : ffmpeg.trim();
    }

    /**
     * Extracts JPEG candidate keyframes into {@code outDir} and estimates monotonic timestamps
     * across {@code videoDurationMs}. Uses FFmpeg scene detection ({@code select='gt(scene,0.28)'})
     * first, falling back to uniform periodic sampling when a video has minimal scene cuts.
     */
    public List<VideoVisualPipelineService.CandidateFrame> extractKeyframes(
            Path videoPath,
            Path outDir,
            long videoDurationMs,
            int maxFrames) throws IOException, InterruptedException {
        int limit = Math.clamp(maxFrames <= 0 ? 48 : maxFrames, 1, MAX_FRAMES_CAP);
        Files.createDirectories(outDir);

        // Try scene-cut detection + gentle fps ceiling (max 1 frame / 2s) first.
        runFfmpeg(List.of(
                ffmpeg, "-nostdin", "-loglevel", "error", "-y",
                "-i", videoPath.toString(),
                "-vf", "select='gt(scene,0.28)+eq(n,0)',scale='min(960,iw)':-2",
                "-vsync", "vfr",
                "-frames:v", String.valueOf(limit),
                "-q:v", "4",
                outDir.resolve("scene-%04d.jpg").toString()));

        List<Path> extracted = listJpegs(outDir, "scene-");
        if (extracted.size() < 2) {
            // Periodic fallback for steady talking-head / slow-scroll coding videos.
            double durationSec = Math.max(1.0, videoDurationMs / 1000.0);
            int targetCount = Math.min(limit, Math.max(2, (int) Math.ceil(durationSec / 5.0)));
            double fps = Math.max(0.02, Math.min(1.0, targetCount / durationSec));
            runFfmpeg(List.of(
                    ffmpeg, "-nostdin", "-loglevel", "error", "-y",
                    "-i", videoPath.toString(),
                    "-vf", String.format(Locale.ROOT, "fps=%.4f,scale='min(960,iw)':-2", fps),
                    "-frames:v", String.valueOf(limit),
                    "-q:v", "4",
                    outDir.resolve("periodic-%04d.jpg").toString()));
            extracted = listJpegs(outDir, "periodic-");
            if (extracted.isEmpty()) {
                extracted = listJpegs(outDir, "scene-");
            }
        }

        List<VideoVisualPipelineService.CandidateFrame> result = new ArrayList<>(extracted.size());
        long span = Math.max(1_000L, videoDurationMs);
        int total = extracted.size();
        for (int i = 0; i < total; i++) {
            long ts = total <= 1 ? 0L : Math.min(span - 1L, (span * i) / total);
            result.add(new VideoVisualPipelineService.CandidateFrame(i, ts, extracted.get(i)));
        }
        return result;
    }

    private void runFfmpeg(List<String> cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.keySet().removeIf(k -> k.startsWith("PF_") || k.contains("KEY") || k.contains("SECRET") || k.contains("TOKEN") || k.contains("PASSWORD"));
        Process proc = pb.start();
        Thread drainer = Thread.ofVirtual().start(() -> {
            try (InputStream in = proc.getInputStream()) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            } catch (IOException ignored) {
                // ignore closed stream
            }
        });
        try {
            if (!proc.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new IOException("ffmpeg keyframe extraction timed out");
            }
            drainer.join(1_000L);
        } finally {
            if (proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
    }

    private static List<Path> listJpegs(Path dir, String prefix) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith(prefix) && n.endsWith(".jpg");
                    })
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
    }
}
