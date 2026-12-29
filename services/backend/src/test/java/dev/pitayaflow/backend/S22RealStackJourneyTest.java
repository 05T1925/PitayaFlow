package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.CommunityController;
import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * S22 real-stack dual-account journey test (MySQL 8.4 + Redis 7.4 + MinIO):
 * 1. Danmu SSE reconnect via Last-Event-ID replays missed same-version events with zero loss/duplicate,
 *    and emits version_changed without leaking older events after video source replacement.
 * 2. Creator feedback report generation, refresh, and HTML export share the exact snapshot_id and
 *    three-layer counts (raw_counts / filtered_counts / selected_counts).
 * 3. Comment root & active counts use versioned Redis read-through cache with zero stale reads on write,
 *    and reply pagination supports CHAR(36) afterReplyId keyset cursor with zero overlap/drop.
 */
@EnabledIfEnvironmentVariable(named = "PF_MEDIA_INTEGRATION", matches = "1")
final class S22RealStackJourneyTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final class CapturingSseEmitter extends SseEmitter {
        final List<String> payloads = new ArrayList<>();

        CapturingSseEmitter(Long timeout) {
            super(timeout);
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            StringBuilder raw = new StringBuilder();
            for (var part : builder.build()) {
                raw.append(part.getData());
            }
            payloads.add(raw.toString());
        }
    }

    @Test
    void dualAccountDanmuReconnectFeedbackConsistencyAndCommentCacheWorkOnRealStack() throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        String redisHost = System.getenv("PF_REDIS_HOST");
        String minioEndpoint = System.getenv("PF_MINIO_ENDPOINT");
        Assumptions.assumeTrue(
                dbUrl != null && !dbUrl.isBlank()
                        && redisHost != null && !redisHost.isBlank()
                        && minioEndpoint != null && !minioEndpoint.isBlank(),
                "PF_DB_URL, PF_REDIS_HOST, and PF_MINIO_ENDPOINT are required for S22 real-stack test");

        var dataSource = new DriverManagerDataSource(
                dbUrl,
                System.getenv().getOrDefault("PF_DB_USER", "pf_s1"),
                System.getenv("PF_DB_PASSWORD"));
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
        String creatorName = "s22c_" + suffix;
        String viewerName = "s22v_" + suffix;
        String videoId = UUID.randomUUID().toString();
        Path probeDir = Files.createTempDirectory("pf-s22-probe-");
        PublicVideoService videos = null;

        try {
            db.update("INSERT INTO pf_user(username,password_hash,display_name,role,token_epoch,memory_enabled) "
                    + "VALUES(?,'pw-init','S22 Creator','USER',1,1)", creatorName);
            db.update("INSERT INTO pf_user(username,password_hash,display_name,role,token_epoch,memory_enabled) "
                    + "VALUES(?,'pw-init','S22 Viewer','USER',1,1)", viewerName);
            long creatorId = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, creatorName);
            long viewerId = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, viewerName);

            db.update("INSERT INTO pf_public_video(id,owner_id,title,status,source_version,object_key,content_sha256,"
                            + "size_bytes,duration_ms,rights_confirmed_at) VALUES(?,?,?,'PUBLISHED',1,?,?,1024,600000,NOW(3))",
                    videoId, creatorId, "S22 双账号全链路旅程测试长片", "public-video/" + videoId + "/1", "d".repeat(64));
            db.update("INSERT INTO pf_video_stats(video_id,play_total,danmu_count,danmu_revision) VALUES(?,0,0,0)",
                    videoId);

            CommunityReadCache cache = new CommunityReadCache(redis, MAPPER, null);
            videos = new PublicVideoService(
                    db, objectStore, new Probe(MAPPER, "ffprobe", 5),
                    new ProbeTempFiles(probeDir.toString()), tx, CoverFrames.disabled());
            List<CapturingSseEmitter> createdEmitters = new ArrayList<>();
            DanmuRoomBroadcaster broadcaster = new DanmuRoomBroadcaster(
                    64, 30_000L, 50, 200, timeout -> {
                        CapturingSseEmitter em = new CapturingSseEmitter(timeout);
                        createdEmitters.add(em);
                        return em;
                    });
            VideoLearningService learning = new VideoLearningService(db, videos, tx, broadcaster, cache);
            CommunityService community = new CommunityService(db, tx, null, null, cache);
            CommunityController controller = new CommunityController(
                    community, broadcaster, new ClientIpResolver(false, 1), learning);

            // 1. Dual-account danmu send -> disconnect -> Last-Event-ID replay (0 drop / 0 dup)
            Map<String, Object> dm1 = learning.sendDanmu(
                    videoId, viewerId, 1L, 10_000L, "第一条问题：为什么分代 GC 要做延迟解除映射？", UUID.randomUUID().toString());
            Map<String, Object> dm2 = learning.sendDanmu(
                    videoId, creatorId, 1L, 20_000L, "第二条弹幕：后台线程释放页映射避免停顿", UUID.randomUUID().toString());
            Thread.sleep(2_100L);
            Map<String, Object> dm3 = learning.sendDanmu(
                    videoId, viewerId, 1L, 30_000L, "第三条提问：内存占用高峰如何压住？", UUID.randomUUID().toString());

            String cursorAfterFirst = DanmuRoomBroadcaster.eventId(dm1);
            MockHttpServletRequest reconnectReq = new MockHttpServletRequest();
            reconnectReq.setRemoteAddr("127.0.0.1");
            reconnectReq.setAttribute("pf.userId", viewerId);
            reconnectReq.addHeader("Last-Event-ID", cursorAfterFirst);
            CapturingSseEmitter replayEmitter = (CapturingSseEmitter) controller.danmuStream(
                    videoId, null, null, null, reconnectReq);
            String joinedReplay = String.join("\n", replayEmitter.payloads);
            assertFalse(joinedReplay.contains("第一条问题"), "already received event must not duplicate");
            assertTrue(joinedReplay.contains("第二条弹幕"), "missed event 2 must replay");
            assertTrue(joinedReplay.contains("第三条提问"), "missed event 3 must replay");
            assertTrue(joinedReplay.contains(DanmuRoomBroadcaster.eventId(dm2)));
            assertTrue(joinedReplay.contains(DanmuRoomBroadcaster.eventId(dm3)));

            // 2. Source version bump -> old cursor must receive version_changed and zero v1 danmu
            db.update("UPDATE pf_public_video SET source_version=2 WHERE id=?", videoId);
            MockHttpServletRequest staleReq = new MockHttpServletRequest();
            staleReq.setRemoteAddr("127.0.0.1");
            staleReq.setAttribute("pf.userId", creatorId);
            staleReq.addHeader("Last-Event-ID", cursorAfterFirst);
            CapturingSseEmitter staleEmitter = (CapturingSseEmitter) controller.danmuStream(
                    videoId, null, null, null, staleReq);
            String staleJoined = String.join("\n", staleEmitter.payloads);
            assertTrue(staleJoined.contains("version_changed"), "old version reconnect must notify version_changed");
            assertTrue(staleJoined.contains("RELOAD_REQUIRED"));
            assertFalse(staleJoined.contains("第二条弹幕"), "old version danmu must never leak into v2 stream");

            // Restore v1 for comment & feedback verification
            db.update("UPDATE pf_public_video SET source_version=1 WHERE id=?", videoId);

            // 3. Versioned comment count cache + CHAR(36) afterReplyId keyset pagination
            Map<String, Object> root1 = community.postComment(
                    viewerId, videoId, 1L, "请问 20 分钟后的性能压测是在真实 Docker 库上跑的吗？", null, null);
            String rootId = String.valueOf(root1.get("comment_id"));
            List<String> replyIds = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                Map<String, Object> reply = community.postComment(
                        i % 2 == 0 ? creatorId : viewerId, videoId, 1L, "楼中楼回复 #" + i, rootId, null);
                replyIds.add(String.valueOf(reply.get("comment_id")));
            }
            Map<String, Object> firstCommentPage = community.listComments(videoId, viewerId, "latest");
            assertEquals(4, ((Number) firstCommentPage.get("total_active")).intValue());
            assertEquals(1, ((Number) firstCommentPage.get("total_roots")).intValue());
            // Second root comment bumps comment_revision -> cache switches keyspace with zero stale read
            community.postComment(creatorId, videoId, 1L, "补充一条根评，核实版本化计数缓存立即刷新", null, null);
            Map<String, Object> secondCommentPage = community.listComments(videoId, viewerId, "latest");
            assertEquals(5, ((Number) secondCommentPage.get("total_active")).intValue());
            assertEquals(2, ((Number) secondCommentPage.get("total_roots")).intValue());

            // Keyset reply pagination via String afterReplyId across 2 pages (2 + 1 = 3, zero dup/drop)
            Map<String, Object> replyPage1 = community.listReplies(videoId, rootId, viewerId, null, "", 2);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> page1Items = (List<Map<String, Object>>) replyPage1.get("items");
            assertEquals(2, page1Items.size());
            String nextAfter = String.valueOf(replyPage1.get("next_after_reply_id"));
            assertNotNull(nextAfter);
            Map<String, Object> replyPage2 = community.listReplies(videoId, rootId, viewerId, null, nextAfter, 2);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> page2Items = (List<Map<String, Object>>) replyPage2.get("items");
            assertEquals(1, page2Items.size());
            Set<String> seenReplies = new HashSet<>();
            page1Items.forEach(item -> seenReplies.add(String.valueOf(item.get("comment_id"))));
            page2Items.forEach(item -> seenReplies.add(String.valueOf(item.get("comment_id"))));
            assertEquals(Set.copyOf(replyIds), seenReplies, "CHAR(36) afterReplyId must cover all replies without dup");

            // 4. Creator feedback report consistency across generate / latest / HTML export
            CommentWatchService watch = new CommentWatchService(
                    db, tx, MAPPER, new CommentWatchFastPath(new CommentWatchGuard()), java.time.Clock.systemUTC());
            Map<String, Object> generated = watch.generateFeedbackReport(creatorId, videoId);
            Map<String, Object> refreshed = watch.latestFeedbackReport(creatorId, videoId);
            String html = watch.feedbackReportHtml(creatorId, videoId);
            assertNotNull(generated.get("snapshot_id"));
            assertEquals(generated.get("snapshot_id"), refreshed.get("snapshot_id"));
            assertEquals(generated.get("raw_counts"), refreshed.get("raw_counts"));
            assertEquals(generated.get("filtered_counts"), refreshed.get("filtered_counts"));
            assertEquals(generated.get("selected_counts"), refreshed.get("selected_counts"));
            assertTrue(html.contains(String.valueOf(generated.get("snapshot_id"))));
            assertTrue(html.contains("raw_counts"));
            assertTrue(html.contains("filtered_counts"));
            assertTrue(html.contains("selected_counts"));
        } finally {
            if (videos != null) {
                videos.stopHeartbeats();
            }
            db.update("DELETE FROM pf_creator_feedback_report WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_feedback_snapshot WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_comment_like WHERE comment_id IN "
                    + "(SELECT id FROM pf_video_comment WHERE video_id=?)", videoId);
            db.update("DELETE FROM pf_video_comment WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_danmu_rate WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_danmu WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_daily_stats WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_stats WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
            db.update("DELETE FROM pf_user WHERE username IN (?,?)", creatorName, viewerName);
            redisFactory.destroy();
            try (var walk = Files.walk(probeDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }
}
