package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import dev.pitayaflow.backend.community.NotificationService;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.search.GlobalSearchService;
import dev.pitayaflow.backend.upload.ChunkUploadService;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Real-stack integration test (MySQL 8.4 + Redis 7.4 + MinIO) verifying S9 Flyway V42/V43, ngram search, RBAC, Pub/Sub, checkpoints, and remote MinIO chunk staging. */
final class S9RealStackStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void s9FullStackFeaturesWorkOnRealMySql84Redis74AndMinio() throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        String redisHost = System.getenv("PF_REDIS_HOST");
        String minioEndpoint = System.getenv("PF_MINIO_ENDPOINT");
        Assumptions.assumeTrue(
                dbUrl != null && !dbUrl.isBlank()
                        && redisHost != null && !redisHost.isBlank()
                        && minioEndpoint != null && !minioEndpoint.isBlank(),
                "PF_DB_URL, PF_REDIS_HOST and PF_MINIO_ENDPOINT are required for real-stack S9 test");

        var dataSource = new DriverManagerDataSource(dbUrl, "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(dataSource).load().migrate();
        JdbcTemplate db = new JdbcTemplate(dataSource);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        ObjectStore objectStore = new ObjectStore(
                minioEndpoint,
                System.getenv("PF_MINIO_ACCESS_KEY"),
                System.getenv("PF_MINIO_SECRET_KEY"),
                System.getenv("PF_MINIO_BUCKET"));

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
        String admin1 = "s9adm1_" + suffix;
        String admin2 = "s9adm2_" + suffix;
        String viewer = "s9usr_" + suffix;
        String videoId = UUID.randomUUID().toString();
        String privateMediaId = UUID.randomUUID().toString();
        String jobId = UUID.randomUUID().toString();
        String uploadedMediaId = null;
        Path tempDir = Files.createTempDirectory("pf-s9-real-");
        RedisMessageListenerContainer listenerContainer = null;

        try {
            // 1. Multi-admin RBAC on MySQL 8.4 (V42 dropped uk_one_admin!)
            IdentityService identity = new IdentityService(db, redis, "", "OPEN", tx);
            identity.create(admin1, "AdminPass#2026a", "ADMIN");
            identity.create(admin2, "AdminPass#2026b", "USER");
            identity.create(viewer, "ViewerPass#2026", "USER");
            long admin1Id = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, admin1);
            long admin2Id = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, admin2);
            long viewerId = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, viewer);

            Map<String, Object> promoted = identity.updateRole(admin1Id, admin2Id, "ADMIN");
            assertEquals("ADMIN", promoted.get("role"));
            Integer adminCount = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_user WHERE id IN (?, ?) AND role='ADMIN'", Integer.class, admin1Id, admin2Id);
            assertEquals(2, adminCount, "V42 must allow multiple concurrent ADMIN accounts");
            identity.updateRole(admin1Id, admin2Id, "USER");

            // 2. MySQL 8.4 FULLTEXT ngram global search + private media isolation
            db.update(
                    "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) "
                            + "VALUES(?,?,?,?,?,?,?,?, 'PUBLISHED', NOW(3))",
                    videoId, admin1Id, "public-video/" + videoId + "/1",
                    "分布式缓存与高可用架构深度实战_" + suffix, "a".repeat(64), 1024L, 120_000L, 1L);
            db.update(
                    "INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin,time_precision,unit_key,text_sha256) "
                            + "VALUES(?,1,10000,18000,'VISUAL','幻灯片：分布式缓存击穿互斥锁与布隆过滤器','OCR','KEYFRAME','ocr-1',?)",
                    videoId, "b".repeat(64));
            db.update(
                    "INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status,duration_ms) "
                            + "VALUES(?,?,?,?,?,1024,'WAV','ACTIVE',60000)",
                    privateMediaId, viewerId, "media/" + privateMediaId, "分布式缓存二面_" + suffix + ".wav", "c".repeat(64));

            GlobalSearchService search = new GlobalSearchService(db);
            Map<String, Object> anonResult = search.search(null, "分布式缓存", "all", 10);
            assertEquals("MYSQL_NGRAM_FULLTEXT", anonResult.get("engine"));
            assertTrue(((List<?>) anonResult.get("videos")).stream().anyMatch(r -> String.valueOf(r).contains(videoId)));
            assertTrue(((List<?>) anonResult.get("segments")).stream().anyMatch(r -> String.valueOf(r).contains("布隆过滤器")));
            assertTrue(((List<?>) anonResult.get("interviews")).isEmpty(), "Anonymous search must never return private media");

            Map<String, Object> ownerResult = search.search(viewerId, "分布式缓存", "all", 10);
            assertTrue(((List<?>) ownerResult.get("interviews")).stream().anyMatch(r -> String.valueOf(r).contains(privateMediaId)));

            // 3. Comment Watch P1-B priority ordering & notifications on real MySQL
            NotificationService notifications = new NotificationService(db);
            CommentWatchService watch = new CommentWatchService(db, tx, MAPPER, new CommentWatchFastPath(new CommentWatchGuard()));
            CommunityService community = new CommunityService(db, tx, watch, notifications);

            community.postComment(viewerId, videoId, 1L, "讲得真好，已三连！", null, null);
            community.postComment(viewerId, videoId, 1L, "第 2 分钟这里讲错了，布隆过滤器存在误判率！", null, null);
            Map<String, Object> inbox = watch.listItems(admin1Id, videoId, null, null);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> watchItems = (List<Map<String, Object>>) inbox.get("items");
            assertEquals(2, watchItems.size());
            assertEquals("CORRECTION_FEEDBACK", watchItems.getFirst().get("primary_reason"),
                    "Higher-priority correction comment must sort ahead of praise");
            assertEquals(95, watchItems.getFirst().get("priority_score"));
            assertEquals("FACTUAL_CORRECTION_RISK", watchItems.getFirst().get("risk_reason"));

            Map<String, Object> notifList = notifications.listForUser(admin1Id, true, 10);
            assertTrue(((Number) notifList.get("unread_count")).intValue() >= 2);
            notifications.markAllRead(admin1Id);
            assertEquals(0, notifications.listForUser(admin1Id, true, 10).get("unread_count"));

            // 4. Pipeline checkpoints (V43)
            PipelineCheckpointStore checkpoints = new PipelineCheckpointStore(db);
            checkpoints.saveCompleted(jobId, "VIDEO_ASR", 0, 0L, 1_200_000L, "[{\"text\":\"window0\"}]");
            Map<Integer, PipelineCheckpointStore.ChunkCheckpoint> loaded = checkpoints.loadCompleted(jobId, "VIDEO_ASR");
            assertEquals(1, loaded.size());
            assertEquals(1_200_000L, loaded.get(0).endMs());
            assertEquals(1, checkpoints.clear(jobId, "VIDEO_ASR"));

            // 5. Real Redis 7.4 Pub/Sub cross-instance danmaku relay
            CountDownLatch relayedLatch = new CountDownLatch(1);
            List<String> receivedByNodeB = new CopyOnWriteArrayList<>();
            DanmuRoomBroadcaster nodeA = new DanmuRoomBroadcaster(
                    16, 64, 60_000L, 1, 64, 8, 4, SseEmitter::new, null, redis, MAPPER);
            DanmuRoomBroadcaster nodeB = new DanmuRoomBroadcaster(
                    16, 64, 60_000L, 1, 64, 8, 4, timeout -> new SseEmitter(timeout) {
                        @Override
                        public void send(SseEventBuilder builder) {
                            for (var d : builder.build()) {
                                String text = String.valueOf(d.getData());
                                receivedByNodeB.add(text);
                                if (text.contains("跨节点真Redis弹幕")) {
                                    relayedLatch.countDown();
                                }
                            }
                        }
                    }, null, redis, MAPPER);

            listenerContainer = new RedisMessageListenerContainer();
            listenerContainer.setConnectionFactory(redisFactory);
            listenerContainer.addMessageListener(
                    (msg, pattern) -> nodeB.onRedisBroadcastMessage(new String(msg.getBody(), StandardCharsets.UTF_8)),
                    new ChannelTopic(DanmuRoomBroadcaster.REDIS_DANMU_CHANNEL));
            listenerContainer.afterPropertiesSet();
            listenerContainer.start();
            // Wait briefly for Redis subscription to establish
            Thread.sleep(250);

            nodeB.subscribe(videoId, viewerId, "127.0.0.1");
            nodeA.publish(videoId, Map.of("danmu_id", "dm-real-1", "text", "跨节点真Redis弹幕", "playback_ms", 1200));
            assertTrue(relayedLatch.await(5, TimeUnit.SECONDS), "Node B must receive danmaku published on Node A via Redis Pub/Sub");
            assertTrue(receivedByNodeB.stream().anyMatch(s -> s.contains("跨节点真Redis弹幕")));

            // 6. Real MinIO stateless remote chunk staging
            Probe probe = mock(Probe.class);
            when(probe.inspect(any(Path.class), any())).thenReturn(Map.of("kind", "WAV", "duration_seconds", 12.0));
            MediaService mediaService = new MediaService(db, objectStore, probe, tx, new ProbeTempFiles(tempDir.toString()));
            try {
                ChunkUploadService remoteUpload = new ChunkUploadService(
                        db, tx, MAPPER, objectStore, mediaService, null, tempDir, ChunkUploadService.MAX_TOTAL_SIZE, true);
                byte[] p0 = "chunk-zero-payload".getBytes(StandardCharsets.UTF_8);
                byte[] p1 = "chunk-one-payload".getBytes(StandardCharsets.UTF_8);
                String manifest = manifestOf(p0, p1);
                Map<String, Object> init = remoteUpload.initSession(
                        viewerId, "remote-minio.wav", "audio/wav", p0.length + p1.length, p0.length, manifest);
                String uploadId = String.valueOf(init.get("upload_id"));
                remoteUpload.uploadChunk(viewerId, uploadId, 0, p0);
                remoteUpload.uploadChunk(viewerId, uploadId, 1, p1);
                // Local chunk files must NOT exist because chunks were staged directly in MinIO!
                assertFalse(Files.exists(remoteUpload.sessionDirectory(uploadId).resolve("chunk-0.part")));
                Map<String, Object> done = remoteUpload.completeSession(viewerId, uploadId, 3L);
                assertEquals("COMPLETED", done.get("status"));
                uploadedMediaId = String.valueOf(done.get("media_id"));
                assertNotNull(uploadedMediaId);
            } finally {
                mediaService.stopHeartbeats();
            }
        } finally {
            if (listenerContainer != null) {
                listenerContainer.stop();
                listenerContainer.destroy();
            }
            redisFactory.destroy();
            if (uploadedMediaId != null) {
                try {
                    objectStore.remove("media/" + uploadedMediaId);
                } catch (Exception ignored) {
                    // best effort
                }
                db.update("DELETE FROM pf_upload_session WHERE media_id=?", uploadedMediaId);
                db.update("DELETE FROM pf_media WHERE id=?", uploadedMediaId);
            }
            db.update("DELETE FROM pf_pipeline_checkpoint WHERE job_id=?", jobId);
            db.update("DELETE FROM pf_comment_watch_retry WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_comment_watch_item WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_comment WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_segment WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
            db.update("DELETE FROM pf_media WHERE id=?", privateMediaId);
            db.update("DELETE FROM pf_notification WHERE user_id IN (SELECT id FROM pf_user WHERE username IN (?,?,?))",
                    admin1, admin2, viewer);
            db.update("DELETE FROM pf_user WHERE username IN (?,?,?)", admin1, admin2, viewer);
            Files.walk(tempDir).sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                    // ignore
                }
            });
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
