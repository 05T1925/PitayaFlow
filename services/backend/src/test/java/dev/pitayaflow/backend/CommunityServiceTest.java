package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.pitayaflow.backend.community.CommentWatchIntake;
import dev.pitayaflow.backend.community.CommunityController;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class CommunityServiceTest {

    @Test
    void channelsFeedAndChannelBindingEnforceOwnershipAndValidation() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        CommunityService service = new CommunityService(db, passThroughTransaction());
        DanmuRoomBroadcaster broadcaster = new DanmuRoomBroadcaster(8, 60_000L, 10, 50, SseEmitter::new);

        when(db.queryForList(contains("FROM pf_channel ORDER BY sort_order")))
                .thenReturn(List.of(
                        channelRow("interview-review", "面试复盘", 10),
                        channelRow("backend-arch", "后端架构", 20),
                        channelRow("ai-agent", "AI 与 Agent", 30),
                        channelRow("algorithms", "算法与数据结构", 40),
                        channelRow("frontend-ui", "前端与工程", 50),
                        channelRow("career-notes", "求职经验", 60)));

        List<Map<String, Object>> channels = service.listChannels();
        assertEquals(6, channels.size());
        assertEquals("interview-review", channels.getFirst().get("slug"));
        assertEquals("career-notes", channels.getLast().get("slug"));

        // Feed with channel + query + pagination probe row.
        Map<String, Object> v1 = feedRow("vid-2", 10L, "alice", "Redis 分布式锁原理", "backend-arch", "后端架构",
                120_000L, 50L, 12L, 8L, 4L, 3L, Instant.parse("2026-12-24T10:00:00Z"));
        Map<String, Object> v2 = feedRow("vid-1", 10L, "alice", "Redis 集群故障切换", "backend-arch", "后端架构",
                90_000L, 20L, 3L, 5L, 2L, 1L, Instant.parse("2026-12-24T09:00:00Z"));
        when(db.queryForList(contains("WHERE v.status = 'PUBLISHED'"), any(Object[].class)))
                .thenReturn(List.of(v1, v2));

        Map<String, Object> feed = service.feed("backend-arch", "Redis", null, null, 1);
        assertEquals(1, feed.get("count"));
        assertEquals(true, feed.get("has_more"));
        assertEquals("vid-2", feed.get("next_before_id"));
        assertEquals("2026-12-24T10:00:00Z", feed.get("next_before_created_at"));

        // Half-cursor and invalid limit reject with 400.
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.feed(null, null, "2026-12-24T10:00:00Z", null, 10)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.feed(null, null, null, null, 0)).getStatusCode());

        // Owner binds channel successfully; non-owner receives 404; unknown slug receives 400.
        when(db.queryForList(contains("FROM pf_public_video WHERE id=? AND owner_id=?"), eq("vid-2"), eq(10L)))
                .thenReturn(List.of(Map.of("id", "vid-2", "owner_id", 10L, "status", "PUBLISHED")));
        when(db.queryForList(contains("FROM pf_channel WHERE slug=?"), eq("backend-arch")))
                .thenReturn(List.of(Map.of("slug", "backend-arch", "name", "后端架构")));
        Map<String, Object> bound = service.bindVideoChannel(10L, "vid-2", "backend-arch");
        assertEquals("backend-arch", bound.get("channel_slug"));
        assertEquals("后端架构", bound.get("channel_name"));
        verify(db).update(contains("INSERT INTO pf_video_channel"), eq("vid-2"), eq("backend-arch"));

        when(db.queryForList(contains("FROM pf_public_video WHERE id=? AND owner_id=?"), eq("vid-2"), eq(99L)))
                .thenReturn(List.of());
        assertEquals(HttpStatus.NOT_FOUND,
                assertThrows(ApiError.class, () -> service.bindVideoChannel(99L, "vid-2", "backend-arch")).getStatusCode());

        when(db.queryForList(contains("FROM pf_channel WHERE slug=?"), eq("nonexistent")))
                .thenReturn(List.of());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.bindVideoChannel(10L, "vid-2", "nonexistent")).getStatusCode());

        // Controller MockMvc wiring check.
        var mvc = MockMvcBuilders.standaloneSetup(new CommunityController(service, broadcaster)).build();
        mvc.perform(get("/api/v1/community/channels"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(6))
                .andExpect(jsonPath("$.items[0].slug").value("interview-review"));
        mvc.perform(put("/api/v1/community/videos/vid-2/channel")
                        .requestAttr("pf_user_id", 10L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"channel_slug\":\"backend-arch\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.channel_slug").value("backend-arch"));
    }

    @Test
    void reactionsFollowSelfFollowRejectionAndUserSpaceWorkProperly() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        CommunityService service = new CommunityService(db, passThroughTransaction());
        DanmuRoomBroadcaster broadcaster = new DanmuRoomBroadcaster(8, 60_000L, 10, 50, SseEmitter::new);

        // Published video allows idempotent LIKE & FAVORITE toggle.
        when(db.queryForList(contains("FROM pf_public_video WHERE id=? AND status='PUBLISHED'"), eq("vid-1")))
                .thenReturn(List.of(Map.of("id", "vid-1")));
        when(db.queryForObject(contains("FROM pf_video_reaction WHERE video_id=? AND kind=?"), eq(Long.class), eq("vid-1"), eq("LIKE")))
                .thenReturn(1L, 0L);
        when(db.queryForObject(contains("FROM pf_video_reaction WHERE video_id=? AND kind=?"), eq(Long.class), eq("vid-1"), eq("FAVORITE")))
                .thenReturn(3L);

        Map<String, Object> liked = service.addReaction(7L, "vid-1", "like");
        assertEquals("LIKE", liked.get("kind"));
        assertEquals(true, liked.get("active"));
        assertEquals(1L, liked.get("count"));

        Map<String, Object> unliked = service.removeReaction(7L, "vid-1", "LIKE");
        assertEquals(false, unliked.get("active"));
        assertEquals(0L, unliked.get("count"));

        Map<String, Object> fav = service.addReaction(7L, "vid-1", "FAVORITE");
        assertEquals(3L, fav.get("count"));

        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.addReaction(7L, "vid-1", "DISLIKE")).getStatusCode());

        // Follow forbids following yourself (400).
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.follow(7L, 7L)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.unfollow(7L, 7L)).getStatusCode());

        // Only a current publisher can be followed.
        when(db.queryForObject(contains("FROM pf_public_video WHERE owner_id=? AND status='PUBLISHED'"), eq(Long.class), eq(42L)))
                .thenReturn(2L);
        when(db.queryForObject(contains("FROM pf_user_follow WHERE followee_id=?"), eq(Long.class), eq(42L)))
                .thenReturn(15L);
        Map<String, Object> followed = service.follow(7L, 42L);
        assertEquals(true, followed.get("following"));
        assertEquals(15L, followed.get("follower_count"));
        verify(db).update(contains("INSERT INTO pf_user_follow"), eq(7L), eq(42L));

        // User public space aggregates published videos and social counts.
        when(db.queryForList(contains("FROM pf_user WHERE id=?"), eq(42L)))
                .thenReturn(List.of(Map.of("id", 42L, "username", "creator_42", "bio", "后端架构与分布式课程", "created_at", Timestamp.from(Instant.now()))));
        when(db.queryForObject(contains("FROM pf_public_video WHERE owner_id=? AND status='PUBLISHED'"), eq(Long.class), eq(42L)))
                .thenReturn(2L);
        when(db.queryForObject(contains("FROM pf_user_follow WHERE follower_id=?"), eq(Long.class), eq(42L)))
                .thenReturn(4L);
        when(db.queryForObject(contains("WHERE follower_id=? AND followee_id=?"), eq(Long.class), eq(7L), eq(42L)))
                .thenReturn(1L);
        when(db.queryForList(contains("WHERE v.owner_id=? AND v.status='PUBLISHED'"), eq(42L)))
                .thenReturn(List.of(feedRow("vid-1", 42L, "creator_42", "并发编程实战", "backend-arch", "后端架构",
                        100_000L, 10L, 2L, 9L, 3L, 1L, Instant.parse("2026-12-24T08:00:00Z"))));

        var mvc = MockMvcBuilders.standaloneSetup(new CommunityController(service, broadcaster)).build();
        mvc.perform(get("/api/v1/community/users/42/space").requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("creator_42"))
                .andExpect(jsonPath("$.public_video_count").value(2))
                .andExpect(jsonPath("$.follower_count").value(15))
                .andExpect(jsonPath("$.following_count").value(4))
                .andExpect(jsonPath("$.viewer_following").value(true))
                .andExpect(jsonPath("$.videos[0].video_id").value("vid-1"));
    }

    @Test
    void privateOnlyAndWithdrawnProfilesStayPrivateEvenForSignedInViewers() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        CommunityService service = new CommunityService(db, passThroughTransaction());
        when(db.queryForList(contains("FROM pf_user WHERE id=?"), eq(42L)))
                .thenReturn(List.of(Map.of("id", 42L, "username", "private")));
        when(db.queryForObject(contains("FROM pf_public_video WHERE owner_id=? AND status='PUBLISHED'"), eq(Long.class), eq(42L)))
                .thenReturn(0L, 0L, 0L, 0L, 1L, 0L);
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ApiError.class, () -> service.userSpace(42L, null)).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ApiError.class, () -> service.userSpace(42L, 2L)).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ApiError.class, () -> service.follow(2L, 42L)).getStatusCode());
        assertEquals("private", service.userSpace(42L, 42L).get("username"));
        assertEquals("private", service.userSpace(42L, null).get("username"));
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ApiError.class, () -> service.userSpace(42L, null)).getStatusCode());
    }

    @Test
    void watchHistoryClampsPositionWithinBoundsWithoutLockingVideoRow() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        CommunityService service = new CommunityService(db, passThroughTransaction());
        DanmuRoomBroadcaster broadcaster = new DanmuRoomBroadcaster(8, 60_000L, 10, 50, SseEmitter::new);

        when(db.queryForList(contains("SELECT id, duration_ms, source_version FROM pf_public_video WHERE id=? AND status='PUBLISHED'"), eq("vid-60s")))
                .thenReturn(List.of(Map.of("id", "vid-60s", "source_version", 1L, "duration_ms", 60_000L)));

        assertEquals(HttpStatus.CONFLICT,
                assertThrows(ApiError.class, () -> service.upsertWatchHistory(7L, "vid-60s", 2L, 5000L, null, false)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.upsertWatchHistory(7L, "vid-60s", 0L, 5000L, null, false)).getStatusCode());

        // Upper bound clamping: 999_999 -> 60_000, completed = true.
        Map<String, Object> clampedHigh = service.upsertWatchHistory(7L, "vid-60s", 1L, 999_999L, 999_999L, false);
        assertEquals(60_000L, clampedHigh.get("position_ms"));
        assertEquals(60_000L, clampedHigh.get("duration_ms"));
        assertEquals(true, clampedHigh.get("completed"));
        assertEquals(true, clampedHigh.get("clamped"));
        verify(db).update(contains("INSERT INTO pf_watch_history"),
                eq(7L), eq("vid-60s"), eq(60_000L), eq(60_000L), eq(true), eq(1L));
        // Ensure no locking query was issued against pf_public_video.
        verify(db, never()).queryForList(contains("FOR UPDATE"), any(Object[].class));

        // Lower bound clamping: -500 -> 0.
        Map<String, Object> clampedLow = service.upsertWatchHistory(7L, "vid-60s", 1L, -500L, null, false);
        assertEquals(0L, clampedLow.get("position_ms"));
        assertEquals(false, clampedLow.get("completed"));
        assertEquals(true, clampedLow.get("clamped"));

        // Zero-duration video clamps position to 0.
        when(db.queryForList(contains("SELECT id, duration_ms, source_version FROM pf_public_video WHERE id=? AND status='PUBLISHED'"), eq("vid-0")))
                .thenReturn(List.of(Map.of("id", "vid-0", "source_version", 1L, "duration_ms", 0L)));
        Map<String, Object> zeroDur = service.upsertWatchHistory(7L, "vid-0", 1L, 5000L, 0L, null);
        assertEquals(0L, zeroDur.get("position_ms"));
        assertEquals(0L, zeroDur.get("duration_ms"));

        // List recent history hides withdrawn video title/cover.
        Map<String, Object> publishedHist = new LinkedHashMap<>();
        publishedHist.put("video_id", "vid-60s");
        publishedHist.put("position_ms", 30_000L);
        publishedHist.put("duration_ms", 60_000L);
        publishedHist.put("completed", false);
        publishedHist.put("updated_at", Timestamp.from(Instant.parse("2026-12-24T11:00:00Z")));
        publishedHist.put("title", "JVM 垃圾回收");
        publishedHist.put("video_status", "PUBLISHED");
        publishedHist.put("cover_key", "cover/1");
        publishedHist.put("cover_version", 1L);

        Map<String, Object> withdrawnHist = new LinkedHashMap<>();
        withdrawnHist.put("video_id", "vid-old");
        withdrawnHist.put("position_ms", 5_000L);
        withdrawnHist.put("duration_ms", 20_000L);
        withdrawnHist.put("completed", false);
        withdrawnHist.put("updated_at", Timestamp.from(Instant.parse("2026-12-23T11:00:00Z")));
        withdrawnHist.put("title", "已下架视频");
        withdrawnHist.put("video_status", "WITHDRAWN");
        withdrawnHist.put("cover_key", "cover/old");
        withdrawnHist.put("cover_version", 1L);

        when(db.queryForList(contains("FROM pf_watch_history h"), eq(7L), eq(30)))
                .thenReturn(List.of(publishedHist, withdrawnHist));

        var mvc = MockMvcBuilders.standaloneSetup(new CommunityController(service, broadcaster)).build();
        mvc.perform(get("/api/v1/community/history").requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(2))
                .andExpect(jsonPath("$.items[0].available").value(true))
                .andExpect(jsonPath("$.items[0].title").value("JVM 垃圾回收"))
                .andExpect(jsonPath("$.items[1].available").value(false))
                .andExpect(jsonPath("$.items[1].title").doesNotExist());
    }

    @Test
    @SuppressWarnings("unchecked")
    void nestedCommentsTriggerWatchIntakeAndEnforceDeleteAuthorization() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        CommentWatchIntake intake = mock(CommentWatchIntake.class);
        CommunityService service = new CommunityService(db, passThroughTransaction(), intake);
        DanmuRoomBroadcaster broadcaster = new DanmuRoomBroadcaster(8, 60_000L, 10, 50, SseEmitter::new);

        // Video owned by creator 10.
        when(db.queryForList(contains("SELECT id, owner_id, source_version FROM pf_public_video WHERE id=? AND status='PUBLISHED'"), eq("vid-1")))
                .thenReturn(List.of(Map.of("id", "vid-1", "source_version", 1L, "owner_id", 10L)));

        assertEquals(HttpStatus.CONFLICT, assertThrows(ApiError.class,
                () -> service.postComment(21L, "vid-1", 2L, "过期评论", null, null)).getStatusCode());
        // Viewer 21 posts top-level comment -> triggers comment-watch intake.
        Map<String, Object> rootComment = service.postComment(21L, "vid-1", 1L, "请问这里分布式锁怎么续期？", null, null);
        String rootId = String.valueOf(rootComment.get("comment_id"));
        assertEquals(rootId, rootComment.get("root_id"));
        assertNull(rootComment.get("parent_id"));
        verify(intake).onCommentPublished("vid-1", 10L, rootId, 21L, "请问这里分布式锁怎么续期？");

        // Viewer 22 replies to root comment -> inherits root_id and reply_to_user_id = 21.
        when(db.queryForList(contains("FROM pf_video_comment WHERE id=? AND video_id=?"), eq(rootId), eq("vid-1"), eq(1L)))
                .thenReturn(List.of(Map.of("id", rootId, "author_id", 21L, "root_id", rootId, "status", "ACTIVE")));
        Map<String, Object> childReply = service.postComment(22L, "vid-1", 1L, "Redisson WatchDog 自动续期", rootId, null);
        String childId = String.valueOf(childReply.get("comment_id"));
        assertEquals(rootId, childReply.get("root_id"));
        assertEquals(rootId, childReply.get("parent_id"));
        assertEquals(21L, childReply.get("reply_to_user_id"));

        // Creator 10 posting their own reply does NOT trigger watch intake.
        when(db.queryForObject(contains("FROM pf_video_comment WHERE video_id=? AND author_id=?"), eq(Long.class), eq("vid-1"), eq(22L), eq(1L), eq(rootId)))
                .thenReturn(1L);
        service.postComment(10L, "vid-1", 1L, "感谢补充，下期展开讲 WatchDog", rootId, 22L);
        verify(intake, times(2)).onCommentPublished(anyString(), eq(10L), anyString(), any(Long.class), anyString());

        // Unknown reply_to_user_id is rejected with 400.
        when(db.queryForObject(contains("FROM pf_video_comment WHERE video_id=? AND author_id=?"), eq(Long.class), eq("vid-1"), eq(99999L), eq(1L), eq(rootId)))
                .thenReturn(0L);
        // A private user with no active comment in this thread is not a reply target.
        when(db.queryForObject(contains("FROM pf_user WHERE id=?"), eq(Long.class), eq(99999L)))
                .thenReturn(1L);
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.postComment(10L, "vid-1", 1L, "无效回复目标", rootId, 99999L)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.postComment(10L, "vid-1", 1L, "非法用户ID", rootId, -1L)).getStatusCode());

        // Comment tree listing builds nested replies and keeps deleted root only when active reply exists.
        when(db.queryForList(contains("SELECT id FROM pf_public_video WHERE id=? AND status='PUBLISHED'"), eq("vid-1")))
                .thenReturn(List.of(Map.of("id", "vid-1")));
        Map<String, Object> rowRoot = commentRow(rootId, "vid-1", 21L, "learner21", null, rootId, null, null,
                "请问这里分布式锁怎么续期？", "ACTIVE", Instant.parse("2026-12-24T10:00:00Z"));
        Map<String, Object> rowChild = commentRow(childId, "vid-1", 22L, "learner22", rootId, rootId, 21L, "learner21",
                "Redisson WatchDog 自动续期", "ACTIVE", Instant.parse("2026-12-24T10:01:00Z"));
        when(db.queryForList(contains("SELECT id, owner_id, source_version, comment_revision"), eq("vid-1")))
                .thenReturn(List.of(Map.of("id", "vid-1", "source_version", 1L, "owner_id", 10L)));
        when(db.queryForList(contains("FROM pf_video_comment c"), eq("vid-1"), eq(1L), eq(21)))
                .thenReturn(List.of(rowRoot));
        rowChild.put("reply_count", 1);
        when(db.queryForList(contains("WITH ranked"), eq("vid-1"), eq(1L), eq(rootId), eq(2)))
                .thenReturn(List.of(rowChild));
        when(db.queryForObject(contains("FROM pf_video_comment WHERE video_id=? AND source_version=?"),
                eq(Long.class), eq("vid-1"), eq(1L))).thenReturn(2L);

        Map<String, Object> tree = service.listComments("vid-1");
        assertEquals(1, tree.get("count"));
        assertEquals(2, tree.get("total_active"));
        List<Map<String, Object>> items = (List<Map<String, Object>>) tree.get("items");
        List<Map<String, Object>> replies = (List<Map<String, Object>>) items.getFirst().get("replies");
        assertEquals(1, replies.size());
        assertEquals(childId, replies.getFirst().get("comment_id"));

        // Delete authorization: unrelated user 99 gets 403; comment author 21 and video owner 10 succeed.
        when(db.queryForList(contains("FROM pf_video_comment WHERE id=?"), eq(rootId)))
                .thenReturn(List.of(Map.of("video_id", "vid-1", "author_id", 21L, "source_version", 1L)));
        when(db.queryForList(contains("FROM pf_public_video WHERE id=? FOR UPDATE"), eq("vid-1")))
                .thenReturn(List.of(Map.of("owner_id", 10L, "source_version", 1L)));
        when(db.update(contains("UPDATE pf_video_comment SET status='DELETED'"), eq(rootId)))
                .thenReturn(1, 0);
        when(db.update(contains("UPDATE pf_public_video SET feedback_revision"), eq("vid-1"), eq(1L)))
                .thenReturn(1);
        ApiError forbidden = assertThrows(ApiError.class, () -> service.deleteComment(99L, rootId));
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());

        Map<String, Object> deletedByAuthor = service.deleteComment(21L, rootId);
        assertEquals("DELETED", deletedByAuthor.get("status"));
        Map<String, Object> deletedByVideoOwner = service.deleteComment(10L, rootId);
        assertEquals("DELETED", deletedByVideoOwner.get("status"));
        verify(db, times(1)).update(contains("UPDATE pf_public_video SET feedback_revision"), eq("vid-1"), eq(1L));

        // Controller MockMvc endpoints for post and delete.
        var mvc = MockMvcBuilders.standaloneSetup(new CommunityController(service, broadcaster)).build();
        mvc.perform(post("/api/v1/community/videos/vid-1/comments")
                        .requestAttr("pf_user_id", 21L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source_version\":1,\"body\":\"干货满满\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        mvc.perform(delete("/api/v1/community/comments/" + rootId).requestAttr("pf_user_id", 99L))
                .andExpect(status().isForbidden());
    }

    @Test
    void danmuBroadcasterEnforcesRoomCapMicroBatchesAndPrunesBrokenEmitters() throws Exception {
        List<SseEmitter> created = new ArrayList<>();
        AtomicInteger seq = new AtomicInteger(0);
        SseEmitter healthyEmitter = mock(SseEmitter.class);
        SseEmitter brokenEmitter = mock(SseEmitter.class);

        DanmuRoomBroadcaster broadcaster = new DanmuRoomBroadcaster(
                2,
                60_000L,
                10,
                50,
                timeout -> {
                    SseEmitter chosen = seq.getAndIncrement() == 0 ? healthyEmitter : brokenEmitter;
                    created.add(chosen);
                    return chosen;
                });

        // Two subscribers join room; third hits per-room limit (429).
        assertNotNull(broadcaster.subscribe("vid-live"));
        assertNotNull(broadcaster.subscribe("vid-live"));
        assertEquals(2, broadcaster.subscriberCount("vid-live"));
        ApiError capError = assertThrows(ApiError.class, () -> broadcaster.subscribe("vid-live"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, capError.getStatusCode());

        // Publishing to an empty room is ignored (no memory accumulation).
        assertFalse(broadcaster.publish("vid-nobody", Map.of("danmu_id", 1L, "text", "hello")));
        assertEquals(0, broadcaster.pendingCount("vid-nobody"));

        // Simulate broken second subscriber failing on batch send.
        doThrow(new IOException("broken pipe")).when(brokenEmitter).send(any(SseEmitter.SseEventBuilder.class));

        assertTrue(broadcaster.publish("vid-live", Map.of("danmu_id", 101L, "playback_ms", 12_000L, "text", "高能预警")));
        assertTrue(broadcaster.publish("vid-live", Map.of("danmu_id", 102L, "playback_ms", 12_500L, "text", "这里很关键")));
        assertEquals(2, broadcaster.pendingCount("vid-live"));

        int flushed = broadcaster.flushRoom("vid-live");
        assertEquals(2, flushed);
        assertEquals(0, broadcaster.pendingCount("vid-live"));
        // Broken emitter was pruned; healthy emitter stays subscribed and received connected + batch.
        assertEquals(1, broadcaster.subscriberCount("vid-live"));
        verify(healthyEmitter, times(2)).send(any(SseEmitter.SseEventBuilder.class));
        verify(brokenEmitter).complete();

        // Controller stream endpoint validates published video before subscribing.
        JdbcTemplate db = mock(JdbcTemplate.class);
        CommunityService service = new CommunityService(db, passThroughTransaction());
        DanmuRoomBroadcaster realBroadcaster = new DanmuRoomBroadcaster(4, 60_000L, 10, 50, SseEmitter::new);
        when(db.queryForList(contains("SELECT id FROM pf_public_video WHERE id=? AND status='PUBLISHED'"), eq("vid-live")))
                .thenReturn(List.of(Map.of("id", "vid-live")));
        when(db.queryForList(contains("SELECT id FROM pf_public_video WHERE id=? AND status='PUBLISHED'"), eq("vid-draft")))
                .thenReturn(List.of());

        var mvc = MockMvcBuilders.standaloneSetup(new CommunityController(service, realBroadcaster)).build();
        mvc.perform(get("/api/v1/community/videos/vid-live/danmu/stream"))
                .andExpect(status().isOk());
        assertEquals(1, realBroadcaster.subscriberCount("vid-live"));
        mvc.perform(get("/api/v1/community/videos/vid-draft/danmu/stream"))
                .andExpect(status().isNotFound());

        realBroadcaster.shutdown();
        assertEquals(0, realBroadcaster.activeRoomCount());
    }

    @Test
    void c06AnonymousDanmuStreamEnforcesPerIpAndRoomCapsWithoutBlockingSignedInUsers() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        CommunityService service = new CommunityService(db, passThroughTransaction());
        when(db.queryForList(contains("SELECT id FROM pf_public_video WHERE id=? AND status='PUBLISHED'"), eq("vid-pub")))
                .thenReturn(List.of(Map.of("id", "vid-pub")));

        // Default per-IP anonymous cap is 4; room cap is 256.
        DanmuRoomBroadcaster broadcaster = new DanmuRoomBroadcaster(256, 60_000L, 10, 50, SseEmitter::new);
        var mvc = MockMvcBuilders.standaloneSetup(new CommunityController(service, broadcaster))
                .setControllerAdvice(new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES))
                .build();

        // 4 anonymous streams from the same IP succeed; 5th is rejected with 429 DANMU_ANON_LIMIT.
        for (int i = 0; i < 4; i++) {
            mvc.perform(get("/api/v1/community/videos/vid-pub/danmu/stream")
                            .with(req -> { req.setRemoteAddr("198.51.100.7"); return req; }))
                    .andExpect(status().isOk());
        }
        mvc.perform(get("/api/v1/community/videos/vid-pub/danmu/stream")
                        .with(req -> { req.setRemoteAddr("198.51.100.7"); return req; }))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("DANMU_ANON_LIMIT"));

        // Signed-in user from the exact same IP is NEVER blocked by the anonymous IP quota.
        mvc.perform(get("/api/v1/community/videos/vid-pub/danmu/stream")
                        .requestAttr("pf_user_id", 42L)
                        .with(req -> { req.setRemoteAddr("198.51.100.7"); return req; }))
                .andExpect(status().isOk());

        // Anonymous users from other IPs can still connect up to the room anonymous cap (64),
        // while total room capacity (256) remains reserved for signed-in users.
        for (int i = 4; i < 64; i++) {
            String ip = "198.51.101." + i;
            mvc.perform(get("/api/v1/community/videos/vid-pub/danmu/stream")
                            .with(req -> { req.setRemoteAddr(ip); return req; }))
                    .andExpect(status().isOk());
        }
        mvc.perform(get("/api/v1/community/videos/vid-pub/danmu/stream")
                        .with(req -> { req.setRemoteAddr("198.51.102.99"); return req; }))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("DANMU_ANON_LIMIT"));

        // Authenticated user still connects even when anonymous room quota is full!
        mvc.perform(get("/api/v1/community/videos/vid-pub/danmu/stream")
                        .requestAttr("pf_user_id", 43L)
                        .with(req -> { req.setRemoteAddr("198.51.102.99"); return req; }))
                .andExpect(status().isOk());

        broadcaster.shutdown();
        // After releasing all connections, the previously saturated IP can connect again.
        mvc.perform(get("/api/v1/community/videos/vid-pub/danmu/stream")
                        .with(req -> { req.setRemoteAddr("198.51.100.7"); return req; }))
                .andExpect(status().isOk());
        broadcaster.shutdown();

        // Single-emitter completion / error callback releases IP & anonymous quotas without shutdown().
        List<Runnable> completionCallbacks = new ArrayList<>();
        DanmuRoomBroadcaster releaseBroadcaster = new DanmuRoomBroadcaster(
                10, 60_000L, 10, 50, 4, 2,
                timeout -> {
                    SseEmitter stub = mock(SseEmitter.class);
                    org.mockito.Mockito.doAnswer(inv -> {
                        completionCallbacks.add(inv.getArgument(0));
                        return null;
                    }).when(stub).onCompletion(any(Runnable.class));
                    return stub;
                });
        releaseBroadcaster.subscribe("vid-pub", null, "203.0.113.5");
        releaseBroadcaster.subscribe("vid-pub", null, "203.0.113.5");
        assertEquals(2, releaseBroadcaster.anonymousIpConnectionCount("203.0.113.5"));
        assertEquals(2, releaseBroadcaster.anonymousSubscriberCount("vid-pub"));
        ApiError thirdAnon = assertThrows(ApiError.class,
                () -> releaseBroadcaster.subscribe("vid-pub", null, "203.0.113.5"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, thirdAnon.getStatusCode());
        assertEquals("anonymous danmu stream limit reached", thirdAnon.getReason());

        // Firing completion twice (e.g. error + completion race) must decrement strictly once.
        completionCallbacks.getFirst().run();
        completionCallbacks.getFirst().run();
        assertEquals(1, releaseBroadcaster.anonymousIpConnectionCount("203.0.113.5"));
        assertEquals(1, releaseBroadcaster.anonymousSubscriberCount("vid-pub"));
        // Freed slot allows reconnecting immediately.
        releaseBroadcaster.subscribe("vid-pub", null, "203.0.113.5");
        assertEquals(2, releaseBroadcaster.anonymousIpConnectionCount("203.0.113.5"));
        releaseBroadcaster.shutdown();
        assertEquals(0, releaseBroadcaster.anonymousIpConnectionCount("203.0.113.5"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void feedReturnsViewerReactionAndFollowStateAndCommentsComputeCanDeleteWithLatestPageOrder() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        CommunityService service = new CommunityService(db, passThroughTransaction());
        DanmuRoomBroadcaster broadcaster = new DanmuRoomBroadcaster(8, 60_000L, 10, 50, SseEmitter::new);

        Map<String, Object> v1 = feedRow("vid-1", 10L, "alice", "系统设计", "backend-arch", "后端架构",
                60_000L, 10L, 2L, 3L, 1L, 2L, Instant.parse("2026-12-24T10:00:00Z"));
        Map<String, Object> v2 = feedRow("vid-2", 20L, "bob", "算法模板", "algorithms", "算法与数据结构",
                90_000L, 5L, 0L, 1L, 0L, 0L, Instant.parse("2026-12-24T09:00:00Z"));
        when(db.queryForList(contains("WHERE v.status = 'PUBLISHED'"), any(Object[].class)))
                .thenReturn(List.of(v1, v2));
        when(db.queryForList(contains("FROM pf_video_reaction WHERE owner_id=?"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("video_id", "vid-1", "kind", "LIKE"),
                        Map.of("video_id", "vid-1", "kind", "FAVORITE")));
        when(db.queryForList(contains("FROM pf_user_follow WHERE follower_id=?"), any(Object[].class)))
                .thenReturn(List.of(Map.of("followee_id", 10L)));

        Map<String, Object> authedFeed = service.feed(null, null, null, null, 20, 7L);
        List<Map<String, Object>> feedItems = (List<Map<String, Object>>) authedFeed.get("items");
        assertEquals(true, feedItems.get(0).get("viewer_liked"));
        assertEquals(true, feedItems.get(0).get("viewer_favorited"));
        assertEquals(true, feedItems.get(0).get("viewer_following"));
        assertEquals(false, feedItems.get(1).get("viewer_liked"));
        assertEquals(false, feedItems.get(1).get("viewer_favorited"));
        assertEquals(false, feedItems.get(1).get("viewer_following"));

        Map<String, Object> anonFeed = service.feed(null, null, null, null, 20, null);
        List<Map<String, Object>> anonItems = (List<Map<String, Object>>) anonFeed.get("items");
        assertEquals(false, anonItems.get(0).get("viewer_liked"));
        assertEquals(false, anonItems.get(0).get("viewer_following"));

        // Apply viewer-specific permissions to a page of roots and its reply previews.
        when(db.queryForList(contains("SELECT id, owner_id, source_version, comment_revision"), eq("vid-hot")))
                .thenReturn(List.of(Map.of("id", "vid-hot", "source_version", 1L, "owner_id", 10L)));
        Map<String, Object> newerRoot = commentRow("r-new", "vid-hot", 31L, "u31", null, "r-new", null, null,
                "最新顶层评论", "ACTIVE", Instant.parse("2026-12-24T12:00:00Z"));
        Map<String, Object> olderRoot = commentRow("r-old", "vid-hot", 21L, "u21", null, "r-old", null, null,
                "较早顶层评论", "ACTIVE", Instant.parse("2026-12-24T10:00:00Z"));
        Map<String, Object> childReply = commentRow("c-reply", "vid-hot", 22L, "u22", "r-old", "r-old", 21L, "u21",
                "子回复内容", "ACTIVE", Instant.parse("2026-12-24T11:00:00Z"));
        when(db.queryForList(contains("c.created_at DESC, c.id DESC LIMIT ?"), eq("vid-hot"), eq(1L), eq(21)))
                .thenReturn(List.of(newerRoot, olderRoot));
        childReply.put("reply_count", 1);
        when(db.queryForList(contains("WITH ranked"), eq("vid-hot"), eq(1L), eq("r-new"), eq("r-old"), eq(2)))
                .thenReturn(List.of(childReply));

        // Viewer 22 is child reply author only.
        Map<String, Object> treeAs22 = service.listComments("vid-hot", 22L);
        List<Map<String, Object>> rootsAs22 = (List<Map<String, Object>>) treeAs22.get("items");
        assertEquals("r-new", rootsAs22.get(0).get("comment_id"));
        assertEquals(false, rootsAs22.get(0).get("can_delete"));
        assertEquals("r-old", rootsAs22.get(1).get("comment_id"));
        assertEquals(false, rootsAs22.get(1).get("can_delete"));
        List<Map<String, Object>> repliesAs22 = (List<Map<String, Object>>) rootsAs22.get(1).get("replies");
        assertEquals(true, repliesAs22.get(0).get("can_delete"));

        // Video owner 10 can delete every active root and reply.
        Map<String, Object> treeAsOwner = service.listComments("vid-hot", 10L);
        List<Map<String, Object>> rootsAsOwner = (List<Map<String, Object>>) treeAsOwner.get("items");
        assertEquals(true, rootsAsOwner.get(0).get("can_delete"));
        assertEquals(true, rootsAsOwner.get(1).get("can_delete"));
        assertEquals(true, ((List<Map<String, Object>>) rootsAsOwner.get(1).get("replies")).get(0).get("can_delete"));

        // Anonymous viewer sees can_delete = false everywhere.
        Map<String, Object> treeAnon = service.listComments("vid-hot", null);
        List<Map<String, Object>> rootsAnon = (List<Map<String, Object>>) treeAnon.get("items");
        assertEquals(false, rootsAnon.get(0).get("can_delete"));
        assertEquals(false, ((List<Map<String, Object>>) rootsAnon.get(1).get("replies")).get(0).get("can_delete"));

        // DanmuRoomBroadcaster tolerates null values in payload without NPE.
        broadcaster.subscribe("vid-hot");
        Map<String, Object> payloadWithNull = new LinkedHashMap<>();
        payloadWithNull.put("danmu_id", 1L);
        payloadWithNull.put("text", "带空字段的弹幕");
        payloadWithNull.put("color", null);
        assertTrue(broadcaster.publish("vid-hot", payloadWithNull));
        assertEquals(1, broadcaster.flushRoom("vid-hot"));
        broadcaster.shutdown();
    }

    private static Map<String, Object> channelRow(String slug, String name, int order) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("slug", slug);
        row.put("name", name);
        row.put("description", name + "频道");
        row.put("sort_order", order);
        return row;
    }

    private static Map<String, Object> feedRow(
            String id,
            long ownerId,
            String authorName,
            String title,
            String channelSlug,
            String channelName,
            long durationMs,
            long playCount,
            long danmuCount,
            long likeCount,
            long favoriteCount,
            long commentCount,
            Instant createdAt) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("owner_id", ownerId);
        row.put("author_name", authorName);
        row.put("title", title);
        row.put("duration_ms", durationMs);
        row.put("source_version", 1L);
        row.put("cover_key", "cover/" + id);
        row.put("cover_version", 1L);
        row.put("created_at", Timestamp.from(createdAt));
        row.put("channel_slug", channelSlug);
        row.put("channel_name", channelName);
        row.put("play_count", playCount);
        row.put("danmu_count", danmuCount);
        row.put("like_count", likeCount);
        row.put("favorite_count", favoriteCount);
        row.put("comment_count", commentCount);
        return row;
    }

    private static Map<String, Object> commentRow(
            String id,
            String videoId,
            long authorId,
            String authorName,
            String parentId,
            String rootId,
            Long replyToUserId,
            String replyToUsername,
            String body,
            String status,
            Instant createdAt) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("video_id", videoId);
        row.put("author_id", authorId);
        row.put("author_name", authorName);
        row.put("parent_id", parentId);
        row.put("root_id", rootId);
        row.put("reply_to_user_id", replyToUserId);
        row.put("reply_to_username", replyToUsername);
        row.put("body", body);
        row.put("like_count", 0);
        row.put("status", status);
        row.put("created_at", Timestamp.from(createdAt));
        row.put("updated_at", Timestamp.from(createdAt));
        return row;
    }

    @SuppressWarnings("unchecked")
    private static TransactionTemplate passThroughTransaction() {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any(TransactionCallback.class))).thenAnswer(inv -> {
            TransactionCallback<Object> callback = inv.getArgument(0);
            return callback.doInTransaction(null);
        });
        return tx;
    }
}
