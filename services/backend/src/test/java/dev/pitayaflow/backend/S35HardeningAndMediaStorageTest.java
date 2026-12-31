package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.imageio.ImageIO;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * S35（PF-061）第 51 类真栈集成测试：
 * 1) 公开视频换源（source_version 1->2）后 /jobs/{taskId} 屏蔽旧答案/引用与线程标识并标 VIDEO_VERSION_CHANGED，
 *    且 OutboxAdminService 拒绝重放旧版本死信（409 VIDEO_VERSION_CHANGED）；
 * 2) RocketMQ 模式下 WorkerRecovery 与 OutboxPublisher 竞态闭环：恢复先抢占至 SUCCEEDED 时
 *    OutboxPublisher 零重投且释放 claim_until，Trace health 暴露 recovery_consumed_count=1 且零假积压，
 *    真实 AttemptTraceService + MinIO 写盘后 getDetail 输出 RECOVERY_CONSUMED / BROKER_PENDING / BROKER_ACK；
 * 3) 真实 Redis 7.4 Pub/Sub 验证延迟到达的旧撤回广播（v1）绝不关闭新发布（v2）弹幕 SSE 房间；
 * 4) 真实 FFmpeg 验证 CoverFrames 默认上限 1280px（1080p 缩至 1280x720，480x270 小片不放大）。
 */
@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class S35HardeningAndMediaStorageTest {
    @TempDir Path dir;
    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private ObjectStore store;
    private JobService jobs;
    private long authorId;
    private long viewerId;
    private long adminId;
    private final List<String> createdVideos = new ArrayList<>();
    private final List<String> createdJobs = new ArrayList<>();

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
        Probe probe = new Probe(mapper, "ffprobe", 12);
        ProbeTempFiles temps = new ProbeTempFiles(dir.resolve("work").toString());
        var policies = new PolicySnapshots(db, mapper, "../../packages/contracts");
        var leases = new JobLease(db, policies, () -> {});
        jobs = new JobService(db, tx, null, store, probe, mapper, temps, leases,
                null, null, null, policies, null);

        String tag = UUID.randomUUID().toString().substring(0, 8);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",
                "s35_author_" + tag, "synthetic-only");
        authorId = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, "s35_author_" + tag);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",
                "s35_viewer_" + tag, "synthetic-only");
        viewerId = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, "s35_viewer_" + tag);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'ADMIN')",
                "s35_admin_" + tag, "synthetic-only");
        adminId = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, "s35_admin_" + tag);
    }

    @AfterEach
    void tearDown() {
        for (String jobId : createdJobs) {
            db.update("DELETE FROM pf_outbox WHERE job_id=?", jobId);
            db.update("DELETE FROM pf_attempt_trace WHERE attempt_id=?", jobId);
            db.update("DELETE FROM pf_attempt_metrics WHERE attempt_id=?", jobId);
            db.update("DELETE FROM pf_job_policy WHERE job_id=?", jobId);
            db.update("DELETE FROM pf_job WHERE id=?", jobId);
        }
        for (String videoId : createdVideos) {
            db.update("DELETE f FROM pf_video_qa_feedback f JOIN pf_video_qa_turn t ON t.id=f.turn_id "
                    + "JOIN pf_video_qa_thread h ON h.id=t.thread_id WHERE h.video_id=?", videoId);
            db.update("DELETE t FROM pf_video_qa_turn t JOIN pf_video_qa_thread h ON h.id=t.thread_id "
                    + "WHERE h.video_id=?", videoId);
            db.update("DELETE FROM pf_video_qa_thread WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_stats WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
        }
        for (long uid : List.of(authorId, viewerId, adminId)) {
            if (uid > 0) {
                db.update("DELETE FROM pf_attempt_metrics WHERE owner_id=?", uid);
                db.update("DELETE FROM pf_user WHERE id=?", uid);
            }
        }
    }

    @Test
    void sourceVersionUpgradeWithholdsOldJobResultAndBlocksStaleDeadLetterReplay() throws Exception {
        String videoId = insertPublishedVideo("S35 换源封闭测试课程");
        String oldAnswer = "旧版本原话正文_s35_v1_secret_quote";
        String qaJobId = "s35-qa-" + UUID.randomUUID().toString().substring(0, 8);
        createdJobs.add(qaJobId);
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,subject_kind,operation,status,"
                        + "idempotency_key,request_digest,deadline_at,result_json) VALUES(?,?,?,1,'PUBLIC_VIDEO',"
                        + "'VIDEO_QA','SUCCEEDED',?,?,DATE_ADD(NOW(3), INTERVAL 10 MINUTE),?)",
                qaJobId, viewerId, videoId, "idem-" + qaJobId, "d".repeat(64),
                "{\"answer\":\"" + oldAnswer + "\"}");

        String threadId = "s35-th-" + UUID.randomUUID().toString().substring(0, 8);
        String turnId = "s35-tn-" + UUID.randomUUID().toString().substring(0, 8);
        db.update("INSERT INTO pf_video_qa_thread(id,owner_id,video_id,source_version) VALUES(?,?,?,1)",
                threadId, viewerId, videoId);
        db.update("INSERT INTO pf_video_qa_turn(id,thread_id,turn_no,job_id,question,status,answer_json) "
                        + "VALUES(?,?,1,?,'旧问题','ANSWERED',?)",
                turnId, threadId, qaJobId, "{\"answer\":\"" + oldAnswer + "\"}");

        String dlqJobId = "s35-dlq-" + UUID.randomUUID().toString().substring(0, 8);
        createdJobs.add(dlqJobId);
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,subject_kind,operation,status,"
                        + "failure_code,idempotency_key,request_digest,deadline_at) VALUES(?,?,?,1,'PUBLIC_VIDEO',"
                        + "'VIDEO_QA','FAILED','OUTBOX_DEAD_LETTERED',?,?,DATE_ADD(NOW(3), INTERVAL 10 MINUTE))",
                dlqJobId, viewerId, videoId, "idem-" + dlqJobId, "d".repeat(64));
        db.update("INSERT INTO pf_outbox(job_id,attempts,dead_lettered_at,last_error) VALUES(?,10,NOW(3),'broker down')",
                dlqJobId);
        Long outboxId = db.queryForObject("SELECT id FROM pf_outbox WHERE job_id=?", Long.class, dlqJobId);
        assertNotNull(outboxId);

        // 换源前 v1 == v1：正常可见
        Map<String, Object> before = jobs.view(qaJobId, viewerId);
        assertTrue(mapper.writeValueAsString(before).contains(oldAnswer));
        assertEquals(threadId, before.get("thread_id"));

        // 模拟作者换源至 v2（仍保持 PUBLISHED）
        db.update("UPDATE pf_public_video SET source_version=2 WHERE id=?", videoId);

        // 换源后：屏蔽旧正文与线程标识，显式标 source_version_stale + VIDEO_VERSION_CHANGED
        Map<String, Object> after = jobs.view(qaJobId, viewerId);
        assertEquals(true, after.get("source_version_stale"));
        assertEquals(2L, ((Number) after.get("current_source_version")).longValue());
        assertEquals(true, after.get("result_withheld"));
        assertEquals("VIDEO_VERSION_CHANGED", after.get("content_unavailable_reason"));
        assertFalse(after.containsKey("result"));
        assertFalse(after.containsKey("thread_id"));
        assertFalse(after.containsKey("turn_id"));
        assertFalse(mapper.writeValueAsString(after).contains(oldAnswer));

        // 死信重放校验到源版本不匹配，返回 409 VIDEO_VERSION_CHANGED
        IdentityService identity = mock(IdentityService.class);
        OutboxAdminService adminService = new OutboxAdminService(db, tx, identity, null);
        ApiError replayError = assertThrows(ApiError.class, () -> adminService.replayDeadLetter(adminId, outboxId));
        assertEquals(HttpStatus.CONFLICT, replayError.getStatusCode());
        assertEquals("video source version changed", replayError.getReason());
    }

    @Test
    @SuppressWarnings("unchecked")
    void rocketMqOutboxRecoveryRaceAndDeliveryPathsAreHonestEndToEnd() throws Exception {
        String videoId = insertPublishedVideo("S35 RocketMQ 恢复竞态与投递语义");
        String recoveredJob = "s35-rec-" + UUID.randomUUID().toString().substring(0, 8);
        String pendingJob = "s35-pend-" + UUID.randomUUID().toString().substring(0, 8);
        createdJobs.add(recoveredJob);
        createdJobs.add(pendingJob);

        // 任务 1：RocketMQ 模式下被 WorkerRecovery 抢先消费至 SUCCEEDED，pf_outbox.delivered_at 诚实保持 NULL
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,subject_kind,operation,status,"
                        + "idempotency_key,request_digest,deadline_at) VALUES(?,?,?,1,'PUBLIC_VIDEO','VIDEO_QA',"
                        + "'SUCCEEDED',?,?,DATE_ADD(NOW(3), INTERVAL 10 MINUTE))",
                recoveredJob, viewerId, videoId, "idem-" + recoveredJob, "d".repeat(64));
        db.update("INSERT INTO pf_outbox(job_id) VALUES(?)", recoveredJob);

        // 任务 2：仍在 QUEUED 等待 Broker 投递
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,subject_kind,operation,status,"
                        + "idempotency_key,request_digest,deadline_at) VALUES(?,?,?,1,'PUBLIC_VIDEO','VIDEO_QA',"
                        + "'QUEUED',?,?,DATE_ADD(NOW(3), INTERVAL 10 MINUTE))",
                pendingJob, viewerId, videoId, "idem-" + pendingJob, "d".repeat(64));
        db.update("INSERT INTO pf_outbox(job_id) VALUES(?)", pendingJob);

        AttemptTraceService attemptTraces = new AttemptTraceService(db, store, mapper);
        TraceStudioService brokerStudio = new TraceStudioService(
                db, mapper, attemptTraces, null, new PipelineCheckpointStore(db), true, true);

        // 写真实白名单 Span 至 MinIO
        recordMinimalTrace(brokerStudio, attemptTraces, recoveredJob);
        recordMinimalTrace(brokerStudio, attemptTraces, pendingJob);
        try {
            // 投递前：pending_count=1（仅 pendingJob），recovery_consumed_count=1（recoveredJob）
            Map<String, Object> outboxBefore = (Map<String, Object>) brokerStudio.health(viewerId).get("outbox");
            assertEquals("ROCKETMQ_OUTBOX", outboxBefore.get("delivery_mode"));
            assertEquals(1L, outboxBefore.get("pending_count"));
            assertEquals(1L, outboxBefore.get("recovery_consumed_count"));
            assertEquals(0L, outboxBefore.get("broker_acked_count"));

            JsonNode recoveredDetail = mapper.valueToTree(brokerStudio.getDetail(viewerId, recoveredJob));
            assertEquals("RECOVERY_CONSUMED", recoveredDetail.path("delivery_path").asText());
            assertEquals("RECOVERY_CONSUMED",
                    recoveredDetail.at("/lifecycle_envelope/prepared/delivery_path").asText());
            assertEquals("VERIFIED", recoveredDetail.at("/lifecycle_envelope/evidence_completion/status").asText());
            assertTrue(recoveredDetail.at("/lifecycle_envelope/evidence_completion/publish_eligible").asBoolean());
            assertEquals("REPORTED", recoveredDetail.at("/lifecycle_envelope/usage/status").asText());

            JsonNode pendingDetail = mapper.valueToTree(brokerStudio.getDetail(viewerId, pendingJob));
            assertEquals("BROKER_PENDING", pendingDetail.path("delivery_path").asText());

            // 执行 OutboxPublisher.deliver()：仅投递 pendingJob，绝不重投已被恢复消费的 recoveredJob
            RocketMQTemplate mq = mock(RocketMQTemplate.class);
            OutboxPublisher publisher = new OutboxPublisher(db, mq);
            publisher.deliver();
            verify(mq, times(1)).syncSend("pf-s1-probe", pendingJob, 3000L);
            verify(mq, never()).syncSend("pf-s1-probe", recoveredJob, 3000L);

            // 投递后：pendingJob 变 BROKER_ACK，pending_count=0，oldest_pending_age_ms=null，recovery_consumed_count 仍为 1
            Map<String, Object> outboxAfter = (Map<String, Object>) brokerStudio.health(viewerId).get("outbox");
            assertEquals(0L, outboxAfter.get("pending_count"));
            assertEquals(1L, outboxAfter.get("broker_acked_count"));
            assertEquals(1L, outboxAfter.get("recovery_consumed_count"));
            assertNull(outboxAfter.get("oldest_pending_age_ms"));

            JsonNode ackedDetail = mapper.valueToTree(brokerStudio.getDetail(viewerId, pendingJob));
            assertEquals("BROKER_ACK", ackedDetail.path("delivery_path").asText());
        } finally {
            store.delete("trace/" + recoveredJob + ".jsonl");
            store.delete("trace/" + pendingJob + ".jsonl");
        }
    }

    @Test
    void delayedV1WithdrawBroadcastOverRealRedisDoesNotCloseNewV2DanmuRoom() throws Exception {
        String videoId = insertPublishedVideo("S35 延迟撤回不误杀新版本房间");
        String redisHost = System.getenv().getOrDefault("PF_REDIS_HOST", "127.0.0.1");
        int redisPort = Integer.parseInt(System.getenv().getOrDefault("PF_REDIS_PORT", "6379"));
        var redisConfig = new RedisStandaloneConfiguration(redisHost, redisPort);
        var redisFactory = new LettuceConnectionFactory(redisConfig);
        redisFactory.afterPropertiesSet();
        var redis = new StringRedisTemplate(redisFactory);
        redis.afterPropertiesSet();

        List<String> v1Events = new CopyOnWriteArrayList<>();
        List<String> v2Events = new CopyOnWriteArrayList<>();
        CountDownLatch v1Closed = new CountDownLatch(1);
        AtomicBoolean v2Closed = new AtomicBoolean(false);

        DanmuRoomBroadcaster nodeA = new DanmuRoomBroadcaster(
                64, 128, 30_000L, 10, 64, 32, 8,
                timeout -> new RecordingEmitter(new CopyOnWriteArrayList<>(), () -> {}),
                null, redis, mapper);
        List<RecordingEmitter> nodeBEmitters = new ArrayList<>();
        nodeBEmitters.add(new RecordingEmitter(v1Events, v1Closed::countDown));
        nodeBEmitters.add(new RecordingEmitter(v2Events, () -> v2Closed.set(true)));
        int[] nextIdx = {0};
        DanmuRoomBroadcaster nodeB = new DanmuRoomBroadcaster(
                64, 128, 30_000L, 10, 64, 32, 8,
                timeout -> nodeBEmitters.get(nextIdx[0]++),
                null, redis, mapper);

        RedisMessageListenerContainer listenerContainer = new RedisMessageListenerContainer();
        listenerContainer.setConnectionFactory(redisFactory);
        listenerContainer.addMessageListener(
                (msg, pattern) -> nodeB.onRedisBroadcastMessage(new String(msg.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(DanmuRoomBroadcaster.REDIS_DANMU_CHANNEL));
        listenerContainer.afterPropertiesSet();
        listenerContainer.start();
        try {
            Thread.sleep(250);
            // 远端实例同时有旧版本 v1 订阅与已重新发布的 v2 订阅
            nodeB.subscribe(videoId, viewerId, "127.0.0.1", 1L);
            nodeB.subscribe(videoId, authorId, "127.0.0.2", 2L);
            assertEquals(2, nodeB.subscriberCount(videoId));

            // 节点 A 延迟发出 v1 撤回广播
            nodeA.closeRoomOnWithdraw(videoId, 1L);

            assertTrue(v1Closed.await(5, TimeUnit.SECONDS), "v1 订阅应被延迟撤回广播立即关闭");
            assertTrue(v1Events.stream().anyMatch(e -> e.contains("video_withdrawn")));
            // v2 订阅绝不可被 v1 撤回误杀
            assertFalse(v2Closed.get(), "v2 新版本订阅绝不能被 v1 旧撤回消息关闭");
            assertTrue(v2Events.stream().noneMatch(e -> e.contains("video_withdrawn")));
            assertEquals(1, nodeB.subscriberCount(videoId));
        } finally {
            listenerContainer.stop();
            listenerContainer.destroy();
            redisFactory.destroy();
        }
    }

    @Test
    void coverFramesExtracts1280pxForHdAndNeverUpscalesSmallVideoWithRealFfmpeg() throws Exception {
        Path hdVideo = dir.resolve("hd-1080p.mp4");
        Path smallVideo = dir.resolve("small-480p.mp4");
        generateSyntheticMp4(hdVideo, "1920x1080");
        generateSyntheticMp4(smallVideo, "480x270");

        CoverFrames covers = new CoverFrames("ffmpeg", 15);
        assertEquals(1280, covers.maxWidth());

        Path hdCover = dir.resolve("hd-cover.jpg");
        assertTrue(covers.render(hdVideo, hdCover, 100));
        BufferedImage hdImg = ImageIO.read(hdCover.toFile());
        assertNotNull(hdImg);
        assertEquals(1280, hdImg.getWidth());
        assertEquals(720, hdImg.getHeight());

        Path smallCover = dir.resolve("small-cover.jpg");
        assertTrue(covers.render(smallVideo, smallCover, 100));
        BufferedImage smallImg = ImageIO.read(smallCover.toFile());
        assertNotNull(smallImg);
        assertEquals(480, smallImg.getWidth());
        assertEquals(270, smallImg.getHeight());
    }

    private void recordMinimalTrace(TraceStudioService studio, AttemptTraceService attemptTraces, String jobId)
            throws Exception {
        studio.recordMetrics(new TraceStudioService.AttemptMetricsInput(
                jobId, viewerId, "VIDEO_QA", 40L, 320L,
                180, 70, 0, null, "REPORTED", Map.of("evidence", 85), "video-qa", "low", 1024, false));
        Path traceFile = dir.resolve(jobId + ".jsonl");
        Files.writeString(traceFile,
                "{\"kind\":\"meta\",\"scenario\":\"VIDEO_QA\",\"attempt_id\":\"" + jobId + "\"}\n"
                        + "{\"seq\":1,\"type\":\"model\",\"name\":\"video_qa_answer\","
                        + "\"at_ms\":40,\"duration_ms\":280,\"status\":\"ok\",\"bytes\":512}\n",
                StandardCharsets.UTF_8);
        attemptTraces.record(jobId, jobId, viewerId, traceFile);
    }

    private static void generateSyntheticMp4(Path output, String size) throws Exception {
        Process p = new ProcessBuilder(
                "ffmpeg", "-nostdin", "-v", "error", "-y",
                "-f", "lavfi", "-i", "testsrc=duration=1:size=" + size + ":rate=25",
                "-pix_fmt", "yuv420p", output.toString())
                .redirectErrorStream(true).start();
        assertTrue(p.waitFor(20, TimeUnit.SECONDS), "ffmpeg synthetic generation timed out");
        assertEquals(0, p.exitValue(), "ffmpeg failed generating " + size);
    }

    private String insertPublishedVideo(String title) {
        String videoId = "s35v-" + UUID.randomUUID().toString().substring(0, 8);
        createdVideos.add(videoId);
        db.update("INSERT INTO pf_public_video("
                        + "id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,"
                        + "source_version,status,rights_confirmed_at) "
                        + "VALUES(?,?,?,?,?,1024,60000,1,'PUBLISHED',NOW(3))",
                videoId, authorId, "public-videos/" + videoId + ".mp4", title, "b".repeat(64));
        db.update("INSERT INTO pf_video_stats(video_id) VALUES(?)", videoId);
        return videoId;
    }

    private static final class RecordingEmitter extends SseEmitter {
        private final List<String> events;
        private final Runnable onComplete;

        RecordingEmitter(List<String> events, Runnable onComplete) {
            super(30_000L);
            this.events = events;
            this.onComplete = onComplete;
        }

        @Override
        public void send(SseEventBuilder builder) {
            StringBuilder sb = new StringBuilder();
            for (var part : builder.build()) {
                sb.append(part.getData());
            }
            events.add(sb.toString());
        }

        @Override
        public synchronized void complete() {
            onComplete.run();
        }
    }
}
