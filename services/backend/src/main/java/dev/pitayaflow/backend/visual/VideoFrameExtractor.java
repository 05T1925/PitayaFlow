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
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/** Bounded local FFmpeg extraction. Only decoded JPEGs paired with showinfo PTS are real evidence. */
@Component
public final class VideoFrameExtractor {
    private static final Logger log = LoggerFactory.getLogger(VideoFrameExtractor.class);
    private static final int MAX_FRAMES_CAP = 120;
    private static final long PASS_TIMEOUT_MS = 45_000L;
    private static final long DEFAULT_MAX_STATIC_GAP_MS = 30_000L;
    private static final long DEFAULT_DEADLINE_MS = 90_000L;
    private static final Pattern SHOWINFO_PTS = Pattern.compile(
            "^\\[Parsed_showinfo_\\d+ @ [^\\]]+]\\s+n:\\s*\\d+\\s+pts:\\s*-?\\d+\\s+pts_time:\\s*"
                    + "(-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)\\s");

    private final String ffmpeg;
    private final long maxStaticGapMs;
    private final long totalDeadlineMs;
    @Nullable
    private final MediaProcessGuard processGuard;

    @Autowired
    public VideoFrameExtractor(
            @Value("${pf.asr.ffmpeg:ffmpeg}") String ffmpeg,
            @Nullable MediaProcessGuard processGuard,
            @Value("${pf.visual.max-static-gap-ms:30000}") long maxStaticGapMs,
            @Value("${pf.visual.extraction-deadline-ms:90000}") long totalDeadlineMs) {
        this.ffmpeg = (ffmpeg == null || ffmpeg.isBlank()) ? "ffmpeg" : ffmpeg.trim();
        this.processGuard = processGuard;
        this.maxStaticGapMs = Math.max(1L, maxStaticGapMs);
        this.totalDeadlineMs = Math.clamp(totalDeadlineMs, 1L, 300_000L);
    }

    public VideoFrameExtractor(String ffmpeg, @Nullable MediaProcessGuard processGuard, long maxStaticGapMs) {
        this(ffmpeg, processGuard, maxStaticGapMs, DEFAULT_DEADLINE_MS);
    }

    public VideoFrameExtractor(String ffmpeg, @Nullable MediaProcessGuard processGuard) {
        this(ffmpeg, processGuard, DEFAULT_MAX_STATIC_GAP_MS);
    }

    public VideoFrameExtractor(String ffmpeg) {
        this(ffmpeg, null);
    }

    public VideoFrameExtractor(String ffmpeg, long maxStaticGapMs) {
        this(ffmpeg, null, maxStaticGapMs);
    }

    public VideoFrameExtractor(String ffmpeg, long maxStaticGapMs, long totalDeadlineMs) {
        this(ffmpeg, null, maxStaticGapMs, totalDeadlineMs);
    }

    public record ExtractionResult(
            List<VideoVisualPipelineService.CandidateFrame> frames,
            int candidateBudget,
            String samplingStatus,
            @Nullable String partialReason) {
        public ExtractionResult {
            frames = List.copyOf(frames);
        }
    }

    public List<VideoVisualPipelineService.CandidateFrame> extractKeyframes(
            Path videoPath, Path outDir, long videoDurationMs, int maxFrames) throws Exception {
        return extractKeyframes(videoPath, outDir, videoDurationMs, maxFrames, false);
    }

    public List<VideoVisualPipelineService.CandidateFrame> extractKeyframes(
            Path videoPath, Path outDir, long videoDurationMs, int maxFrames, boolean highResForOcr) throws Exception {
        return extractKeyframes(videoPath, outDir, videoDurationMs, maxFrames, highResForOcr, maxStaticGapMs);
    }

    /** Compatibility list entry point; use the detailed result to inspect incomplete extraction. */
    public List<VideoVisualPipelineService.CandidateFrame> extractKeyframes(
            Path videoPath, Path outDir, long videoDurationMs, int maxFrames, boolean highResForOcr,
            long requestedMaxStaticGapMs) throws Exception {
        return extractKeyframesDetailed(videoPath, outDir, videoDurationMs, maxFrames, highResForOcr,
                requestedMaxStaticGapMs).frames();
    }

    /** The shared deadline bounds all passes, including the legacy VFR retry. Permit wait is separate. */
    public ExtractionResult extractKeyframesDetailed(
            Path videoPath, Path outDir, long videoDurationMs, int maxFrames, boolean highResForOcr,
            long requestedMaxStaticGapMs) throws Exception {
        if (processGuard != null) {
            return processGuard.withFfmpegPermit(() -> extractKeyframesInternal(
                    videoPath, outDir, videoDurationMs, maxFrames, highResForOcr,
                    Math.max(1L, requestedMaxStaticGapMs)));
        }
        return extractKeyframesInternal(videoPath, outDir, videoDurationMs, maxFrames, highResForOcr,
                Math.max(1L, requestedMaxStaticGapMs));
    }

    static int candidateBudget(long durationMs, int maxFrames, long gapMs) {
        int requested = Math.clamp(maxFrames <= 0 ? 48 : maxFrames, 1, MAX_FRAMES_CAP);
        // Include both endpoints: N candidates cover at most N-1 interior intervals.
        if (durationMs > 10 * 60_000L) {
            long needed = (long) Math.ceil(durationMs / (double) Math.max(1L, gapMs)) + 1;
            requested = Math.max(requested, (int) Math.min(MAX_FRAMES_CAP, needed));
        }
        return requested;
    }

    private ExtractionResult extractKeyframesInternal(
            Path source, Path outDir, long durationMs, int maxFrames, boolean highResForOcr, long gapMs)
            throws IOException, InterruptedException {
        int limit = candidateBudget(durationMs, maxFrames, gapMs);
        int width = highResForOcr ? 960 : 640;
        String quality = highResForOcr ? "4" : "5";
        Files.createDirectories(outDir);
        Deadline deadline = new Deadline(totalDeadlineMs);

        // Reserve a real tail anchor before any scan can exhaust the deadline or frame budget.
        long tailWindowMs = Math.max(gapMs, 5_000L);
        long seekMs = Math.max(0L, durationMs - tailWindowMs);
        List<String> tailCmd = new ArrayList<>(List.of(ffmpeg, "-nostdin", "-loglevel", "info", "-y",
                "-ss", String.format(Locale.ROOT, "%.3f", seekMs / 1000.0), "-i", source.toString(),
                "-map", "0:V:0", "-an", "-sn", "-dn", "-vf",
                "scale='min(" + width + ",iw)':-2,showinfo", "-frames:v", "1", "-q:v", quality,
                outDir.resolve("tail-%04d.jpg").toString()));
        FfmpegRun tailRun = runFfmpeg(tailCmd, deadline);
        List<VideoVisualPipelineService.CandidateFrame> tail = readFrames(
                outDir, "tail-", tailRun, durationMs, seekMs, 1);
        List<VideoVisualPipelineService.CandidateFrame> main = List.of();
        int scanLimit = limit - tail.size();
        if (scanLimit > 0 && deadline.canRun()) {
            boolean timeline = durationMs > 10 * 60_000L
                    || gapMs <= (Math.max(1L, durationMs) - 1) / Math.max(1, scanLimit);
            if (timeline) {
                main = sampleTimeline(source, outDir, durationMs, scanLimit, width, quality, true, deadline);
                long achievableGap = Math.max(gapMs, (long) Math.ceil(durationMs / (double) Math.max(1, limit - 1)));
                long observedGap = FrameCoverage.measure(merge(main, tail), durationMs, gapMs).actualMaxRealGapMs();
                if ((main.size() < 2 || observedGap > achievableGap) && deadline.canRun()) {
                    List<VideoVisualPipelineService.CandidateFrame> full = sampleTimeline(
                            source, outDir, durationMs, scanLimit, width, quality, false, deadline);
                    if (FrameCoverage.measure(merge(full, tail), durationMs, gapMs).actualMaxRealGapMs() <= observedGap) {
                        main = full;
                    }
                }
            } else {
                String scale = "scale='min(" + width + ",iw)':-2,showinfo";
                main = extractPass(source, outDir, "scene-", "select='gt(scene,0.22)+eq(n,0)'," + scale,
                        scanLimit, quality, true, durationMs, deadline);
                if (main.size() < 2 && deadline.canRun()) {
                    List<VideoVisualPipelineService.CandidateFrame> keys = extractPass(
                            source, outDir, "key-", scale, scanLimit, quality, true, durationMs, deadline);
                    if (keys.size() > main.size()) main = keys;
                }
                if (main.size() < 2 && deadline.canRun()) {
                    List<VideoVisualPipelineService.CandidateFrame> periodic = sampleTimeline(
                            source, outDir, durationMs, scanLimit, width, quality, false, deadline);
                    if (periodic.size() > main.size()) main = periodic;
                }
            }
        }
        List<VideoVisualPipelineService.CandidateFrame> real = merge(main, tail);
        // Stable unique indices remain compatible with OCR checkpoint keys.
        List<VideoVisualPipelineService.CandidateFrame> indexed = new ArrayList<>(real.size());
        for (int i = 0; i < real.size(); i++) {
            var frame = real.get(i);
            indexed.add(new VideoVisualPipelineService.CandidateFrame(i, frame.timestampMs(), frame.imagePath()));
        }
        String reason = deadline.reason;
        if (reason == null && tail.isEmpty()) reason = "REAL_TAIL_ANCHOR_UNAVAILABLE";
        if (reason == null && indexed.isEmpty()) reason = "NO_REAL_FRAMES";
        return new ExtractionResult(fillStaticGaps(indexed, durationMs, limit, gapMs), limit,
                reason == null ? "COMPLETE" : "PARTIAL", reason);
    }

    private List<VideoVisualPipelineService.CandidateFrame> sampleTimeline(
            Path source, Path outDir, long durationMs, int limit, int width, String quality,
            boolean keysOnly, Deadline deadline) throws IOException, InterruptedException {
        String bucket = "*" + (limit * 1000L) + "/" + Math.max(1L, durationMs);
        String filter = "select='isnan(prev_selected_t)+gt(floor(t" + bucket
                + "),floor(prev_selected_t" + bucket + "))',scale='min(" + width + ",iw)':-2,showinfo";
        return extractPass(source, outDir, keysOnly ? "timeline-key-" : "timeline-full-", filter,
                limit, quality, keysOnly, durationMs, deadline);
    }

    private List<VideoVisualPipelineService.CandidateFrame> extractPass(
            Path source, Path outDir, String prefix, String filter, int limit, String quality,
            boolean keysOnly, long durationMs, Deadline deadline) throws IOException, InterruptedException {
        Path pattern = outDir.resolve(prefix + "%04d.jpg");
        FfmpegRun run = runFfmpeg(buildVfrCommand(keysOnly, "-fps_mode", source, filter, limit, quality, pattern), deadline);
        if (run.unrecognizedFpsMode() && deadline.canRun()) {
            run = runFfmpeg(buildVfrCommand(keysOnly, "-vsync", source, filter, limit, quality, pattern), deadline);
        }
        if (run.exitCode() != 0 && deadline.reason == null) {
            throw new IOException("ffmpeg keyframe pass failed");
        }
        return readFrames(outDir, prefix, run, durationMs, 0L, limit);
    }

    private static List<VideoVisualPipelineService.CandidateFrame> readFrames(
            Path outDir, String prefix, FfmpegRun run, long durationMs, long offsetMs, int limit) throws IOException {
        List<Path> images = listJpegs(outDir, prefix);
        List<VideoVisualPipelineService.CandidateFrame> frames = new ArrayList<>();
        int count = Math.min(limit, Math.min(images.size(), run.ptsMillis().size()));
        long previous = -1L;
        for (int i = 0; i < count; i++) {
            long pts = offsetMs + run.ptsMillis().get(i);
            // Never invent timestamps when showinfo is missing or silently clamp out-of-range PTS.
            if (pts < 0L || pts <= previous || pts >= durationMs) continue;
            var image = ImageIO.read(images.get(i).toFile());
            if (image == null) continue;
            image.flush();
            frames.add(new VideoVisualPipelineService.CandidateFrame(frames.size(), pts, images.get(i)));
            previous = pts;
        }
        return frames;
    }

    private static List<VideoVisualPipelineService.CandidateFrame> merge(
            List<VideoVisualPipelineService.CandidateFrame> first,
            List<VideoVisualPipelineService.CandidateFrame> second) {
        List<VideoVisualPipelineService.CandidateFrame> out = new ArrayList<>(first);
        for (var frame : second) {
            if (out.stream().noneMatch(existing -> existing.timestampMs() == frame.timestampMs())) out.add(frame);
        }
        out.sort(Comparator.comparingLong(VideoVisualPipelineService.CandidateFrame::timestampMs));
        return out;
    }

    static List<VideoVisualPipelineService.CandidateFrame> fillStaticGaps(
            List<VideoVisualPipelineService.CandidateFrame> frames, long durationMs, int limit, long maxGapMs) {
        if (frames.isEmpty() || maxGapMs <= 0) return frames;
        List<VideoVisualPipelineService.CandidateFrame> sorted = new ArrayList<>(frames);
        sorted.sort(Comparator.comparingLong(VideoVisualPipelineService.CandidateFrame::timestampMs));
        // Synthetic thumbnails consume only spare capacity. They must never evict real evidence.
        List<VideoVisualPipelineService.CandidateFrame> out = new ArrayList<>(sorted);
        long previous = 0L;
        Path previousImage = sorted.getFirst().imagePath();
        int syntheticIndex = -1;
        for (int i = 0; i <= sorted.size() && out.size() < limit; i++) {
            long next = i < sorted.size() ? sorted.get(i).timestampMs() : durationMs;
            for (long anchor = previous + maxGapMs; anchor < next && out.size() < limit; anchor += maxGapMs) {
                out.add(new VideoVisualPipelineService.CandidateFrame(syntheticIndex--, anchor, previousImage, true));
            }
            if (i < sorted.size()) {
                previous = next;
                previousImage = sorted.get(i).imagePath();
            }
        }
        out.sort(Comparator.comparingLong(VideoVisualPipelineService.CandidateFrame::timestampMs));
        return out;
    }

    private List<String> buildVfrCommand(
            boolean keysOnly, String vfrFlag, Path source, String filter, int limit, String quality, Path output) {
        List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-nostdin", "-loglevel", "info", "-y"));
        if (keysOnly) cmd.addAll(List.of("-skip_frame", "nokey"));
        cmd.addAll(List.of("-i", source.toString(), "-map", "0:V:0", "-an", "-sn", "-dn", "-vf", filter,
                vfrFlag, "vfr", "-frames:v", String.valueOf(limit), "-q:v", quality, output.toString()));
        return cmd;
    }

    private static final class Deadline {
        private final long expiresNanos;
        @Nullable
        private String reason;

        private Deadline(long budgetMs) {
            expiresNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        }

        private boolean canRun() {
            if (reason != null) return false;
            if (System.nanoTime() >= expiresNanos) reason = "FFMPEG_DEADLINE";
            return reason == null;
        }
    }

    private record FfmpegRun(int exitCode, List<Long> ptsMillis, boolean unrecognizedFpsMode) {}

    private FfmpegRun runFfmpeg(List<String> cmd, Deadline deadline) throws IOException, InterruptedException {
        if (!deadline.canRun()) return new FfmpegRun(-124, List.of(), false);
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        MediaProcessEnv.applyMinimal(pb);
        Process proc = pb.start();
        List<Long> ptsMillis = new ArrayList<>();
        boolean[] unrecognizedFps = {false};
        AtomicReference<Exception> readError = new AtomicReference<>();
        Thread drainer = Thread.ofVirtual().start(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.contains("Unrecognized option 'fps_mode'")) unrecognizedFps[0] = true;
                    Matcher matcher = SHOWINFO_PTS.matcher(line);
                    if (matcher.find() && ptsMillis.size() < MAX_FRAMES_CAP + 1) {
                        double seconds = Double.parseDouble(matcher.group(1));
                        if (Double.isFinite(seconds)) ptsMillis.add(Math.round(seconds * 1000.0));
                    }
                }
            } catch (IOException | NumberFormatException failure) {
                readError.set(failure);
            }
        });
        try {
            long remainingNanos = Math.max(1L, deadline.expiresNanos - System.nanoTime());
            long allowedNanos = Math.min(TimeUnit.MILLISECONDS.toNanos(PASS_TIMEOUT_MS), remainingNanos);
            boolean completed = proc.waitFor(allowedNanos, TimeUnit.NANOSECONDS);
            if (!completed) {
                deadline.reason = System.nanoTime() >= deadline.expiresNanos ? "FFMPEG_DEADLINE" : "FFMPEG_PASS_TIMEOUT";
                terminate(proc);
            }
            drainer.join(500L);
            if (drainer.isAlive()) throw new IOException("incomplete keyframe timing information");
            if (readError.get() != null && completed) {
                throw new IOException("invalid keyframe timing information", readError.get());
            }
            int code = completed ? proc.exitValue() : -124;
            if (code != 0) log.debug("ffmpeg_keyframe_nonzero exit={} reason={}", code, deadline.reason);
            return new FfmpegRun(code, List.copyOf(ptsMillis), unrecognizedFps[0]);
        } finally {
            if (proc.isAlive()) terminate(proc);
        }
    }

    private static void terminate(Process process) throws InterruptedException {
        try {
            process.descendants().forEach(child -> child.destroyForcibly());
        } catch (RuntimeException inspectionFailure) {
            // Some macOS sandbox profiles deny process-tree inspection; the owner process is still killed below.
            log.debug("ffmpeg_process_tree_inspection_unavailable type={}", inspectionFailure.getClass().getSimpleName());
        }
        process.destroyForcibly().waitFor(500L, TimeUnit.MILLISECONDS);
    }

    private static List<Path> listJpegs(Path dir, String prefix) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().startsWith(prefix) && p.getFileName().toString().endsWith(".jpg"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        }
    }
}
