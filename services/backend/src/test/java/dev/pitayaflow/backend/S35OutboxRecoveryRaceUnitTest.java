package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class S35OutboxRecoveryRaceUnitTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void recoveryClaimThatObservesRunningReleasesClaimWithoutSending() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        RocketMQTemplate mq = mock(RocketMQTemplate.class);
        when(db.queryForList(contains("FROM pf_outbox o"), eq(8)))
                .thenReturn(List.of(outboxRow(1L, "race-running", 0L, 0)));
        when(db.update(contains("SET delivery_seq = delivery_seq + 1"), eq(45), eq(1L), eq(0L)))
                .thenReturn(1);
        when(db.queryForList("SELECT status FROM pf_job WHERE id = ?", String.class, "race-running"))
                .thenReturn(List.of("RUNNING"));

        new OutboxPublisher(db, mq).deliver();

        verify(db).update(contains("SET claim_until = NULL WHERE id = ? AND delivery_seq = ?"),
                eq(1L), eq(1L));
        verify(mq, never()).syncSend("pf-s1-probe", "race-running", 3000);
        verify(db, never()).update(contains("SET delivered_at = NOW(3)"), eq(1L), eq(1L));
    }

    @Test
    void queuedClaimSendsAndAcknowledgesBrokerDelivery() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        RocketMQTemplate mq = mock(RocketMQTemplate.class);
        when(db.queryForList(contains("FROM pf_outbox o"), eq(8)))
                .thenReturn(List.of(outboxRow(2L, "broker-ack", 4L, 1)));
        when(db.update(contains("SET delivery_seq = delivery_seq + 1"), eq(45), eq(2L), eq(4L)))
                .thenReturn(1);
        when(db.queryForList("SELECT status FROM pf_job WHERE id = ?", String.class, "broker-ack"))
                .thenReturn(List.of("QUEUED"));

        new OutboxPublisher(db, mq).deliver();

        verify(mq).syncSend("pf-s1-probe", "broker-ack", 3000);
        verify(db).update(contains("SET delivered_at = NOW(3)"), eq(2L), eq(5L));

        Map<String, Object> row = metricsRow("attempt-broker-ack", "broker-ack", "SUCCEEDED");
        row.put("outbox_delivered_at", Timestamp.from(Instant.now()));
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq("attempt-broker-ack")))
                .thenReturn(List.of(row));
        Map<String, Object> detail = new TraceStudioService(db, MAPPER, null).getDetail(7L, "attempt-broker-ack");
        assertEquals("BROKER_ACK", detail.get("delivery_path"));
        assertEquals("BROKER_ACK", ((Map<?, ?>) detail.get("lifecycle_envelope"))
                .get("prepared") instanceof Map<?, ?> prepared ? prepared.get("delivery_path") : null);
    }

    @Test
    void recoveredSuccessIsNotPendingAndIsReportedAsRecoveryConsumed() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        Map<String, Object> healthRow = new LinkedHashMap<>();
        healthRow.put("pending_count", 0L);
        healthRow.put("retrying_count", 0L);
        healthRow.put("dead_lettered_count", 0L);
        healthRow.put("oldest_pending_at", null);
        healthRow.put("broker_acked_count", 0L);
        healthRow.put("local_consumed_count", 1L);
        healthRow.put("local_queued_count", 0L);
        healthRow.put("recovery_consumed_count", 1L);
        when(db.queryForList(contains("FROM pf_outbox o JOIN pf_job j"), anyLong()))
                .thenReturn(List.of(healthRow));

        TraceStudioService studio = new TraceStudioService(db, MAPPER, null, null,
                new PipelineCheckpointStore(db), true, true);
        Map<String, Object> outbox = outbox(studio.health(7L));
        assertEquals(0L, outbox.get("pending_count"));
        assertEquals(1L, outbox.get("recovery_consumed_count"));
        assertNull(outbox.get("oldest_pending_age_ms"));

        Map<String, Object> row = metricsRow("attempt-recovered", "recovered-success", "SUCCEEDED");
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq("attempt-recovered")))
                .thenReturn(List.of(row));
        Map<String, Object> detail = studio.getDetail(7L, "attempt-recovered");
        assertEquals("RECOVERY_CONSUMED", detail.get("delivery_path"));
        Map<?, ?> envelope = (Map<?, ?>) detail.get("lifecycle_envelope");
        assertEquals("RECOVERY_CONSUMED", ((Map<?, ?>) envelope.get("prepared")).get("delivery_path"));
    }

    @Test
    void queuedAndConsumedPathsFollowMqModeAndRecoveryCountIsZeroLocally() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        Map<String, Object> brokerQueued = metricsRow("attempt-broker-queued", "broker-queued", "QUEUED");
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq("attempt-broker-queued")))
                .thenReturn(List.of(brokerQueued));
        TraceStudioService broker = new TraceStudioService(db, MAPPER, null, null,
                new PipelineCheckpointStore(db), true, true);
        assertEquals("BROKER_PENDING", broker.getDetail(7L, "attempt-broker-queued").get("delivery_path"));

        Map<String, Object> localQueued = metricsRow("attempt-local-queued", "local-queued", "QUEUED");
        Map<String, Object> localConsumed = metricsRow("attempt-local-consumed", "local-consumed", "SUCCEEDED");
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq("attempt-local-queued")))
                .thenReturn(List.of(localQueued));
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq("attempt-local-consumed")))
                .thenReturn(List.of(localConsumed));
        TraceStudioService local = new TraceStudioService(db, MAPPER, null, null,
                new PipelineCheckpointStore(db), true, false);
        assertEquals("LOCAL_QUEUED", local.getDetail(7L, "attempt-local-queued").get("delivery_path"));
        assertEquals("LOCAL_CONSUMED", local.getDetail(7L, "attempt-local-consumed").get("delivery_path"));

        Map<String, Object> healthRow = new LinkedHashMap<>();
        healthRow.put("pending_count", 1L);
        healthRow.put("retrying_count", 0L);
        healthRow.put("dead_lettered_count", 0L);
        healthRow.put("oldest_pending_at", Timestamp.from(Instant.now().minusSeconds(2)));
        healthRow.put("broker_acked_count", 0L);
        healthRow.put("local_consumed_count", 1L);
        healthRow.put("local_queued_count", 1L);
        healthRow.put("recovery_consumed_count", 1L);
        when(db.queryForList(contains("FROM pf_outbox o JOIN pf_job j"), anyLong()))
                .thenReturn(List.of(healthRow));
        Map<String, Object> localOutbox = outbox(local.health(7L));
        assertEquals(0L, localOutbox.get("pending_count"));
        assertEquals(0L, localOutbox.get("recovery_consumed_count"));
        assertEquals(1L, localOutbox.get("local_queued_count"));
    }

    private static Map<String, Object> outboxRow(long id, String jobId, long deliverySeq, int attempts) {
        return Map.of("id", id, "job_id", jobId, "delivery_seq", deliverySeq, "attempts", attempts);
    }

    private static Map<String, Object> metricsRow(String attemptId, String jobId, String status) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("attempt_id", attemptId);
        row.put("owner_id", 7L);
        row.put("scenario", "INTERVIEW_REVIEW");
        row.put("trace_job_id", jobId);
        row.put("job_status", status);
        row.put("outbox_id", 1L);
        row.put("outbox_delivered_at", null);
        row.put("outbox_dead_lettered_at", null);
        row.put("total_ms", 100L);
        row.put("usage_status", "REPORTED");
        row.put("input_tokens", 10);
        row.put("output_tokens", 5);
        row.put("cached_tokens", 0);
        row.put("trace_object_key", null);
        row.put("trace_created_at", null);
        return row;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> outbox(Map<String, Object> health) {
        return (Map<String, Object>) health.get("outbox");
    }
}
