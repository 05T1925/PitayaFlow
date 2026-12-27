package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner;
import dev.pitayaflow.backend.upload.HttpImportFetcher;
import dev.pitayaflow.backend.visual.PerceptualHash;
import dev.pitayaflow.backend.visual.VideoVisualPipelineService;
import dev.pitayaflow.backend.visual.VisualOcrProvider;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

final class S9MultimodalPipelineTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void perceptualHashDeduplicatesIdenticalSlidesAndSeparatesDistinctSlides() {
        BufferedImage slideA = new BufferedImage(128, 72, BufferedImage.TYPE_INT_RGB);
        Graphics2D g1 = slideA.createGraphics();
        g1.setColor(Color.WHITE);
        g1.fillRect(0, 0, 128, 72);
        g1.setColor(Color.BLACK);
        g1.fillRect(10, 10, 50, 50);
        g1.dispose();

        BufferedImage slideASlightNoise = new BufferedImage(128, 72, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = slideASlightNoise.createGraphics();
        g2.setColor(new Color(250, 250, 250));
        g2.fillRect(0, 0, 128, 72);
        g2.setColor(new Color(8, 8, 8));
        g2.fillRect(10, 10, 50, 50);
        g2.dispose();

        BufferedImage slideB = new BufferedImage(128, 72, BufferedImage.TYPE_INT_RGB);
        Graphics2D g3 = slideB.createGraphics();
        g3.setColor(Color.BLACK);
        g3.fillRect(0, 0, 128, 72);
        g3.setColor(Color.WHITE);
        g3.fillRect(68, 8, 52, 56);
        g3.dispose();

        long hA = PerceptualHash.dhash64(slideA);
        long hA2 = PerceptualHash.dhash64(slideASlightNoise);
        long hB = PerceptualHash.dhash64(slideB);

        assertTrue(PerceptualHash.isNearDuplicate(hA, hA2, PerceptualHash.DEFAULT_DEDUP_HAMMING_THRESHOLD));
        assertFalse(PerceptualHash.isNearDuplicate(hA, hB, PerceptualHash.DEFAULT_DEDUP_HAMMING_THRESHOLD));
    }

    @Test
    void visualPipelineDeduplicatesReusesCheckpointAndPersistsOcrSegments(@TempDir Path dir) throws Exception {
        Path f0 = dir.resolve("f0.png");
        Path f1 = dir.resolve("f1.png");
        Path f2 = dir.resolve("f2.png");
        writeSlide(f0, true);
        writeSlide(f1, true);  // Duplicate of f0 -> skipped before OCR!
        writeSlide(f2, false); // Distinct slide -> OCR extracted!

        JdbcTemplate db = mock(JdbcTemplate.class);
        PipelineCheckpointStore checkpoints = mock(PipelineCheckpointStore.class);
        when(checkpoints.loadCompleted("job-v1", VideoVisualPipelineService.STAGE_VISUAL_OCR))
                .thenReturn(Map.of(0, new PipelineCheckpointStore.ChunkCheckpoint(
                        0, 5000L, 25000L, "COMPLETED", "Slide 1: Redis Cluster Architecture")));

        AtomicInteger ocrCalls = new AtomicInteger();
        VisualOcrProvider stubOcr = new VisualOcrProvider() {
            @Override
            public boolean isConfigured() {
                return true;
            }

            @Override
            public Optional<String> extractText(Path frameImage, long timestampMs) {
                ocrCalls.incrementAndGet();
                return Optional.of("Slide 2: MySQL 8.4 FULLTEXT ngram Benchmark P99=45ms");
            }
        };

        VideoVisualPipelineService pipeline = new VideoVisualPipelineService(db, stubOcr, checkpoints);
        VideoVisualPipelineService.PipelineSummary summary = pipeline.indexFrames(
                "job-v1", "vid-99", 2L, 60_000L,
                List.of(
                        new VideoVisualPipelineService.CandidateFrame(0, 5_000L, f0),
                        new VideoVisualPipelineService.CandidateFrame(1, 12_000L, f1),
                        new VideoVisualPipelineService.CandidateFrame(2, 25_000L, f2)),
                PerceptualHash.DEFAULT_DEDUP_HAMMING_THRESHOLD);

        assertEquals(3, summary.totalFramesScanned());
        assertEquals(2, summary.deduplicatedFramesKept());
        assertEquals(1, summary.checkpointsReused());
        assertEquals(2, summary.visualUnitsPersisted());
        assertEquals(1, ocrCalls.get(), "Duplicate frame skipped and frame 0 reused from checkpoint!");
        verify(checkpoints).saveCompleted(eq("job-v1"), eq("VISUAL_OCR"), eq(2), eq(25_000L), eq(60_000L), contains("FULLTEXT ngram"));
        verify(checkpoints).clear("job-v1", "VISUAL_OCR");
        verify(db, times(2)).update(contains("INSERT INTO pf_video_segment"), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void segmentedPublicVideoNarrationRaisesCeilingTo120Minutes() {
        SegmentedNarrationPlanner planner = new SegmentedNarrationPlanner();
        PublicVideoNarration legacy = new PublicVideoNarration(
                mock(JdbcTemplate.class), null, null, null, null, null, null, MAPPER, null, "ffmpeg");
        PublicVideoNarration segmented = new PublicVideoNarration(
                mock(JdbcTemplate.class), null, null, null, null, null, null, MAPPER, null, "ffmpeg",
                () -> {}, null, null, null, null, planner, null, true);

        assertEquals(DeepgramAsr.MAX_ASR_MILLIS, legacy.maxAllowedCourseDurationMs());
        assertEquals(SegmentedNarrationPlanner.COURSE_MAX_DURATION_MS, segmented.maxAllowedCourseDurationMs());
        assertEquals(7_200_000L, segmented.maxAllowedCourseDurationMs());
    }

    @Test
    void mediaServiceAcceptsExpandedAudioVideoFormatsUpTo120Min(@TempDir Path dir) throws Exception {
        Path dummy = dir.resolve("lecture.mp3");
        Files.write(dummy, "fake-mp3-bytes".getBytes(StandardCharsets.UTF_8));
        Probe probe = mock(Probe.class);
        when(probe.inspect(eq(dummy), any())).thenReturn(Map.of("kind", "MP3", "duration_seconds", 5400.0));
        MediaService media = new MediaService(
                mock(JdbcTemplate.class), mock(ObjectStore.class), probe, null, new ProbeTempFiles(dir.toString()));
        try {
            MediaService.UploadMetadata meta = media.inspectUpload(dummy);
            assertEquals("MP3", meta.kind());
            assertEquals(5_400_000L, meta.durationMs());
        } finally {
            media.stopHeartbeats();
        }
    }

    @Test
    void httpImportFetcherStreamsEnforcesByteCapAndPersistsPrivateMedia(@TempDir Path dir) throws Exception {
        byte[] payload = "synthetic-course-audio-content".getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/course.mp3", ex -> {
            ex.getResponseHeaders().set("Content-Type", "audio/mpeg");
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            JdbcTemplate db = mock(JdbcTemplate.class);
            ObjectStore objectStore = mock(ObjectStore.class);
            Probe probe = mock(Probe.class);
            when(probe.inspect(any(Path.class), any())).thenReturn(Map.of("kind", "MP3", "duration_seconds", 120.0));
            MediaService media = new MediaService(db, objectStore, probe, null, new ProbeTempFiles(dir.toString()));
            try {
                OutboundUrlGuard guard = new OutboundUrlGuard(true);
                OutboundHttpGateway outbound = new OutboundHttpGateway(guard);
                HttpImportFetcher fetcher = new HttpImportFetcher(
                        db, objectStore, media, guard, outbound, 1024L * 1024L, 5000L);
                String mediaId = fetcher.fetch(7L, "imp-1", "http://127.0.0.1:" + port + "/course.mp3", "MIT 分布式系统");
                assertFalse(mediaId.isBlank());
                verify(objectStore).put(eq("media/" + mediaId), any(Path.class));
                verify(db).update(contains("INSERT INTO pf_media"),
                        eq(mediaId), eq(7L), eq("media/" + mediaId), eq("MIT 分布式系统"), anyString(),
                        eq((long) payload.length), eq("MP3"), eq(120_000L));

                // Oversized remote body rejected cleanly before DB/MinIO write
                HttpImportFetcher tinyFetcher = new HttpImportFetcher(
                        db, objectStore, media, guard, outbound, 8L, 5000L);
                assertThrows(ApiError.class, () -> tinyFetcher.fetch(
                        7L, "imp-2", "http://127.0.0.1:" + port + "/course.mp3", "Oversize"));
            } finally {
                media.stopHeartbeats();
            }
        } finally {
            server.stop(0);
        }
    }

    private static void writeSlide(Path target, boolean leftBlock) throws Exception {
        BufferedImage img = new BufferedImage(128, 72, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        if (leftBlock) {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 128, 72);
            g.setColor(Color.BLACK);
            g.fillRect(8, 8, 52, 56);
        } else {
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, 128, 72);
            g.setColor(Color.WHITE);
            g.fillRect(68, 8, 52, 56);
        }
        g.dispose();
        ImageIO.write(img, "png", target.toFile());
    }
}
