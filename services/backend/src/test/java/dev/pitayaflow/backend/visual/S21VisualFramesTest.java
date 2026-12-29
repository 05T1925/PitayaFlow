package dev.pitayaflow.backend.visual;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class S21VisualFramesTest {
    @TempDir
    Path tempDir;

    @Test
    void pipelineReportsRealGapAndTailWithoutCountingSyntheticFrames() throws Exception {
        VisualOcrProvider provider = mock(VisualOcrProvider.class);
        when(provider.isConfigured()).thenReturn(false);
        VideoVisualPipelineService pipeline = new VideoVisualPipelineService(null, provider, null, 30_000L);
        var summary = pipeline.indexFrames("job", "video", 1L, 120_000L, java.util.List.of(
                new VideoVisualPipelineService.CandidateFrame(0, 0L, Path.of("real-0.jpg")),
                new VideoVisualPipelineService.CandidateFrame(-1, 30_000L, Path.of("real-0.jpg"), true),
                new VideoVisualPipelineService.CandidateFrame(1, 60_000L, Path.of("real-1.jpg"))), 6);

        assertEquals(2, summary.realFrames());
        assertEquals(1, summary.syntheticFillFrames());
        assertEquals(60_000L, summary.actualMaxRealGapMs());
        assertEquals(60_000L, summary.tailGapMs());
        assertEquals(summary.actualMaxRealGapMs(), summary.actualMaxStaticGapMs());
    }

    @Test
    void longVideoBudgetKeepsRealTailAndSeparatesSyntheticFill() throws Exception {
        assertEquals(48, VideoFrameExtractor.candidateBudget(600_000L, 48, 30_000L));
        assertEquals(61, VideoFrameExtractor.candidateBudget(1_800_000L, 48, 30_000L));
        assertEquals(120, VideoFrameExtractor.candidateBudget(3_600_000L, 48, 30_000L));
        Assumptions.assumeTrue(commandWorks("ffmpeg", "-version"));
        Path tenMinutes = makeVideo("ten.mp4", 600);
        Path thirtyMinutes = makeVideo("thirty.mp4", 1_800);

        VideoFrameExtractor tenExtractor = new VideoFrameExtractor("ffmpeg", 30_000L, 60_000L);
        VideoFrameExtractor.ExtractionResult ten = tenExtractor.extractKeyframesDetailed(
                tenMinutes, tempDir.resolve("ten-frames"), 600_000L, 48, false, 30_000L);
        VideoFrameExtractor.ExtractionResult thirty = tenExtractor.extractKeyframesDetailed(
                thirtyMinutes, tempDir.resolve("thirty-frames"), 1_800_000L, 48, false, 30_000L);

        assertEquals("COMPLETE", ten.samplingStatus());
        assertEquals("COMPLETE", thirty.samplingStatus());
        assertTrue(thirty.frames().size() <= 120);
        var thirtyReal = thirty.frames().stream().filter(frame -> !frame.dedupReusedVisual()).toList();
        var thirtySynthetic = thirty.frames().stream().filter(VideoVisualPipelineService.CandidateFrame::dedupReusedVisual).toList();
        assertFalse(thirtyReal.isEmpty());
        assertTrue(thirtyReal.getLast().timestampMs() >= 1_800_000L - 30_000L,
                () -> "tail real frame was " + thirtyReal.getLast().timestampMs());
        assertEquals(thirty.frames().size(), thirtyReal.size() + thirtySynthetic.size());
        assertTrue(ten.frames().size() <= 48);
        System.out.printf("s21-visual ten_frames=%d thirty_frames=%d thirty_real=%d thirty_synthetic=%d "
                + "thirty_tail_real_ms=%d budget_30m=%d budget_60m=%d%n",
                ten.frames().size(), thirty.frames().size(), thirtyReal.size(), thirtySynthetic.size(),
                thirtyReal.getLast().timestampMs(), VideoFrameExtractor.candidateBudget(1_800_000L, 48, 30_000L),
                VideoFrameExtractor.candidateBudget(3_600_000L, 48, 30_000L));
    }

    @Test
    void totalDeadlineReturnsPartialInsteadOfWaitingForEveryPass() throws Exception {
        Path slow = tempDir.resolve("slow-ffmpeg.sh");
        Files.writeString(slow, "#!/bin/sh\nsleep 3\n");
        try {
            Files.setPosixFilePermissions(slow, Set.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE));
        } catch (UnsupportedOperationException ignored) {
            Assumptions.abort("POSIX executable permissions unavailable");
        }
        VideoFrameExtractor extractor = new VideoFrameExtractor(slow.toString(), 30_000L, 1_000L);
        long started = System.nanoTime();
        VideoFrameExtractor.ExtractionResult result = extractor.extractKeyframesDetailed(
                slow, tempDir.resolve("slow-frames"), 1_800_000L, 48, false, 30_000L);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertEquals("PARTIAL", result.samplingStatus());
        assertEquals("FFMPEG_DEADLINE", result.partialReason());
        assertTrue(elapsedMs < 2_500L, () -> "deadline took " + elapsedMs + "ms");
    }

    private Path makeVideo(String name, int seconds) throws Exception {
        Path output = tempDir.resolve(name);
        Process process = new ProcessBuilder(
                "ffmpeg", "-nostdin", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "testsrc=size=16x16:rate=1/30",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=8000",
                "-t", String.valueOf(seconds), "-c:v", "libx264", "-preset", "ultrafast",
                "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", output.toString())
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(45, TimeUnit.SECONDS), "ffmpeg fixture generation timed out");
        assertEquals(0, process.exitValue());
        return output;
    }

    private static boolean commandWorks(String command, String arg) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command, arg).redirectErrorStream(true).start();
        return process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
    }

}
