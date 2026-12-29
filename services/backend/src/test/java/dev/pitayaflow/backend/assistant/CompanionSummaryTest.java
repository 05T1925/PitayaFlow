package dev.pitayaflow.backend.assistant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CompanionSummaryTest {
    @Test void twoCheckpointsAndLongerSessionsRetainTheFirstTopicAndTheRealWatermark() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int round = 1; round <= 13; round++) {
            rows.add(Map.of("role", "user", "turn_seq", 2 * round - 1, "content", "主题-" + round + "号"));
            rows.add(Map.of("role", "assistant", "turn_seq", 2 * round, "content", "回答-" + round + "号"));
        }
        var first = CompanionSummary.summarize(rows.subList(0, 6), 6).orElseThrow();
        assertTrue(first.text().contains("主题-1号"));
        assertFalse(first.text().contains("回答-4号"));
        var second = CompanionSummary.summarize(rows.subList(0, 10), 10).orElseThrow();
        assertTrue(second.text().contains("主题-1号"));
        assertTrue(second.text().contains("[5] 问「主题-5号」"));
        assertEquals(10, second.through());
        List<Map<String, Object>> tail = new ArrayList<>(rows.subList(0, 4));
        tail.addAll(rows.subList(16, 26));
        var later = CompanionSummary.summarize(tail, 26).orElseThrow();
        assertTrue(later.text().contains("主题-1号"));
        assertTrue(later.text().contains("回答-13号"));
        assertTrue(later.text().contains("中间 6 轮已省略"));
    }

    @Test void missingMessageOrRoleMismatchCannotAdvanceTheCheckpoint() {
        List<Map<String, Object>> rows = List.of(
                Map.of("turn_seq", 7, "role", "user", "content", "完整问题"),
                Map.of("turn_seq", 8, "role", "assistant", "content", "完整回答"),
                Map.of("turn_seq", 9, "role", "user", "content", "缺回复"),
                Map.of("turn_seq", 10, "role", "user", "content", "另一个问题"));
        assertEquals(1, CompanionSummary.contiguous(rows, 6).size());
        assertTrue(CompanionSummary.contiguous(rows, 4).isEmpty());
        assertTrue(CompanionSummary.summarize(rows, 4).isEmpty());
    }
}
