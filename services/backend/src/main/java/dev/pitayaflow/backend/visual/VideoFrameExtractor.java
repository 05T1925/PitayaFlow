package dev.pitayaflow.backend.visual;

import dev.pitayaflow.backend.MediaProcessEnv;
import dev.pitayaflow.backend.MediaProcessGuard;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * Extracts bounded candidate keyframes from a local video file using fast I-frame scene-change
 * detection ({@code -skip_frame nokey} + {@code -fps_mode vfr} + {@code showinfo} real PTS parsing)
 * with compatibility fallback for older FFmpeg builds ({@code -vsync vfr}), minimal environment
 * allowlisting ({@link MediaProcessEnv}), and bounded global process concurrency ({@link MediaProcessGuard}).
 */
@Component
public final class VideoFrameExtractor {
    private static final Logger log = LoggerFactory.getLogger(VideoFrameExtractor.class);
    private static final int MAX_FRAMES_CAP = 120;
    private static final int TIMEOUT_SECONDS = 45;
    private static final long DEFAULT_MAX_STATIC_GAP_MS = 30_000L;
    private static final Pattern SHOWINFO_PTS = Pattern.compile("pts_time:([0-9]+(?:\\.[0-9]+)?)");

    private final String ffmpeg;
    private final long maxStaticGapMs;
    @Nullable
    private final MediaProcessGuard processGuard;

    @Autowired
    public VideoFrameExtractor(
            @Value("${pf.asr.ffmpeg:ffmpeg}") String ffmpeg,
            @Nullable MediaProcessGuard processGuard,
            @Value("${pf.visual.max-static-gap-ms:30000}") long maxStaticGapMs) {
        this.ffmpeg = (ffmpeg == null || ffmpeg.isBlank()) ? "ffmpeg" : ffmpeg.trim();
        this.processGuard = processGuard;
        this.maxStaticGapMs = Math.max(1L, maxStaticGapMs);
    }

    public VideoFrameExtractor(String ffmpeg, @Nullable MediaProcessGuard processGuard) {
        this(ffmpeg, processGuard, DEFAULT_MAX_STATIC_GAP_MS);
    }

    /** Backwards-compatible constructor for unit tests without a concurrency guard. */
    public VideoFrameExtractor(String ffmpeg) {
        this(ffmpeg, null);
    }

    public VideoFrameExtractor(String ffmpeg, long maxStaticGapMs) {
        this(ffmpeg, null, maxStaticGapMs);
    }

    public List<VideoVisualPipelineService.CandidateFrame> extractKeyframes(
            Path videoPath,
            Path outDir,
            long videoDurationMs,
            int maxFrames) throws Exception {
        return extractKeyframes(videoPath, outDir, videoDurationMs, maxFrames, false);
    }

    /**
     * Extracts JPEG candidate keyframes into {@code outDir} with real frame PTS timestamps parsed
     * from FFmpeg {@code showinfo}. Uses {@code -skip_frame nokey} fast I-frame scene detection first,
     * falling back to all I-frames and finally periodic sampling if fewer than 2 keyframes exist.
     */
    public List<VideoVisualPipelineService.CandidateFrame> extractKeyframes(
            Path videoPath,
            Path outDir,
            long videoDurationMs,
            int maxFrames,
            boolean highResForOcr) throws Exception {
        return extractKeyframes(videoPath, outDir, videoDurationMs, maxFrames, highResForOcr, maxStaticGapMs);
    }

    public List<VideoVisualPipelineService.CandidateFrame> extractKeyframes(
            Path videoPath, Path outDir, long videoDurationMs, int maxFrames, boolean highResForOcr,
            long requestedMaxStaticGapMs) throws Exception {
        if (processGuard != null) {
            return processGuard.withFfmpegPermit(() ->
                    extractKeyframesInternal(videoPath, outDir, videoDurationMs, maxFrames, highResForOcr,
                            Math.max(1L, requestedMaxStaticGapMs)));
        }
        return extractKeyframesInternal(videoPath, outDir, videoDurationMs, maxFrames, highResForOcr,
                Math.max(1L, requestedMaxStaticGapMs));
    }

    private List<VideoVisualPipelineService.CandidateFrame> extractKeyframesInternal(
            Path videoPath,
            Path outDir,
            long videoDurationMs,
            int maxFrames,
            boolean highResForOcr,
            long requestedMaxStaticGapMs) throws IOException, InterruptedException {
        int limit = Math.clamp(maxFrames <= 0 ? 48 : maxFrames, 1, MAX_FRAMES_CAP);
        int width = highResForOcr ? 960 : 640;
        String quality = highResForOcr ? "4" : "5";
        Files.createDirectories(outDir);

        // Pass 1: Fast I-frame scene-cut detection with real PTS logging via showinfo.
        FfmpegRun sceneRun = runVfrFfmpeg(
                true,
                videoPath,
                String.format(Locale.ROOT, "select='gt(scene,0.22)+eq(n,0)',scale='min(%d,iw)':-2,showinfo", width),
                limit,
                quality,
                outDir.resolve("scene-%04d.jpg"));
        List<Path> extracted = listJpegs(outDir, "scene-");
        List<Long> ptsList = sceneRun.ptsMillis();

        // Pass 2: If fewer than 2 scene-cut I-frames, try all I-frames (still 5-8x faster than full decode).
        if (extracted.size() < 2) {
            FfmpegRun keyRun = runVfrFfmpeg(
                    true,
                    videoPath,
                    String.format(Locale.ROOT, "scale='min(%d,iw)':-2,showinfo", width),
                    limit,
                    quality,
                    outDir.resolve("key-%04d.jpg"));
            List<Path> keyFrames = listJpegs(outDir, "key-");
            if (keyFrames.size() > extracted.size()) {
                extracted = keyFrames;
                ptsList = keyRun.ptsMillis();
            }
        }

        // Pass 3: Periodic fallback for single-GOP / ultra-steady videos.
        if (extracted.size() < 2) {
            double durationSec = Math.max(1.0, videoDurationMs / 1000.0);
            int targetCount = Math.min(limit, Math.max(2, (int) Math.ceil(durationSec / 5.0)));
            double fps = Math.max(0.02, Math.min(1.0, targetCount / durationSec));
            FfmpegRun periodicRun = runFfmpeg(List.of(
                    ffmpeg, "-nostdin", "-loglevel", "info", "-y",
                    "-i", videoPath.toString(),
                    "-an", "-sn", "-dn",
                    "-vf", String.format(Locale.ROOT, "fps=%.4f,scale='min(%d,iw)':-2,showinfo", fps, width),
                    "-frames:v", String.valueOf(limit),
                    "-q:v", quality,
                    outDir.resolve("periodic-%04d.jpg").toString()));
            List<Path> periodic = listJpegs(outDir, "periodic-");
            if (!periodic.isEmpty()) {
                extracted = periodic;
                ptsList = periodicRun.ptsMillis();
            }
        }

        List<VideoVisualPipelineService.CandidateFrame> result = new ArrayList<>(extracted.size());
        long span = Math.max(1_000L, videoDurationMs);
        int total = extracted.size();
        for (int i = 0; i < total; i++) {
            long ts;
            if (i < ptsList.size() && ptsList.get(i) >= 0L) {
                ts = Math.min(span - 1L, ptsList.get(i));
            } else {
                ts = total <= 1 ? 0L : Math.min(span - 1L, (span * i) / total);
            }
            result.add(new VideoVisualPipelineService.CandidateFrame(i, ts, extracted.get(i)));
        }
        return fillStaticGaps(result, span, limit, requestedMaxStaticGapMs);
    }

    private static List<VideoVisualPipelineService.CandidateFrame> fillStaticGaps(
            List<VideoVisualPipelineService.CandidateFrame> frames, long durationMs, int limit, long maxGapMs) {
        if (frames.isEmpty() || maxGapMs <= 0) return frames;
        List<VideoVisualPipelineService.CandidateFrame> sorted = new ArrayList<>(frames);
        sorted.sort(Comparator.comparingLong(VideoVisualPipelineService.CandidateFrame::timestampMs));
        List<VideoVisualPipelineService.CandidateFrame> out = new ArrayList<>();
        int syntheticIndex = -1;
        for (int i = 0; i < sorted.size(); i++) {
            VideoVisualPipelineService.CandidateFrame current = sorted.get(i);
            if (i == 0 && current.timestampMs() > maxGapMs) {
                long anchor = maxGapMs;
                while (anchor < current.timestampMs() && out.size() < limit) {
                    out.add(new VideoVisualPipelineService.CandidateFrame(
                            syntheticIndex--, anchor, current.imagePath(), true));
                    anchor += maxGapMs;
                }
            }
            if (!out.isEmpty()) {
                VideoVisualPipelineService.CandidateFrame previous = out.getLast();
                long anchor = previous.timestampMs() + maxGapMs;
                while (anchor < current.timestampMs() && out.size() < limit) {
                    out.add(new VideoVisualPipelineService.CandidateFrame(
                            syntheticIndex--, anchor, previous.imagePath(), true));
                    anchor += maxGapMs;
                }
            }
            if (out.size() < limit) out.add(current);
        }
        if (!out.isEmpty()) {
            VideoVisualPipelineService.CandidateFrame last = out.getLast();
            long anchor = last.timestampMs() + maxGapMs;
            while (anchor < durationMs && out.size() < limit) {
                out.add(new VideoVisualPipelineService.CandidateFrame(syntheticIndex--, anchor, last.imagePath(), true));
                anchor += maxGapMs;
            }
        }
        out.sort(Comparator.comparingLong(VideoVisualPipelineService.CandidateFrame::timestampMs));
        return out;
    }

    private FfmpegRun runVfrFfmpeg(
            boolean nokeyOnly,
            Path videoPath,
            String vf,
            int limit,
            String quality,
            Path outputPattern) throws IOException, InterruptedException {
        List<String> cmd = buildVfrCommand(nokeyOnly, "-fps_mode", videoPath, vf, limit, quality, outputPattern);
        FfmpegRun run = runFfmpeg(cmd);
        if (run.exitCode() != 0 && run.unrecognizedFpsMode()) {
            // Backwards compatibility for FFmpeg < 5.1 where -fps_mode is unavailable.
            List<String> legacy = buildVfrCommand(nokeyOnly, "-vsync", videoPath, vf, limit, quality, outputPattern);
            run = runFfmpeg(legacy);
        }
        return run;
    }

    private List<String> buildVfrCommand(
            boolean nokeyOnly,
            String vfrFlag,
            Path videoPath,
            String vf,
            int limit,
            String quality,
            Path outputPattern) {
        List<String> cmd = new ArrayList<>(18);
        cmd.add(ffmpeg);
        cmd.add("-nostdin");
        cmd.add("-loglevel");
        cmd.add("info");
        cmd.add("-y");
        if (nokeyOnly) {
            cmd.add("-skip_frame");
            cmd.add("nokey");
        }
        cmd.add("-i");
        cmd.add(videoPath.toString());
        cmd.add("-an");
        cmd.add("-sn");
        cmd.add("-dn");
        cmd.add("-vf");
        cmd.add(vf);
        cmd.add(vfrFlag);
        cmd.add("vfr");
        cmd.add("-frames:v");
        cmd.add(String.valueOf(limit));
        cmd.add("-q:v");
        cmd.add(quality);
        cmd.add(outputPattern.toString());
        return cmd;
    }

    private record FfmpegRun(int exitCode, List<Long> ptsMillis, boolean unrecognizedFpsMode) {}

    private FfmpegRun runFfmpeg(List<String> cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        MediaProcessEnv.applyMinimal(pb);
        Process proc = pb.start();
        List<Long> ptsMillis = new ArrayList<>();
        boolean[] unrecognizedFps = {false};
        Thread drainer = Thread.ofVirtual().start(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.contains("Unrecognized option 'fps_mode'")) {
                        unrecognizedFps[0] = true;
                    }
                    if (line.contains("pts_time:")) {
                        Matcher m = SHOWINFO_PTS.matcher(line);
                        if (m.find()) {
                            double sec = Double.parseDouble(m.group(1));
                            ptsMillis.add(Math.max(0L, Math.round(sec * 1000.0)));
                        }
                    }
                }
            } catch (Exception ignored) {
                // ignore closed stream or malformed showinfo line
            }
        });
        try {
            if (!proc.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new IOException("ffmpeg keyframe extraction timed out");
            }
            drainer.join(1_000L);
            int code = proc.exitValue();
            if (code != 0) {
                log.debug("ffmpeg_keyframe_nonzero exit={} unrecognized_fps_mode={}", code, unrecognizedFps[0]);
            }
            return new FfmpegRun(code, ptsMillis, unrecognizedFps[0]);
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
