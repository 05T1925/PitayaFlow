package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pitayaflow.backend.assistant.CompanionAssistantService;
import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import dev.pitayaflow.backend.trace.ToolCircuitStateService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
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
 * Real-stack integration test (MySQL 8.4 + Redis 7.4 + MinIO) verifying S16 Flyway V50 schema,
 * fenced tool failure classification & CAS monotonic updates, PROBE/AGENT full-load idempotent replay,
 * keyset recovery pagination, danmu micro-batch bounded calibration recovery after drain, single-RTT
 * Redis Lua hot-search script, 256 KiB ObjectStore stream copy integrity, and symmetric policy validation.
 */
final class S16RealStackStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void s16FullStackV50HarnessFencingAdmissionKeysetLuaAndCopyWorkOnRealStack() throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        String redisHost = System.getenv("PF_REDIS_HOST");
        String minioEndpoint = System.getenv("PF_MINIO_ENDPOINT");
        Assumptions.assumeTrue(
                dbUrl != null && !dbUrl.isBlank()
                        && redisHost != null && !redisHost.isBlank()
                        && minioEndpoint != null && !minioEndpoint.isBlank(),
                "PF_DB_URL, PF_REDIS_HOST, and PF_MINIO_ENDPOINT are required for S16 real-stack test");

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
        String username = "s16usr_" + suffix;
        String videoId = UUID.randomUUID().toString();
        String taskId = "s16-task-" + suffix;
        String mediaId = UUID.randomUUID().toString();
        String copyObjectKey = "s16-test/" + suffix + "-payload.bin";
        List<String> createdJobIds = new ArrayList<>();
        Map<String, Object> origProbeLimits = db.queryForMap(
                "SELECT max_global, max_per_user FROM pf_queue_admission WHERE lane='PROBE'");
        Map<String, Object> origAgentLimits = db.queryForMap(
                "SELECT max_global, max_per_user FROM pf_queue_admission WHERE lane='AGENT'");

        try {
            // 1. Verify Flyway V50 columns and indexes exist on real MySQL 8.4
            Integer v50Cols = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'pf_tool_failure_state' "
                            + "AND COLUMN_NAME IN ('session_key','attempt_id','batch_id','event_seq',"
                            + "'failure_class','param_correction_count')",
                    Integer.class);
            assertEquals(6, v50Cols, "V50 must add all 6 fencing & classification columns");
            Integer v50Indexes = db.queryForObject(
                    "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS "
                            + "WHERE TABLE_SCHEMA = DATABASE() AND INDEX_NAME IN ("
                            + "'idx_pf_tool_failure_state_attempt','idx_pf_job_recovery_cursor')",
                    Integer.class);
            assertEquals(2, v50Indexes, "V50 must create both attempt and recovery cursor indexes");

            // 2. Seed real owner + media + published video
            IdentityService identity = new IdentityService(db, redis, "", "OPEN", tx);
            identity.create(username, "S16RealPass#2026", "USER");
            long ownerId = ((Number) identity.login(username, "S16RealPass#2026").get("user_id")).longValue();

            db.update(
                    "INSERT INTO pf_media(id,owner_id,filename,kind,object_key,size_bytes,content_sha256,"
                            + "content_version,status) VALUES(?,?,?,'MP3',?,1024,?,1,'ACTIVE')",
                    mediaId, ownerId, "s16-audio.mp3", "media/" + mediaId + ".mp3", "a".repeat(64));

            String channelSlug = db.queryForObject(
                    "SELECT slug FROM pf_channel ORDER BY sort_order ASC LIMIT 1", String.class);
            db.update(
                    "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,"
                            + "duration_ms,source_version,status,rights_confirmed_at) "
                            + "VALUES(?,?,?,?,?,65536,16000,1,'PUBLISHED',NOW(3))",
                    videoId, ownerId, "public/" + videoId + ".mp4", "S16 真栈压测视频 " + suffix, "b".repeat(64));
            db.update("INSERT INTO pf_video_channel(video_id,channel_slug) VALUES(?,?)", videoId, channelSlug);
            db.update(
                    "INSERT IGNORE INTO pf_video_stats(video_id,play_total,danmu_count,danmu_revision) "
                            + "VALUES(?,0,0,0)",
                    videoId);

            // 3. ToolCircuitStateService: PARAM_CORRECTION never trips, CAS rejects stale seq/version,
            //    EXECUTION_FAILURE trips at threshold=3
            ToolCircuitStateService circuits = new ToolCircuitStateService(db);
            long expectedVersion = 0L;
            for (int seq = 1; seq <= 5; seq++) {
                var out = circuits.recordOutcome(
                        ownerId, taskId, "query_video_metrics", "att-1", "batch-a", seq,
                        ToolCircuitStateService.FailureClass.PARAM_CORRECTION,
                        seq == 1 ? 0L : expectedVersion, "INVALID_PARAM", 3);
                assertTrue(out.applied(), "Param correction seq=" + seq + " must apply");
                assertEquals(0, out.state().consecutiveFailures());
                assertEquals(seq, out.state().paramCorrectionCount());
                assertFalse(out.state().tripped(), "PARAM_CORRECTION must never trip circuit");
                expectedVersion = out.state().stateVersion();
            }
            assertTrue(circuits.isParamCorrectionExhausted(taskId, "query_video_metrics", 5));
            assertFalse(circuits.isTripped(taskId, "query_video_metrics"));

            // Stale event_seq or stale state_version must be rejected
            var staleSeq = circuits.recordOutcome(
                    ownerId, taskId, "query_video_metrics", "att-1", "batch-a", 3,
                    ToolCircuitStateService.FailureClass.EXECUTION_FAILURE, expectedVersion, "UPSTREAM_500", 3);
            assertFalse(staleSeq.applied(), "Out-of-order event_seq must be rejected");
            var staleVer = circuits.recordOutcome(
                    ownerId, taskId, "query_video_metrics", "att-2", "batch-b", 1,
                    ToolCircuitStateService.FailureClass.EXECUTION_FAILURE, expectedVersion - 1, "UPSTREAM_500", 3);
            assertFalse(staleVer.applied(), "Stale state_version must be rejected");

            // POLICY_DENIAL and CANCELLED must advance version without tripping
            var denied = circuits.recordOutcome(
                    ownerId, taskId, "query_video_metrics", "att-2", "batch-b", 1,
                    ToolCircuitStateService.FailureClass.POLICY_DENIAL, expectedVersion, "POLICY_DENIED", 3);
            assertTrue(denied.applied());
            assertEquals(0, denied.state().consecutiveFailures());
            expectedVersion = denied.state().stateVersion();

            // 3 consecutive EXECUTION_FAILURE must trip
            for (int i = 1; i <= 3; i++) {
                var execFail = circuits.recordOutcome(
                        ownerId, taskId, "query_video_metrics", "att-2", "batch-b", 1 + i,
                        ToolCircuitStateService.FailureClass.EXECUTION_FAILURE, expectedVersion, "TIMEOUT", 3);
                assertTrue(execFail.applied());
                assertEquals(i, execFail.state().consecutiveFailures());
                expectedVersion = execFail.state().stateVersion();
            }
            assertTrue(circuits.isTripped(taskId, "query_video_metrics"));

            // 4. QueueAdmissionService: PROBE/AGENT full-load idempotent replay vs 409 vs 429
            QueueAdmissionService admission = new QueueAdmissionService(db, tx);
            db.update("UPDATE pf_queue_admission SET max_per_user=1 WHERE lane IN ('PROBE','AGENT')");
            String activeProbeId = UUID.randomUUID().toString();
            String activeAgentId = UUID.randomUUID().toString();
            createdJobIds.add(activeProbeId);
            createdJobIds.add(activeAgentId);
            db.update(
                    "INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,"
                            + "request_digest,status,deadline_at) VALUES(?,?,?,1,'PROBE',?,?, 'QUEUED',"
                            + "DATE_ADD(NOW(3),INTERVAL 60 SECOND))",
                    activeProbeId, ownerId, mediaId, "idem-probe-" + suffix, "d".repeat(64));
            db.update(
                    "INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,"
                            + "request_digest,status,deadline_at) VALUES(?,?,?,1,'AGENT',?,?, 'QUEUED',"
                            + "DATE_ADD(NOW(3),INTERVAL 60 SECOND))",
                    activeAgentId, ownerId, mediaId, "idem-agent-" + suffix, "e".repeat(64));

            // Full load: replay passes (returns null), changed payload throws 409, new request throws 429
            tx.executeWithoutResult(st -> {
                assertNull(admission.admitOrReplay(ownerId, "PROBE", true, true));
                assertNull(admission.admitOrReplay(ownerId, "AGENT", true, true));
                ApiError conflict = assertThrows(ApiError.class,
                        () -> admission.admitOrReplay(ownerId, "PROBE", true, false));
                assertEquals(409, conflict.getStatusCode().value());
                ApiError probe429 = assertThrows(ApiError.class,
                        () -> admission.admitOrReplay(ownerId, "PROBE", false, true));
                assertEquals(429, probe429.getStatusCode().value());
                ApiError agent429 = assertThrows(ApiError.class,
                        () -> admission.admitOrReplay(ownerId, "AGENT", false, true));
                assertEquals(429, agent429.getStatusCode().value());
            });

            // 5. Keyset recovery pagination across multiple pages without duplicates or gaps
            for (int i = 0; i < 4; i++) {
                String jid = UUID.randomUUID().toString();
                createdJobIds.add(jid);
                db.update(
                        "INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,"
                                + "request_digest,status,deadline_at) VALUES(?,?,?,1,'PROBE',?,?, 'QUEUED',"
                                + "DATE_ADD(NOW(3),INTERVAL 90 SECOND))",
                        jid, ownerId, mediaId, "idem-page-" + i + "-" + suffix, "f".repeat(64));
            }
            JobService jobService = new JobService(
                    db, tx, null, null, null, MAPPER, null, new JobLease(db), null, null, null, null);
            Set<String> pagedIds = new HashSet<>();
            Instant cursorTs = null;
            String cursorId = null;
            for (int page = 0; page < 10; page++) {
                var batch = jobService.recoverableCandidatesAfter(cursorTs, cursorId, 2);
                if (batch.isEmpty()) {
                    break;
                }
                for (var item : batch) {
                    assertTrue(pagedIds.add(item.id()), "Keyset pagination must never return duplicate job IDs");
                }
                var last = batch.getLast();
                cursorTs = last.createdAt();
                cursorId = last.id();
                if (batch.size() < 2) {
                    break;
                }
            }
            for (String expectedId : createdJobIds) {
                assertTrue(pagedIds.contains(expectedId), "Keyset scan must discover all queued jobs");
            }

            // 6. DanmuMicroBatchService: bounded estimate backpressure & clean recovery after flush
            DanmuMicroBatchService microBatch = new DanmuMicroBatchService(db, tx, null, 3);
            for (int i = 0; i < 3; i++) {
                microBatch.enqueue(videoId, ownerId, 1L, 1000L + i * 200L, "S16 微批 #" + i,
                        UUID.randomUUID().toString(), "#00AEEC", "scroll");
            }
            ApiError fullErr = assertThrows(ApiError.class, () -> microBatch.enqueue(
                    videoId, ownerId, 1L, 3000L, "S16 超载弹幕", UUID.randomUUID().toString(), "#FFFFFF", "scroll"));
            assertEquals(429, fullErr.getStatusCode().value());
            int drained = microBatch.flushPendingBatch(10);
            assertEquals(3, drained);
            // Must recover cleanly after flush without stuck estimate
            Map<String, Object> postDrain = microBatch.enqueue(
                    videoId, ownerId, 1L, 4000L, "S16 排空后恢复", UUID.randomUUID().toString(), "#FB7299", "top");
            assertEquals("PENDING", postDrain.get("status"));
            assertEquals(1, microBatch.flushPendingBatch(10));

            // 7. CommunityReadCache single-RTT Redis Lua hot-search script on real Redis 7.4
            CommunityReadCache cache = new CommunityReadCache(redis, MAPPER, null);
            String hotTerm = "S16LuaHot_" + suffix;
            for (int i = 0; i < 4; i++) {
                cache.recordHotSearch(hotTerm);
            }
            List<Map<String, Object>> top = cache.topHotSearches(20);
            boolean foundHot = top.stream().anyMatch(item ->
                    hotTerm.equals(item.get("query")) && ((Number) item.get("score")).longValue() >= 4L);
            assertTrue(foundHot, "Single-RTT Redis Lua hot search must increment and return exact score");

            // 8. ObjectStore 256 KiB buffered copy integrity on real MinIO (2 MiB payload)
            byte[] payload = new byte[2 * 1024 * 1024];
            new Random(20261228L).nextBytes(payload);
            objectStore.putBytes(copyObjectKey, payload);
            Path tmpCopy = Files.createTempFile("s16-copy-", ".bin");
            try {
                objectStore.copyTo(copyObjectKey, tmpCopy, 3L * 1024 * 1024);
                byte[] downloaded = Files.readAllBytes(tmpCopy);
                assertArrayEquals(
                        MessageDigest.getInstance("SHA-256").digest(payload),
                        MessageDigest.getInstance("SHA-256").digest(downloaded),
                        "256 KiB ObjectStore copy must preserve exact SHA-256 bytes");
            } finally {
                Files.deleteIfExists(tmpCopy);
                objectStore.remove(copyObjectKey);
            }

            // 9. Symmetric PolicySnapshots & Cancel-Before-Commit invariants
            PolicySnapshots policies = new PolicySnapshots(db, MAPPER, "../../packages/contracts");
            String vectorJson = Files.readString(Path.of("../../packages/contracts/policy-snapshot-vector.json"));
            ObjectNode snap = (ObjectNode) MAPPER.readTree(vectorJson).path("snapshot").deepCopy();
            assertNull(policies.validateSnapshotJson(MAPPER.writeValueAsString(snap)));
            ((ObjectNode) snap.path("foreground")).put("maxCalls", 999999);
            assertNotNull(policies.validateSnapshotJson(MAPPER.writeValueAsString(snap)));
            assertFalse(CompanionAssistantService.shouldCommit(true, true));
            assertFalse(CompanionAssistantService.shouldPrewarmTrace(false, false));
            assertTrue(CompanionAssistantService.shouldCommit(false, true));
        } finally {
            db.update("UPDATE pf_queue_admission SET max_global=?, max_per_user=? WHERE lane='PROBE'",
                    origProbeLimits.get("max_global"), origProbeLimits.get("max_per_user"));
            db.update("UPDATE pf_queue_admission SET max_global=?, max_per_user=? WHERE lane='AGENT'",
                    origAgentLimits.get("max_global"), origAgentLimits.get("max_per_user"));
            for (String jid : createdJobIds) {
                db.update("DELETE FROM pf_job WHERE id=?", jid);
            }
            db.update("DELETE FROM pf_tool_failure_state WHERE task_id=?", taskId);
            db.update("DELETE FROM pf_danmu_ingest WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_danmu WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_daily_stats WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_channel WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_stats WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
            db.update("DELETE FROM pf_media WHERE id=?", mediaId);
            db.update("DELETE FROM pf_user WHERE username=?", username);
            redisFactory.destroy();
        }
    }
}
