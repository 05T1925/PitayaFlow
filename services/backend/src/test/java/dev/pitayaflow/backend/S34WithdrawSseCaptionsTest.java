package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class S34WithdrawSseCaptionsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final JdbcTemplate db = mock(JdbcTemplate.class);

    @Test
    void videoJobKeepsCurrentAnswersButWithholdsReplacedAndWithdrawnContent() throws Exception {
        PublicVideoNarration narrations = mock(PublicVideoNarration.class);
        JobService jobs = new JobService(db, null, null, null, null, MAPPER, null, null, null, null, null, null, narrations);
        String answer = "{\"answer\":\"原回答\",\"citations\":[\"原文\"]}";
        Map<String, Object> row = new HashMap<>(Map.of(
                "id", "job", "operation", "VIDEO_QA", "media_id", "video", "media_version", 3L,
                "status", "SUCCEEDED", "cancel_requested", false, "epoch", 2L, "result_json", answer,
                "video_status", "PUBLISHED", "current_source_version", 3L));
        when(db.queryForList(contains("subject_kind='PUBLIC_VIDEO'"), eq("job"), eq(7L))).thenReturn(List.of(row));
        when(db.queryForList(contains("FROM pf_video_qa_turn"), eq("job")))
                .thenReturn(List.of(Map.of("id", "turn", "thread_id", "thread", "turn_no", 1)));

        var current = jobs.view("job", 7L);
        assertEquals(MAPPER.readTree(answer), current.get("result"));
        assertEquals("thread", current.get("thread_id"));
        assertEquals("turn", current.get("turn_id"));
        assertEquals(1, current.get("turn_no"));
        assertFalse(current.containsKey("source_version_stale"));
        row.put("current_source_version", 4L);
        var stale = jobs.view("job", 7L);
        assertEquals(4L, stale.get("current_source_version"));
        assertEquals(true, stale.get("source_version_stale"));
        assertEquals(true, stale.get("result_withheld"));
        assertEquals("VIDEO_VERSION_CHANGED", stale.get("content_unavailable_reason"));
        assertFalse(stale.containsKey("result"));
        assertFalse(stale.containsKey("thread_id"));
        assertFalse(stale.containsKey("turn_id"));
        assertFalse(stale.containsKey("turn_no"));

        row.put("video_status", "WITHDRAWN");
        row.put("failure_code", "VIDEO_WITHDRAWN");
        Map<String, Object> audit = new HashMap<>(Map.of(
                "task_id", "job", "subject_kind", "PUBLIC_VIDEO", "operation", "VIDEO_QA", "video_id", "video",
                "source_version", 3L, "status", "SUCCEEDED", "cancel_requested", false, "epoch", 2L,
                "failure_code", "VIDEO_WITHDRAWN", "video_status", "WITHDRAWN"));
        audit.put("result_withheld", true);
        audit.put("content_unavailable_reason", "VIDEO_WITHDRAWN");
        assertEquals(audit, jobs.view("job", 7L));

        row.put("operation", "VIDEO_ASR");
        row.put("result_json", "{\"captions_published\":true,\"text\":\"字幕正文\"}");
        audit.put("operation", "VIDEO_ASR");
        audit.put("captions_published", false);
        assertEquals(audit, jobs.view("job", 7L));
        verifyNoInteractions(narrations);
    }

    @Test
    void privateMediaTaskRetainsItsOriginalShape() throws Exception {
        JobService jobs = new JobService(db, null, null, null, null, MAPPER, null, null, null, null, null, null);
        when(db.queryForList(contains("subject_kind='MEDIA'"), eq("private"), eq(7L))).thenReturn(List.of(Map.of(
                "id", "private", "media_id", "media", "media_version", 1L, "media_status", "ACTIVE",
                "status", "SUCCEEDED", "cancel_requested", false, "epoch", 2L, "result_json", "{}")));
        assertEquals(Map.of("task_id", "private", "media_id", "media", "media_version", 1L,
                "status", "SUCCEEDED", "cancel_requested", false, "epoch", 2L, "result", MAPPER.readTree("{}")),
                jobs.view("private", 7L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"vtt", "srt"})
    void captionsStreamUtf8AndRejectWithdrawnVideoBeforeAsyncDispatch(String format) throws Exception {
        var tx = new TransactionTemplate(mock(PlatformTransactionManager.class));
        var videos = new PublicVideoService(db, null, null, null, tx);
        var learning = new VideoLearningService(db, videos, tx);
        var mvc = MockMvcBuilders.standaloneSetup(new PublicVideoController(videos, learning)).build();
        var video = new PublicVideoService.Video("video", 7L, "object", "课程", "a".repeat(64), 10, 5000,
                3L, "PUBLISHED", null, null);
        var published = new ArrayList<>(List.of(video));
        when(db.query(contains("status='PUBLISHED'"),
                ArgumentMatchers.<RowMapper<PublicVideoService.Video>>any(), eq("video"))).thenReturn(published);
        when(db.queryForList(contains("FROM pf_video_segment"), any(Object[].class))).thenReturn(List.of(Map.of(
                "id", 1L, "start_ms", 100L, "end_ms", 2300L, "source_type", "NARRATION", "origin", "ASR",
                "time_precision", "EXACT", "text_content", "中文字幕")));
        boolean vtt = "vtt".equals(format);
        String url = "/api/v1/videos/video/captions." + format;
        String type = vtt ? "text/vtt;charset=UTF-8" : "application/x-subrip;charset=UTF-8";
        String expected = (vtt ? "WEBVTT\n\n1\n00:00:00.100 --> 00:00:02.300" : "1\n00:00:00,100 --> 00:00:02,300")
                + "\n中文字幕\n\n";
        try {
            var started = mvc.perform(get(url)).andExpect(request().asyncStarted()).andReturn();
            mvc.perform(asyncDispatch(started)).andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.CONTENT_TYPE, type))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(content().bytes(expected.getBytes(StandardCharsets.UTF_8)));

            published.clear();
            mvc.perform(get(url)).andExpect(status().isNotFound()).andExpect(request().asyncNotStarted())
                    .andExpect(content().bytes(new byte[0]));
        } finally {
            videos.stopHeartbeats();
        }
    }

    @Test
    void withdrawalDropsQueuedDanmuAndClosesBothNodesWithoutEcho() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        var local = broadcaster(redis, null);
        var remote = broadcaster(redis, null);
        var member = (RecordingEmitter) local.subscribe("video", 7L, null);
        var guest = (RecordingEmitter) local.subscribe("video", null, "192.0.2.1");
        var peer = (RecordingEmitter) remote.subscribe("video", 7L, null);
        local.publish("video", Map.of("text", "待发弹幕"));
        var message = ArgumentCaptor.forClass(String.class);
        verify(redis).convertAndSend(eq(DanmuRoomBroadcaster.REDIS_DANMU_CHANNEL), message.capture());
        assertTrue(remote.onRedisBroadcastMessage(message.getValue()));
        assertEquals(1, local.pendingCount("video"));
        assertEquals(1, remote.pendingCount("video"));
        clearInvocations(redis);

        assertEquals(2, local.closeRoomOnWithdraw(" video ", 3L));
        verify(redis).convertAndSend(eq(DanmuRoomBroadcaster.REDIS_DANMU_CHANNEL), message.capture());
        String wire = message.getValue();
        assertEquals(MAPPER.valueToTree(Map.of("origin", local.presenceView("video").get("instance_id"),
                "kind", "VIDEO_WITHDRAWN", "video_id", "video", "source_version", 3, "reason", "VIDEO_WITHDRAWN")),
                MAPPER.readTree(wire));
        assertFalse(local.onRedisBroadcastMessage(wire));
        assertTrue(remote.onRedisBroadcastMessage(wire));
        verifyNoMoreInteractions(redis);
        for (var node : List.of(local, remote)) {
            assertEquals(0, node.pendingCount("video"));
            assertEquals(0, node.flushAll());
            assertEquals(0, node.activeRoomCount());
            assertEquals(0, node.subscriberCount("video"));
            assertEquals(0, node.totalSubscriberCount());
            assertEquals(0, node.authenticatedUserConnectionCount(7L));
            assertEquals(0, node.anonymousIpConnectionCount("192.0.2.1"));
        }
        for (var emitter : List.of(member, guest, peer)) {
            assertEquals(List.of("event:connected", "event:video_withdrawn", "complete"), emitter.events);
            assertEquals(Map.of("video_id", "video", "source_version", 3L, "reason", "VIDEO_WITHDRAWN"), emitter.lastData);
        }
    }

    @Test
    void brokenWithdrawalStreamStillReleasesItsSlotAndRelaysToOtherNodes() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        var broken = mock(SseEmitter.class);
        var node = new DanmuRoomBroadcaster(1, 1, 60_000L, 10, 50, 1, 1, timeout -> broken, null, redis, MAPPER);
        node.subscribe("video", 7L, null);
        doThrow(new IOException("disconnected")).when(broken).send(any(SseEmitter.SseEventBuilder.class));
        assertEquals(1, node.closeRoomOnWithdraw("video", 3L));
        verify(broken).complete();
        assertEquals(0, node.authenticatedUserConnectionCount(7L));
        assertEquals(0, node.totalSubscriberCount());
        verify(redis).convertAndSend(eq(DanmuRoomBroadcaster.REDIS_DANMU_CHANNEL), contains("VIDEO_WITHDRAWN"));
    }

    @Test
    void withdrawalBetweenDrainAndFanoutSuppressesTheAlreadyDispatchedBatch() {
        ExecutorService executor = mock(ExecutorService.class);
        var node = broadcaster(null, executor);
        var emitter = (RecordingEmitter) node.subscribe("video");
        node.publish("video", Map.of("text", "已出队弹幕"));
        doAnswer(call -> {
            node.closeRoomOnWithdraw("video", 3L);
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        node.flushAll();
        assertEquals(List.of("event:connected", "event:video_withdrawn", "complete"), emitter.events);
    }

    @Test
    void withdrawClosesRoomOnlyAfterDatabaseCommitAndNeverOnRollback() throws Exception {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var videos = new PublicVideoService(db, null, null, null, tx);
        var broadcaster = mock(DanmuRoomBroadcaster.class);
        videos.setDanmuBroadcaster(broadcaster);
        when(db.queryForList(contains("FROM pf_public_video WHERE id=? FOR UPDATE"), eq("video")))
                .thenReturn(List.of(Map.of("owner_id", 7L, "source_version", 3L, "status", "PUBLISHED")));
        try {
            tx.executeWithoutResult(outer -> {
                videos.withdraw("video", 7L, 3L);
                outer.setRollbackOnly();
            });
            verify(connection).rollback();
            verifyNoInteractions(broadcaster);
            videos.withdraw("video", 7L, 3L);
            var order = inOrder(connection, broadcaster);
            order.verify(connection).commit();
            order.verify(broadcaster).closeRoomOnWithdraw("video", 3L);

            clearInvocations(connection, broadcaster);
            tx.executeWithoutResult(outer -> {
                videos.withdraw("video", 7L, 3L);
                verifyNoInteractions(broadcaster);
            });
            order = inOrder(connection, broadcaster);
            order.verify(connection).commit();
            order.verify(broadcaster).closeRoomOnWithdraw("video", 3L);
        } finally {
            videos.stopHeartbeats();
        }
    }

    static DanmuRoomBroadcaster broadcaster(StringRedisTemplate redis, ExecutorService executor) {
        return new DanmuRoomBroadcaster(8, 8, 60_000L, 10, 50, 4, 2, RecordingEmitter::new, executor, redis, MAPPER);
    }

    static final class RecordingEmitter extends SseEmitter {
        final List<String> events = new ArrayList<>();
        Map<?, ?> lastData;
        String lastEventId;

        RecordingEmitter(long timeout) {
            super(timeout);
        }

        @Override
        public void send(SseEventBuilder builder) {
            for (var part : builder.build()) {
                if (part.getData() instanceof String text) {
                    for (String line : text.lines().toList()) {
                        if (line.startsWith("event:")) events.add(line);
                        if (line.startsWith("id:")) lastEventId = line.substring(3);
                    }
                } else if (part.getData() instanceof Map<?, ?> data) {
                    lastData = data;
                }
            }
        }

        @Override
        public void complete() {
            events.add("complete");
            super.complete();
        }
    }
}
