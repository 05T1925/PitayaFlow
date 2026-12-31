package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.trace.TraceStudioService;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class S34OutboxAndEnvelopeUnitTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void healthSeparatesLocalConsumptionFromBrokerBacklog() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        Map<String, Object> localRow = new LinkedHashMap<>();
        localRow.put("pending_count", 1L);
        localRow.put("retrying_count", 0L);
        localRow.put("dead_lettered_count", 0L);
        localRow.put("oldest_pending_at", null);
        localRow.put("broker_acked_count", 0L);
        localRow.put("local_consumed_count", 1L);
        localRow.put("local_queued_count", 0L);
        localRow.put("recovery_consumed_count", 1L);
        Map<String, Object> brokerRow = new LinkedHashMap<>();
        brokerRow.put("pending_count", 3L);
        brokerRow.put("retrying_count", 2L);
        brokerRow.put("dead_lettered_count", 1L);
        brokerRow.put("oldest_pending_at", Timestamp.from(Instant.now().minusSeconds(4)));
        brokerRow.put("broker_acked_count", 4L);
        brokerRow.put("local_consumed_count", 2L);
        brokerRow.put("local_queued_count", 3L);
        brokerRow.put("recovery_consumed_count", 2L);
        when(db.queryForList(contains("FROM pf_outbox o JOIN pf_job j"), anyLong()))
                .thenReturn(List.of(localRow), List.of(brokerRow));

        TraceStudioService local = new TraceStudioService(db, MAPPER, null, null,
                new dev.pitayaflow.backend.narration.PipelineCheckpointStore(db), true, false);
        Map<String, Object> localOutbox = outbox(local.health(7L));
        assertEquals(0L, localOutbox.get("pending_count"));
        assertEquals(1L, localOutbox.get("local_consumed_count"));
        assertEquals(0L, localOutbox.get("recovery_consumed_count"));
        assertEquals(0L, localOutbox.get("local_queued_count"));
        assertEquals("LOCAL_POLLING", localOutbox.get("delivery_mode"));
        assertEquals(null, localOutbox.get("oldest_pending_age_ms"));

        TraceStudioService broker = new TraceStudioService(db, MAPPER, null, null,
                new dev.pitayaflow.backend.narration.PipelineCheckpointStore(db), true, true);
        Map<String, Object> brokerOutbox = outbox(broker.health(7L));
        assertEquals(3L, brokerOutbox.get("pending_count"));
        assertEquals(4L, brokerOutbox.get("broker_acked_count"));
        assertEquals(2L, brokerOutbox.get("recovery_consumed_count"));
        assertEquals(2L, brokerOutbox.get("retrying_count"));
        assertEquals(1L, brokerOutbox.get("dead_lettered_count"));
        assertEquals(0L, brokerOutbox.get("local_queued_count"));
        assertEquals("ROCKETMQ_OUTBOX", brokerOutbox.get("delivery_mode"));
    }

    @Test
    void outboxPublisherQueryBindsDeliveryToQueuedJobs() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        RocketMQTemplate mq = mock(RocketMQTemplate.class);
        when(db.queryForList(contains("dead_lettered_at IS NULL"), eq(8)))
                .thenReturn(List.of(Map.of("id", 11L, "job_id", "queued-job",
                        "delivery_seq", 0L, "attempts", 0)));
        when(db.update(contains("SET delivery_seq = delivery_seq + 1"), eq(45), eq(11L), eq(0L)))
                .thenReturn(1);
        when(db.queryForList("SELECT status FROM pf_job WHERE id = ?", String.class, "queued-job"))
                .thenReturn(List.of("QUEUED"));

        new OutboxPublisher(db, mq).deliver();

        verify(db).queryForList(contains("JOIN pf_job j ON j.id = o.job_id WHERE j.status = 'QUEUED'"), eq(8));
        verify(mq).syncSend("pf-s1-probe", "queued-job", 3000);
        verify(mq, never()).syncSend("pf-s1-probe", "terminal-job", 3000);
    }

    @Test
    void withdrawnPublicVideoCannotBeReplayed() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        IdentityService identity = mock(IdentityService.class);
        when(db.queryForList(contains("FROM pf_outbox o LEFT JOIN pf_job j"), eq(91L)))
                .thenReturn(List.of(Map.of("id", 91L, "job_id", "job-91",
                        "dead_lettered_at", Timestamp.from(Instant.now()), "subject_kind", "PUBLIC_VIDEO",
                        "media_id", "video-91", "job_status", "FAILED",
                        "failure_code", "OUTBOX_DEAD_LETTERED")));
        when(db.queryForList("SELECT status FROM pf_public_video WHERE id = ?", String.class, "video-91"))
                .thenReturn(List.of("WITHDRAWN"));

        ApiError error = assertThrows(ApiError.class,
                () -> new OutboxAdminService(db, tx, identity, null).replayDeadLetter(1L, 91L));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertEquals("video is not published", error.getReason());
    }

    @Test
    @SuppressWarnings("unchecked")
    void lifecycleEnvelopeCoversSuccessSecurityUnknownAndLocalConsumedWithoutRawText() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TraceStudioService studio = new TraceStudioService(db, MAPPER, null, null,
                new PipelineCheckpointStore(db), true, false);

        Map<String, Object> successRow = metrics("success", "INTERVIEW_REVIEW", "job-success", "SUCCEEDED");
        when(db.queryForList(contains("WHERE m.attempt_id=?"), eq("success")))
                .thenReturn(List.of(successRow));
        Map<String, Object> success = studio.getDetail(7L, "success");
        Map<String, Object> successEnvelope = (Map<String, Object>) success.get("lifecycle_envelope");
        assertEquals("VERIFIED", ((Map<String, Object>) successEnvelope.get("evidence_completion")).get("status"));
        assertEquals(true, ((Map<String, Object>) successEnvelope.get("evidence_completion")).get("publish_eligible"));
        assertEquals("LOCAL_CONSUMED", success.get("delivery_path"));

        studio.cacheInlineSpans(7L, "blocked", "COMPANION_CHAT",
                List.of(Map.of("type", "gate", "status", "blocked",
                        "error_code", "SECURITY_GUARD_BLOCKED", "detail", "private body")));
        when(db.queryForList(contains("WHERE m.attempt_id=?"), eq("blocked")))
                .thenReturn(List.of(metrics("blocked", "COMPANION_CHAT", null, "SUCCEEDED")));
        Map<String, Object> blocked = studio.getDetail(7L, "blocked");
        Map<String, Object> blockedEnvelope = (Map<String, Object>) blocked.get("lifecycle_envelope");
        assertEquals("BLOCKED", ((Map<String, Object>) blockedEnvelope.get("evidence_completion")).get("status"));
        assertEquals("SECURITY_BLOCKED", ((Map<String, Object>) blockedEnvelope.get("evidence_completion")).get("blocked_reason"));

        Map<String, Object> asrRow = metrics("asr", "VIDEO_ASR", "job-asr", "FAILED");
        when(db.queryForList(contains("WHERE m.attempt_id=?"), eq("asr"))).thenReturn(List.of(asrRow));
        when(db.queryForList(contains("j.operation='VIDEO_ASR'"), eq("job-asr"), eq(7L)))
                .thenReturn(List.of(Map.of("status", "FAILED", "failure_code", "ASR_TIMEOUT",
                        "result_json", "{\"captions_published\":false,\"window_stages\":["
                                + "{\"window_index\":0,\"start_ms\":0,\"end_ms\":10,\"status\":\"COMPLETED\"},"
                                + "{\"window_index\":1,\"start_ms\":10,\"end_ms\":20,\"status\":\"UNKNOWN\"}]}")));
        when(db.queryForList(contains("owner_id=? AND (attempt_id=? OR job_id=?)"), eq(7L), eq("asr"), eq("job-asr")))
                .thenReturn(List.of(Map.of("call_id", "call-asr", "job_id", "job-asr",
                        "attempt_id", "asr", "state", "UNKNOWN", "usage_status", "UNKNOWN")));
        Map<String, Object> asr = studio.getDetail(7L, "asr");
        Map<String, Object> asrEnvelope = (Map<String, Object>) asr.get("lifecycle_envelope");
        Map<String, Object> execution = (Map<String, Object>) asrEnvelope.get("execution");
        assertEquals(2, execution.get("unit_count"));
        assertEquals(1, execution.get("unknown_units"));
        assertEquals("PARTIAL", ((Map<String, Object>) asrEnvelope.get("evidence_completion")).get("status"));
        assertEquals("PROVIDER_OUTCOME_UNKNOWN",
                ((Map<String, Object>) asrEnvelope.get("evidence_completion")).get("blocked_reason"));
        assertFalse(MAPPER.writeValueAsString(asrEnvelope).contains("private body"));
    }

    private static Map<String, Object> outbox(Map<String, Object> health) {
        return (Map<String, Object>) health.get("outbox");
    }

    private static Map<String, Object> metrics(String attemptId, String scenario, String jobId, String status) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("attempt_id", attemptId);
        row.put("owner_id", 7L);
        row.put("scenario", scenario);
        row.put("trace_job_id", jobId);
        row.put("job_status", status);
        row.put("outbox_id", jobId == null ? null : 1L);
        row.put("total_ms", 100L);
        row.put("usage_status", "REPORTED");
        row.put("input_tokens", 10);
        row.put("output_tokens", 5);
        row.put("cached_tokens", 0);
        row.put("trace_object_key", null);
        return row;
    }

    @SuppressWarnings("unchecked")
    private static TransactionTemplate passThroughTransaction() {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any(TransactionCallback.class))).thenAnswer(invocation -> {
            TransactionCallback<Object> callback = invocation.getArgument(0);
            return callback.doInTransaction(null);
        });
        return tx;
    }
}
