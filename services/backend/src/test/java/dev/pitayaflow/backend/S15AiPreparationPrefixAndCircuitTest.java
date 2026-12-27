package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.assistant.CompanionAssistantService;
import dev.pitayaflow.backend.assistant.PreparationCoordinator;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.trace.ToolCircuitStateService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** S15 deterministic checks for preparation, prefix metadata, circuit recovery and memory paging. */
final class S15AiPreparationPrefixAndCircuitTest {
    @Test
    void parallelPreparationTimeoutKeepsIntentAndUsesStableSnapshotHash() {
        PreparationCoordinator coordinator = new PreparationCoordinator(
                40L,
                ignored -> "COURSE_QA",
                ignored -> {
                    try {
                        Thread.sleep(250L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return "CURIOUS";
                },
                ignored -> new PreparationCoordinator.ClarificationDecision(false, List.of()));
        try {
            PreparationCoordinator.RequestSnapshot first = new PreparationCoordinator.RequestSnapshot(
                    7L, "video-1", 2L, "", "session-1", "为什么？", List.of(), "TODAY");
            PreparationCoordinator.RequestSnapshot second = new PreparationCoordinator.RequestSnapshot(
                    7L, "video-1", 2L, "", "session-1", "为什么？", List.of(), "TODAY");
            long started = System.nanoTime();
            PreparationCoordinator.PreparationResult result = coordinator.prepare(first);
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
            assertEquals(first.snapshotHash(), second.snapshotHash());
            assertEquals("COURSE_QA", result.intent());
            assertEquals("UNKNOWN", result.mood());
            assertEquals(PreparationCoordinator.MoodStatus.TIMEOUT_DEGRADED, result.moodStatus());
            assertTrue(result.degradedBranches().contains("MOOD"));
            assertTrue(elapsedMs < 180L);
        } finally {
            coordinator.close();
        }
    }

    @Test
    void followupVersionGuardRejectsReuseWhenVideoStateCannotBeVerified() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        CompanionAssistantService assistant = new CompanionAssistantService(
                new ObjectMapper(), db, null, null, null, null, null, null,
                "", "", "model", 2_000L);
        try {
            Map<String, Object> response = assistant.chat(9L, new CompanionAssistantService.ChatRequest(
                    "刚才查到多少条？", "video-1", 2L, null, 0L,
                    List.of(Map.of("role", "assistant", "content", "共 4 条")), null, false));
            Map<?, ?> meta = (Map<?, ?>) response.get("meta");
            assertEquals("VIDEO_NOT_PUBLISHED", meta.get("followup_reuse_rejected_reason"));
            assertFalse(Boolean.TRUE.equals(response.get("followup_reused")));
        } finally {
            assistant.shutdown();
        }
    }

    @Test
    void stablePrefixHashDoesNotChangeWhenOnlyDynamicTailChanges() {
        CompanionAssistantService.PrefixMetrics first = CompanionAssistantService.measureStablePrefix("question-one");
        CompanionAssistantService.PrefixMetrics second = CompanionAssistantService.measureStablePrefix(
                "question-two with a different evidence tail");
        assertEquals(first.stablePrefixHash(), second.stablePrefixHash());
        assertEquals(first.stablePrefixBytes(), second.stablePrefixBytes());
        assertTrue(first.dynamicTailBytes() != second.dynamicTailBytes());
    }

    @Test
    void followupVersionGuardRejectsWhenPublishedVideoVersionChanged() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(anyString(), any(Object[].class))).thenReturn(
                List.of(Map.of("status", "PUBLISHED", "source_version", 3L)));
        CompanionAssistantService assistant = new CompanionAssistantService(
                new ObjectMapper(), db, null, null, null, null, null, null,
                "", "", "model", 2_000L);
        try {
            Map<String, Object> response = assistant.chat(9L, new CompanionAssistantService.ChatRequest(
                    "复述一下刚才的结论", "video-1", 2L, null, 0L,
                    List.of(Map.of("role", "assistant", "content", "上一轮结论")), null, false));
            Map<?, ?> meta = (Map<?, ?>) response.get("meta");
            assertEquals("VIDEO_SOURCE_VERSION_CHANGED", meta.get("followup_reuse_rejected_reason"));
        } finally {
            assistant.shutdown();
        }
    }

    @Test
    void fallbackCircuitStateSurvivesNewServiceInstanceAndTripsAtThreeFailures() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.update(anyString(), any(Object[].class))).thenThrow(new DataAccessResourceFailureException("old schema"));
        when(db.queryForList(anyString(), any(Object[].class))).thenThrow(new DataAccessResourceFailureException("old schema"));
        ToolCircuitStateService first = new ToolCircuitStateService(db);
        first.recordFailure(3L, "task-1", "read_units", "TIMEOUT", 3);
        first.recordFailure(3L, "task-1", "read_units", "TIMEOUT", 3);
        first.recordFailure(3L, "task-1", "read_units", "TIMEOUT", 3);
        ToolCircuitStateService second = new ToolCircuitStateService(db);
        assertTrue(second.isTripped("task-1", "read_units"));
        assertEquals(3, second.loadState("task-1", "read_units").orElseThrow().consecutiveFailures());
    }

    @Test
    void keysetMemoryPageUsesCursorWithoutDuplicates() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(
                Map.of("id", "z-3", "category", "GOAL", "fact_key", "a", "content", "one", "version", 1,
                        "source_kind", "USER", "status", "ACTIVE"),
                Map.of("id", "z-2", "category", "GOAL", "fact_key", "b", "content", "two", "version", 1,
                        "source_kind", "USER", "status", "ACTIVE"),
                Map.of("id", "z-1", "category", "GOAL", "fact_key", "c", "content", "three", "version", 1,
                        "source_kind", "USER", "status", "ACTIVE")));
        PersonalMemoryService memory = new PersonalMemoryService(db, mock(TransactionTemplate.class));
        Map<String, Object> page = memory.listPaged(5L, "ACTIVE", null, "z-4", 2);
        assertEquals(2, ((List<?>) page.get("items")).size());
        assertTrue(Boolean.TRUE.equals(page.get("has_more")));
        assertEquals("z-2", page.get("next_cursor"));
        assertEquals(3, page.get("total_scanned"));
    }
}
