package dev.pitayaflow.backend;

import static dev.pitayaflow.backend.S34WithdrawSseCaptionsTest.broadcaster;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.S34WithdrawSseCaptionsTest.RecordingEmitter;
import dev.pitayaflow.backend.community.CommunityController;
import dev.pitayaflow.backend.community.CommunityService;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class S35VersionAndCoverUnitTest {
    private static final String WITHDRAW_V1 = """
            {"origin":"peer","kind":"VIDEO_WITHDRAWN","video_id":"video","source_version":1}
            """;
    private static final List<String> CLOSED = List.of("event:connected", "event:video_withdrawn", "complete");
    private final JdbcTemplate db = mock(JdbcTemplate.class);

    @ParameterizedTest
    @ValueSource(strings = {VideoQaService.OPERATION, PublicVideoNarration.OPERATION})
    void replacedSourceExposesOnlyAuditFields(String operation) {
        var narrations = mock(PublicVideoNarration.class);
        var jobs = new JobService(db, null, null, null, null, new ObjectMapper(), null, null, null, null, null, null, narrations);
        Map<String, Object> row = new HashMap<>(Map.of(
                "id", "task", "operation", operation, "media_id", "video", "media_version", 1L,
                "current_source_version", 2L, "video_status", "PUBLISHED", "status", "FAILED",
                "failure_code", "VIDEO_VERSION_CHANGED", "cancel_requested", false, "epoch", 3L));
        row.put("result_json", "{\"answer\":\"old\",\"citations\":[1],\"captions_published\":true}");
        when(db.queryForList(contains("subject_kind='PUBLIC_VIDEO'"), eq("task"), eq(7L))).thenReturn(List.of(row));
        when(db.queryForList(contains("FROM pf_video_qa_turn"), eq("task")))
                .thenReturn(List.of(Map.of("id", "turn", "thread_id", "thread", "turn_no", 1)));

        Map<String, Object> audit = new HashMap<>(Map.of(
                "task_id", "task", "subject_kind", "PUBLIC_VIDEO", "operation", operation, "video_id", "video",
                "source_version", 1L, "current_source_version", 2L, "video_status", "PUBLISHED",
                "status", "FAILED", "cancel_requested", false, "epoch", 3L));
        audit.put("failure_code", "VIDEO_VERSION_CHANGED");
        audit.put("source_version_stale", true);
        audit.put("result_withheld", true);
        audit.put("content_unavailable_reason", "VIDEO_VERSION_CHANGED");
        if (PublicVideoNarration.OPERATION.equals(operation)) audit.put("captions_published", false);
        assertEquals(audit, jobs.view("task", 7L));
        verify(db, never()).queryForList(contains("FROM pf_video_qa_turn"), eq("task"));
        verifyNoInteractions(narrations);
    }

    private OutboxAdminService deadLetter(String status, int sourceVersion) {
        when(db.queryForList(contains("FROM pf_outbox o LEFT JOIN pf_job j"), eq(91L)))
                .thenReturn(List.of(Map.of("id", 91L, "job_id", "task", "dead_lettered_at", "2026-12-31",
                        "subject_kind", "PUBLIC_VIDEO", "media_id", "video", "media_version", 2L,
                        "job_status", "FAILED", "failure_code", "OUTBOX_DEAD_LETTERED")));
        when(db.queryForList(contains("FROM pf_public_video"), eq("video"))).thenReturn(status == null
                ? List.of() : List.of(Map.of("status", status, "source_version", sourceVersion)));
        var tx = new TransactionTemplate(mock(PlatformTransactionManager.class));
        return new OutboxAdminService(db, tx, mock(IdentityService.class), null);
    }

    @ParameterizedTest
    @CsvSource({"PUBLISHED,3,video source version changed", "PUBLISHED,1,video source version changed",
            "DRAFT,3,video is not published", "WITHDRAWN,2,video is not published", ",2,video is not published"})
    void replayRejectsIneligibleVideoBeforeUpdatingEitherRow(String status, int version, String reason) {
        var admin = deadLetter(status, version);
        ApiError error = assertThrows(ApiError.class, () -> admin.replayDeadLetter(7L, 91L));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertEquals(reason, error.getReason());
        verify(db, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void replayAllowsMatchingPublishedVersion() {
        var admin = deadLetter("PUBLISHED", 2);
        when(db.update(contains("UPDATE pf_job"), eq("task"))).thenReturn(1);
        assertEquals("REQUEUED", admin.replayDeadLetter(7L, 91L).get("status"));
        verify(db).update(contains("UPDATE pf_outbox"), eq(91L));
    }

    @Test
    void delayedRedisWithdrawalKeepsRepublishedControllerStreamAlive() {
        var node = broadcaster(null, null);
        var learning = mock(VideoLearningService.class);
        when(learning.currentPublishedVersion("video")).thenReturn(1L, 2L);
        var controller = new CommunityController(mock(CommunityService.class), node, new ClientIpResolver(false, 1), learning);
        var request = new MockHttpServletRequest();
        request.setAttribute("pf_user_id", 7L);
        var first = (RecordingEmitter) controller.danmuStream("video", request);
        assertEquals(1, node.closeRoomOnWithdraw("video", 1L));
        assertEquals(CLOSED, first.events);
        assertEquals(0, node.authenticatedUserConnectionCount(7L));

        var second = (RecordingEmitter) controller.danmuStream("video", request);
        assertTrue(node.onRedisBroadcastMessage(WITHDRAW_V1));
        assertEquals(List.of("event:connected"), second.events);
        assertEquals(1, node.authenticatedUserConnectionCount(7L));
        assertEquals(1, node.heartbeatAll());
        assertEquals(1, node.closeRoomOnWithdraw("video", 2L));
        assertEquals(List.of("event:connected", "event:presence", "event:video_withdrawn", "complete"), second.events);
        assertEquals(0, node.totalSubscriberCount());
    }

    @Test
    void mixedRoomReleasesOnlyWithdrawnQuotasAndKeepsNewerPendingItems() {
        var node = broadcaster(null, null);
        var legacy = (RecordingEmitter) node.subscribe("video", null, "192.0.2.1");
        var first = (RecordingEmitter) node.subscribe("video", 7L, null, 1L);
        var second = (RecordingEmitter) node.subscribe("video", 7L, null, 2L);
        Map<String, Object> current = Map.of("source_version", 2L, "danmu_id", 8L, "playback_ms", 100L);
        node.publish("video", Map.of("source_version", 1, "danmu_id", 7L));
        node.publish("video", current);
        assertTrue(node.onRedisBroadcastMessage(WITHDRAW_V1));
        assertEquals(CLOSED, legacy.events);
        assertEquals(CLOSED, first.events);
        assertEquals(0, node.anonymousIpConnectionCount("192.0.2.1"));
        assertEquals(1, node.authenticatedUserConnectionCount(7L));
        assertEquals(1, node.totalSubscriberCount());
        assertEquals(1, node.subscriberCount("video"));
        assertEquals(1, node.pendingCount("video"));
        assertEquals(1, node.flushAll());
        assertEquals(List.of("event:connected", "event:danmu_batch"), second.events);
        assertEquals(Map.of("video_id", "video", "count", 1, "items", List.of(current)), second.lastData);

        node.publish("video", Map.of("source_version", 4L));
        assertEquals(1, node.closeRoomOnWithdraw("video", 3L));
        assertEquals(0, node.pendingCount("video"));
        assertEquals(0, node.activeRoomCount());
        assertEquals(0, node.totalSubscriberCount());
    }

    @Test
    void delayedWithdrawalBetweenDrainAndFanoutCannotLeakOldDanmuToNewStream() {
        var executor = mock(ExecutorService.class);
        var node = broadcaster(null, executor);
        var second = (RecordingEmitter) node.subscribe("video", 7L, null, 2L);
        Map<String, Object> current = Map.of("source_version", 2L, "danmu_id", 8L, "playback_ms", 100L);
        node.publish("video", current);
        node.publish("video", Map.of("source_version", 1L, "danmu_id", 7L));
        doAnswer(call -> {
            node.onRedisBroadcastMessage(WITHDRAW_V1);
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        node.flushAll();
        assertEquals(Map.of("video_id", "video", "count", 1, "items", List.of(current)), second.lastData);
        assertEquals("v2:100:8", second.lastEventId);
    }

    @Test
    void defaultCoverWidthAndQuality() {
        var frames = new CoverFrames("ffmpeg", 15);
        assertEquals(1280, frames.maxWidth());
        assertCoverFilter(frames, "scale='min(1280,iw)':-2");
    }

    @ParameterizedTest
    @CsvSource({"-1,320", "320,320", "960,960", "1920,1920", "3840,1920"})
    void coverFilterUsesClampedWidth(int configured, int expected) {
        var frames = new CoverFrames("ffmpeg", 15, configured);
        assertEquals(expected, frames.maxWidth());
        assertCoverFilter(frames, "scale='min(" + expected + ",iw)':-2");
    }

    private static void assertCoverFilter(CoverFrames frames, String filter) {
        var command = frames.command(Path.of("video.mp4"), Path.of("cover.jpg"), 500L);
        int vf = command.indexOf("-vf");
        assertEquals(List.of("-vf", filter, "-q:v", "3"), command.subList(vf, vf + 4));
    }
}
