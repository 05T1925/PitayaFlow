package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.assistant.CompanionAssistantService;
import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import dev.pitayaflow.backend.trace.TraceStudioService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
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
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real-stack integration test (MySQL 8.4 + Redis 7.4 + MinIO) verifying S12 Flyway V46 schema,
 * persistent owner-isolated multi-session Companion Assistant CRUD, SQL danmaku metrics & follow-up reuse,
 * 8-field zero-raw-text inline trace recording to MinIO + TraceStudioService DAG/bytes readback,
 * and followingFeed / myFollowing / watch-history single-delete & clear endpoints.
 */
final class S12RealStackStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void s12CompanionSessionsTraceSpansAndSocialHistoryWorkOnRealMySqlRedisMinio() throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        String redisHost = System.getenv("PF_REDIS_HOST");
        String minioEndpoint = System.getenv("PF_MINIO_ENDPOINT");
        Assumptions.assumeTrue(
                dbUrl != null && !dbUrl.isBlank()
                        && redisHost != null && !redisHost.isBlank()
                        && minioEndpoint != null && !minioEndpoint.isBlank(),
                "PF_DB_URL, PF_REDIS_HOST, and PF_MINIO_ENDPOINT are required for S12 real-stack test");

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
        String creatorUser = "s12up_" + suffix;
        String viewerUser = "s12vw_" + suffix;
        String videoId = UUID.randomUUID().toString();
        String videoId2 = UUID.randomUUID().toString();
        String sessionId = null;
        String attemptId = null;

        try {
            // 1. Verify Flyway V46 tables & nullable pf_attempt_trace.job_id exist on real MySQL 8.4
            Integer v46Tables = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME IN ('pf_companion_session', 'pf_companion_message')",
                    Integer.class);
            assertEquals(2, v46Tables, "Flyway V46 companion tables must exist");
            String jobIdNullable = db.queryForObject(
                    "SELECT IS_NULLABLE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'pf_attempt_trace' AND COLUMN_NAME = 'job_id'",
                    String.class);
            assertEquals("YES", jobIdNullable, "pf_attempt_trace.job_id must be nullable after V46");

            // 2. Create two users (UP creator + viewer) and two published videos with real danmaku rows
            IdentityService identity = new IdentityService(db, redis, "", "OPEN", tx);
            identity.create(creatorUser, "S12RealPass#2026", "USER");
            identity.create(viewerUser, "S12RealPass#2026", "USER");
            long upId = ((Number) identity.login(creatorUser, "S12RealPass#2026").get("user_id")).longValue();
            long viewerId = ((Number) identity.login(viewerUser, "S12RealPass#2026").get("user_id")).longValue();

            String channelSlug = db.queryForObject("SELECT slug FROM pf_channel ORDER BY sort_order ASC LIMIT 1", String.class);
            db.update(
                    "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,"
                            + "source_version,status,rights_confirmed_at) "
                            + "VALUES(?,?,?,?,?,4096,600000,1,'PUBLISHED',NOW(3))",
                    videoId, upId, "public-video/" + videoId + "/v1.mp4",
                    "S12 分布式共识与日志复制实战 " + suffix, "a".repeat(64));
            db.update(
                    "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,"
                            + "source_version,status,rights_confirmed_at) "
                            + "VALUES(?,?,?,?,?,4096,540000,1,'PUBLISHED',NOW(3))",
                    videoId2, upId, "public-video/" + videoId2 + "/v1.mp4",
                    "S12 缓存单飞与限流压测 " + suffix, "b".repeat(64));
            db.update("INSERT INTO pf_video_channel(video_id,channel_slug) VALUES(?,?),(?,?)",
                    videoId, channelSlug, videoId2, channelSlug);
            db.update("INSERT INTO pf_video_stats(video_id,play_total,danmu_count,danmu_revision) VALUES(?,320,3,1),(?,150,0,1)",
                    videoId, videoId2);

            for (int i = 0; i < 3; i++) {
                db.update(
                        "INSERT INTO pf_video_danmu (video_id, source_version, sender_id, playback_ms, text_content) "
                                + "VALUES (?, 1, ?, ?, ?)",
                        videoId, viewerId, 45_000L + i * 2_000L, "高能弹幕讨论 Pre-Vote 边界 #" + i);
            }

            // 3. Companion Assistant: persistent session + real SQL DANMU_METRICS + MinIO 8-field spans + Trace Studio readback
            AttemptTraceService attemptTraces = new AttemptTraceService(db, objectStore, MAPPER);
            TraceStudioService traceStudio = new TraceStudioService(db, MAPPER, attemptTraces);
            PersonalMemoryService memoryService = new PersonalMemoryService(db, tx);
            CompanionAssistantService assistant = new CompanionAssistantService(
                    MAPPER, db, null, memoryService, null, null, null, null,
                    traceStudio, attemptTraces, "", "", "deepseek-flash", 8_000L);

            try {
                String sensitivePrompt = "这个视频弹幕有多少条，哪一段讨论最多？secret_sentinel_" + suffix;
                Map<String, Object> turn1 = assistant.chat(
                        viewerId,
                        new CompanionAssistantService.ChatRequest(sensitivePrompt, videoId, 1L, null, 45_000L, List.of(), null, true));
                assertEquals("DANMU_METRICS", turn1.get("intent"));
                sessionId = String.valueOf(turn1.get("session_id"));
                attemptId = String.valueOf(turn1.get("attempt_id"));
                assertNotNull(sessionId);
                assertNotNull(attemptId);
                Map<String, Object> danmuMetrics = (Map<String, Object>) turn1.get("danmu_metrics");
                assertNotNull(danmuMetrics);
                assertEquals("AUDIENCE_OPINION_NOT_FACT", danmuMetrics.get("evidence_tier"));
                assertEquals(3L, ((Number) danmuMetrics.get("total_danmu")).longValue());
                assertEquals(3L, ((Number) danmuMetrics.get("peak_window_count")).longValue());

                // Verify second turn reuses prior verified turn cleanly on the same persisted session
                Map<String, Object> turn2 = assistant.chat(
                        viewerId,
                        new CompanionAssistantService.ChatRequest("刚才查的弹幕一共几条？", videoId, 1L, null, 45_000L, List.of(), sessionId, true));
                assertEquals("FOLLOWUP_REUSE", turn2.get("intent"));
                assertEquals(Boolean.TRUE, turn2.get("followup_reused"));
                assertEquals(sessionId, turn2.get("session_id"));

                // A reply that depended on private memory cannot be replayed as verified course evidence.
                db.update("UPDATE pf_companion_message SET memory_refs_json='[{}]',content='prior-private-sentinel' "
                        + "WHERE session_id=? AND turn_seq=4", sessionId);
                Map<String, Object> privateTurn = assistant.chat(viewerId, new CompanionAssistantService.ChatRequest(
                        "刚才查的弹幕一共几条？", videoId, 1L, null, 0L, List.of(), sessionId, false));
                Map<String, Object> meta = (Map<String, Object>) privateTurn.get("meta");
                assertEquals("PRIOR_EVIDENCE_UNAVAILABLE", meta.get("followup_reuse_rejected_reason"));
                assertEquals("NONE", meta.get("history_selection_mode"));
                assertEquals(false, privateTurn.get("followup_reused"));
                assertFalse(privateTurn.toString().contains("prior-private-sentinel"));

                Map<String, Object> changedSource = assistant.chat(viewerId, new CompanionAssistantService.ChatRequest(
                        "刚才查到多少条？", videoId2, 1L, null, 0L,
                        List.of(Map.of("role", "assistant", "content", "不可复用的甲视频统计")), sessionId, true));
                assertEquals("CLARIFICATION_REQUIRED", changedSource.get("intent"));
                assertEquals(false, changedSource.get("followup_reused"));
                assertFalse(changedSource.toString().contains("甲视频统计"));

            } finally {
                // Join asynchronous trace writes before inspecting MinIO or deleting their owner.
                assistant.shutdown();
            }
            // Verify session list, getSession (4 persisted messages), and cross-user 404 isolation
            Map<String, Object> listed = assistant.listSessions(viewerId, null, null);
            assertTrue(((Number) listed.get("count")).intValue() >= 1);
            Map<String, Object> loaded = assistant.getSession(viewerId, sessionId);
            assertEquals(4, ((List<?>) loaded.get("messages")).size());

            final String targetSession = sessionId;
            ApiError foreignRead = assertThrows(ApiError.class, () -> assistant.getSession(upId, targetSession));
            assertEquals(HttpStatus.NOT_FOUND, foreignRead.getStatusCode());

            // Verify Trace Studio detail readback from MySQL + MinIO JSONL with zero raw prompt leak!
            Map<String, Object> traceDetail = traceStudio.getDetail(viewerId, attemptId);
            assertEquals("COMPANION_CHAT", traceDetail.get("scenario"));
            assertEquals(Boolean.TRUE, traceDetail.get("spans_available"));
            Map<String, Object> dag = (Map<String, Object>) traceDetail.get("dag");
            assertTrue(((Number) dag.get("span_count")).intValue() >= 2);
            Map<String, Object> ctx = (Map<String, Object>) traceDetail.get("context_breakdown");
            assertTrue(((Number) ctx.get("estimated_total_bytes")).longValue() > 0L);

            byte[] rawJsonl = objectStore.getBytes("trace/" + attemptId + ".jsonl", 262_144);
            String jsonlText = new String(rawJsonl, StandardCharsets.UTF_8);
            assertFalse(jsonlText.contains("secret_sentinel_" + suffix), "MinIO trace JSONL must never persist raw prompt text");

            // A recommendation from another video must not inherit the bound course's permission.
            var linked = Map.of("source", "COURSE_SEGMENT", "video_id", videoId2, "source_version", 1L,
                    "evidence_revision", 1L, "text", "linked-course");
            db.update("UPDATE pf_companion_message SET citations_json=? WHERE session_id=? AND turn_seq=2",
                    MAPPER.writeValueAsString(List.of(linked)), targetSession);
            assertTrue(assistant.getSession(viewerId, targetSession).toString().contains("linked-course"));
            db.update("UPDATE pf_public_video SET evidence_revision=evidence_revision+1 WHERE id=?", videoId2);
            assertThrows(ApiError.class, () -> assistant.getSession(viewerId, targetSession));
            db.update("UPDATE pf_companion_message SET citations_json='[]' WHERE session_id=? AND turn_seq=2", targetSession);
            db.update("UPDATE pf_companion_session SET summary_text='revoked-summary' WHERE id=?", targetSession);
            db.update("UPDATE pf_public_video SET status='WITHDRAWN' WHERE id=?", videoId);
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ApiError.class,
                    () -> assistant.getSession(viewerId, targetSession)).getStatusCode());
            assertEquals(List.of(Map.of("session_id", targetSession, "source_available", false)),
                    assistant.listSessions(viewerId, videoId, null).get("items"));
            db.update("UPDATE pf_public_video SET status='PUBLISHED',source_version=2 WHERE id=?", videoId);
            assertThrows(ApiError.class, () -> assistant.getSession(viewerId, targetSession));
            db.update("UPDATE pf_public_video SET source_version=1,evidence_revision=evidence_revision+1 WHERE id=?", videoId);
            assertThrows(ApiError.class, () -> assistant.getSession(viewerId, targetSession));

            String mediaId = UUID.randomUUID().toString();
            db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status) "
                            + "VALUES(?,?,?,'test.wav',?,123,'AUDIO','ACTIVE')",
                    mediaId, viewerId, "private/" + mediaId, "a".repeat(64));
            try {
                db.update("UPDATE pf_companion_session SET video_id=NULL,media_id=? WHERE id=?", mediaId, targetSession);
                assertEquals(mediaId, assistant.getSession(viewerId, targetSession).get("media_id"));
                db.update("UPDATE pf_media SET status='DELETED' WHERE id=?", mediaId);
                assertThrows(ApiError.class, () -> assistant.getSession(viewerId, targetSession));
                db.update("UPDATE pf_media SET owner_id=?,status='ACTIVE' WHERE id=?", upId, mediaId);
                assertThrows(ApiError.class, () -> assistant.getSession(viewerId, targetSession));
            } finally {
                db.update("DELETE FROM pf_media WHERE id=?", mediaId);
            }

            // Delete session cleanly
            assistant.deleteSession(viewerId, sessionId);
            assertThrows(ApiError.class, () -> assistant.getSession(viewerId, targetSession));
            sessionId = null;

            // 4. Community followingFeed, myFollowing, enriched listWatchHistory, single delete & clear
            PitayaMetrics metrics = new PitayaMetrics(new SimpleMeterRegistry());
            CommunityReadCache cache = new CommunityReadCache(redis, MAPPER, metrics, 20);
            CommunityService community = new CommunityService(db, tx, null, null, cache);

            assertEquals(0, ((List<?>) community.followingFeed(viewerId, 10).get("items")).size());
            community.follow(viewerId, upId);
            List<Map<String, Object>> followingFeed = (List<Map<String, Object>>) community.followingFeed(viewerId, 10).get("items");
            assertEquals(2, followingFeed.size(), "Following UP must expose both published videos in followingFeed");
            List<Map<String, Object>> myFollowing = (List<Map<String, Object>>) community.myFollowing(viewerId, 10).get("items");
            assertEquals(1, myFollowing.size());
            assertEquals(upId, ((Number) myFollowing.getFirst().get("user_id")).longValue());

            community.upsertWatchHistory(viewerId, videoId, 1L, 120_000L, 600_000L, false);
            community.upsertWatchHistory(viewerId, videoId2, 1L, 540_000L, 540_000L, true);
            List<Map<String, Object>> history = community.listWatchHistory(viewerId);
            assertEquals(2, history.size());
            assertEquals(creatorUser, history.getFirst().get("author_name"));

            Map<String, Object> delOne = community.deleteWatchHistoryItem(viewerId, videoId);
            assertEquals(Boolean.TRUE, delOne.get("deleted"));
            assertEquals(1, community.listWatchHistory(viewerId).size());

            Map<String, Object> cleared = community.clearWatchHistory(viewerId);
            assertEquals(1, ((Number) cleared.get("cleared_count")).intValue());
            assertEquals(0, community.listWatchHistory(viewerId).size());
        } finally {
            db.update("DELETE FROM pf_attempt_metrics WHERE owner_id IN (SELECT id FROM pf_user WHERE username IN (?, ?))",
                    creatorUser, viewerUser);
            db.update("DELETE FROM pf_attempt_trace WHERE owner_id IN (SELECT id FROM pf_user WHERE username IN (?, ?))",
                    creatorUser, viewerUser);
            if (sessionId != null) {
                db.update("DELETE FROM pf_companion_session WHERE id=?", sessionId);
            }
            db.update("DELETE FROM pf_watch_history WHERE video_id IN (?, ?)", videoId, videoId2);
            db.update("DELETE FROM pf_video_danmu WHERE video_id IN (?, ?)", videoId, videoId2);
            db.update("DELETE FROM pf_video_stats WHERE video_id IN (?, ?)", videoId, videoId2);
            db.update("DELETE FROM pf_video_channel WHERE video_id IN (?, ?)", videoId, videoId2);
            db.update("DELETE FROM pf_public_video WHERE id IN (?, ?)", videoId, videoId2);
            db.update("DELETE FROM pf_user_follow WHERE follower_id IN (SELECT id FROM pf_user WHERE username IN (?, ?)) "
                    + "OR followee_id IN (SELECT id FROM pf_user WHERE username IN (?, ?))",
                    creatorUser, viewerUser, creatorUser, viewerUser);
            db.update("DELETE FROM pf_companion_session WHERE owner_id IN (SELECT id FROM pf_user WHERE username IN (?, ?))",
                    creatorUser, viewerUser);
            db.update("DELETE FROM pf_user WHERE username IN (?, ?)", creatorUser, viewerUser);
            redisFactory.destroy();
        }
    }
}
