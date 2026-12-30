package dev.pitayaflow.backend.narration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class PublicVideoNarrationStageTraceTest {
    @Test
    void checkpointStoreLoadsEveryStateInWindowOrder() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(contains("ORDER BY chunk_index ASC"), eq("job-1"), eq("VIDEO_ASR")))
                .thenReturn(List.of(
                        Map.of("chunk_index", 0, "start_ms", 0L, "end_ms", 1_200_000L,
                                "status", "RUNNING", "units_json", "{\"schema\":1}"),
                        Map.of("chunk_index", 1, "start_ms", 1_195_000L, "end_ms", 2_400_000L,
                                "status", "UNKNOWN", "units_json", "{\"failure_code\":\"ASR_TIMEOUT\"}")));

        var rows = new PipelineCheckpointStore(db).loadAll("job-1", "VIDEO_ASR");

        assertEquals(List.of(0, 1), rows.keySet().stream().toList());
        assertEquals("RUNNING", rows.get(0).status());
        assertEquals("UNKNOWN", rows.get(1).status());
    }

    @Test
    void checkpointStoreRejectsStatusesOutsideTheStateMachine() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        var store = new PipelineCheckpointStore(db);

        assertThrows(IllegalArgumentException.class,
                () -> store.saveState("job-1", "VIDEO_ASR", 0, 0L, 10L, "DISPATCHING", null));
    }

    @Test
    void activeWindowsUseThePlanAndOnlyExposeStructuralMetadata() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        var mapper = new ObjectMapper();
        var store = new PipelineCheckpointStore(db);
        when(db.queryForList(contains("ORDER BY chunk_index ASC"), eq("job-1"), eq("VIDEO_ASR")))
                .thenReturn(List.of(Map.of("chunk_index", 0, "start_ms", 0L, "end_ms", 1_200_000L,
                        "status", "COMPLETED", "units_json", """
                        {"schema":1,"epoch":1,"call_id":"receipt","attempt_id":"attempt","utterances":["private text"]}
                        """)));
        var windows = PipelineCheckpointStore.windows(3_600_000L, true);
        var snapshot = PipelineCheckpointStore.readNarration(mapper, store, "job-1", "RUNNING", null, windows, 2,
                List.of(Map.of("call_id", "receipt", "state", "COMMITTED", "usage_status", "UNKNOWN")));
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        snapshot.addTo(result, "job-1");
        var view = mapper.valueToTree(result);
        assertEquals("job-1", view.path("trace_attempt_id").asText());
        assertEquals(3, view.path("window_stages").size());
        assertEquals("COMMITTED", view.at("/window_stages/0/ledger_state").asText());
        assertEquals(1, view.at("/call_ledger_summary/reused_windows").asInt());
        assertEquals("UNREPORTED", view.at("/call_ledger_summary/usage_status").asText());
        assertEquals(1_195_000, view.at("/window_stages/1/start_ms").asLong());
        assertEquals("PENDING", view.at("/window_stages/2/status").asText());
        assertFalse(view.toString().contains("private text"));
        assertFalse(snapshot.published());
        assertEquals(1, PipelineCheckpointStore.windows(2_000_000L, false).size());
    }

    @Test
    void deterministicFailureIsDistinctFromAnUnconfirmedChargeAndBlocksTheTail() throws Exception {
        var mapper = new ObjectMapper();
        var result = mapper.readTree("""
                {"window_stages":[
                 {"window_index":0,"start_ms":0,"end_ms":10,"status":"FAILED","call_id":"a",
                  "failure_code":"ASR_REJECTED_400","utterances":["private text"]},
                 {"window_index":1,"start_ms":9,"end_ms":20,"status":"NOT_EXECUTED"}]}
                """);
        var snapshot = PipelineCheckpointStore.readNarration(mapper, null, "job-1", "FAILED", result, List.of(), 1,
                List.of(Map.of("call_id", "a", "state", "UNKNOWN_CHARGED", "usage_status", "UNKNOWN")));
        assertEquals("FAILED", snapshot.stages().getFirst().status());
        assertEquals("UNKNOWN_CHARGED", snapshot.stages().getFirst().ledgerState());
        var spans = TraceStudioService.narrationSpans(snapshot.stages(), false, 42, "ASR_REJECTED_400");
        assertEquals("ASR_REJECTED_400", spans.getFirst().get("error_code"));
        assertEquals("not_executed", spans.get(1).get("status"));
        assertEquals("span-1", spans.get(1).get("blocked_by"));
        assertEquals("span-1", spans.getLast().get("blocked_by"));
        assertEquals("publish_captions", spans.getLast().get("name"));
        assertEquals(42L, spans.getLast().get("at_ms"));
        assertFalse(spans.toString().contains("private text"));
        assertEquals("USER_CANCELLED", TraceStudioService.narrationSpans(snapshot.stages(), false, 42, "CANCELLED")
                .getLast().get("reason_code"));
    }

    @Test
    void usageSummaryDoesNotAssumeUnreportedCallsAreFree() {
        var reported = Map.<String, Object>of("call_id", "a", "state", "COMMITTED", "usage_status", "REPORTED");
        var estimated = Map.<String, Object>of("call_id", "b", "state", "COMMITTED", "usage_status", "ESTIMATED");
        var unknown = Map.<String, Object>of("call_id", "c", "state", "UNKNOWN", "usage_status", "UNKNOWN");
        assertEquals("REPORTED", usage(List.of(reported)));
        assertEquals("PARTIAL", usage(List.of(estimated)));
        assertEquals("PARTIAL", usage(List.of(reported, unknown)));
        assertEquals("UNREPORTED", usage(List.of(unknown)));
        assertEquals("UNREPORTED", usage(List.of()));
    }

    private String usage(List<Map<String, Object>> calls) {
        return (String) PipelineCheckpointStore.snapshot(List.of(), "FAILED", calls).summary().get("usage_status");
    }
}
