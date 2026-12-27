package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import dev.pitayaflow.backend.trace.ToolCircuitStateService;
import dev.pitayaflow.backend.trace.ToolCircuitStateService.FailureClass;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

class S16HarnessResilienceAndPerfTest {

    @Test
    void toolOutcomeClassesKeepCircuitAndCorrectionCountersIndependent() {
        ToolCircuitStateService service = new ToolCircuitStateService(null);
        String task = "task-" + UUID.randomUUID();
        Long version = null;
        ToolCircuitStateService.Outcome outcome = null;
        for (int seq = 0; seq < 5; seq++) {
            outcome = service.recordOutcome(7L, task, "tool", "attempt-a", "batch-a", seq,
                    FailureClass.PARAM_CORRECTION, version);
            assertTrue(outcome.applied());
            version = outcome.state().stateVersion();
        }
        assertNotNull(outcome);
        assertEquals(5, outcome.state().paramCorrectionCount());
        assertEquals(0, outcome.state().consecutiveFailures());
        assertFalse(outcome.state().tripped());
        assertTrue(service.isParamCorrectionExhausted(task, "tool"));

        ToolCircuitStateService execution = new ToolCircuitStateService(null);
        String executionTask = "task-" + UUID.randomUUID();
        execution.recordFailure(7L, executionTask, "tool", "TIMEOUT", 3);
        execution.recordFailure(7L, executionTask, "tool", "TIMEOUT", 3);
        assertFalse(execution.isTripped(executionTask, "tool"));
        execution.recordFailure(7L, executionTask, "tool", "TIMEOUT", 3);
        assertTrue(execution.isTripped(executionTask, "tool"));
    }

    @Test
    void policyCancellationAndStaleEventsDoNotTripOrOverwriteState() {
        ToolCircuitStateService service = new ToolCircuitStateService(null);
        String task = "task-" + UUID.randomUUID();
        ToolCircuitStateService.Outcome policy = service.recordOutcome(
                2L, task, "tool", "attempt-a", "batch-a", 0L, FailureClass.POLICY_DENIAL, null);
        ToolCircuitStateService.Outcome cancelled = service.recordOutcome(
                2L, task, "tool", "attempt-a", "batch-a", 1L, FailureClass.CANCELLED,
                policy.state().stateVersion());
        ToolCircuitStateService.Outcome stale = service.recordOutcome(
                2L, task, "tool", "attempt-a", "batch-a", 1L, FailureClass.EXECUTION_FAILURE,
                policy.state().stateVersion());

        assertTrue(policy.applied());
        assertTrue(cancelled.applied());
        assertFalse(cancelled.state().tripped());
        assertEquals(0, cancelled.state().consecutiveFailures());
        assertFalse(stale.applied());
        assertEquals(cancelled.state().stateVersion(), stale.state().stateVersion());
        Map<String, Object> snapshot = service.snapshotForBridge(task, "tool");
        assertEquals(cancelled.state().stateVersion(), snapshot.get("state_version"));
        assertEquals("attempt-a", snapshot.get("attempt_id"));
        assertEquals("CANCELLED", snapshot.get("failure_class"));
    }

    @Test
    void idempotentAdmissionBypassesCapacityAndChangedPayloadConflicts() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate transaction = mock(TransactionTemplate.class);
        QueueAdmissionService admission = new QueueAdmissionService(db, transaction);

        assertNull(admission.admitOrReplay(9L, "PROBE", true, true));
        var conflict = assertThrows(ApiError.class,
                () -> admission.admitOrReplay(9L, "PROBE", true, false));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());

        when(db.queryForList(contains("FROM pf_queue_admission"), eq("PROBE")))
                .thenReturn(List.of(Map.of("max_global", 2, "max_per_user", 2)));
        when(db.queryForObject(contains("FROM pf_job WHERE operation=?"), eq(Integer.class), eq("PROBE")))
                .thenReturn(0);
        when(db.queryForObject(contains("FROM pf_job WHERE owner_id=?"), eq(Integer.class), eq(9L), eq("PROBE")))
                .thenReturn(0);
        QueueAdmissionService.CapacitySnapshot snapshot = admission.admitOrReplay(9L, "PROBE", false, true);
        assertEquals(0, snapshot.activeGlobal());
        assertEquals(2, snapshot.maxGlobal());

        when(db.queryForObject(contains("FROM pf_job WHERE operation=?"), eq(Integer.class), eq("PROBE")))
                .thenReturn(2);
        var full = assertThrows(ApiError.class, () -> admission.admitOrReplay(9L, "PROBE", false, true));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, full.getStatusCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void hotSearchUsesOneRedisScriptRoundTrip() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any())).thenReturn(1L);
        CommunityReadCache cache = new CommunityReadCache(redis, null, null);

        cache.recordHotSearch("distributed systems");

        verify(redis).execute(any(RedisScript.class), anyList(), eq("1"), eq("distributed systems"),
                eq("500"), eq("259200"));
        verify(redis, never()).opsForZSet();
    }

    @Test
    void migrationAndTerminalPublishContractsContainTheS16Guards() throws Exception {
        String migration = readProjectFile(
                "services/backend/src/main/resources/db/migration/V50__s16_tool_circuit_fencing_and_recovery_index.sql");
        assertTrue(migration.contains("attempt_id VARCHAR(64) NOT NULL DEFAULT ''"));
        assertTrue(migration.contains("failure_class VARCHAR(32) NOT NULL DEFAULT 'EXECUTION_FAILURE'"));
        assertTrue(migration.contains("idx_pf_tool_failure_state_attempt"));
        assertTrue(migration.contains("idx_pf_job_recovery_cursor"));

        String agent = readProjectFile("services/backend/src/main/java/dev/pitayaflow/backend/AgentService.java");
        String review = readProjectFile("services/backend/src/main/java/dev/pitayaflow/backend/QuestionReviewService.java");
        for (String source : List.of(agent, review)) {
            assertTrue(source.contains("WHERE id=? AND epoch=? AND claim_token=? AND status='RUNNING'"));
            assertTrue(source.contains("cancel_requested=FALSE AND lease_until>NOW(3) AND deadline_at>NOW(3)"));
        }

        String objectStore = readProjectFile("services/backend/src/main/java/dev/pitayaflow/backend/ObjectStore.java");
        assertTrue(objectStore.contains("new byte[256 * 1024]"));
        String jobs = readProjectFile("services/backend/src/main/java/dev/pitayaflow/backend/JobService.java");
        assertTrue(jobs.contains("(j.created_at, j.id) > (?, ?)"));
        assertTrue(jobs.contains("ORDER BY j.created_at ASC, j.id ASC LIMIT ?"));
    }

    private static String readProjectFile(String path) throws Exception {
        Path candidate = Path.of(path);
        if (!Files.exists(candidate) && path.startsWith("services/backend/")) {
            candidate = Path.of(path.substring("services/backend/".length()));
        }
        return Files.readString(candidate);
    }
}
