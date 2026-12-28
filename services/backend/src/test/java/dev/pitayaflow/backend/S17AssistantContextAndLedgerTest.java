package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.pitayaflow.backend.assistant.CompanionAssistantService;
import dev.pitayaflow.backend.assistant.HistorySelectionPolicy;
import dev.pitayaflow.backend.watch.FeedbackBudgetSelector;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class S17AssistantContextAndLedgerTest {
    @Test
    void historySelectionUsesNoneTopicAndExactTurns() {
        List<Map<String, String>> history = List.of(
                Map.of("role", "user", "content", "解释缓存击穿"),
                Map.of("role", "assistant", "content", "请求合并"),
                Map.of("role", "user", "content", "讲讲消息队列"),
                Map.of("role", "assistant", "content", "削峰填谷"));

        HistorySelectionPolicy.Selection independent = HistorySelectionPolicy.select(
                "视频 abc123 的播放量指标是多少？", history);
        assertEquals(HistorySelectionPolicy.Mode.NONE, independent.mode());
        assertEquals(4, independent.skippedHistoryTurns());

        HistorySelectionPolicy.Selection topic = HistorySelectionPolicy.select(
                "这个缓存方案为什么抖动？", history);
        assertEquals(HistorySelectionPolicy.Mode.TOPIC, topic.mode());
        assertTrue(topic.history().size() < history.size());

        HistorySelectionPolicy.Selection exact = HistorySelectionPolicy.select(
                "基于上面的回答继续改写", history);
        assertEquals(HistorySelectionPolicy.Mode.EXACT_TURNS, exact.mode());
        assertEquals(2, exact.history().size());
    }

    @Test
    void feedbackBudgetSelectorDisclosesSelectionAndExclusions() {
        FeedbackBudgetSelector selector = new FeedbackBudgetSelector(20);
        List<Map<String, Object>> comments = List.of(
                Map.of("id", "c1", "author_id", 9L, "body", "为什么会报错？", "like_count", 3),
                Map.of("id", "c2", "author_id", 7L, "body", "如何排查这个错误？", "like_count", 1),
                Map.of("id", "c3", "author_id", 10L, "body", "作者自评", "like_count", 99));
        List<Map<String, Object>> danmu = List.of(
                Map.of("id", "d1", "sender_id", 7L, "text_content", "为什么这里不一致？", "playback_ms", 1000L),
                Map.of("id", "d2", "sender_id", 8L, "text_content", "这段如何优化？", "playback_ms", 60000L));

        FeedbackBudgetSelector.Selection selected = selector.select(comments, danmu, 10L);
        assertEquals(FeedbackBudgetSelector.REPRESENTATIVE_CLUSTERED, selected.mode());
        assertEquals(2, selected.counts().get("eligible_comment_count"));
        assertTrue(selected.excludedReasons().containsKey("author_excluded"));
        assertTrue(selected.counts().get("selected_comment_count") < 3);
    }

    @Test
    void streamingCommitRequiresNormalCompleteReason() {
        assertTrue(CompanionAssistantService.shouldCommit(false, true));
        assertFalse(CompanionAssistantService.shouldCommit(true, true));
        assertFalse(CompanionAssistantService.shouldCommit(false, false));
    }
}
