package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import dev.pitayaflow.backend.visual.VideoFrameExtractor;
import dev.pitayaflow.backend.visual.VideoVisualPipelineService;
import dev.pitayaflow.backend.visual.VisualOcrProvider;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

/** A two-hour, low-rate synthetic course. No external recognition or user recordings. */
@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class S20LongCourseStorageTest {
    @TempDir Path dir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Probe probe = new Probe(mapper, "ffprobe", 12);
    private DeepgramAsr asr;
    private volatile String text = "合成分窗测试";
    private final List<Long> bytes = new CopyOnWriteArrayList<>();
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private ObjectStore store;
    private PublicVideoService videos;
    private long owner;
    private HttpServer fixture;
    private PipelineCheckpointStore checkpoints;
    private PublicVideoNarration narration;
    private JobService jobs;

    @BeforeEach void start() throws Exception {
        var source = new DriverManagerDataSource(System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        store = new ObjectStore(System.getenv("PF_MINIO_ENDPOINT"), System.getenv("PF_MINIO_ACCESS_KEY"),
                System.getenv("PF_MINIO_SECRET_KEY"), System.getenv("PF_MINIO_BUCKET"));
        String username = "s20long_" + UUID.randomUUID().toString().substring(0, 8);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", username, "synthetic-only");
        owner = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, username);
        fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/v1/listen", exchange -> {
            try (exchange) {
                bytes.add(exchange.getRequestBody().transferTo(OutputStream.nullOutputStream()));
                String body = "{\"results\":{\"utterances\":[{\"start\":0.25,\"end\":1.5,\"transcript\":\"" + text + "\"}]}}";
                byte[] response = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        fixture.start();
        var temps = new ProbeTempFiles(dir.resolve("work").toString());
        videos = new PublicVideoService(db, store, probe, temps, tx);
        var policies = new PolicySnapshots(db, mapper, "../../packages/contracts");
        var leases = new JobLease(db, policies, () -> {});
        asr = spy(new DeepgramAsr(mapper, "http://127.0.0.1:" + fixture.getAddress().getPort() + "/v1/listen",
                "synthetic-test-only", "nova-3", true));
        checkpoints = spy(new PipelineCheckpointStore(db));
        narration = new PublicVideoNarration(db, tx, store, probe, temps, leases, asr, mapper, policies,
                "ffmpeg", null, null, null, null, new SegmentedNarrationPlanner(), checkpoints, true);
        jobs = new JobService(db, tx, null, store, probe, mapper, temps, leases, null, null, null, policies, narration);
    }

    @AfterEach void stop() throws Exception {
        if (fixture != null) fixture.stop(0);
        if (videos != null) videos.stopHeartbeats();
        if (owner == 0) return;
        for (String job : db.queryForList("SELECT id FROM pf_job WHERE owner_id=?", String.class, owner)) {
            checkpoints.clear(job, PublicVideoNarration.OPERATION);
            db.update("DELETE FROM pf_outbox WHERE job_id=?", job);
            db.update("DELETE FROM pf_job WHERE id=?", job);
        }
        for (var video : db.queryForList("SELECT id,object_key FROM pf_public_video WHERE owner_id=?", owner)) {
            Object id = video.get("id");
            store.remove(String.valueOf(video.get("object_key")));
            for (String key : db.queryForList("SELECT DISTINCT thumbnail_object_key FROM pf_video_segment "
                    + "WHERE video_id=? AND thumbnail_object_key IS NOT NULL", String.class, id)) {
                store.remove(key);
            }
            db.update("DELETE FROM pf_artifact_write WHERE subject_id=? AND owner_id=?", id, owner);
            db.update("DELETE FROM pf_video_unit WHERE video_id=?", id);
            db.update("DELETE FROM pf_video_segment WHERE video_id=?", id);
            db.update("DELETE FROM pf_video_stats WHERE video_id=?", id);
            db.update("DELETE FROM pf_public_video WHERE id=?", id);
        }
        db.update("DELETE FROM pf_user WHERE id=?", owner);
    }

    private Path capture(int seconds) throws Exception {
        Path path = dir.resolve("course.mp4");
        Process render = MediaProcessEnv.applyMinimal(new ProcessBuilder(
                "ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "color=green:s=160x90:r=1",
                "-itsoffset", "2", "-f", "lavfi", "-i", "anullsrc=r=16000:cl=mono:d=" + (seconds - 3),
                "-t", Integer.toString(seconds), "-g", "5", "-c:v", "mpeg4", "-c:a", "aac", path.toString())
                .redirectErrorStream(true)).start();
        try {
            assertTrue(render.waitFor(60, TimeUnit.SECONDS));
            assertEquals(0, render.exitValue(), new String(render.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            if (render.isAlive()) render.destroyForcibly().waitFor(2, TimeUnit.SECONDS);
        }
        return path;
    }

    private String upload(Path file) throws Exception {
        var part = new MockMultipartFile("file", "course.mp4", "video/mp4", Files.readAllBytes(file));
        return (String) videos.upload(owner, "合成长课", true, part).get("video_id");
    }

    private void expireLease(String task) {
        assertEquals(1, db.update("UPDATE pf_job SET lease_until=DATE_SUB(NOW(3),INTERVAL 1 SECOND) "
                + "WHERE id=? AND status='RUNNING'", task));
    }

    @Test void leaseTakeoverSkipsPaidWindowAndSplitsLongRestoredText() throws Exception {
        String id = upload(capture(1210));
        String task = (String) narration.accept(owner, id, 1, "resume-audio").get("task_id");
        text = "甲".repeat(560) + "。" + "乙".repeat(120);
        doAnswer(call -> {
            call.callRealMethod();
            expireLease(task);
            return null;
        }).when(checkpoints).saveCompleted(eq(task), eq("VIDEO_ASR"), eq(0), anyLong(), anyLong(), anyString());
        jobs.run(task);
        assertEquals(1, bytes.size());
        checkpoints.pruneTerminatedNarrations();
        assertEquals(java.util.Map.of("completed", 1, "total", 2), jobs.view(task, owner).get("window_progress"));
        assertThrows(ApiError.class, () -> jobs.view(task, owner + 1));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_video_segment WHERE video_id=?", Integer.class, id));
        text = "下一个窗口";
        jobs.run(task);
        var done = jobs.view(task, owner);
        assertEquals("SUCCEEDED", done.get("status"));
        assertFalse(done.containsKey("window_progress"));
        assertEquals(2, bytes.size());
        assertEquals(0, checkpoints.loadCompleted(task, "VIDEO_ASR").size());
        assertEquals(List.of("甲".repeat(560) + "。", "乙".repeat(120), text), db.queryForList(
                "SELECT text_content FROM pf_video_segment WHERE video_id=? ORDER BY start_ms", String.class, id));
    }

    @Test void staleProviderResponseCannotBecomeACheckpoint() throws Exception {
        String id = upload(capture(1210));
        String task = (String) narration.accept(owner, id, 1, "stale-window").get("task_id");
        doAnswer(call -> {
            Object result = call.callRealMethod();
            expireLease(task);
            return result;
        }).when(asr).transcribe(any(), any(), any(), anyLong(), eq(true));
        jobs.run(task);
        assertEquals(1, bytes.size());
        assertEquals(0, checkpoints.loadCompleted(task, "VIDEO_ASR").size());
        assertEquals("RUNNING", jobs.view(task, owner).get("status"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_video_segment WHERE video_id=?", Integer.class, id));
    }

    @Test void unversionedCheckpointDoesNotSilentlyTriggerASecondRequest() throws Exception {
        String id = upload(capture(1210));
        String task = (String) narration.accept(owner, id, 1, "legacy-window").get("task_id");
        checkpoints.saveCompleted(task, "VIDEO_ASR", 0, 0, 1_200_000, "[]");
        jobs.run(task);
        var failure = jobs.view(task, owner);
        assertEquals("FAILED", failure.get("status"));
        assertEquals("ASR_CONFIG_CHANGED", failure.get("failure_code"));
        assertTrue(bytes.isEmpty());
        assertTrue(checkpoints.loadCompleted(task, "VIDEO_ASR").isEmpty());
    }

    @Test void expiredCancellationDropsOnlyTheNarrationCheckpoint() throws Exception {
        String id = upload(capture(1210));
        String task = (String) narration.accept(owner, id, 1, "cancel-test").get("task_id");
        db.update("UPDATE pf_job SET status='RUNNING',cancel_requested=TRUE,"
                + "lease_until=DATE_SUB(NOW(3),INTERVAL 1 SECOND) WHERE id=?", task);
        checkpoints.saveCompleted(task, "VIDEO_ASR", 0, 0, 1_200_000, "[]");
        jobs.expireTerminated();
        assertEquals("CANCELLED", jobs.view(task, owner).get("status"));
        checkpoints.pruneTerminatedNarrations();
        assertTrue(checkpoints.loadCompleted(task, "VIDEO_ASR").isEmpty());
    }

    @Test void audioOnlyStartsAtZeroAndSingleChannelRequestUsesMonoPcm() throws Exception {
        Path path = dir.resolve("voice.mp3");
        Process render = MediaProcessEnv.applyMinimal(new ProcessBuilder(
                "ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "anullsrc=r=44100:cl=stereo:d=4",
                "-c:a", "libmp3lame", path.toString()).redirectErrorStream(true)).start();
        try {
            assertTrue(render.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, render.exitValue(), new String(render.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            if (render.isAlive()) render.destroyForcibly().waitFor(2, TimeUnit.SECONDS);
        }
        var part = new MockMultipartFile("file", "voice.mp3", "audio/mpeg", Files.readAllBytes(path));
        String id = (String) videos.upload(owner, "立体声样例", true, part).get("video_id");
        String task = (String) narration.accept(owner, id, 1, "mp3-clock").get("task_id");
        jobs.run(task);
        assertEquals("SUCCEEDED", jobs.view(task, owner).get("status"));
        assertEquals(1, bytes.size());
        assertTrue(bytes.getFirst() > 126_000 && bytes.getFirst() < 130_000);
        assertEquals(250L, db.queryForObject(
                "SELECT start_ms FROM pf_video_segment WHERE video_id=? AND origin='ASR'", Long.class, id));
    }

    @Test void twoHoursOfPcmAreSentOneWindowAtATimeAndTheTailHasARealFrame() throws Exception {
        Path file = capture(7200);
        String id = upload(file);
        long offset = ((Number) probe.inspect(file, Duration.ofSeconds(10)).get("audio_start_ms")).longValue();
        assertTrue(offset > 0);
        String task = (String) narration.accept(owner, id, 1, "test-two-hours").get("task_id");
        long started = System.nanoTime();
        jobs.run(task);
        long asrMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        var job = jobs.view(task, owner);
        assertEquals("SUCCEEDED", job.get("status"), job::toString);
        assertTrue(checkpoints.loadCompleted(task, PublicVideoNarration.OPERATION).isEmpty());
        var starts = db.queryForList("SELECT start_ms FROM pf_video_segment WHERE video_id=? AND origin='ASR' "
                + "ORDER BY start_ms", Long.class, id);
        var noOcr = new VisualOcrProvider() {
            public boolean isConfigured() { return false; }
            public Optional<String> extractText(Path image, long timestamp) { throw new AssertionError(); }
        };
        var guard = new MediaProcessGuard(1, 1, null);
        var visual = new VideoVisualPipelineService(db, noOcr, checkpoints, store, new VideoFrameExtractor("ffmpeg", guard),
                null, tx, new ArtifactCleanupService(db, tx, store), guard);
        started = System.nanoTime();
        var summary = visual.extractAndIndexVideo(owner, id, 1L, 48);
        long visualMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        var frames = db.queryForList("SELECT start_ms FROM pf_video_segment WHERE video_id=? AND origin='KEYFRAME' "
                + "AND thumbnail_object_key IS NOT NULL ORDER BY start_ms", Long.class, id);
        int thumbnails = db.queryForObject("SELECT COUNT(DISTINCT thumbnail_object_key) FROM pf_video_segment "
                + "WHERE video_id=?", Integer.class, id);
        System.out.printf("s20-long sha256=%s bytes=%d offset=%d asrMs=%d requests=%s starts=%s visualMs=%d frames=%d "
                        + "first=%d last=%d maxGap=%s thumbnails=%d%n", TranscriptService.hash(file), Files.size(file), offset, asrMs, bytes, starts,
                visualMs, frames.size(), frames.getFirst(), frames.getLast(), summary.get("actual_max_static_gap_ms"), thumbnails);
        assertEquals(6, bytes.size());
        assertTrue(bytes.stream().allMatch(n -> n > 38_000_000 && n < 39_000_000));
        assertEquals(List.of(offset + 250L, 1_195_250L, 2_395_250L, 3_595_250L, 4_795_250L, 5_995_250L), starts);
        assertEquals(120, frames.size());
        assertEquals(1, thumbnails);
        assertTrue(frames.getLast() >= 7_140_000L, () -> "tail frame was " + frames.getLast());
        long maxGap = ((Number) summary.get("actual_max_static_gap_ms")).longValue();
        assertTrue(maxGap > 30_000L && maxGap <= 65_000L, () -> "unexpected max gap " + maxGap);
        assertEquals(120, ((Number) summary.get("real_frames")).intValue());
        assertEquals(0, ((Number) summary.get("synthetic_fill_frames")).intValue());
        assertFalse(((List<?>) summary.get("unsampled_gaps")).isEmpty());
        try (var files = Files.list(dir.resolve("work"))) {
            assertEquals(0L, files.count());
        }
    }
}
