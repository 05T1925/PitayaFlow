package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.assistant.CompanionAssistantService;
import dev.pitayaflow.backend.assistant.PreparationCoordinator;
import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.multimodal.TemporalVideoContext;
import dev.pitayaflow.backend.multimodal.TemporalVideoContextService;
import dev.pitayaflow.backend.multimodal.VideoModeReportService;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import dev.pitayaflow.backend.search.GlobalSearchService;
import dev.pitayaflow.backend.trace.ToolCircuitStateService;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real-stack integration test (MySQL 8.4 + Redis 7.4 + MinIO) verifying S15 Flyway V49 schema,
 * sharded danmu micro-batch ingest & idempotency, temporal ASR+OCR+keyframe context alignment,
 * four-mode structured reports with stale-on-version-bump, immutable feedback snapshots & escaped
 * HTML export, generation-bumped public search cache invalidation, parallel assistant preparation
 * with version-guarded follow-up reuse, cross-attempt durable tool circuit state, and keyset memory paging.
 */
final class S15RealStackStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void s15FullStackV49MicroBatchMultimodalSnapshotsSearchEvictionAndCircuitWorkOnRealStack() throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        String redisHost = System.getenv("PF_REDIS_HOST");
        String minioEndpoint = System.getenv("PF_MINIO_ENDPOINT");
        Assumptions.assumeTrue(
                dbUrl != null && !dbUrl.isBlank()
                        && redisHost != null && !redisHost.isBlank()
                        && minioEndpoint != null && !minioEndpoint.isBlank(),
                "PF_DB_URL, PF_REDIS_HOST, and PF_MINIO_ENDPOINT are required for S15 real-stack test");

        var dataSource = new DriverManagerDataSource(dbUrl, "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(dataSource).load().migrate();
        JdbcTemplate db = new JdbcTemplate(dataSource);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

        var redisConfig = new RedisStandaloneConfiguration(
                redisHost, Integer.parseInt(System.getenv().getOrDefault("PF_REDIS_PORT", "6379")));
        String redisPassword = System.getenv("PF_REDIS_PASSWORD");
        if (redisPassword != null && !redisPassword.isBlank()) {
            redisConfig.setPassword(RedisPassword.of(redisPassword));
        }
        var redisFactory = new LettuceConnectionFactory(redisConfig);
        redisFactory.afterPropertiesSet();
        StringRedisTemplate redis = new StringRedisTemplate(redisFactory);
        redis.afterPropertiesSet();

        ObjectStore objectStore = new ObjectStore(
                minioEndpoint,
                System.getenv().getOrDefault("PF_MINIO_ACCESS_KEY", "pitayaflow"),
                System.getenv().getOrDefault("PF_MINIO_SECRET_KEY", "pitayaflow-local-minio"),
                System.getenv().getOrDefault("PF_MINIO_BUCKET", "pf-s1-private"));

        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String creatorUser = "s15up_" + suffix;
        String viewerA = "s15va_" + suffix;
        String viewerB = "s15vb_" + suffix;
        String videoId1 = UUID.randomUUID().toString();
        String videoId2 = UUID.randomUUID().toString();
        String taskId = "s15-task-" + suffix;

        try {
            // 1. Verify Flyway V49 schema objects exist on real MySQL 8.4
            Integer v49Tables = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME IN ('pf_video_mode_report', 'pf_feedback_snapshot', "
                            + "'pf_danmu_ingest', 'pf_tool_failure_state')",
                    Integer.class);
            assertEquals(4, v49Tables, "All 4 V49 tables must exist on real MySQL 8.4");

            // 2. Seed creator and two viewers + two published videos
            IdentityService identity = new IdentityService(db, redis, "", "OPEN", tx);
            identity.create(creatorUser, "S15RealPass#2026", "USER");
            identity.create(viewerA, "S15RealPass#2026", "USER");
            identity.create(viewerB, "S15RealPass#2026", "USER");
            long upId = ((Number) identity.login(creatorUser, "S15RealPass#2026").get("user_id")).longValue();
            long viewerAId = ((Number) identity.login(viewerA, "S15RealPass#2026").get("user_id")).longValue();
            long viewerBId = ((Number) identity.login(viewerB, "S15RealPass#2026").get("user_id")).longValue();

            String channelSlug = db.queryForObject(
                    "SELECT slug FROM pf_channel ORDER BY sort_order ASC LIMIT 1", String.class);
            String uniqueSearchToken = "S15MicroBatchToken" + suffix;
            for (Object[] spec : List.<Object[]>of(
                    new Object[] {videoId1, uniqueSearchToken + " 高并发微批与音画融合", 180_000L},
                    new Object[] {videoId2, "S15 撤回失效验证课程 " + suffix, 120_000L})) {
                String vid = (String) spec[0];
                db.update(
                        "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,"
                                + "duration_ms,source_version,status,rights_confirmed_at) "
                                + "VALUES(?,?,?,?,?,8192,?,1,'PUBLISHED',NOW(3))",
                        vid, upId, "public-video/" + vid + "/v1.mp4", spec[1], "c".repeat(64), spec[2]);
                db.update("INSERT INTO pf_video_channel(video_id,channel_slug) VALUES(?,?)", vid, channelSlug);
                db.update(
                        "INSERT INTO pf_video_stats(video_id,play_total,danmu_count,danmu_revision) VALUES(?,10,0,0)",
                        vid);
            }

            PitayaMetrics metrics = new PitayaMetrics(new SimpleMeterRegistry());
            CommunityReadCache cache = new CommunityReadCache(redis, MAPPER, metrics, 20);
            PublicVideoService publicVideos = new PublicVideoService(
                    db, objectStore, null, null, tx, CoverFrames.disabled(), null, cache);
            VideoLearningService learning = new VideoLearningService(db, publicVideos, tx, null, cache);
            CommunityService community = new CommunityService(db, tx, null, null, cache);

            // 3. Sharded danmu micro-batch ingest: idempotency, conflict 409, multi-video flush & exact stats delta
            DanmuMicroBatchService microBatch = new DanmuMicroBatchService(db, tx);
            String ev1 = UUID.randomUUID().toString();
            String ev2 = UUID.randomUUID().toString();
            String ev3 = UUID.randomUUID().toString();
            String evSelf = UUID.randomUUID().toString();
            Map<String, Object> firstEnqueue = microBatch.enqueue(
                    videoId1, viewerAId, 1L, 12_000L, "为什么 Outbox 这里要用微批合并？", ev1, "#FB7299", "scroll");
            Map<String, Object> replayEnqueue = microBatch.enqueue(
                    videoId1, viewerAId, 1L, 12_000L, "为什么 Outbox 这里要用微批合并？", ev1, "#FB7299", "scroll");
            assertEquals(firstEnqueue.get("ingest_id"), replayEnqueue.get("ingest_id"));
            assertThrows(ApiError.class, () -> microBatch.enqueue(
                    videoId1, viewerAId, 1L, 12_000L, "篡改后的弹幕文案", ev1, "#FB7299", "scroll"),
                    "Same clientEventId with different payload must fail with 409 Conflict");

            microBatch.enqueue(videoId1, viewerBId, 1L, 18_500L, "缓存穿透和布隆过滤器怎么配合？", ev2, "#00AEEC", "top");
            microBatch.enqueue(videoId1, upId, 1L, 20_000L, "作者自问：评论区置顶链接能打开吗？", evSelf, "#FFFFFF", "bottom");
            microBatch.enqueue(videoId2, viewerAId, 1L, 9_000L, "第二部视频弹幕微批测试", ev3, "#FFFFFF", "scroll");

            int applied = microBatch.flushPendingBatch(200);
            assertEquals(4, applied, "All 4 pending danmu events across 2 videos must apply cleanly");
            assertEquals(3L, db.queryForObject(
                    "SELECT danmu_count FROM pf_video_stats WHERE video_id=?", Long.class, videoId1));
            assertEquals(1L, db.queryForObject(
                    "SELECT danmu_count FROM pf_video_stats WHERE video_id=?", Long.class, videoId2));
            assertTrue(db.queryForObject(
                    "SELECT danmu_revision FROM pf_video_stats WHERE video_id=?", Long.class, videoId1) >= 1L);
            Map<String, Object> postApplyReplay = microBatch.enqueue(
                    videoId1, viewerAId, 1L, 12_000L, "为什么 Outbox 这里要用微批合并？", ev1, "#FB7299", "scroll");
            assertEquals("APPLIED", postApplyReplay.get("status"));
            assertNotNull(postApplyReplay.get("danmu_id"));

            // Author feedback excludes creator's own question danmu
            Map<String, Object> authorFb = learning.authorFeedback(videoId1, upId, 1L);
            List<Map<String, Object>> fbGroups = (List<Map<String, Object>>) authorFb.get("groups");
            int totalAudienceQuestions = fbGroups.stream()
                    .mapToInt(g -> ((Number) g.get("question_count")).intValue())
                    .sum();
            assertEquals(2, totalAudienceQuestions,
                    "authorFeedback must include the 2 viewer questions and exclude creator's own question danmu");
            assertTrue(fbGroups.stream()
                    .flatMap(g -> ((List<Map<String, Object>>) g.get("samples")).stream())
                    .noneMatch(s -> String.valueOf(s.get("text")).contains("作者自问")));

            // 4. TemporalVideoContextService (ASR + overlapping OCR + KEYFRAME) & 4-mode VideoModeReportService
            db.update(
                    "INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,"
                            + "text_content,origin,time_precision,unit_key) VALUES(?,?,?,?,?,?,?,?,?)",
                    videoId1, 1L, 10_000L, 45_000L, "NARRATION",
                    "本节拆解 Outbox 本地事务表与微批合并如何消除单行热点锁竞争。", "ASR", "TRANSCRIBED", "asr-u1");
            db.update(
                    "INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,"
                            + "text_content,origin,time_precision,unit_key,thumbnail_object_key) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?)",
                    videoId1, 1L, 15_000L, 35_000L, "VISUAL",
                    "Slide: Outbox Batch Flush -> pf_video_stats", "OCR", "EXTRACTED", "ocr-u1",
                    "public-video/" + videoId1 + "/v1/frames/kf-15000.jpg");
            db.update(
                    "INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,"
                            + "text_content,origin,time_precision,unit_key,thumbnail_object_key) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?)",
                    videoId1, 1L, 60_000L, 90_000L, "VISUAL",
                    "架构关键帧：双写一致性状态机", "KEYFRAME", "EXTRACTED", "kf-u2",
                    "public-video/" + videoId1 + "/v1/frames/kf-60000.jpg");
            db.update(
                    "INSERT INTO pf_video_unit(video_id,source_version,modality,unit_key,start_ms,end_ms,status) "
                            + "VALUES(?,?,?,?,?,?,?)",
                    videoId1, 1L, "NARRATION", "asr-u1", 10_000L, 45_000L, "SUCCEEDED");
            db.update(
                    "INSERT INTO pf_video_unit(video_id,source_version,modality,unit_key,start_ms,end_ms,status) "
                            + "VALUES(?,?,?,?,?,?,?)",
                    videoId1, 1L, "OCR", "ocr-u1", 15_000L, 35_000L, "SUCCEEDED");

            TemporalVideoContextService contextService = new TemporalVideoContextService(db);
            TemporalVideoContext context = contextService.assembleContext(videoId1, viewerAId);
            assertEquals(2, context.units().size(), "Overlapping ASR and OCR must merge into one ASR+OCR unit");
            assertEquals("ASR+OCR", context.units().getFirst().sourceKind());
            assertTrue(context.units().getFirst().ocrText().contains("Outbox Batch Flush"));
            assertEquals("VISUAL_KEYFRAME", context.units().get(1).sourceKind());
            assertEquals("SUCCEEDED", context.coverage().get("asr_status"));
            assertEquals("SUCCEEDED", context.coverage().get("ocr_status"));
            assertEquals(1, ((Number) context.coverage().get("keyframe_count")).intValue());

            VideoModeReportService modeReports = new VideoModeReportService(
                    db, new AnalysisModeRouter(), contextService, new EvidenceVerificationService(), MAPPER);
            for (String mode : List.of("GENERAL", "STUDY", "AUDIT", "CREATOR")) {
                Map<String, Object> report = modeReports.generateReport(
                        videoId1, viewerAId, mode, "分析" + mode + "模式视频证据");
                assertEquals(mode, report.get("mode"));
                assertEquals("READY", report.get("status"));
                assertEquals("DETERMINISTIC_STRUCTURED", report.get("ai_label"));
                assertNotNull(report.get("advisory_disclaimer"));
                assertFalse(((List<?>) report.get("evidence_bindings")).isEmpty());
            }
            List<Map<String, Object>> persistedReports = modeReports.listReports(videoId1, viewerAId);
            assertEquals(4, persistedReports.size());

            // 5. Immutable feedback snapshot, revision bump on comment edit & danmu delete, and escaped HTML export
            Map<String, Object> comment1 = community.postComment(
                    viewerAId, videoId1, 1L, "请问 Outbox 表索引怎么建才不回表？<script>alert(1)</script>", null, null);
            String commentId = String.valueOf(comment1.get("comment_id"));
            community.postComment(viewerBId, videoId1, 1L, "Redis 缓存穿透在并发下会不会击穿数据库？", null, null);

            CommentWatchService watch = new CommentWatchService(
                    db, tx, MAPPER, new CommentWatchFastPath(new CommentWatchGuard()));
            Map<String, Object> fbReport = watch.generateFeedbackReport(upId, videoId1);
            assertNotNull(fbReport.get("snapshot_id"));
            assertNotNull(fbReport.get("snapshot_hash"));
            assertTrue(((Number) fbReport.get("excluded_count")).intValue() >= 1,
                    "Creator's own danmu must be accounted in excluded_count");
            Integer snapshotRows = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_feedback_snapshot WHERE snapshot_id=?",
                    Integer.class, fbReport.get("snapshot_id"));
            assertEquals(1, snapshotRows, "Immutable pf_feedback_snapshot row must be persisted");

            String html = watch.feedbackReportHtml(upId, videoId1);
            assertTrue(html.contains("<!doctype html>"));
            assertFalse(html.contains("<script>alert(1)</script>"), "Raw script tag must be escaped in HTML export");
            assertThrows(ApiError.class, () -> watch.feedbackReportHtml(viewerAId, videoId1),
                    "Non-owner must receive 404 on creator feedback HTML export");

            long revBeforeEdit = db.queryForObject(
                    "SELECT feedback_revision FROM pf_public_video WHERE id=?", Long.class, videoId1);
            community.editComment(viewerAId, commentId, "补充提问：Outbox 联合索引顺序是什么？");
            long revAfterEdit = db.queryForObject(
                    "SELECT feedback_revision FROM pf_public_video WHERE id=?", Long.class, videoId1);
            assertTrue(revAfterEdit > revBeforeEdit, "Editing a comment must increment feedback_revision");
            assertThrows(ApiError.class, () -> watch.latestFeedbackReport(upId, videoId1),
                    "Latest feedback report must fail-closed (404) once feedback_revision advances");

            long danmuIdToDelete = ((Number) postApplyReplay.get("danmu_id")).longValue();
            learning.deleteDanmu(videoId1, viewerAId, danmuIdToDelete);
            long revAfterDelete = db.queryForObject(
                    "SELECT feedback_revision FROM pf_public_video WHERE id=?", Long.class, videoId1);
            assertTrue(revAfterDelete > revAfterEdit, "Deleting a danmu must also increment feedback_revision");

            // 6. GlobalSearchService publicSearchGeneration Redis cache invalidation on video withdraw
            GlobalSearchService search = new GlobalSearchService(db, metrics, cache);
            long genBefore = cache.publicSearchGeneration();
            Map<String, Object> searchBefore = search.search(viewerAId, uniqueSearchToken, "videos", 10);
            List<Map<String, Object>> hitsBefore = (List<Map<String, Object>>) searchBefore.get("videos");
            assertTrue(hitsBefore.stream().anyMatch(v -> videoId1.equals(v.get("video_id"))),
                    "Published video must appear in search and populate Redis cache");

            publicVideos.withdraw(videoId1, upId, 1L);
            long genAfter = cache.publicSearchGeneration();
            assertTrue(genAfter > genBefore, "Withdrawing a video must advance publicSearchGeneration in Redis");
            Map<String, Object> searchAfter = search.search(viewerAId, uniqueSearchToken, "videos", 10);
            List<Map<String, Object>> hitsAfter = (List<Map<String, Object>>) searchAfter.get("videos");
            assertTrue(hitsAfter.stream().noneMatch(v -> videoId1.equals(v.get("video_id"))),
                    "Withdrawn video must vanish immediately from search despite Redis cache TTL");

            // Re-publish video1 as source_version=2 to test report STALE & FOLLOWUP_REUSE version guard
            db.update("UPDATE pf_public_video SET status='PUBLISHED', source_version=2 WHERE id=?", videoId1);
            List<Map<String, Object>> staleReports = modeReports.listReports(videoId1, viewerAId);
            assertTrue(staleReports.stream().allMatch(r -> "STALE".equals(r.get("status"))),
                    "All v1 mode reports must automatically transition to STALE after source_version bumps to 2");

            // 7. CompanionAssistantService: parallel preparation, mood timeout fallback, stable prefix & FOLLOWUP_REUSE guard
            PreparationCoordinator slowMoodPrep = new PreparationCoordinator(
                    30L,
                    ignored -> "COURSE_QA",
                    ignored -> {
                        try {
                            Thread.sleep(160L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        return "CURIOUS";
                    },
                    ignored -> new PreparationCoordinator.ClarificationDecision(false, List.of()));
            try {
                PreparationCoordinator.PreparationResult prepRes = slowMoodPrep.prepare(
                        new PreparationCoordinator.RequestSnapshot(
                                viewerAId, videoId1, 2L, "", "sess-" + suffix, "这一段为什么用微批？", List.of(), "TODAY"));
                assertEquals("COURSE_QA", prepRes.intent());
                assertEquals("UNKNOWN", prepRes.mood());
                assertEquals(PreparationCoordinator.MoodStatus.TIMEOUT_DEGRADED, prepRes.moodStatus());
                assertTrue(prepRes.parallelElapsedMs() < 140L);
            } finally {
                slowMoodPrep.close();
            }

            CompanionAssistantService.PrefixMetrics p1 = CompanionAssistantService.measureStablePrefix("动态问题 A");
            CompanionAssistantService.PrefixMetrics p2 = CompanionAssistantService.measureStablePrefix("完全不同的动态上下文 B");
            assertEquals(p1.stablePrefixHash(), p2.stablePrefixHash());
            assertNotEquals(p1.dynamicTailBytes(), p2.dynamicTailBytes());

            CompanionAssistantService assistant = new CompanionAssistantService(
                    MAPPER, db, null, null, null, null, null, null, "", "", "deepseek-flash", 4_000L);
            try {
                Map<String, Object> blockedReuse = assistant.chat(viewerAId, new CompanionAssistantService.ChatRequest(
                        "刚才查到多少条弹幕？", videoId1, 1L, null, 0L,
                        List.of(Map.of("role", "assistant", "content", "刚才共 3 条")), null, false));
                Map<?, ?> meta = (Map<?, ?>) blockedReuse.get("meta");
                assertEquals("VIDEO_SOURCE_VERSION_CHANGED", meta.get("followup_reuse_rejected_reason"));
                assertFalse(Boolean.TRUE.equals(blockedReuse.get("followup_reused")));
            } finally {
                assistant.shutdown();
            }

            // 8. Cross-attempt ToolCircuitStateService persisted in real MySQL pf_tool_failure_state
            ToolCircuitStateService circuitA = new ToolCircuitStateService(db);
            circuitA.recordFailure(viewerAId, taskId, "read_video_context", "UPSTREAM_TIMEOUT", 3);
            circuitA.recordFailure(viewerAId, taskId, "read_video_context", "UPSTREAM_TIMEOUT", 3);
            assertFalse(circuitA.isTripped(taskId, "read_video_context"));
            circuitA.recordFailure(viewerAId, taskId, "read_video_context", "UPSTREAM_TIMEOUT", 3);

            ToolCircuitStateService circuitB = new ToolCircuitStateService(db);
            assertTrue(circuitB.isTripped(taskId, "read_video_context"),
                    "Second service instance must recover tripped circuit from pf_tool_failure_state");
            assertEquals(3, circuitB.loadState(taskId, "read_video_context").orElseThrow().consecutiveFailures());
            circuitB.recordSuccess(taskId, "read_video_context");
            assertFalse(circuitB.isTripped(taskId, "read_video_context"));

            // 9. PersonalMemoryService keyset pagination (no duplicates/gaps) & RecallManifest
            PersonalMemoryService memoryService = new PersonalMemoryService(db, tx);
            for (int i = 1; i <= 5; i++) {
                memoryService.upsert(viewerAId, "GOAL", "s15_key_" + i + "_" + suffix,
                        "S15 目标记录 #" + i + " Outbox 微批架构", "USER_MANUAL", null,
                        i == 1 ? "PINNED" : "ON_DEMAND", null);
            }
            Set<String> seenIds = new HashSet<>();
            String cursor = null;
            int pages = 0;
            while (pages < 10) {
                Map<String, Object> page = memoryService.listPaged(viewerAId, "ACTIVE", "GOAL", cursor, 2);
                List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
                for (Map<String, Object> item : items) {
                    assertTrue(seenIds.add(String.valueOf(item.get("id"))),
                            "Keyset memory pagination must never return duplicate ids");
                }
                pages++;
                if (!Boolean.TRUE.equals(page.get("has_more"))) {
                    break;
                }
                cursor = String.valueOf(page.get("next_cursor"));
            }
            assertEquals(5, seenIds.size(), "Keyset pagination must traverse all 5 records without gaps");
            assertEquals(3, pages);

            PersonalMemoryService.RecallWithManifest recalled = memoryService.recallWithManifest(
                    viewerAId, "Outbox 微批架构", 2048);
            assertFalse(recalled.items().isEmpty());
            assertTrue(recalled.manifest().candidateCount() >= 5);
            assertEquals(recalled.items().size(), recalled.manifest().returnedCount());
        } finally {
            db.update("DELETE FROM pf_tool_failure_state WHERE task_id=?", taskId);
            for (String vid : List.of(videoId1, videoId2)) {
                db.update("DELETE FROM pf_video_mode_report WHERE video_id=?", vid);
                db.update("DELETE FROM pf_feedback_snapshot WHERE video_id=?", vid);
                db.update("DELETE FROM pf_creator_feedback_report WHERE video_id=?", vid);
                db.update("DELETE FROM pf_danmu_ingest WHERE video_id=?", vid);
                db.update("DELETE FROM pf_video_danmu_report WHERE video_id=?", vid);
                db.update("DELETE FROM pf_video_danmu WHERE video_id=?", vid);
                db.update("DELETE FROM pf_video_daily_stats WHERE video_id=?", vid);
                db.update("DELETE FROM pf_video_comment_like WHERE comment_id IN "
                        + "(SELECT id FROM pf_video_comment WHERE video_id=?)", vid);
                db.update("DELETE FROM pf_video_comment WHERE video_id=?", vid);
                db.update("DELETE FROM pf_video_segment WHERE video_id=?", vid);
                db.update("DELETE FROM pf_video_unit WHERE video_id=?", vid);
                db.update("DELETE FROM pf_video_channel WHERE video_id=?", vid);
                db.update("DELETE FROM pf_video_stats WHERE video_id=?", vid);
                db.update("DELETE FROM pf_public_video WHERE id=?", vid);
            }
            for (String uname : List.of(creatorUser, viewerA, viewerB)) {
                List<Map<String, Object>> urows = db.queryForList("SELECT id FROM pf_user WHERE username=?", uname);
                for (Map<String, Object> u : urows) {
                    long uid = ((Number) u.get("id")).longValue();
                    db.update("DELETE FROM pf_companion_message WHERE owner_id=?", uid);
                    db.update("DELETE FROM pf_companion_session WHERE owner_id=?", uid);
                    db.update("DELETE FROM pf_memory_audit WHERE owner_id=?", uid);
                    db.update("DELETE FROM pf_memory_item WHERE owner_id=?", uid);
                    db.update("DELETE FROM pf_attempt_metrics WHERE owner_id=?", uid);
                    db.update("DELETE FROM pf_attempt_trace WHERE owner_id=?", uid);
                    db.update("DELETE FROM pf_user WHERE id=?", uid);
                }
            }
            redisFactory.destroy();
        }
    }
}
