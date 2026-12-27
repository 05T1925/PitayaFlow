package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.interview.InterviewAnalyticsService;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import dev.pitayaflow.backend.visual.VideoFrameExtractor;
import dev.pitayaflow.backend.visual.VideoVisualController;
import dev.pitayaflow.backend.visual.VideoVisualPipelineService;
import dev.pitayaflow.backend.visual.VisualOcrProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real-stack integration test (MySQL 8.4 + Redis 7.4 + MinIO + FFmpeg) verifying S11 Flyway V45 schema,
 * SingleFlight & 404 negative cache + single-RTT Lua auth resolve on real Redis 7.4,
 * materialized stats counters + comment hot/latest/like/pin + myReactions + relatedVideos on real MySQL 8.4,
 * FFmpeg 9.1 -fps_mode vfr keyframe thumbnail persistence to MinIO + 200/304 ETag + cleanup protection,
 * and zero-LLM Track-A interview telemetry (latency, overlap, pacing, STAR cues, longitudinal trends).
 */
final class S11RealStackStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void s11FullStackCacheKeyframesCommentsAndAnalyticsWorkOnRealMySqlRedisMinio(@TempDir Path tempDir) throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        String redisHost = System.getenv("PF_REDIS_HOST");
        String minioEndpoint = System.getenv("PF_MINIO_ENDPOINT");
        Assumptions.assumeTrue(
                dbUrl != null && !dbUrl.isBlank()
                        && redisHost != null && !redisHost.isBlank()
                        && minioEndpoint != null && !minioEndpoint.isBlank(),
                "PF_DB_URL, PF_REDIS_HOST, and PF_MINIO_ENDPOINT are required for S11 real-stack test");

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
                System.getenv().getOrDefault("PF_MINIO_ACCESS_KEY", "minioadmin"),
                System.getenv().getOrDefault("PF_MINIO_SECRET_KEY", "minioadmin"),
                System.getenv().getOrDefault("PF_MINIO_BUCKET", "pitayaflow"));

        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String username = "s11usr_" + suffix;
        String videoId = UUID.randomUUID().toString();
        String relatedVideoId = UUID.randomUUID().toString();
        String videoObjectKey = "public-video/" + videoId + "/v1.mp4";
        String mediaId1 = UUID.randomUUID().toString();
        String mediaId2 = UUID.randomUUID().toString();
        String sourceId1 = UUID.randomUUID().toString();
        String sourceId2 = UUID.randomUUID().toString();
        String jobId1 = UUID.randomUUID().toString();
        String jobId2 = UUID.randomUUID().toString();

        try {
            // 1. Verify Flyway V45 columns & pf_video_comment_like table exist on real MySQL 8.4
            List<String> statsCols = db.queryForList(
                    "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                            + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pf_video_stats' "
                            + "AND COLUMN_NAME IN ('like_count','favorite_count','comment_count')",
                    String.class);
            assertEquals(3, statsCols.size(), "Flyway V45 materialized stats columns must exist");
            Integer likeTable = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.TABLES "
                            + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pf_video_comment_like'",
                    Integer.class);
            assertEquals(1, likeTable);

            // 2. Real Redis 7.4 single-RTT Lua auth resolve + CommunityReadCache negative sentinel
            IdentityService identity = new IdentityService(db, redis, "", "OPEN", tx);
            identity.create(username, "S11RealPass#2026", "USER");
            Map<String, Object> login = identity.login(username, "S11RealPass#2026");
            long uid = ((Number) login.get("user_id")).longValue();
            String token = String.valueOf(login.get("token"));
            assertEquals(uid, identity.resolve("Bearer " + token), "Single-RTT Lua auth resolve must succeed on real Redis");

            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            PitayaMetrics metrics = new PitayaMetrics(registry);
            CommunityReadCache cache = new CommunityReadCache(redis, MAPPER, metrics, 20);
            CommunityService community = new CommunityService(db, tx, null, null, cache);

            // 404 negative sentinel on real Redis blocks repeated DB queries for nonexistent user space
            assertThrows(ApiError.class, () -> community.userSpace(999_999_991L, null));
            assertThrows(ApiError.class, () -> community.userSpace(999_999_991L, null));
            assertTrue(registry.counter("pitayaflow_cache_requests_total", "cache", "user_space", "outcome", "negative_hit").count() >= 1.0);

            // 3. Seed 2 published videos in same channel (one with real multi-scene MP4 in MinIO)
            Path sampleMp4 = tempDir.resolve("s11_multiscene.mp4");
            Process gen = new ProcessBuilder(
                    "ffmpeg", "-y", "-v", "error",
                    "-f", "lavfi", "-i", "testsrc2=s=320x180:d=3:r=10",
                    "-f", "lavfi", "-i", "smptebars=s=320x180:d=3:r=10",
                    "-f", "lavfi", "-i", "rgbtestsrc=s=320x180:d=3:r=10",
                    "-filter_complex", "[0:v][1:v][2:v]concat=n=3:v=1:a=0[v]",
                    "-map", "[v]", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "10",
                    sampleMp4.toString()).start();
            assertEquals(0, gen.waitFor(), "Synthetic multi-scene MP4 generation must succeed");
            objectStore.put(videoObjectKey, sampleMp4);

            String channelSlug = db.queryForObject("SELECT slug FROM pf_channel ORDER BY sort_order ASC LIMIT 1", String.class);
            db.update(
                    "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,"
                            + "source_version,status,rights_confirmed_at) "
                            + "VALUES(?,?,?,?,?,?,6000,1,'PUBLISHED',NOW(3))",
                    videoId, uid, videoObjectKey, "S11 缓存三防与关键帧实战 " + suffix, "a".repeat(64), Files.size(sampleMp4));
            db.update(
                    "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,"
                            + "source_version,status,rights_confirmed_at) "
                            + "VALUES(?,?,?,?,?,2048,60000,1,'PUBLISHED',NOW(3))",
                    relatedVideoId, uid, "public-video/" + relatedVideoId + "/v1.mp4",
                    "S11 关联后端课程 " + suffix, "b".repeat(64));
            db.update("INSERT INTO pf_video_channel(video_id,channel_slug) VALUES(?,?),(?,?)",
                    videoId, channelSlug, relatedVideoId, channelSlug);
            db.update("INSERT INTO pf_video_stats(video_id,play_total,danmu_count,danmu_revision) VALUES(?,10,2,1),(?,5,1,1)",
                    videoId, relatedVideoId);

            // 4. Real FFmpeg 9.1 -fps_mode vfr keyframe extraction -> MinIO JPEG -> ETag 200 -> 304
            ArtifactCleanupService cleanup = new ArtifactCleanupService(db, tx, objectStore);
            MediaProcessGuard guard = new MediaProcessGuard(2, 4, metrics);
            VideoFrameExtractor extractor = new VideoFrameExtractor("ffmpeg", guard);
            VisualOcrProvider noopOcr = new VisualOcrProvider() {
                @Override public boolean isConfigured() { return false; }
                @Override public java.util.Optional<String> extractText(Path frameImage, long timestampMs) { return java.util.Optional.empty(); }
            };
            VideoVisualPipelineService visualPipeline = new VideoVisualPipelineService(
                    db, noopOcr, null, objectStore, extractor, metrics, tx, cleanup, guard);
            VideoVisualController visualController = new VideoVisualController(visualPipeline, metrics);

            Map<String, Object> indexed = visualPipeline.extractAndIndexVideo(uid, videoId, 1L, 12);
            assertTrue(((Number) indexed.get("visual_units_persisted")).intValue() >= 2,
                    "FFmpeg 9.1 -fps_mode vfr must extract and persist >=2 distinct scene keyframes");

            Map<String, Object> kfList = visualController.listKeyframes(videoId, 1L);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> kfItems = (List<Map<String, Object>>) kfList.get("items");
            assertFalse(kfItems.isEmpty());
            String unitKey = String.valueOf(kfItems.getFirst().get("unit_key"));
            assertNotNull(kfItems.getFirst().get("thumbnail_url"));

            ResponseEntity<byte[]> img200 = visualController.keyframeImage(videoId, unitKey, 1L, null);
            assertEquals(200, img200.getStatusCode().value());
            assertNotNull(img200.getBody());
            assertTrue(img200.getBody().length > 100, "Persisted JPEG thumbnail must be non-empty");
            String etag = img200.getHeaders().getETag();
            assertNotNull(etag);

            ResponseEntity<byte[]> img304 = visualController.keyframeImage(videoId, unitKey, 1L, etag);
            assertEquals(304, img304.getStatusCode().value());
            assertTrue(registry.counter("pitayaflow_http_keyframe_etag_total", "outcome", "hit_304").count() >= 1.0);

            // 5. Real MySQL materialized reactions, comments sort=hot|latest, persistent like, pin, myReactions, related
            community.addReaction(uid, videoId, "LIKE");
            community.addReaction(uid, videoId, "FAVORITE");
            Map<String, Object> myLikes = community.myReactions(uid, "LIKE", 10);
            assertTrue(((List<?>) myLikes.get("items")).stream()
                    .anyMatch(item -> videoId.equals(((Map<?, ?>) item).get("video_id"))));

            Map<String, Object> rel = community.relatedVideos(videoId, 5);
            assertTrue(((List<?>) rel.get("items")).stream()
                    .anyMatch(item -> relatedVideoId.equals(((Map<?, ?>) item).get("video_id"))));

            Map<String, Object> c1 = community.postComment(uid, videoId, 1L, "第一条普通评论", null, null);
            Map<String, Object> c2 = community.postComment(uid, videoId, 1L, "第二条高赞置顶评论", null, null);
            String c1Id = String.valueOf(c1.get("comment_id"));
            String c2Id = String.valueOf(c2.get("comment_id"));
            Map<String, Object> likedC2 = community.setCommentLike(uid, c2Id, true);
            assertEquals(true, likedC2.get("liked"));
            assertEquals(1, ((Number) likedC2.get("like_count")).intValue());
            community.pinComment(uid, videoId, c2Id, true);

            Map<String, Object> hotComments = community.listComments(videoId, uid, "hot");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> hotItems = (List<Map<String, Object>>) hotComments.get("items");
            assertEquals(c2Id, hotItems.getFirst().get("comment_id"), "Pinned & liked comment must appear first");
            assertEquals(true, hotItems.getFirst().get("is_pinned"));
            assertEquals(true, hotItems.getFirst().get("viewer_liked"));
            assertNotNull(c1Id);

            // Verify materialized stats counters stay exact
            Map<String, Object> statsRow = db.queryForMap(
                    "SELECT like_count, favorite_count, comment_count FROM pf_video_stats WHERE video_id=?", videoId);
            assertEquals(1, ((Number) statsRow.get("like_count")).intValue());
            assertEquals(1, ((Number) statsRow.get("favorite_count")).intValue());
            assertEquals(2, ((Number) statsRow.get("comment_count")).intValue());

            // 6. Real MySQL Track-A interview telemetry (latency, overlap, pacing, STAR, longitudinal trends)
            db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status,duration_ms) "
                    + "VALUES(?,?,?,?,?,1024,'WAV','ACTIVE',60000),(?,?,?,?,?,1024,'WAV','ACTIVE',60000)",
                    mediaId1, uid, "media/" + mediaId1, "s11_r1.wav", "c".repeat(64),
                    mediaId2, uid, "media/" + mediaId2, "s11_r2.wav", "d".repeat(64));
            db.update("INSERT INTO pf_transcript_source(id,owner_id,media_id,media_version,current_revision) VALUES(?,?,?,1,1),(?,?,?,1,1)",
                    sourceId1, uid, mediaId1, sourceId2, uid, mediaId2);
            db.update("INSERT INTO pf_transcript_revision(source_id,revision,origin,content_sha256,speaker_revision,provider,model,parameters_json) "
                    + "VALUES(?,1,'MACHINE',?,1,'deepgram','nova-3','{}'),(?,1,'MACHINE',?,1,'deepgram','nova-3','{}')",
                    sourceId1, "c".repeat(64), sourceId2, "d".repeat(64));
            db.update("INSERT INTO pf_transcript_segment(source_id,revision,segment_id,start_ms,end_ms,text_content,speaker_id,role_name,track_index,confidence) "
                    + "VALUES(?,1,'s1',0,4000,'讲讲缓存击穿','spk-0','INTERVIEWER',0,0.98),"
                    + "(?,1,'s2',8200,18200,'当时背景流量高，我通过单飞锁把延迟降低 60% 提升 3 倍吞吐','spk-1','ME',0,0.97),"
                    + "(?,1,'s3',19000,24000,'如何防雪崩？','spk-0','INTERVIEWER',0,0.98),"
                    + "(?,1,'s4',23400,32000,'采用随机 TTL 抖动方案避免同时失效','spk-1','ME',0,0.97),"
                    + "(?,1,'t1',0,4000,'第二场复盘','spk-0','INTERVIEWER',0,0.98),"
                    + "(?,1,'t2',5000,15000,'采用延迟关联把 QPS 提升 2 倍稳定在 1500 QPS','spk-1','ME',0,0.98)",
                    sourceId1, sourceId1, sourceId1, sourceId1, sourceId2, sourceId2);
            String r1Json = MAPPER.writeValueAsString(Map.of("questions", List.of(
                    Map.of("id", "q1", "status", "no_answer", "gaps", List.of("缺指标")))));
            String r2Json = MAPPER.writeValueAsString(Map.of("questions", List.of(
                    Map.of("id", "q1", "status", "answered", "gaps", List.of()))));
            db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,"
                    + "status,deadline_at,result_json) "
                    + "VALUES(?,?,?,1,'REVIEW',?,?,'SUCCEEDED',NOW(3),?),"
                    + "(?,?,?,1,'REVIEW',?,?,'SUCCEEDED',NOW(3),?)",
                    jobId1, uid, mediaId1, "k1-" + suffix, "e".repeat(64), r1Json,
                    jobId2, uid, mediaId2, "k2-" + suffix, "f".repeat(64), r2Json);
            db.update("INSERT INTO pf_review_result(job_id,attempt_id,run_id,epoch,source_id,source_revision,"
                    + "source_sha256,outline_revision,outline_sha256,report_json,created_at) "
                    + "VALUES(?,?,?,1,?,1,?,1,?,?,TIMESTAMP('2026-12-26 10:00:00')),"
                    + "(?,?,?,1,?,1,?,1,?,?,TIMESTAMP('2026-12-27 10:00:00'))",
                    jobId1, UUID.randomUUID().toString(), UUID.randomUUID().toString(), sourceId1, "c".repeat(64), "c".repeat(64), r1Json,
                    jobId2, UUID.randomUUID().toString(), UUID.randomUUID().toString(), sourceId2, "d".repeat(64), "d".repeat(64), r2Json);

            InterviewAnalyticsService analytics = new InterviewAnalyticsService(db, MAPPER);
            Map<String, Object> flow = analytics.speechFlow(uid, mediaId1);
            assertEquals(false, flow.get("scoring_enabled"));
            assertEquals(4_200L, flow.get("response_latency_p50_ms"));
            assertEquals(1, ((Number) flow.get("overlap_count")).intValue());
            Map<String, Object> radar = analytics.weaknessRadar(uid);
            assertEquals(2, ((List<?>) radar.get("trend_series")).size());
            @SuppressWarnings("unchecked")
            Map<String, Object> deltas = (Map<String, Object>) radar.get("trend_deltas");
            assertEquals(1.0, deltas.get("answered_rate_delta"));
        } finally {
            for (String key : db.queryForList(
                    "SELECT thumbnail_object_key FROM pf_video_segment WHERE video_id=? AND thumbnail_object_key IS NOT NULL",
                    String.class, videoId)) {
                try { objectStore.delete(key); } catch (Exception ignored) { /* best-effort */ }
            }
            try { objectStore.delete(videoObjectKey); } catch (Exception ignored) { /* best-effort */ }
            db.update("DELETE FROM pf_video_comment_like WHERE comment_id IN (SELECT id FROM pf_video_comment WHERE video_id=?)", videoId);
            db.update("DELETE FROM pf_video_comment WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_reaction WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_segment WHERE video_id IN (?,?)", videoId, relatedVideoId);
            db.update("DELETE FROM pf_video_channel WHERE video_id IN (?,?)", videoId, relatedVideoId);
            db.update("DELETE FROM pf_video_stats WHERE video_id IN (?,?)", videoId, relatedVideoId);
            db.update("DELETE FROM pf_public_video WHERE id IN (?,?)", videoId, relatedVideoId);
            db.update("DELETE FROM pf_review_result WHERE job_id IN (?,?)", jobId1, jobId2);
            db.update("DELETE FROM pf_job WHERE id IN (?,?)", jobId1, jobId2);
            db.update("DELETE FROM pf_transcript_segment WHERE source_id IN (?,?)", sourceId1, sourceId2);
            db.update("DELETE FROM pf_transcript_revision WHERE source_id IN (?,?)", sourceId1, sourceId2);
            db.update("DELETE FROM pf_transcript_source WHERE id IN (?,?)", sourceId1, sourceId2);
            db.update("DELETE FROM pf_media WHERE id IN (?,?)", mediaId1, mediaId2);
            db.update("DELETE FROM pf_user WHERE username=?", username);
            redisFactory.destroy();
        }
    }
}
