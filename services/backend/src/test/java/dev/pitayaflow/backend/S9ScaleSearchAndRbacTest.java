package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import dev.pitayaflow.backend.community.NotificationService;
import dev.pitayaflow.backend.search.GlobalSearchService;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

final class S9ScaleSearchAndRbacTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final class RecordingEmitter extends SseEmitter {
        final List<String> events = new CopyOnWriteArrayList<>();

        RecordingEmitter(long timeout) {
            super(timeout);
        }

        @Override
        public void send(SseEventBuilder builder) {
            for (var item : builder.build()) {
                events.add(String.valueOf(item.getData()));
            }
        }
    }

    @Test
    void danmuBroadcasterRelaysCrossInstanceViaRedisAndDropsSelfEcho() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        DanmuRoomBroadcaster nodeA = new DanmuRoomBroadcaster(
                16, 64, 60_000L, 1, 64, 8, 4, RecordingEmitter::new, null, redis, MAPPER);
        DanmuRoomBroadcaster nodeB = new DanmuRoomBroadcaster(
                16, 64, 60_000L, 1, 64, 8, 4, RecordingEmitter::new, null, redis, MAPPER);

        RecordingEmitter subB = (RecordingEmitter) nodeB.subscribe("vid-cross-1", 10L, "127.0.0.1");
        nodeA.publish("vid-cross-1", Map.of("danmu_id", "dm-1", "text", "跨节点弹幕实测", "playback_ms", 4200));

        ArgumentCaptor<String> wireCaptor = ArgumentCaptor.forClass(String.class);
        verify(redis).convertAndSend(eq(DanmuRoomBroadcaster.REDIS_DANMU_CHANNEL), wireCaptor.capture());

        // Node A ignores its own self-origin echo; Node B delivers to its SSE subscriber!
        assertFalse(nodeA.onRedisBroadcastMessage(wireCaptor.getValue()));
        assertTrue(nodeB.onRedisBroadcastMessage(wireCaptor.getValue()));
        assertTrue(subB.events.stream().anyMatch(e -> e.contains("跨节点弹幕实测")));
    }

    @Test
    void multiAdminRbacPromotesDemotesAndProtectsLastAdmin() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        IdentityService identity = new IdentityService(db, redis, "", (raw, hash) -> true);

        // Caller is ADMIN
        when(db.queryForList("SELECT role FROM pf_user WHERE id=?", String.class, 1L)).thenReturn(List.of("ADMIN"));
        // Cannot demote self
        ApiError selfErr = assertThrows(ApiError.class, () -> identity.updateRole(1L, 1L, "USER"));
        assertEquals("CANNOT_DEMOTE_SELF", selfErr.getReason());

        // Last admin protection when demoting user 2 who is the only active admin
        when(db.queryForList(contains("SELECT id,username,role,disabled_at FROM pf_user WHERE id=? FOR UPDATE"), eq(2L)))
                .thenReturn(List.of(Map.of("id", 2L, "username", "ops", "role", "ADMIN")));
        when(db.queryForObject("SELECT COUNT(*) FROM pf_user WHERE role='ADMIN' AND disabled_at IS NULL", Integer.class))
                .thenReturn(1);
        ApiError lastAdminErr = assertThrows(ApiError.class, () -> identity.updateRole(1L, 2L, "USER"));
        assertEquals(409, lastAdminErr.getStatusCode().value());
        assertEquals("LAST_ADMIN_PROTECTED", lastAdminErr.getReason());

        // Promote normal user 3 to ADMIN succeeds
        when(db.queryForList(contains("SELECT id,username,role,disabled_at FROM pf_user WHERE id=? FOR UPDATE"), eq(3L)))
                .thenReturn(List.of(Map.of("id", 3L, "username", "bob", "role", "USER")));
        when(db.queryForObject("SELECT token_epoch FROM pf_user WHERE id=?", Long.class, 3L)).thenReturn(2L);
        Map<String, Object> promoted = identity.updateRole(1L, 3L, "ADMIN");
        assertEquals("ADMIN", promoted.get("role"));
        verify(db).update("UPDATE pf_user SET role=?,token_epoch=token_epoch+1 WHERE id=?", "ADMIN", 3L);
    }

    @Test
    void globalSearchUsesFulltextBooleanQueryAndIsolatesPrivateInterviews() {
        assertEquals("+redis +缓存击穿", GlobalSearchService.toBooleanFulltextQuery("Redis + 缓存击穿!"));
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(contains("MATCH(v.title) AGAINST"), anyString(), anyString(), eq(10)))
                .thenReturn(List.of(Map.of("video_id", "v1", "title", "Redis 缓存实战", "score", 2.4)));
        when(db.queryForList(contains("MATCH(s.text_content) AGAINST"), anyString(), anyString(), eq(10)))
                .thenReturn(List.of(Map.of("segment_id", 11L, "video_id", "v1", "snippet", "互斥锁防击穿")));
        when(db.queryForList(contains("FROM pf_media m WHERE m.owner_id = ?"), eq(7L), anyString(), eq(10)))
                .thenReturn(List.of(Map.of("media_id", "m1", "filename", "redis-interview.wav")));

        GlobalSearchService service = new GlobalSearchService(db);
        // Anonymous search MUST NEVER query private pf_media!
        Map<String, Object> anon = service.search(null, "Redis 缓存", "all", 10);
        assertEquals("MYSQL_NGRAM_FULLTEXT", anon.get("engine"));
        assertEquals(2, anon.get("total_hits"));
        verify(db, never()).queryForList(contains("FROM pf_media"), any(), any(), any());

        // Authenticated user gets their own matching private interviews too
        Map<String, Object> authed = service.search(7L, "Redis 缓存", "all", 10);
        assertEquals(3, authed.get("total_hits"));
    }

    @Test
    void commentWatchP1BPrioritizesCorrectionsOverQuestionsOverPraiseAndChatter() {
        CommentWatchFastPath router = new CommentWatchFastPath(new CommentWatchGuard());
        var correction = router.classify("第 5 分钟这里 B+树 的结论讲错了，叶子节点才存指针", null, false);
        var negative = router.classify("声音太小而且画面太糊了看不清代码", null, false);
        var question = router.classify("请问 ReadView 在 RC 和 RR 下有什么区别？", null, false);
        var praise = router.classify("讲得太好了，已三连收藏！", null, false);
        var chatter = router.classify("666", null, false);

        assertTrue(correction.priorityScore() > negative.priorityScore());
        assertTrue(negative.priorityScore() > question.priorityScore());
        assertTrue(question.priorityScore() > praise.priorityScore());
        assertTrue(praise.priorityScore() > chatter.priorityScore());
        assertEquals("FACTUAL_CORRECTION_RISK", correction.riskReason());
        assertEquals("EXPERIENCE_COMPLAINT_RISK", negative.riskReason());
        assertEquals("NONE", praise.riskReason());
    }

    @Test
    void notificationsAndOutboxRetentionAndPrometheusGuardBehaveSafely() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        NotificationService notifications = new NotificationService(db);
        String id = notifications.notifyUser(5L, "COMMENT_REPLY", "新回复", "感谢指正", "/creator");
        assertFalse(id.isBlank());
        verify(db).update(contains("INSERT INTO pf_notification"), eq(id), eq(5L), eq("COMMENT_REPLY"), eq("新回复"), eq("感谢指正"), eq("/creator"));

        OutboxPublisher outbox = new OutboxPublisher(db, null);
        when(db.update(contains("DELETE FROM pf_outbox WHERE delivered_at IS NOT NULL"))).thenReturn(42);
        assertEquals(42, outbox.purgeExpiredDeliveredRows());

        IdentityService identity = mock(IdentityService.class);
        IdentityFilter filter = new IdentityFilter(identity);
        // Loopback scraper allowed for /actuator/prometheus
        MockHttpServletRequest localReq = new MockHttpServletRequest("GET", "/actuator/prometheus");
        localReq.setRemoteAddr("127.0.0.1");
        MockHttpServletResponse localRes = new MockHttpServletResponse();
        filter.doFilter(localReq, localRes, new MockFilterChain());
        assertEquals(200, localRes.getStatus());

        // External unauthenticated scraper rejected on /actuator/prometheus
        when(identity.resolve(null)).thenThrow(ApiError.unauthorized());
        MockHttpServletRequest extReq = new MockHttpServletRequest("GET", "/actuator/prometheus");
        extReq.setRemoteAddr("203.0.113.9");
        MockHttpServletResponse extRes = new MockHttpServletResponse();
        filter.doFilter(extReq, extRes, new MockFilterChain());
        assertEquals(401, extRes.getStatus());
    }
}
