package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import dev.pitayaflow.backend.assistant.CompanionAssistantService;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Unit tests for S12 companion intent routing, danmaku metrics, follow-up reuse, trace spans, and social/history APIs. */
final class S12BackendUpgradeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void companionIntentRoutingDetectsDanmuMetricsMemoryAndFollowupReuse() {
        assertEquals("DANMU_METRICS", CompanionAssistantService.classifyIntent("这个视频弹幕有多少条，哪一段讨论最多？", true, false, false));
        assertEquals("MEMORY_RECALL", CompanionAssistantService.classifyIntent("你记得我什么学习目标？", false, false, false));
        assertEquals("FOLLOWUP_REUSE", CompanionAssistantService.classifyIntent("刚才查了多少条？", true, false, true));
        assertEquals("INTERVIEW_COACH", CompanionAssistantService.classifyIntent("这道分布式锁题怎么改？", false, true, false));
        assertEquals("COURSE_QA", CompanionAssistantService.classifyIntent("讲一下 MVCC ReadView", true, false, false));
    }

    @Test
    void companionChatQueriesRealDanmuMetricsAndRecordsTraceAttemptId() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TraceStudioService traceStudio = mock(TraceStudioService.class);
        when(db.queryForList(contains("FROM pf_public_video"), eq("v-100"))).thenReturn(
                List.of(Map.of("id", "v-100", "source_version", 1L, "evidence_revision", 2L)));
        when(db.queryForObject(contains("COUNT(*) FROM pf_video_danmu"), eq(Integer.class), eq("v-100"), eq(1L))).thenReturn(42);
        when(db.queryForList(contains("FLOOR(playback_ms / 30000)"), eq("v-100"), eq(1L)))
                .thenReturn(List.of(Map.of("window_start_ms", 120_000L, "cnt", 15)));
        when(db.queryForList(contains("ORDER BY created_at DESC LIMIT 5"), eq("v-100"), eq(1L)))
                .thenReturn(List.of(Map.of("playback_ms", 125_000L, "text_content", "这里单飞锁讲太好了")));

        CompanionAssistantService companion = new CompanionAssistantService(
                MAPPER, db, null, null, null, null, null, null, traceStudio, null, "", "", "", 5000);
        Map<String, Object> out = companion.chat(7L, new CompanionAssistantService.ChatRequest(
                "这个视频弹幕有多少条？高能段在哪？", "v-100", null, null, 0L, List.of(), null, false));

        assertEquals("DANMU_METRICS", out.get("intent"));
        assertEquals("DANMU_METRICS_SQL", out.get("retrieval_mode"));
        assertNotNull(out.get("attempt_id"));
        assertTrue(String.valueOf(out.get("reply")).contains("42"));
        assertTrue(String.valueOf(out.get("reply")).contains("02:00"));
        @SuppressWarnings("unchecked")
        Map<String, Object> dm = (Map<String, Object>) out.get("danmu_metrics");
        assertEquals(42, dm.get("total_danmu"));
        assertEquals("AUDIENCE_OPINION_NOT_FACT", dm.get("evidence_tier"));
        verify(traceStudio).recordMetrics(any(TraceStudioService.AttemptMetricsInput.class));
    }

    @Test
    void changedEvidenceBeforeCommitNeverLabelsAnOldAnswerWithTheNewRevision() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        when(db.queryForList(contains("FROM pf_public_video"), eq("v-100"))).thenAnswer(invocation ->
                List.of(Map.of("id", "v-100", "source_version", 1L, "evidence_revision", reads.incrementAndGet() < 3 ? 2L : 3L)));
        CompanionAssistantService companion = new CompanionAssistantService(
                MAPPER, db, null, null, null, null, null, null, "", "", "", 5000);
        try {
            assertThrows(ApiError.class, () -> companion.chat(7L, new CompanionAssistantService.ChatRequest(
                    "这个视频弹幕有多少条？", "v-100", 1L, null, 0L, List.of(), null, true)));
            assertEquals(3, reads.get());
            verify(db, never()).update(contains("INSERT INTO pf_companion_session"), any(Object[].class));
        } finally {
            companion.shutdown();
        }
    }

    @Test
    void companionFollowupReuseSkipsRedundantRetrieval() {
        CompanionAssistantService companion = new CompanionAssistantService(
                MAPPER, null, null, null, null, null, null, null, null, null, "", "", "", 5000);
        Map<String, Object> out = companion.chat(7L, new CompanionAssistantService.ChatRequest(
                "刚才查了多少条？", "v-100", 1L, null, 0L,
                List.of(
                        Map.of("role", "user", "content", "查一下弹幕"),
                        Map.of("role", "assistant", "content", "该版本当前累计保存弹幕 42 条。")),
                null, false));
        assertEquals("FOLLOWUP_REUSE", out.get("intent"));
        assertEquals(true, out.get("followup_reused"));
        assertEquals("PRIOR_TURN_REUSED", out.get("retrieval_mode"));
        assertTrue(String.valueOf(out.get("reply")).contains("42"));
    }

    @Test
    void communityFollowingFeedAndHistoryDeleteWorkCleanly() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(db.update(eq("DELETE FROM pf_watch_history WHERE owner_id=? AND video_id=?"), eq(9L), eq("vid-1"))).thenReturn(1);
        when(db.update(eq("DELETE FROM pf_watch_history WHERE owner_id=?"), eq(9L))).thenReturn(3);
        when(db.queryForList(contains("FROM pf_user_follow f JOIN pf_user u"), eq(9L), eq(20)))
                .thenReturn(List.of(Map.of("user_id", 2L, "username", "creator_a", "public_video_count", 4L, "follower_count", 18L)));
        when(db.queryForList(anyString(), eq(9L), eq(20)))
                .thenReturn(List.of());

        CommunityService community = new CommunityService(db, tx);
        Map<String, Object> delOne = community.deleteWatchHistoryItem(9L, "vid-1");
        assertEquals(true, delOne.get("deleted"));
        Map<String, Object> cleared = community.clearWatchHistory(9L);
        assertEquals(3, cleared.get("cleared_count"));
        Map<String, Object> following = community.followingFeed(9L, 20);
        assertEquals(0, following.get("count"));
    }
}
