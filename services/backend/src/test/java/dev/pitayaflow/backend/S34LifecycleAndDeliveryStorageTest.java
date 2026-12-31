package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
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
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * S34（PF-060）第 50 类真栈集成测试：
 * 1) P1-A：公开视频撤回后 /jobs/{taskId} 屏蔽原答案/引用正文并标 VIDEO_WITHDRAWN，且关联死信拒绝重放；
 * 2) P1-B & P2-F：关闭 MQ 时 Trace health 区分 LOCAL_CONSUMED/LOCAL_QUEUED 零假积压，
 *    切回 MQ 后 OutboxPublisher 跳过已消费终态任务，getDetail 输出 delivery_path 与 lifecycle_envelope；
 * 3) P2-D：真实嵌入式 Tomcat TCP HTTP/1.1 实测 /captions.vtt 与 /captions.srt 精确 Content-Type、
 *    UTF-8 中文正文、Cache-Control、X-Content-Type-Options 及撤回后 404；
 * 4) P2-E：真实 Redis 7.4 Pub/Sub 验证撤回提交后主动关闭本地与远端实例已有弹幕 SSE 订阅。
 */
@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class S34LifecycleAndDeliveryStorageTest {
    @TempDir Path dir;
    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private ObjectStore store;
    private PublicVideoService videos;
    private VideoLearningService learning;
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
        videos = new PublicVideoService(db, store, probe, temps, tx);
        learning = new VideoLearningService(db, videos, tx);
        var policies = new PolicySnapshots(db, mapper, "../../packages/contracts");
        var leases = new JobLease(db, policies, () -> {});
        jobs = new JobService(db, tx, null, store, probe, mapper, temps, leases,
                null, null, null, policies, null);

        String tag = UUID.randomUUID().toString().substring(0, 8);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",
                "s34_author_" + tag, "synthetic-only");
        authorId = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, "s34_author_" + tag);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",
                "s34_viewer_" + tag, "synthetic-only");
        viewerId = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, "s34_viewer_" + tag);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'ADMIN')",
                "s34_admin_" + tag, "synthetic-only");
        adminId = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, "s34_admin_" + tag);
    }

    @AfterEach
    void tearDown() {
        if (videos != null) videos.stopHeartbeats();
        for (String jobId : createdJobs) {
            db.update("DELETE FROM pf_outbox WHERE job_id=?", jobId);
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
            db.update("DELETE FROM pf_video_segment WHERE video_id=?", videoId);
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
    void withdrawnVideoHidesJobResultAndBlocksDeadLetterReplay() throws Exception {
        String videoId = insertPublishedVideo("S34 撤回封闭测试课程");
        String secretAnswer = "核心机密回答正文_s34_secret_quote_991";

        String qaJobId = "s34-qa-" + UUID.randomUUID().toString().substring(0, 8);
        createdJobs.add(qaJobId);
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,subject_kind,operation,status,"
                        + "idempotency_key,request_digest,deadline_at,result_json) VALUES(?,?,?,1,'PUBLIC_VIDEO',"
                        + "'VIDEO_QA','SUCCEEDED',?,?,DATE_ADD(NOW(3), INTERVAL 10 MINUTE),?)",
                qaJobId, viewerId, videoId, "idem-" + qaJobId, "d".repeat(64),
                "{\"answer\":\"" + secretAnswer + "\",\"citations\":[{\"segment_id\":1}]}");

        String threadId = "s34-th-" + UUID.randomUUID().toString().substring(0, 8);
        String turnId = "s34-tn-" + UUID.randomUUID().toString().substring(0, 8);
        db.update("INSERT INTO pf_video_qa_thread(id,owner_id,video_id,source_version) VALUES(?,?,?,1)",
                threadId, viewerId, videoId);
        db.update("INSERT INTO pf_video_qa_turn(id,thread_id,turn_no,job_id,question,status,answer_json) "
                        + "VALUES(?,?,1,?,'什么是分片？','ANSWERED',?)",
                turnId, threadId, qaJobId, "{\"answer\":\"" + secretAnswer + "\"}");

        String dlqJobId = "s34-dlq-" + UUID.randomUUID().toString().substring(0, 8);
        createdJobs.add(dlqJobId);
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,subject_kind,operation,status,"
                        + "failure_code,idempotency_key,request_digest,deadline_at) VALUES(?,?,?,1,'PUBLIC_VIDEO',"
                        + "'VIDEO_QA','FAILED','OUTBOX_DEAD_LETTERED',?,?,DATE_ADD(NOW(3), INTERVAL 10 MINUTE))",
                dlqJobId, viewerId, videoId, "idem-" + dlqJobId, "d".repeat(64));
        db.update("INSERT INTO pf_outbox(job_id,attempts,dead_lettered_at,last_error) VALUES(?,10,NOW(3),'broker down')",
                dlqJobId);
        Long outboxId = db.queryForObject("SELECT id FROM pf_outbox WHERE job_id=?", Long.class, dlqJobId);
        assertNotNull(outboxId);

        // 撤回前：用户 B 读取任务可拿到正文和线程标识
        Map<String, Object> before = jobs.view(qaJobId, viewerId);
        assertNotNull(before.get("result"));
        assertTrue(mapper.writeValueAsString(before).contains(secretAnswer));
        assertEquals(threadId, before.get("thread_id"));

        // 作者 A 撤回视频
        videos.withdraw(videoId, authorId, 1L);

        // 撤回后：用户 B 读取任务保留审计元数据，但绝不返回正文、引用或线程标识
        Map<String, Object> after = jobs.view(qaJobId, viewerId);
        assertEquals(qaJobId, after.get("task_id"));
        assertEquals("SUCCEEDED", after.get("status"));
        assertEquals("WITHDRAWN", after.get("video_status"));
        assertEquals(true, after.get("result_withheld"));
        assertEquals("VIDEO_WITHDRAWN", after.get("content_unavailable_reason"));
        assertFalse(after.containsKey("result"));
        assertFalse(after.containsKey("thread_id"));
        assertFalse(after.containsKey("turn_id"));
        assertFalse(mapper.writeValueAsString(after).contains(secretAnswer));

        // 关联撤回视频的死信任务不允许被重放
        IdentityService identity = mock(IdentityService.class);
        OutboxAdminService adminService = new OutboxAdminService(db, tx, identity, null);
        ApiError replayError = assertThrows(ApiError.class, () -> adminService.replayDeadLetter(adminId, outboxId));
        assertEquals(HttpStatus.CONFLICT, replayError.getStatusCode());
        assertEquals("video is not published", replayError.getReason());
    }

    @Test
    @SuppressWarnings("unchecked")
    void localPollingModeEliminatesFalseOutboxBacklogAndMqSwitchSkipsTerminalJobs() throws Exception {
        String videoId = insertPublishedVideo("S34 MQ 投递语义测试");
        String doneJob = "s34-done-" + UUID.randomUUID().toString().substring(0, 8);
        String queuedJob = "s34-q-" + UUID.randomUUID().toString().substring(0, 8);
        createdJobs.add(doneJob);
        createdJobs.add(queuedJob);

        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,subject_kind,operation,status,"
                        + "idempotency_key,request_digest,deadline_at) VALUES(?,?,?,1,'PUBLIC_VIDEO','VIDEO_QA',"
                        + "'SUCCEEDED',?,?,DATE_ADD(NOW(3), INTERVAL 10 MINUTE))",
                doneJob, viewerId, videoId, "idem-" + doneJob, "d".repeat(64));
        db.update("INSERT INTO pf_outbox(job_id) VALUES(?)", doneJob);

        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,subject_kind,operation,status,"
                        + "idempotency_key,request_digest,deadline_at) VALUES(?,?,?,1,'PUBLIC_VIDEO','VIDEO_QA',"
                        + "'QUEUED',?,?,DATE_ADD(NOW(3), INTERVAL 10 MINUTE))",
                queuedJob, viewerId, videoId, "idem-" + queuedJob, "d".repeat(64));
        db.update("INSERT INTO pf_outbox(job_id) VALUES(?)", queuedJob);

        // 1) MQ 关闭时（LOCAL_POLLING）：已成功任务归入 local_consumed_count，pending_count 恒为 0
        AttemptTraceService attemptTraces = new AttemptTraceService(db, store, mapper);
        TraceStudioService localStudio = new TraceStudioService(
                db, mapper, attemptTraces, null, new PipelineCheckpointStore(db), true, false);
        Map<String, Object> healthWithQueue = localStudio.health(viewerId);
        Map<String, Object> outbox1 = (Map<String, Object>) healthWithQueue.get("outbox");
        assertEquals("LOCAL_POLLING", outbox1.get("delivery_mode"));
        assertEquals(0L, outbox1.get("pending_count"));
        assertEquals(1L, outbox1.get("local_consumed_count"));
        assertEquals(1L, outbox1.get("local_queued_count"));
        assertEquals(0L, outbox1.get("broker_acked_count"));
        assertNotNull(outbox1.get("oldest_pending_age_ms"));

        // 2) 记录 Trace metrics 并经真实 AttemptTraceService + MinIO 写入白名单 Span，检查 delivery_path 与 lifecycle_envelope
        localStudio.recordMetrics(new TraceStudioService.AttemptMetricsInput(
                doneJob, viewerId, "VIDEO_QA", 45L, 380L,
                200, 80, 0, null, "REPORTED", Map.of("evidence", 90), "video-qa", "low", 1024, false));
        Path traceFile = dir.resolve(doneJob + ".jsonl");
        Files.writeString(traceFile,
                "{\"kind\":\"meta\",\"scenario\":\"VIDEO_QA\",\"attempt_id\":\"" + doneJob + "\"}\n"
                        + "{\"seq\":1,\"type\":\"model\",\"name\":\"video_qa_answer\","
                        + "\"at_ms\":45,\"duration_ms\":335,\"status\":\"ok\",\"bytes\":512}\n",
                StandardCharsets.UTF_8);
        attemptTraces.record(doneJob, doneJob, viewerId, traceFile);
        try {
            JsonNode detail = mapper.valueToTree(localStudio.getDetail(viewerId, doneJob));
            assertEquals("LOCAL_CONSUMED", detail.path("delivery_path").asText());
            assertEquals("LOCAL_CONSUMED", detail.at("/lifecycle_envelope/prepared/delivery_path").asText());
            assertEquals("VERIFIED", detail.at("/lifecycle_envelope/evidence_completion/status").asText());
            assertTrue(detail.at("/lifecycle_envelope/evidence_completion/publish_eligible").asBoolean());
            assertEquals("REPORTED", detail.at("/lifecycle_envelope/usage/status").asText());
        } finally {
            db.update("DELETE FROM pf_attempt_trace WHERE attempt_id=?", doneJob);
            store.delete("trace/" + doneJob + ".jsonl");
        }

        // 3) 切回 MQ 开启并执行 OutboxPublisher.deliver()：只发 QUEUED 任务，绝不重复发送已本地消费的 doneJob
        RocketMQTemplate mq = mock(RocketMQTemplate.class);
        OutboxPublisher publisher = new OutboxPublisher(db, mq);
        publisher.deliver();
        verify(mq, times(1)).syncSend("pf-s1-probe", queuedJob, 3000L);
        verify(mq, never()).syncSend("pf-s1-probe", doneJob, 3000L);

        // 投递后：Broker 模式下 pending_count 归 0，broker_acked_count=1，oldest_pending_age_ms=null
        TraceStudioService brokerStudio = new TraceStudioService(
                db, mapper, null, null, new PipelineCheckpointStore(db), true, true);
        Map<String, Object> outbox2 = (Map<String, Object>) brokerStudio.health(viewerId).get("outbox");
        assertEquals("ROCKETMQ_OUTBOX", outbox2.get("delivery_mode"));
        assertEquals(0L, outbox2.get("pending_count"));
        assertEquals(1L, outbox2.get("broker_acked_count"));
        assertEquals(1L, outbox2.get("local_consumed_count"));
        assertNull(outbox2.get("oldest_pending_age_ms"));
    }

    @Test
    void realEmbeddedTomcatHttpReturnsExactCaptionContentTypesUtf8And404AfterWithdraw() throws Exception {
        String videoId = insertPublishedVideo("S34 真实 HTTP 字幕头验证");
        db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,origin,"
                        + "time_precision,text_content) VALUES(?,1,1000,4500,'NARRATION','PUBLISHER_ASR',"
                        + "'SUBTITLE_CUE','第一句中文原声字幕，验证 UTF-8 与响应头')",
                videoId);

        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(dir.resolve("tomcat-base").toString());
        tomcat.setHostname("127.0.0.1");
        tomcat.setPort(0);
        tomcat.getConnector();

        File docBase = dir.resolve("tomcat-docbase").toFile();
        assertTrue(docBase.mkdirs() || docBase.exists());
        Context ctx = tomcat.addContext("", docBase.getAbsolutePath());

        var webCtx = new AnnotationConfigWebApplicationContext();
        webCtx.register(CaptionHttpConfig.class);
        webCtx.addBeanFactoryPostProcessor(bf -> bf.registerSingleton(
                "publicVideoController", new PublicVideoController(videos, learning)));
        DispatcherServlet servlet = new DispatcherServlet(webCtx);

        Wrapper wrapper = Tomcat.addServlet(ctx, "dispatcher", servlet);
        wrapper.setAsyncSupported(true);
        wrapper.setLoadOnStartup(1);
        ctx.addServletMappingDecoded("/", "dispatcher");

        tomcat.start();
        try {
            int port = tomcat.getConnector().getLocalPort();
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            HttpResponse<String> vtt = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                                    + "/api/v1/public/videos/" + videoId + "/captions.vtt"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, vtt.statusCode());
            String vttType = vtt.headers().firstValue("content-type").orElse("");
            assertTrue(vttType.toLowerCase().startsWith("text/vtt"), "Unexpected VTT Content-Type: " + vttType);
            assertTrue(vttType.toLowerCase().contains("charset=utf-8"), "Missing UTF-8 in VTT: " + vttType);
            assertEquals("private, no-store", vtt.headers().firstValue("cache-control").orElse(""));
            assertEquals("nosniff", vtt.headers().firstValue("x-content-type-options").orElse(""));
            assertTrue(vtt.body().startsWith("WEBVTT"));
            assertTrue(vtt.body().contains("第一句中文原声字幕"));

            HttpResponse<String> srt = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                                    + "/api/v1/public/videos/" + videoId + "/captions.srt"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, srt.statusCode());
            String srtType = srt.headers().firstValue("content-type").orElse("");
            assertTrue(srtType.toLowerCase().startsWith("application/x-subrip"),
                    "Unexpected SRT Content-Type: " + srtType);
            assertTrue(srtType.toLowerCase().contains("charset=utf-8"), "Missing UTF-8 in SRT: " + srtType);
            assertEquals("private, no-store", srt.headers().firstValue("cache-control").orElse(""));
            assertEquals("nosniff", srt.headers().firstValue("x-content-type-options").orElse(""));
            assertTrue(srt.body().contains("00:00:01,000 --> 00:00:04,500"));
            assertTrue(srt.body().contains("第一句中文原声字幕"));

            // 撤回后，真实 HTTP 直接返回 404 且绝不泄露原字幕
            videos.withdraw(videoId, authorId, 1L);
            HttpResponse<String> withdrawnVtt = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                                    + "/api/v1/public/videos/" + videoId + "/captions.vtt"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(404, withdrawnVtt.statusCode());
            assertFalse(withdrawnVtt.body().contains("第一句中文原声字幕"));
        } finally {
            tomcat.stop();
            tomcat.destroy();
            webCtx.close();
        }
    }

    @Test
    void withdrawClosesLocalAndRemoteDanmuSseRoomsOverRealRedisPubSub() throws Exception {
        String videoId = insertPublishedVideo("S34 真实 Redis 撤回关闭弹幕 SSE");
        String redisHost = System.getenv().getOrDefault("PF_REDIS_HOST", "127.0.0.1");
        int redisPort = Integer.parseInt(System.getenv().getOrDefault("PF_REDIS_PORT", "6379"));
        var redisConfig = new RedisStandaloneConfiguration(redisHost, redisPort);
        var redisFactory = new LettuceConnectionFactory(redisConfig);
        redisFactory.afterPropertiesSet();
        var redis = new StringRedisTemplate(redisFactory);
        redis.afterPropertiesSet();

        List<String> nodeAEvents = new CopyOnWriteArrayList<>();
        List<String> nodeBEvents = new CopyOnWriteArrayList<>();
        AtomicBoolean nodeACompleted = new AtomicBoolean(false);
        CountDownLatch nodeBClosed = new CountDownLatch(1);

        DanmuRoomBroadcaster nodeA = new DanmuRoomBroadcaster(
                64, 128, 30_000L, 10, 64, 32, 8,
                timeout -> new RecordingEmitter(nodeAEvents, () -> nodeACompleted.set(true)),
                null, redis, mapper);
        DanmuRoomBroadcaster nodeB = new DanmuRoomBroadcaster(
                64, 128, 30_000L, 10, 64, 32, 8,
                timeout -> new RecordingEmitter(nodeBEvents, nodeBClosed::countDown),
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
            nodeA.subscribe(videoId, viewerId, "127.0.0.1");
            nodeB.subscribe(videoId, authorId, "127.0.0.2");
            assertEquals(1, nodeA.subscriberCount(videoId));
            assertEquals(1, nodeB.subscriberCount(videoId));

            videos.setDanmuBroadcaster(nodeA);
            videos.withdraw(videoId, authorId, 1L);

            assertTrue(nodeACompleted.get(), "Local SSE emitter must be completed immediately after withdraw commit");
            assertEquals(0, nodeA.subscriberCount(videoId));
            assertTrue(nodeAEvents.stream().anyMatch(e -> e.contains("video_withdrawn")));

            assertTrue(nodeBClosed.await(5, TimeUnit.SECONDS),
                    "Remote SSE emitter must be closed via real Redis Pub/Sub after withdraw");
            assertEquals(0, nodeB.subscriberCount(videoId));
            assertTrue(nodeBEvents.stream().anyMatch(e -> e.contains("video_withdrawn")));
        } finally {
            videos.setDanmuBroadcaster(null);
            listenerContainer.stop();
            listenerContainer.destroy();
            redisFactory.destroy();
        }
    }

    private String insertPublishedVideo(String title) {
        String videoId = "s34v-" + UUID.randomUUID().toString().substring(0, 8);
        createdVideos.add(videoId);
        db.update("INSERT INTO pf_public_video("
                        + "id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,"
                        + "source_version,status,rights_confirmed_at) "
                        + "VALUES(?,?,?,?,?,1024,60000,1,'PUBLISHED',NOW(3))",
                videoId, authorId, "public-videos/" + videoId + ".mp4", title, "a".repeat(64));
        db.update("INSERT INTO pf_video_stats(video_id) VALUES(?)", videoId);
        return videoId;
    }

    @Configuration
    @EnableWebMvc
    static class CaptionHttpConfig {
        @Bean
        String s34HttpMarker() {
            return "s34-caption-http";
        }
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
