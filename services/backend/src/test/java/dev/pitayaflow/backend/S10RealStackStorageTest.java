package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.assistant.CompanionAssistantService;
import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.interview.InterviewAnalyticsService;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import dev.pitayaflow.backend.search.GlobalSearchService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
 * Real-stack integration test (MySQL 8.4 + Redis 7.4) verifying S10 Flyway V44 indexes,
 * fixed speechFlow & private interview companion queries on {@code pf_transcript_segment},
 * honest ngram search without zero-hit LIKE DoS fallback, Redis read-through cache hit/evict,
 * and Bilibili-style discovery APIs (trending, myVideos, danmuDensity).
 */
final class S10RealStackStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void s10PerfIndexesCacheAnalyticsAndSearchWorkOnRealMySql84AndRedis74() throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        String redisHost = System.getenv("PF_REDIS_HOST");
        Assumptions.assumeTrue(
                dbUrl != null && !dbUrl.isBlank() && redisHost != null && !redisHost.isBlank(),
                "PF_DB_URL and PF_REDIS_HOST are required for real-stack S10 test");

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

        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String username = "s10usr_" + suffix;
        String videoId = UUID.randomUUID().toString();
        String mediaId = UUID.randomUUID().toString();
        String sourceId = UUID.randomUUID().toString();

        try {
            // 1. Verify Flyway V44 indexes & danmaku metadata columns exist on real MySQL 8.4
            List<String> idxNames = db.queryForList(
                    "SELECT DISTINCT INDEX_NAME FROM information_schema.STATISTICS "
                            + "WHERE TABLE_SCHEMA = DATABASE() AND INDEX_NAME IN "
                            + "('idx_pf_comment_author_created','idx_pf_danmu_video_ver_created','idx_pf_notification_user_created')",
                    String.class);
            assertEquals(3, idxNames.size(), "All 3 Flyway V44 indexes must exist");

            List<String> danmuCols = db.queryForList(
                    "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                            + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pf_video_danmu' "
                            + "AND COLUMN_NAME IN ('color','mode')",
                    String.class);
            assertEquals(2, danmuCols.size(), "pf_video_danmu must have color and mode columns");

            // 2. Seed real user, private interview transcript segments, and published course with colored danmaku
            IdentityService identity = new IdentityService(db, redis, "", "OPEN", tx);
            identity.create(username, "S10RealPass#2026", "USER");
            long uid = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, username);

            db.update(
                    "INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status,duration_ms) "
                            + "VALUES(?,?,?,?,?,4096,'WAV','ACTIVE',120000)",
                    mediaId, uid, "media/" + mediaId, "s10_real_interview_" + suffix + ".wav", "d".repeat(64));
            db.update(
                    "INSERT INTO pf_transcript_source(id,owner_id,media_id,media_version,current_revision) "
                            + "VALUES(?,?,?,1,1)",
                    sourceId, uid, mediaId);
            db.update(
                    "INSERT INTO pf_transcript_revision(source_id,revision,origin,content_sha256,speaker_revision,provider,model,parameters_json) "
                            + "VALUES(?,1,'MACHINE',?,1,'deepgram','nova-3','{}')",
                    sourceId, "d".repeat(64));
            db.update(
                    "INSERT INTO pf_transcript_segment(source_id,revision,segment_id,start_ms,end_ms,text_content,speaker_id,role_name,track_index,confidence) "
                            + "VALUES(?,1,'s1',0,8000,'请解释 InnoDB 死锁排查方案','spk-0','INTERVIEWER',0,0.98),"
                            + "(?,1,'s2',9000,25000,'嗯我们统一了行锁加锁顺序并用监控验证了并发吞吐提升','spk-1','ME',0,0.97),"
                            + "(?,1,'s3',30000,45000,'另外 Redis 读穿缓存配合显式失效避免了热点打爆数据库','spk-1','ME',0,0.96)",
                    sourceId, sourceId, sourceId);

            // Verify speechFlow works cleanly on real pf_transcript_segment (fixed S10 P0 bug)
            InterviewAnalyticsService analytics = new InterviewAnalyticsService(db, MAPPER);
            Map<String, Object> flow = analytics.speechFlow(uid, mediaId);
            assertEquals("SERVER_DETERMINISTIC", flow.get("source"));
            assertTrue(((Number) flow.get("chars_per_minute")).intValue() > 0);
            assertEquals(1, ((Number) flow.get("long_pause_count")).intValue());
            assertEquals(1, ((Number) flow.get("filler_count")).intValue());

            // Verify CompanionAssistant private interview chat queries pf_transcript_segment cleanly
            CompanionAssistantService companion = new CompanionAssistantService(
                    MAPPER, db, null, null, null, null, null, null, "", "", "deepseek-flash", 5_000L);
            Map<String, Object> reply = companion.chat(uid, new CompanionAssistantService.ChatRequest(
                    "刚才 Redis 读穿缓存怎么避免打爆数据库的？", null, null, mediaId, 15_000L, List.of()));
            assertEquals("PRIVATE_TRANSCRIPT_LOCAL", reply.get("retrieval_mode"));
            List<?> citations = (List<?>) reply.get("citations");
            assertFalse(citations.isEmpty(), "Private interview companion must return grounded transcript citations");
            assertTrue(String.valueOf(citations).contains("Redis 读穿缓存"));

            // 3. Verify Redis read-through cache hit/evict + trending + myVideos + danmuDensity
            db.update(
                    "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) "
                            + "VALUES(?,?,?,?,?,?,?,?, 'PUBLISHED', NOW(3))",
                    videoId, uid, "public-video/" + videoId + "/1",
                    "S10真栈压测与高能弹幕课程_" + suffix, "e".repeat(64), 2048L, 100_000L, 1L);
            db.update(
                    "INSERT INTO pf_video_stats(video_id,play_total,danmu_count,danmu_revision) VALUES(?,500,2,1)",
                    videoId);
            db.update(
                    "INSERT INTO pf_video_danmu(video_id,source_version,sender_id,playback_ms,text_content,client_event_id,color,mode) "
                            + "VALUES(?,1,?,25000,'高能预警',?,'#FB7299','top'),"
                            + "(?,1,?,27000,'太硬核了',?,'#00AEEC','scroll')",
                    videoId, uid, UUID.randomUUID().toString(),
                    videoId, uid, UUID.randomUUID().toString());

            SimpleMeterRegistry meters = new SimpleMeterRegistry();
            PitayaMetrics metrics = new PitayaMetrics(meters);
            CommunityReadCache cache = new CommunityReadCache(redis, MAPPER, metrics);
            CommunityService community = new CommunityService(db, tx, null, null, cache);

            cache.evictFeedAndTrending();
            cache.evictDanmuDensity(videoId, 1L);
            Map<String, Object> firstTrending = community.trending(6);
            Map<String, Object> secondTrending = community.trending(6);
            assertEquals(
                    MAPPER.writeValueAsString(firstTrending.get("items")),
                    MAPPER.writeValueAsString(secondTrending.get("items")));
            assertTrue(meters.get("pitayaflow_cache_requests_total")
                    .tag("cache", "community_trending").tag("outcome", "hit").counter().count() >= 1.0);

            Map<String, Object> mine = community.myVideos(uid, 20);
            assertTrue(((List<?>) mine.get("items")).stream().anyMatch(v -> String.valueOf(v).contains(videoId)));

            Map<String, Object> density = community.danmuDensity(videoId, 1L, 10);
            assertEquals(2, ((Number) density.get("total_danmu")).intValue());
            assertEquals(10, ((List<?>) density.get("buckets")).size());

            // 4. Verify GlobalSearch zero-hit stays MYSQL_NGRAM_FULLTEXT with zero LIKE fallback metric
            GlobalSearchService search = new GlobalSearchService(db, metrics);
            Map<String, Object> zeroHit = search.search(uid, "完全不存在的随机词_" + suffix, "all", 10);
            assertEquals("MYSQL_NGRAM_FULLTEXT", zeroHit.get("engine"));
            assertEquals(0, ((Number) zeroHit.get("total_hits")).intValue());
            assertEquals(0.0, meters.get("pitayaflow_search_requests_total")
                    .tag("engine", "like_fallback").counter().count());
        } finally {
            db.update("DELETE FROM pf_video_danmu WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_stats WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
            db.update("DELETE FROM pf_transcript_segment WHERE source_id=?", sourceId);
            db.update("DELETE FROM pf_transcript_revision WHERE source_id=?", sourceId);
            db.update("DELETE FROM pf_transcript_source WHERE id=?", sourceId);
            db.update("DELETE FROM pf_media WHERE id=?", mediaId);
            db.update("DELETE FROM pf_user WHERE username=?", username);
            redisFactory.destroy();
        }
    }
}
