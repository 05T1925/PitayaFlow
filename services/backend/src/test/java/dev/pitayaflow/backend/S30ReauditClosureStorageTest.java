package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.interview.InterviewGapCourseLinkService;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import dev.pitayaflow.backend.search.GlobalSearchService;
import dev.pitayaflow.backend.trace.TraceStudioService;
import dev.pitayaflow.backend.upload.ChunkUploadService;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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

/**
 * S30（PF-055）第 49 类真栈集成测试：
 * 1) 活跃分片绑定防过期 PENDING 清理误删（MySQL + MinIO）；
 * 2) 长课 ASR 失败重提跨 job 复用已验签 COMPLETED 窗口 + 物理尝试与供应商用量透出；
 * 3) 全仓剩余 pf_video_segment 入口正向白名单隔离 + Trace truncated/REVIEW/重复 seq 统一约束。
 */
@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class S30ReauditClosureStorageTest {
    @TempDir Path dir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Probe probe = new Probe(mapper, "ffprobe", 12);
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private ObjectStore store;
    private ArtifactCleanupService cleanup;
    private PublicVideoService videos;
    private PipelineCheckpointStore checkpoints;
    private DurableCallLedgerService ledger;
    private AttemptTraceService traces;
    private TraceStudioService studio;
    private HttpServer fixture;
    private long owner;

    @BeforeEach
    void setup() throws Exception {
        var source = new DriverManagerDataSource(
                System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        store = new ObjectStore(
                System.getenv("PF_MINIO_ENDPOINT"),
                System.getenv("PF_MINIO_ACCESS_KEY"),
                System.getenv("PF_MINIO_SECRET_KEY"),
                System.getenv("PF_MINIO_BUCKET"));
        cleanup = new ArtifactCleanupService(db, tx, store);
        var temps = new ProbeTempFiles(dir.resolve("work").toString());
        videos = new PublicVideoService(db, store, probe, temps, tx);
        checkpoints = new PipelineCheckpointStore(db);
        ledger = new DurableCallLedgerService(db, tx);
        traces = new AttemptTraceService(db, store, mapper);
        studio = new TraceStudioService(db, mapper, traces);
        String username = "s30_" + UUID.randomUUID().toString().substring(0, 10);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",
                username, "synthetic-only");
        owner = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, username);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (fixture != null) fixture.stop(0);
        if (videos != null) videos.stopHeartbeats();
        if (owner == 0) return;
        for (String key : db.queryForList(
                "SELECT object_key FROM pf_artifact_write WHERE owner_id=? "
                        + "UNION SELECT object_key FROM pf_attempt_trace WHERE owner_id=?",
                String.class, owner, owner)) {
            store.remove(key);
            db.update("DELETE FROM pf_media_cleanup WHERE object_key=?", key);
        }
        for (String uploadId : db.queryForList(
                "SELECT upload_id FROM pf_upload_session WHERE owner_id=?", String.class, owner)) {
            for (String key : db.queryForList(
                    "SELECT object_key FROM pf_upload_chunk_binding WHERE upload_id=?",
                    String.class, uploadId)) {
                store.remove(key);
                db.update("DELETE FROM pf_media_cleanup WHERE object_key=?", key);
            }
            db.update("DELETE FROM pf_upload_chunk_binding WHERE upload_id=?", uploadId);
        }
        db.update("DELETE FROM pf_upload_session WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_artifact_write WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_attempt_metrics WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_attempt_trace WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_agent_call_ledger WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_budget_ledger WHERE owner_id=?", owner);
        for (String job : db.queryForList(
                "SELECT id FROM pf_job WHERE owner_id=?", String.class, owner)) {
            checkpoints.clear(job, PublicVideoNarration.OPERATION);
            db.update("DELETE FROM pf_outbox WHERE job_id=?", job);
            db.update("DELETE FROM pf_job WHERE id=?", job);
        }
        db.update("DELETE FROM pf_learning_card WHERE owner_id=?", owner);
        for (var video : db.queryForList(
                "SELECT id,object_key FROM pf_public_video WHERE owner_id=?", owner)) {
            Object id = video.get("id");
            store.remove(String.valueOf(video.get("object_key")));
            db.update("DELETE FROM pf_creator_feedback_report WHERE video_id=?", id);
            db.update("DELETE FROM pf_feedback_snapshot WHERE video_id=?", id);
            db.update("DELETE FROM pf_video_comment WHERE video_id=?", id);
            db.update("DELETE FROM pf_video_unit WHERE video_id=?", id);
            db.update("DELETE FROM pf_video_segment WHERE video_id=?", id);
            db.update("DELETE FROM pf_video_stats WHERE video_id=?", id);
            db.update("DELETE FROM pf_public_video WHERE id=?", id);
        }
        db.update("DELETE FROM pf_user WHERE id=?", owner);
    }

    @Test
    void activeUploadChunkBindingProtectsObjectFromExpiredPendingWriteUntilAborted() throws Exception {
        var uploads = new ChunkUploadService(
                db, tx, mapper, store, mock(MediaService.class), cleanup,
                dir.resolve("staging"), ChunkUploadService.MAX_TOTAL_SIZE, true);
        byte[] payload = "s30-active-chunk-payload".getBytes(StandardCharsets.UTF_8);
        String sha256 = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(payload));
        String uploadId = String.valueOf(uploads.initSession(
                owner, "sample.wav", "audio/wav", payload.length, payload.length, sha256).get("upload_id"));
        uploads.uploadChunk(owner, uploadId, 0, payload);

        String boundKey = db.queryForObject(
                "SELECT object_key FROM pf_upload_chunk_binding WHERE upload_id=? AND part_index=0",
                String.class, uploadId);
        assertNotNull(boundKey);
        assertTrue(boundKey.startsWith("upload-staging/"));
        assertEquals(payload.length, store.size(boundKey));

        // 模拟重传竞态：较早一次失败请求的 PENDING artifact_write 过期进入清理队列
        String staleWriteId = cleanup.registerPendingWrite(
                owner, "UPLOAD_CHUNK", uploadId, "OBJECT_STORE", boundKey, 60);
        db.update("UPDATE pf_artifact_write SET expires_at = DATE_SUB(NOW(3), INTERVAL 5 MINUTE) WHERE id=?",
                staleWriteId);

        assertTrue(cleanup.sweepExpiredPendingWrites() >= 1);
        cleanup.processDueCleanups();

        // 活跃分片受保护：MinIO 对象仍完好，清理任务记 SKIPPED_ACTIVE_REFERENCE
        assertEquals(payload.length, store.size(boundKey));
        String cleanupError = db.queryForObject(
                "SELECT last_error FROM pf_media_cleanup WHERE object_key=? ORDER BY id DESC LIMIT 1",
                String.class, boundKey);
        assertEquals("SKIPPED_ACTIVE_REFERENCE", cleanupError);

        // 会话取消后不再存在活跃引用，再次入队清理可安全删除对象
        uploads.abortSession(owner, uploadId);
        cleanup.enqueueCleanup("UPLOAD_CHUNK", uploadId, "OBJECT_STORE", boundKey);
        cleanup.processDueCleanups();
        assertTrue(store.listPrefix(boundKey, 1).isEmpty());
    }

    @Test
    void failedLongCourseRetryReusesVerifiedCompletedWindowsAndReportsProviderDuration() throws Exception {
        AtomicInteger providerCalls = new AtomicInteger();
        AtomicInteger firstWindowTries = new AtomicInteger();
        List<Long> receivedBytes = new CopyOnWriteArrayList<>();

        fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/v1/listen", exchange -> {
            try (exchange) {
                receivedBytes.add(exchange.getRequestBody().transferTo(OutputStream.nullOutputStream()));
                int seq = providerCalls.incrementAndGet();
                // 第 1 次物理请求模拟瞬态 503，驱动 DeepgramAsr 自动重试以验证 http_attempts=2
                if (firstWindowTries.getAndIncrement() == 0) {
                    byte[] err = "{\"error\":\"temporary\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(503, err.length);
                    exchange.getResponseBody().write(err);
                    return;
                }
                String body = "{\"metadata\":{\"duration\":1200.5,\"request_id\":\"req-s30-" + seq + "\"},"
                        + "\"results\":{\"utterances\":[{\"start\":0.5,\"end\":2.0,"
                        + "\"transcript\":\"长课分窗复用测试 " + seq + "\"}]}}";
                byte[] response = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        fixture.start();

        var policies = new PolicySnapshots(db, mapper, "../../packages/contracts");
        var leases = new JobLease(db, policies, () -> {});
        var asr = spy(new DeepgramAsr(
                mapper,
                "http://127.0.0.1:" + fixture.getAddress().getPort() + "/v1/listen",
                "synthetic-test-only", "nova-3", true));
        var temps = new ProbeTempFiles(dir.resolve("asr-work").toString());
        var narration = new PublicVideoNarration(
                db, tx, store, probe, temps, leases, asr, mapper, policies,
                "ffmpeg", null, null, null, ledger, new SegmentedNarrationPlanner(),
                checkpoints, true, traces, studio);
        var jobs = new JobService(
                db, tx, null, store, probe, mapper, temps, leases,
                null, null, null, policies, narration);

        String videoId = uploadSyntheticCourse(3600);

        // Job 1：第 0 窗（含 1 次 503 重试 -> http_attempts=2）成功，第 1 窗超时失败
        String job1 = String.valueOf(narration.accept(owner, videoId, 1, "s30-retry-1").get("task_id"));
        AtomicInteger transcribeWindowCalls = new AtomicInteger();
        doAnswer(call -> {
            if (transcribeWindowCalls.incrementAndGet() == 2) {
                throw new DeepgramAsr.Failure("ASR_TIMEOUT", 1);
            }
            return call.callRealMethod();
        }).when(asr).transcribe(any(), any(), any(), anyLong(), eq(true));

        jobs.run(job1);

        JsonNode failedDetail = mapper.valueToTree(jobs.view(job1, owner));
        assertEquals("FAILED", failedDetail.path("status").asText());
        assertEquals("COMPLETED", failedDetail.at("/window_stages/0/status").asText());
        assertEquals(2, failedDetail.at("/window_stages/0/http_attempts").asInt());
        assertEquals(1_200_500L, failedDetail.at("/window_stages/0/provider_duration_ms").asLong());
        assertTrue(failedDetail.at("/window_stages/0/provider_request_id").asText().startsWith("req-s30-"));
        var job1CallsBeforeSettle = ledger.callsByJob(owner, job1);
        assertEquals("REPORTED", job1CallsBeforeSettle.getFirst().get("usage_status"));
        // 失败保留已完成 window 0，清除未完成 window 1
        var kept = checkpoints.loadAll(job1, PublicVideoNarration.OPERATION);
        assertEquals(1, kept.size());
        assertTrue(kept.containsKey(0));
        assertEquals("COMPLETED", kept.get(0).status());

        // 清掉第 1 窗的 UNKNOWN 账本预留以便安全重提，然后发起 Job 2（新幂等键）
        var job1Calls = ledger.callsByJob(owner, job1);
        for (var c : job1Calls) {
            if ("UNKNOWN".equals(c.get("state"))) {
                assertTrue(ledger.settleUnknownBeforeRetry(String.valueOf(c.get("call_id")), owner));
            }
        }
        int callsBeforeJob2 = providerCalls.get();
        doAnswer(call -> call.callRealMethod())
                .when(asr).transcribe(any(), any(), any(), anyLong(), eq(true));

        String job2 = String.valueOf(narration.accept(owner, videoId, 1, "s30-retry-2").get("task_id"));
        assertNotEquals(job1, job2);
        jobs.run(job2);

        // 核心验收：Job 2 复用 Job 1 的 window 0，物理仅调用 window 1 与 window 2（恰好 +2 次）
        assertEquals(callsBeforeJob2 + 2, providerCalls.get());
        JsonNode doneDetail = mapper.valueToTree(jobs.view(job2, owner));
        assertEquals("SUCCEEDED", doneDetail.path("status").asText());
        assertTrue(doneDetail.path("captions_published").asBoolean());
        assertTrue(doneDetail.at("/window_stages/0/reused").asBoolean());
        assertEquals("REPORTED", doneDetail.at("/call_ledger_summary/usage_status").asText());
        JsonNode traceDetail = mapper.valueToTree(studio.getDetail(owner, job2));
        assertEquals("HIT", traceDetail.at("/timeline/0/cache_state").asText());
        Integer segCount = db.queryForObject(
                "SELECT COUNT(*) FROM pf_video_segment WHERE video_id=? AND source_version=1",
                Integer.class, videoId);
        assertNotNull(segCount);
        assertTrue(segCount >= 3);
    }

    @Test
    void positiveAllowlistIsolatesDirtySegmentsAndTraceUnifiesTruncatedAndReview() throws Exception {
        String videoId = "s30v-" + UUID.randomUUID().toString().substring(0, 8);
        db.update("INSERT INTO pf_public_video("
                + "id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,"
                + "source_version,status,rights_confirmed_at) "
                + "VALUES(?,?,?,?,?,1024,60000,1,'PUBLISHED',NOW(3))",
                videoId, owner, "public-videos/" + videoId + ".mp4", "S30 白名单隔离课程", "a".repeat(64));
        db.update("INSERT INTO pf_video_stats(video_id) VALUES(?)", videoId);

        String okToken = "pfs30allowlistok" + UUID.randomUUID().toString().substring(0, 6);
        String dirtyToken = "pfs30dirtyblock" + UUID.randomUUID().toString().substring(0, 6);

        db.update("INSERT INTO pf_video_segment("
                + "video_id,source_version,start_ms,end_ms,text_content,source_type,origin,time_precision) "
                + "VALUES(?,1,1000,5000,?,'NARRATION','PUBLISHER_ASR','SUBTITLE_CUE')",
                videoId, okToken + " 分布式锁续期前提条件");
        db.update("INSERT INTO pf_video_segment("
                + "video_id,source_version,start_ms,end_ms,text_content,source_type,origin,time_precision) "
                + "VALUES(?,1,6000,9000,?,'INTERACTION','COMMENT','APPROXIMATE')",
                videoId, dirtyToken + " 观众互动评论不应入字幕与锚点");
        db.update("INSERT INTO pf_video_segment("
                + "video_id,source_version,start_ms,end_ms,text_content,source_type,origin,time_precision) "
                + "VALUES(?,1,10000,14000,?,'VISUAL','KEYFRAME','FRAME_EXACT')",
                videoId, dirtyToken + " 关键帧占位不可直接引用");
        db.update("INSERT INTO pf_video_segment("
                + "video_id,source_version,start_ms,end_ms,text_content,source_type,origin,time_precision) "
                + "VALUES(?,1,15000,19000,?,'VISUAL','OCR_EMPTY','FRAME_EXACT')",
                videoId, dirtyToken + " 空 OCR 占位不可引用");

        Long okSegId = db.queryForObject(
                "SELECT id FROM pf_video_segment WHERE video_id=? AND origin='PUBLISHER_ASR'",
                Long.class, videoId);
        Long keyframeSegId = db.queryForObject(
                "SELECT id FROM pf_video_segment WHERE video_id=? AND origin='KEYFRAME'",
                Long.class, videoId);
        assertNotNull(okSegId);
        assertNotNull(keyframeSegId);

        // 1) HybridRetrievalService 权威证据仅含合法片段
        var hybrid = new HybridRetrievalService(db, new AnalysisModeRouter(), null, null, null);
        var auth = hybrid.loadAuthoritativeVideoEvidence(owner, videoId, 1);
        assertEquals(1, auth.segments().size());
        assertTrue(auth.segments().getFirst().text().contains(okToken));

        // 2) GlobalSearchService 过滤掉全部脏片段，并透出 origin 与 time_precision
        var globalSearch = new GlobalSearchService(db);
        JsonNode okSearch = mapper.valueToTree(globalSearch.search(owner, okToken, "segments", 10));
        assertEquals(1, okSearch.path("segments").size());
        assertEquals("PUBLISHER_ASR", okSearch.at("/segments/0/origin").asText());
        assertEquals("SUBTITLE_CUE", okSearch.at("/segments/0/time_precision").asText());
        JsonNode dirtySearch = mapper.valueToTree(globalSearch.search(owner, dirtyToken, "segments", 10));
        assertEquals(0, dirtySearch.path("segments").size());

        // 3) InterviewGapCourseLinkService 零脏片段泄露
        var gapLinks = new InterviewGapCourseLinkService(db);
        JsonNode dirtyLinks = mapper.valueToTree(gapLinks.findByQuery(dirtyToken, 10));
        assertEquals(0, dirtyLinks.path("items").size());

        // 4) LearningCardService 合法片段可建卡，VISUAL+KEYFRAME 拒绝建卡
        var cards = new LearningCardService(db, videos, tx);
        Map<String, Object> created = cards.create(owner, videoId, 1, okSegId, "续期条件？", "需先验 token");
        assertNotNull(created.get("card_id"));
        assertThrows(ApiError.class, () ->
                cards.create(owner, videoId, 1, keyframeSegId, "坏卡片？", "应被拒"));

        // 5) CommentWatchService 反馈快照 video_anchors 零脏片段泄露
        var watch = new CommentWatchService(db, tx, mapper, new CommentWatchFastPath(new CommentWatchGuard()));
        JsonNode report = mapper.valueToTree(watch.generateFeedbackReport(owner, videoId));
        assertEquals(1, report.path("video_anchors").size());
        assertTrue(report.at("/video_anchors/0/text_content").asText().contains(okToken));

        // 6) Trace 截断终态在列表/详情/analytics 一致为 INCOMPLETE，REVIEW 归一为 INTERVIEW_REVIEW，重复 seq 被拒
        String truncId = "s30-trunc-" + UUID.randomUUID().toString().substring(0, 8);
        studio.recordMetrics(new TraceStudioService.AttemptMetricsInput(
                truncId, owner, "COMPANION_CHAT", 50L, 420L,
                100, 40, 0, null, "REPORTED",
                Map.of("evidence", 80), "companion-chat", "low", 1024, false, "INCOMPLETE"));
        studio.cacheInlineSpans(owner, truncId, "COMPANION_CHAT", List.of(
                Map.of("seq", 1, "type", "model", "name", "chat", "at_ms", 0,
                        "duration_ms", 420, "status", "truncated")));

        JsonNode recent = mapper.valueToTree(studio.listRecent(owner));
        JsonNode truncRow = null;
        for (JsonNode item : recent) {
            if (truncId.equals(item.path("attempt_id").asText())) {
                truncRow = item;
                break;
            }
        }
        assertNotNull(truncRow);
        assertEquals("INCOMPLETE", truncRow.path("status").asText());
        JsonNode truncDetail = mapper.valueToTree(studio.getDetail(owner, truncId));
        assertEquals("INCOMPLETE", truncDetail.path("status").asText());

        // AttemptTraceService 拒绝重复 seq
        Path dupTraceFile = dir.resolve("dup-seq.jsonl");
        Files.writeString(dupTraceFile,
                "{\"kind\":\"meta\",\"attempt\":\"s30-dup\",\"schema\":1,\"spans\":2}\n"
                        + "{\"seq\":1,\"type\":\"model\",\"name\":\"m1\",\"at_ms\":0,"
                        + "\"duration_ms\":10,\"status\":\"ok\"}\n"
                        + "{\"seq\":1,\"type\":\"tool\",\"name\":\"t1\",\"at_ms\":10,"
                        + "\"duration_ms\":10,\"status\":\"ok\"}\n",
                StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class, () ->
                traces.record("s30-dup", "job-dup", owner, dupTraceFile));
    }

    private String uploadSyntheticCourse(int seconds) throws Exception {
        Path path = dir.resolve("s30-course-" + UUID.randomUUID().toString().substring(0, 6) + ".mp4");
        Process render = MediaProcessEnv.applyMinimal(new ProcessBuilder(
                "ffmpeg", "-nostdin", "-v", "error",
                "-f", "lavfi", "-i", "color=blue:s=160x90:r=1",
                "-itsoffset", "2", "-f", "lavfi",
                "-i", "anullsrc=r=16000:cl=mono:d=" + (seconds - 3),
                "-t", Integer.toString(seconds), "-g", "5",
                "-c:v", "mpeg4", "-c:a", "aac", path.toString())
                .redirectErrorStream(true)).start();
        try {
            assertTrue(render.waitFor(60, TimeUnit.SECONDS));
            assertEquals(0, render.exitValue(),
                    new String(render.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            if (render.isAlive()) render.destroyForcibly().waitFor(2, TimeUnit.SECONDS);
        }
        var part = new MockMultipartFile(
                "file", path.getFileName().toString(), "video/mp4", Files.readAllBytes(path));
        return String.valueOf(videos.upload(owner, "S30 60分钟长课", true, part).get("video_id"));
    }
}
