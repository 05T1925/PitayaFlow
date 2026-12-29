package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.multimodal.TemporalVideoContext;
import dev.pitayaflow.backend.multimodal.TemporalVideoContextService;
import dev.pitayaflow.backend.multimodal.VideoAgentLoopService;
import dev.pitayaflow.backend.multimodal.VideoModeReportService;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.upload.ChunkUploadService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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
 * Real-stack integration test (MySQL 8.4 + Redis 7.4 + MinIO) verifying S17 Flyway V51 schema,
 * requester-scoped multi-role VideoAgentLoop (Planner -> Executor -> Critic) with honest MANUAL_NARRATION
 * provenance, danmu micro-batch stale version fencing & versioned Redis read-through cache,
 * upload merge lease takeover by monotonic fence_token, and orphaned RESULT_STAGED ledger recovery.
 */
final class S17RealStackStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void s17FullStackV51AgentLoopVersionedCacheStaleMicroBatchLeaseTakeoverAndLedgerWorkOnRealStack() throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        String redisHost = System.getenv("PF_REDIS_HOST");
        String minioEndpoint = System.getenv("PF_MINIO_ENDPOINT");
        Assumptions.assumeTrue(
                dbUrl != null && !dbUrl.isBlank()
                        && redisHost != null && !redisHost.isBlank()
                        && minioEndpoint != null && !minioEndpoint.isBlank(),
                "PF_DB_URL, PF_REDIS_HOST, and PF_MINIO_ENDPOINT are required for S17 real-stack test");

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
        String userAName = "s17a_" + suffix;
        String userBName = "s17b_" + suffix;
        String videoId = UUID.randomUUID().toString();
        String staleVideoId = UUID.randomUUID().toString();
        Path uploadTempDir = Files.createTempDirectory("pf-s17-upload-" + suffix);

        try {
            // 1. Verify Flyway V51 tables and columns exist on real MySQL 8.4
            Integer v51Tables = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME IN ('pf_video_analysis_run', 'pf_video_analysis_round')",
                    Integer.class);
            assertEquals(2, v51Tables, "V51 must create pf_video_analysis_run and pf_video_analysis_round");

            Integer v51VideoCols = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'pf_public_video' "
                            + "AND COLUMN_NAME IN ('evidence_revision', 'comment_revision')",
                    Integer.class);
            assertEquals(2, v51VideoCols, "V51 must add evidence_revision and comment_revision to pf_public_video");

            Integer v51ReportCols = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'pf_video_mode_report' "
                            + "AND COLUMN_NAME IN ('requester_id', 'visibility', 'run_id')",
                    Integer.class);
            assertEquals(3, v51ReportCols, "V51 must add requester_id, visibility, run_id to pf_video_mode_report");

            Integer v51UploadCols = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'pf_upload_session' AND COLUMN_NAME = 'merge_lease_until'",
                    Integer.class);
            assertEquals(1, v51UploadCols, "V51 must add merge_lease_until to pf_upload_session");

            Integer v51SessionCols = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'pf_companion_session' AND COLUMN_NAME = 'next_turn_seq'",
                    Integer.class);
            assertEquals(1, v51SessionCols, "V51 must add next_turn_seq to pf_companion_session");

            // 2. Seed two real users (User A & User B) and published videos with manual + ASR segments
            IdentityService identity = new IdentityService(db, redis, "", "OPEN", tx);
            identity.create(userAName, "S17RealPass#2026", "USER");
            identity.create(userBName, "S17RealPass#2026", "USER");
            long userAId = ((Number) identity.login(userAName, "S17RealPass#2026").get("user_id")).longValue();
            long userBId = ((Number) identity.login(userBName, "S17RealPass#2026").get("user_id")).longValue();

            String channelSlug = db.queryForObject(
                    "SELECT slug FROM pf_channel ORDER BY sort_order ASC LIMIT 1", String.class);
            db.update(
                    "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,"
                            + "duration_ms,source_version,status,rights_confirmed_at) "
                            + "VALUES(?,?,?,?,?,65536,60000,1,'PUBLISHED',NOW(3))",
                    videoId, userAId, "public/" + videoId + ".mp4", "S17 AgentLoop 实栈课程 " + suffix, "a".repeat(64));
            db.update("INSERT INTO pf_video_channel(video_id,channel_slug) VALUES(?,?)", videoId, channelSlug);
            db.update(
                    "INSERT IGNORE INTO pf_video_stats(video_id,play_total,danmu_count,danmu_revision) "
                            + "VALUES(?,0,0,0)",
                    videoId);

            // Seed one MANUAL_NARRATION (synthetic) segment and one genuine ASR segment + visual keyframe
            db.update(
                    "INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,"
                            + "text_content,origin,time_precision,unit_key,text_sha256) "
                            + "VALUES(?,1,0,18000,'NARRATION',?,'SYNTHETIC','UTTERANCE','man-1',?)",
                    videoId, "手工导学：Redis 分布式锁需要 Redlock 或 Fencing Token 配合防脑裂。", "b".repeat(64));
            db.update(
                    "INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,"
                            + "text_content,origin,time_precision,unit_key,text_sha256) "
                            + "VALUES(?,1,20000,45000,'NARRATION',?,'ASR','UTTERANCE','asr-1',?)",
                    videoId, "真实讲授：缓存击穿可以用分布式互斥锁与逻辑过期双层兜底，并发压测需测 P99。", "c".repeat(64));
            db.update(
                    "INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,"
                            + "text_content,origin,time_precision,unit_key,text_sha256) "
                            + "VALUES(?,1,46000,58000,'VISUAL',?,'VISUAL','FRAME','vis-1',?)",
                    videoId, "板书架构图：Client -> API -> Redis Cache -> MySQL InnoDB", "d".repeat(64));

            // 3. Verify TemporalVideoContext honest provenance (MANUAL_NARRATION != ASR)
            TemporalVideoContextService contextService = new TemporalVideoContextService(db);
            TemporalVideoContext ctx = contextService.assembleContext(videoId, userAId);
            assertTrue(ctx.units().stream().anyMatch(u -> "MANUAL_NARRATION".equals(u.sourceKind())),
                    "Synthetic narration must be labeled MANUAL_NARRATION, never ASR");
            assertTrue(ctx.units().stream().anyMatch(u -> "ASR".equals(u.sourceKind())),
                    "Genuine ASR segment must remain labeled ASR");

            // 4. Verify VideoAgentLoopService (Planner -> Executor -> Critic, bounded <= 2 follow-up rounds)
            //    and strict requester isolation between User A and User B
            AnalysisModeRouter router = new AnalysisModeRouter();
            EvidenceVerificationService verifier = new EvidenceVerificationService();
            VideoModeReportService reportService = new VideoModeReportService(db, router, contextService, verifier, MAPPER);
            VideoAgentLoopService loopService = new VideoAgentLoopService(
                    db, tx, MAPPER, router, contextService, reportService, verifier);

            String secretGoalA = "请帮我为下周面试整理缓存击穿复习自测题与重点笔记-" + suffix;
            Map<String, Object> runA = loopService.analyze(videoId, userAId, secretGoalA, "AUTO");
            assertEquals("STUDY", runA.get("resolved_mode"));
            assertEquals(true, runA.get("ai_advisory"));
            assertNotNull(runA.get("run_id"));
            int totalRounds = ((Number) runA.get("total_rounds")).intValue();
            assertTrue(totalRounds >= 1 && totalRounds <= 3, "Rounds must be bounded within 0..2");

            Integer persistedRounds = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_video_analysis_round WHERE run_id=?",
                    Integer.class, runA.get("run_id"));
            assertEquals(totalRounds, persistedRounds, "All AgentLoop rounds must persist in MySQL");

            // User B must NEVER see User A's private goal report or run history
            List<Map<String, Object>> runsForA = loopService.listRuns(videoId, userAId);
            List<Map<String, Object>> runsForB = loopService.listRuns(videoId, userBId);
            assertEquals(1, runsForA.size());
            assertTrue(runsForB.isEmpty(), "Requester isolation: User B must not see User A analysis runs");

            List<Map<String, Object>> reportsForA = reportService.listReports(videoId, userAId);
            List<Map<String, Object>> reportsForB = reportService.listReports(videoId, userBId);
            assertFalse(reportsForA.isEmpty());
            assertTrue(reportsForB.isEmpty(), "Requester isolation: User B must not see User A private mode reports");

            // Same-source evidence changes stale both the public-video run and its private revision chain.
            String reportId = String.valueOf(runA.get("report_id"));
            long actor = userAId;
            long other = userBId;
            assertThrows(ApiError.class, () -> reportService.detail(videoId, other, reportId));
            assertThrows(ApiError.class, () -> reportService.revise(videoId, other, reportId, "逻辑过期"));
            Map<String, Object> revised = reportService.revise(videoId, actor, reportId, "逻辑过期");
            assertEquals(reportId, revised.get("parent_report_id"));
            assertEquals(2, revised.get("revision_no"));
            assertEquals(revised.get("report_id"),
                    reportService.revise(videoId, actor, reportId, "逻辑过期").get("report_id"));
            assertThrows(ApiError.class, () -> reportService.revise(videoId, actor, reportId, "另一条反馈"));
            assertEquals(2, reportService.listReports(videoId, actor).size());
            assertEquals(1, reportService.detail(videoId, actor, reportId).get("revision_no"));
            // A long board spans more than eight quotes. The chapter at the end must be verified too.
            for (int i = 0; i < 16; i++) {
                db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,"
                                + "text_content,origin,time_precision,unit_key,text_sha256) "
                                + "VALUES(?,1,?,?,'VISUAL',?,'OCR','FRAME',?,SHA2(?,256))",
                        videoId, 45_000 + i * 900, 45_900 + i * 900, "板书摘录 " + i, "ocr-" + i, "板书摘录 " + i);
            }
            db.update("UPDATE pf_public_video SET evidence_revision=5 WHERE id=?", videoId);
            assertTrue(reportService.listReports(videoId, actor).stream().allMatch(r -> "STALE".equals(r.get("status"))));
            assertEquals("STALE", loopService.listRuns(videoId, actor).getFirst().get("status"));
            assertThrows(ApiError.class, () -> reportService.revise(videoId, actor, reportId, "请复核"));
            Map<String, Object> current = reportService.generateReport(videoId, actor, "GENERAL", "缓存");
            assertEquals(5L, current.get("evidence_revision"));
            List<?> bound = (List<?>) current.get("evidence_bindings");
            assertTrue(bound.size() > 8 && bound.size() <= 11);
            assertEquals(bound.size(), ((Map<?, ?>) current.get("verification")).get("total_claim_count"));
            assertTrue(((Map<?, ?>) current.get("sections")).get("chapters").toString().contains("板书摘录 15"));
            assertEquals(5L, reportService.detail(videoId, actor, String.valueOf(current.get("report_id"))).get("evidence_revision"));

            // 5. Verify DanmuMicroBatchService stale version fencing + versioned Redis read-through cache
            db.update(
                    "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,"
                            + "duration_ms,source_version,status,rights_confirmed_at) "
                            + "VALUES(?,?,?,?,?,65536,60000,1,'PUBLISHED',NOW(3))",
                    staleVideoId, userAId, "public/" + staleVideoId + ".mp4", "S17 换版防脏写视频 " + suffix, "e".repeat(64));
            db.update("INSERT INTO pf_video_channel(video_id,channel_slug) VALUES(?,?)", staleVideoId, channelSlug);
            db.update("INSERT IGNORE INTO pf_video_stats(video_id,play_total,danmu_count,danmu_revision) VALUES(?,0,0,0)",
                    staleVideoId);

            DanmuMicroBatchService microBatch = new DanmuMicroBatchService(db, tx);
            String evtV1 = UUID.randomUUID().toString();
            microBatch.enqueue(staleVideoId, userBId, 1L, 5_000L, "旧版本弹幕必须被拦", evtV1, "#FFFFFF", "scroll");
            // Video advances to source_version=2 before micro-batch drains
            db.update("UPDATE pf_public_video SET source_version=2 WHERE id=?", staleVideoId);
            microBatch.flushPendingBatch(200);

            String staleStatus = db.queryForObject(
                    "SELECT status FROM pf_danmu_ingest WHERE video_id=? AND client_event_id=?",
                    String.class, staleVideoId, evtV1);
            assertEquals("STALE_DROPPED", staleStatus, "Micro-batch must drop stale version danmu");
            Integer staleInserted = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_video_danmu WHERE video_id=?", Integer.class, staleVideoId);
            assertEquals(0, staleInserted, "Stale danmu must never enter pf_video_danmu");

            // Active version micro-batch + versioned Redis read-through cache
            CommunityReadCache cache = new CommunityReadCache(redis, MAPPER, null);
            String evtLive = UUID.randomUUID().toString();
            microBatch.enqueue(videoId, userBId, 1L, 12_000L, "真栈缓存测试弹幕", evtLive, "#00AEEC", "scroll");
            microBatch.flushPendingBatch(200);

            long rev1 = db.queryForObject(
                    "SELECT danmu_revision FROM pf_video_stats WHERE video_id=?", Long.class, videoId);
            assertTrue(rev1 >= 1L);
            AtomicInteger dbLoads = new AtomicInteger(0);
            String winKeyRev1 = cache.danmuWindowKey(videoId, 1L, rev1, 0L, 0L, 50);
            Map<String, Object> firstRead = cache.getOrLoadMap("danmu-window", winKeyRev1, Duration.ofSeconds(30), () -> {
                dbLoads.incrementAndGet();
                return Map.of("revision", rev1, "count", 1);
            });
            Map<String, Object> secondRead = cache.getOrLoadMap("danmu-window", winKeyRev1, Duration.ofSeconds(30), () -> {
                dbLoads.incrementAndGet();
                return Map.of("revision", rev1, "count", 999);
            });
            assertEquals(1, dbLoads.get(), "Second read at same danmu_revision must hit real Redis 7.4 cache");
            assertEquals(firstRead.get("count"), secondRead.get("count"));

            // Enqueue another danmu -> danmu_revision advances -> cache key switches cleanly with zero stale reads
            microBatch.enqueue(videoId, userBId, 1L, 25_000L, "第二条弹幕触发版本切换", UUID.randomUUID().toString(),
                    "#FFFFFF", "scroll");
            microBatch.flushPendingBatch(200);
            long rev2 = db.queryForObject(
                    "SELECT danmu_revision FROM pf_video_stats WHERE video_id=?", Long.class, videoId);
            assertTrue(rev2 > rev1);
            String winKeyRev2 = cache.danmuWindowKey(videoId, 1L, rev2, 0L, 0L, 50);
            assertNotEquals(winKeyRev1, winKeyRev2);
            Map<String, Object> freshRead = cache.getOrLoadMap("danmu-window", winKeyRev2, Duration.ofSeconds(30), () -> {
                dbLoads.incrementAndGet();
                return Map.of("revision", rev2, "count", 2);
            });
            assertEquals(2, dbLoads.get(), "Version bump must bypass stale cache key cleanly");
            assertEquals(2, ((Number) freshRead.get("count")).intValue());

            // 6. Verify ChunkUploadService merge_lease_until takeover with monotonic fence_token on real MySQL + MinIO
            byte[] part0 = "RIFF0000WAVEfmt ".getBytes(StandardCharsets.UTF_8);
            byte[] part1 = "data0000abcdefgh".getBytes(StandardCharsets.UTF_8);
            String manifestSha = manifestOf(part0, part1);
            Probe probe = mock(Probe.class);
            when(probe.inspect(any(Path.class), any())).thenReturn(Map.of("kind", "WAV", "duration_seconds", 2.0));
            MediaService mediaService = new MediaService(
                    db, objectStore, probe, tx, new ProbeTempFiles(uploadTempDir.toString()));
            ChunkUploadService uploads = new ChunkUploadService(
                    db, tx, MAPPER, objectStore, mediaService, null, uploadTempDir,
                    ChunkUploadService.MAX_TOTAL_SIZE, true);
            Map<String, Object> session = uploads.initSession(
                    userAId, "s17-lease.wav", "audio/wav", part0.length + part1.length, part0.length, manifestSha);
            String uploadId = String.valueOf(session.get("upload_id"));
            uploads.uploadChunk(userAId, uploadId, 0, part0);
            uploads.uploadChunk(userAId, uploadId, 1, part1);
            // Duplicate retry with different bytes must be rejected outside lock
            assertThrows(ApiError.class, () -> uploads.uploadChunk(
                    userAId, uploadId, 0, "ZZZZ0000WAVEfmt ".getBytes(StandardCharsets.UTF_8)));

            // Simulate a crashed worker that claimed MERGING and whose merge_lease_until has expired
            db.update(
                    "UPDATE pf_upload_session SET status='MERGING', fence_token=fence_token+1, "
                            + "merge_lease_until=DATE_SUB(NOW(3), INTERVAL 5 MINUTE) WHERE upload_id=?",
                    uploadId);
            long staleFence = db.queryForObject(
                    "SELECT fence_token FROM pf_upload_session WHERE upload_id=?", Long.class, uploadId);
            Map<String, Object> takenOver = uploads.completeSession(userAId, uploadId, staleFence);
            assertEquals("COMPLETED", takenOver.get("status"), "Expired merge lease must allow fenced takeover");
            long finalFence = ((Number) takenOver.get("fence_token")).longValue();
            assertTrue(finalFence > staleFence, "Takeover must advance monotonic fence_token");
            String createdMediaId = String.valueOf(takenOver.get("media_id"));
            assertNotNull(createdMediaId);

            // 7. Verify DurableCallLedgerService orphaned RESULT_STAGED recovery on real MySQL
            DurableCallLedgerService ledger = new DurableCallLedgerService(db, tx);
            String scope = "s17-orphan-" + suffix;
            ledger.ensureBudget(userAId, scope, 10_000L);
            String callId = ledger.prepareCall(
                    userAId, scope, null, "att-s17-" + suffix, 1L, 500L, "f".repeat(64),
                    "companion-chat", "deepseek-chat");
            assertTrue(ledger.markDispatching(callId, "att-s17-" + suffix, 1L, Duration.ofMinutes(1)));
            assertTrue(ledger.stageResult(
                    callId, "att-s17-" + suffix, 1L, "REPORTED", 120L, 80L, 200L,
                    "deepseek-chat", 150, 420));
            // Backdate updated_at so orphan RESULT_STAGED reconciliation picks it up
            db.update("UPDATE pf_agent_call_ledger SET updated_at=DATE_SUB(NOW(3), INTERVAL 10 MINUTE) WHERE call_id=?",
                    callId);
            int reconciled = ledger.reconcileStalePreparedAndExpiredDispatches();
            assertTrue(reconciled >= 1, "Orphaned RESULT_STAGED call must be automatically settled");
            String finalCallState = db.queryForObject(
                    "SELECT state FROM pf_agent_call_ledger WHERE call_id=?", String.class, callId);
            assertEquals("COMMITTED", finalCallState);
            DurableCallLedgerService.Budget budget = ledger.budgetSnapshot(userAId, scope);
            assertEquals(0L, budget.reservedUnits(), "Settled orphan must release reserved units");
            assertEquals(200L, budget.usedUnits(), "Settled orphan must charge staged actual units");

            // Clean up created MinIO object
            String mediaObjKey = db.queryForObject(
                    "SELECT object_key FROM pf_media WHERE id=?", String.class, createdMediaId);
            if (mediaObjKey != null) {
                objectStore.delete(mediaObjKey);
            }
        } finally {
            db.update("DELETE FROM pf_video_analysis_run WHERE video_id IN (?,?)", videoId, staleVideoId);
            db.update("DELETE FROM pf_video_mode_report WHERE video_id IN (?,?)", videoId, staleVideoId);
            db.update("DELETE FROM pf_danmu_ingest WHERE video_id IN (?,?)", videoId, staleVideoId);
            db.update("DELETE FROM pf_video_danmu WHERE video_id IN (?,?)", videoId, staleVideoId);
            db.update("DELETE FROM pf_video_segment WHERE video_id IN (?,?)", videoId, staleVideoId);
            db.update("DELETE FROM pf_public_video WHERE id IN (?,?)", videoId, staleVideoId);
            db.update("DELETE FROM pf_upload_session WHERE owner_id IN (SELECT id FROM pf_user WHERE username IN (?,?))",
                    userAName, userBName);
            db.update("DELETE FROM pf_media WHERE owner_id IN (SELECT id FROM pf_user WHERE username IN (?,?))",
                    userAName, userBName);
            db.update("DELETE FROM pf_agent_call_ledger WHERE owner_id IN (SELECT id FROM pf_user WHERE username IN (?,?))",
                    userAName, userBName);
            db.update("DELETE FROM pf_budget_ledger WHERE owner_id IN (SELECT id FROM pf_user WHERE username IN (?,?))",
                    userAName, userBName);
            db.update("DELETE FROM pf_user WHERE username IN (?,?)", userAName, userBName);
            redisFactory.destroy();
            try (var walk = Files.walk(uploadTempDir)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                        // best-effort temp cleanup
                    }
                });
            } catch (Exception ignored) {
                // best-effort temp cleanup
            }
        }
    }

    private static String manifestOf(byte[]... parts) throws Exception {
        MessageDigest manifest = MessageDigest.getInstance("SHA-256");
        for (byte[] part : parts) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            manifest.update(md.digest(part));
        }
        return HexFormat.of().formatHex(manifest.digest());
    }
}
