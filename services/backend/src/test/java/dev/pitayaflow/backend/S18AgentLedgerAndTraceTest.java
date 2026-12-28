package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.pitayaflow.backend.assistant.HistorySelectionPolicy;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S18 regression checks for context isolation, budget-unit routing, and trace terminal labels. */
class S18AgentLedgerAndTraceTest {
    @Test
    void noneSelectionClearsHistorySummaryAndReferencesTogether() {
        HistorySelectionPolicy.Selection selection = HistorySelectionPolicy.select(
                "如何排查 MySQL 死锁？",
                List.of(Map.of("role", "user", "content", "上一轮视频章节摘要")))
                .withContext("旧滚动摘要", List.of(Map.of("role", "user", "content", "旧引用")));

        assertEquals(HistorySelectionPolicy.Mode.NONE, selection.mode());
        assertEquals(List.of(), selection.history());
        assertNull(selection.sessionSummary());
        assertEquals(List.of(), selection.contextReferences());
    }

    @Test
    void omittedSubjectFollowupRetainsSelectedContext() {
        HistorySelectionPolicy.Selection selection = HistorySelectionPolicy.select(
                "继续展开",
                List.of(Map.of("role", "user", "content", "解释缓存击穿")))
                .withContext("滚动摘要", List.of(Map.of("role", "user", "content", "缓存击穿")));

        assertEquals(HistorySelectionPolicy.Mode.EXACT_TURNS, selection.mode());
        assertEquals("滚动摘要", selection.sessionSummary());
        assertEquals(1, selection.contextReferences().size());
    }

    @Test
    void scopesDeclareTheirBillableUnitKind() {
        assertEquals("REQUEST", DurableCallLedgerService.budgetUnitKindForScope("COMPANION_CHAT"));
        assertEquals("REQUEST", DurableCallLedgerService.budgetUnitKindForScope("EVIDENCE_VERIFY"));
        assertEquals("REQUEST", DurableCallLedgerService.budgetUnitKindForScope("INTERVIEW_REVIEW"));
        assertEquals("REQUEST", DurableCallLedgerService.budgetUnitKindForScope("VIDEO_QA"));
        assertEquals("REQUEST", DurableCallLedgerService.budgetUnitKindForScope("ASR"));
        assertEquals("TOKEN", DurableCallLedgerService.budgetUnitKindForScope("LLM_TOKEN_BUDGET"));
        assertEquals("TOKEN", DurableCallLedgerService.budgetUnitKindForScope("AGENT_TOKEN"));
    }
}
