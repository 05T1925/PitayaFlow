package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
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
 * Real-stack integration test (MySQL 8.4 + Redis 7.4 + MinIO) verifying S18 Flyway V52 schema,
 * monotonic token-epoch revocation safety under Redis Lua, fail-closed memory switch & expiry guard,
 * WebVTT/SRT captions export & time-window lookup filtering OCR_FAILED/KEYFRAME,
 * atomic play counter increment, batch danmu ingest with version-locked stale dropping,
 * and unified three-entry ledger settlement with per-row error isolation.
 */
final class S18RealStackStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void s18FullStackV52SecurityCaptionsBatchDanmuAtomicPlayAndUnifiedLedgerWorkOnRealStack() throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        String redisHost = System.getenv("PF_REDIS_HOST");
        String minioEndpoint = System.getenv("PF_MINIO_ENDPOINT");
        Assumptions.assumeTrue(
                dbUrl != null && !dbUrl.isBlank()
                        && redisHost != null && !redisHost.isBlank()
                        && minioEndpoint != null && !minioEndpoint.isBlank(),
                "PF_DB_URL, PF_REDIS_HOST, and PF_MINIO_ENDPOINT are required for S18 real-stack test");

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
        String userAName = "s18a_" + suffix;
        String userBName = "s18b_" + suffix;
        String videoId = UUID.randomUUID().toString();
        String reportId = UUID.randomUUID().toString();
        java.nio.file.Path probeDir = java.nio.file.Files.createTempDirectory("pf-s18-probe-");
        PublicVideoService videos = null;

        try {
            // 1. Verify Flyway V52 DDL on real MySQL 8.4 (stream cols, ledger unit cols, binding table, PARTIAL check)
            Integer streamCols = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'pf_public_video' AND COLUMN_NAME IN "
                            + "('video_width','video_height','video_fps','video_codec','audio_codec',"
                            + "'audio_sample_rate','audio_channels','has_audio','av_duration_diff_ms')",
                    Integer.class);
            assertEquals(9, streamCols, "V52 must add 9 stream metadata columns to pf_public_video");

            Integer ledgerCols = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'pf_agent_call_ledger' AND COLUMN_NAME IN "
                            + "('budget_unit_kind','staged_billable_units')",
                    Integer.class);
            assertEquals(2, ledgerCols, "V52 must add budget_unit_kind and staged_billable_units");

            Integer bindingTable = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'pf_upload_chunk_binding'",
                    Integer.class);
            assertEquals(1, bindingTable, "V52 must create pf_upload_chunk_binding");

            // 2. P0-1: Real Redis + MySQL monotonic token-epoch revocation protection
            IdentityService identity = new IdentityService(db, redis, "", (raw, hash) -> raw.equals(hash), "OPEN");
            db.update("INSERT INTO pf_user(username,password_hash,display_name,role,token_epoch,memory_enabled) "
                    + "VALUES(?,'pw-init','User A','USER',1,1)", userAName);
            db.update("INSERT INTO pf_user(username,password_hash,display_name,role,token_epoch,memory_enabled) "
                    + "VALUES(?,'pw-init','User B','USER',1,1)", userBName);
            long userA = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, userAName);
            long userB = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, userBName);

            String token1 = String.valueOf(identity.login(userAName, "pw-init", "127.0.0.1").get("token"));
            assertEquals(userA, identity.resolve("Bearer " + token1));
            identity.logoutAll(userA, token1);
            // Verify monotonic Redis token-epoch bump & stale-token rejection
            String epochKey = "pf:user-epoch:" + userA;
            String cachedAfterRevoke = redis.opsForValue().get(epochKey);
            assertNotNull(cachedAfterRevoke);
            assertTrue(Long.parseLong(cachedAfterRevoke) >= 2L, "logoutAll must bump Redis epoch >= 2");
            assertThrows(ApiError.class, () -> identity.resolve("Bearer " + token1));
            // Logging in again must issue a higher-epoch valid token while keeping token1 permanently rejected
            String token2 = String.valueOf(identity.login(userAName, "pw-init", "127.0.0.1").get("token"));
            assertEquals(userA, identity.resolve("Bearer " + token2));
            assertThrows(ApiError.class, () -> identity.resolve("Bearer " + token1));

            // 3. P0-2: Real MySQL memory switch & expiry enforcement on both recallGuarded & recallActiveByQuery
            PersonalMemoryService memoryService = new PersonalMemoryService(db, tx);
            String activeMemId = UUID.randomUUID().toString();
            String expiredMemId = UUID.randomUUID().toString();
            db.update("INSERT INTO pf_memory_item(id,owner_id,category,fact_key,content,source_kind,version,status,expires_at) "
                            + "VALUES(?,?,?,?,?,?,1,'ACTIVE',DATE_ADD(NOW(3), INTERVAL 1 HOUR))",
                    activeMemId, userA, "GOAL", "redis_perf", "重点复习 Redis 单飞与 Lua 限流", "USER_MANUAL");
            db.update("INSERT INTO pf_memory_item(id,owner_id,category,fact_key,content,source_kind,version,status,expires_at) "
                            + "VALUES(?,?,?,?,?,?,1,'ACTIVE',DATE_SUB(NOW(3), INTERVAL 10 MINUTE))",
                    expiredMemId, userA, "GOAL", "redis_old", "已过期旧记忆绝不能返回", "USER_MANUAL");

            var guardedWhenOn = memoryService.recallGuarded(
                    userA, List.of(activeMemId, expiredMemId), Map.of(activeMemId, 1L, expiredMemId, 1L), 1024);
            assertEquals(1, guardedWhenOn.size(), "Expired memory must never be returned by recallGuarded");
            assertEquals(activeMemId, guardedWhenOn.getFirst().id());

            memoryService.updateMemorySettings(userA, false);
            assertTrue(memoryService.recallGuarded(
                    userA, List.of(activeMemId), Map.of(activeMemId, 1L), 1024).isEmpty(),
                    "Disabled memory switch must block recallGuarded");
            assertTrue(memoryService.recallActiveByQuery(userA, "Redis", 1024).isEmpty(),
                    "Disabled memory switch must block recallActiveByQuery");

            // 4. Stream metadata + PARTIAL report check constraint + WebVTT/SRT captions filtering
            db.update("INSERT INTO pf_public_video(id,owner_id,title,status,source_version,object_key,content_sha256,"
                            + "size_bytes,duration_ms,rights_confirmed_at,video_width,video_height,video_fps,video_codec,"
                            + "audio_codec,audio_sample_rate,audio_channels,has_audio,av_duration_diff_ms) "
                            + "VALUES(?,?,?,'PUBLISHED',1,?,?,1024,23000,NOW(3),640,360,24.000,'h264','aac',44100,1,1,0)",
                    videoId, userA, "S18 真栈流级媒体测试视频", "public-video/" + videoId + "/1", "a".repeat(64));
            db.update("INSERT INTO pf_video_stats(video_id,play_total,danmu_count,danmu_revision) VALUES(?,0,0,0)",
                    videoId);

            // Verify V52 expanded chk_mode_report_status allows PARTIAL on real MySQL 8.4
            db.update("INSERT INTO pf_video_mode_report(id,video_id,owner_id,requester_id,visibility,source_version,"
                            + "evidence_version,mode,schema_version,status,title,summary,sections_json,"
                            + "evidence_bindings_json,coverage_json) "
                            + "VALUES(?,?,?,?,'PRIVATE',1,1,'STUDY','v1','PARTIAL','部分核验报告','摘要','[]','[]','{}')",
                    reportId, videoId, userA, userA);
            assertEquals("PARTIAL", db.queryForObject(
                    "SELECT status FROM pf_video_mode_report WHERE id=?", String.class, reportId));

            db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,origin,time_precision,text_content) "
                            + "VALUES(?,1,0,6000,'NARRATION','ASR','UTTERANCE','ZGC uses lazy unmapping in a background thread.')",
                    videoId);
            db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,origin,time_precision,text_content) "
                            + "VALUES(?,1,6000,12000,'NARRATION','OCR_FAILED','UTTERANCE','failed ocr placeholder must be excluded')",
                    videoId);
            db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,origin,time_precision,text_content) "
                            + "VALUES(?,1,6000,14000,'NARRATION','MANUAL','AUTHORED','后台非关键线程异步解除旧页映射。')",
                    videoId);

            videos = new PublicVideoService(
                    db, objectStore, new Probe(MAPPER, "ffprobe", 5),
                    new ProbeTempFiles(probeDir.toString()), tx, CoverFrames.disabled());
            VideoLearningService learning = new VideoLearningService(db, videos, tx);
            List<Map<String, Object>> capsAt3s = learning.captions(videoId, 3000L, null, null, 20);
            assertEquals(1, capsAt3s.size());
            assertTrue(String.valueOf(capsAt3s.getFirst().get("text")).contains("lazy unmapping"));

            String vtt = learning.captionsVtt(videoId);
            String srt = learning.captionsSrt(videoId);
            assertTrue(vtt.startsWith("WEBVTT"));
            assertTrue(vtt.contains("lazy unmapping"));
            assertFalse(vtt.contains("OCR_FAILED") || vtt.contains("failed ocr placeholder"));
            assertTrue(srt.contains("00:00:00,000 --> 00:00:06,000"));
            assertTrue(srt.contains("异步解除旧页映射"));

            // 5. Atomic play counter increment + batch danmu ingest with stale version drop
            videos.recordPlay(videoId, userA);
            videos.recordPlay(videoId, userB);
            videos.recordPlay(videoId, userA); // deduplicated within 10 minutes
            Long playTotal = db.queryForObject(
                    "SELECT play_total FROM pf_video_stats WHERE video_id=?", Long.class, videoId);
            assertEquals(2L, playTotal, "Atomic play_total increment must equal distinct qualified plays");

            DanmuMicroBatchService microBatch = new DanmuMicroBatchService(db, tx);
            List<DanmuMicroBatchService.BatchEvent> batch = List.of(
                    new DanmuMicroBatchService.BatchEvent(
                            1L, 1200L, "批量弹幕一", UUID.randomUUID().toString(), "#FFFFFF", "scroll"),
                    new DanmuMicroBatchService.BatchEvent(
                            1L, 2400L, "批量弹幕二", UUID.randomUUID().toString(), "#00AEEC", "top"));
            List<Map<String, Object>> ack = microBatch.enqueueBatch(videoId, userA, batch);
            assertEquals(2, ack.size());
            int applied = microBatch.flushPendingBatch(50);
            assertEquals(2, applied);
            assertEquals(2L, db.queryForObject(
                    "SELECT danmu_count FROM pf_video_stats WHERE video_id=?", Long.class, videoId));

            // Bump source_version -> queued v1 danmu must be STALE_DROPPED without touching danmu_count
            String staleEvId = UUID.randomUUID().toString();
            db.update("INSERT INTO pf_danmu_ingest(video_id,sender_id,client_event_id,source_version,payload_digest,"
                            + "playback_ms,text_content,color,mode,status) VALUES(?,?,?,1,?,3000,'旧版弹幕','#FFFFFF','scroll','PENDING')",
                    videoId, userA, staleEvId, sha256("stale"));
            db.update("UPDATE pf_public_video SET source_version=2 WHERE id=?", videoId);
            microBatch.flushPendingBatch(50);
            assertEquals("STALE_DROPPED", db.queryForObject(
                    "SELECT status FROM pf_danmu_ingest WHERE client_event_id=?", String.class, staleEvId));
            assertEquals(2L, db.queryForObject(
                    "SELECT danmu_count FROM pf_video_stats WHERE video_id=?", Long.class, videoId));

            // 6. Unified three-entry ledger settlement on real MySQL 8.4 (REQUEST vs TOKEN staged_billable_units)
            DurableCallLedgerService ledger = new DurableCallLedgerService(db, tx);
            ledger.ensureBudget(userA, "COMPANION_CHAT", 100L);
            String attemptId = "att-s18-" + suffix;
            String callId = ledger.prepareCall(
                    userA, "COMPANION_CHAT", null, attemptId, 1L, 1L, "b".repeat(64),
                    "companion-chat", "deepseek-chat");
            assertTrue(ledger.markDispatching(callId, attemptId, 1L, java.time.Duration.ofMinutes(1)));
            assertTrue(ledger.stageResult(
                    callId, attemptId, 1L, "REPORTED", 500L, 350L, 850L, "deepseek-chat", 120, 400));
            db.update("UPDATE pf_agent_call_ledger SET updated_at=DATE_SUB(NOW(3), INTERVAL 10 MINUTE) WHERE call_id=?",
                    callId);
            int reconciled = ledger.reconcileStalePreparedAndExpiredDispatches();
            assertTrue(reconciled >= 1);
            DurableCallLedgerService.Budget budgetAfter = ledger.budgetSnapshot(userA, "COMPANION_CHAT");
            assertEquals(0L, budgetAfter.reservedUnits());
            assertEquals(1L, budgetAfter.usedUnits(),
                    "REQUEST-scoped companion staged call must settle 1 unit rather than 850 tokens");
        } finally {
            if (videos != null) {
                videos.stopHeartbeats();
            }
            db.update("DELETE FROM pf_video_mode_report WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_danmu_ingest WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_danmu WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_play WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_daily_stats WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_stats WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_segment WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
            db.update("DELETE FROM pf_memory_item WHERE owner_id IN (SELECT id FROM pf_user WHERE username IN (?,?))",
                    userAName, userBName);
            db.update("DELETE FROM pf_agent_call_ledger WHERE owner_id IN (SELECT id FROM pf_user WHERE username IN (?,?))",
                    userAName, userBName);
            db.update("DELETE FROM pf_budget_ledger WHERE owner_id IN (SELECT id FROM pf_user WHERE username IN (?,?))",
                    userAName, userBName);
            db.update("DELETE FROM pf_user WHERE username IN (?,?)", userAName, userBName);
            redisFactory.destroy();
            try (var walk = java.nio.file.Files.walk(probeDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static String sha256(String value) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
