package dev.pitayaflow.backend.trace;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

class TraceStudioServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final TraceStudioService studio = new TraceStudioService(db, mapper, null);

    @Test
    void emptyAnalyticsHasThirtyUtcPointsWithNullMeasurements() {
        JsonNode result = mapper.valueToTree(studio.analytics(17L));
        LocalDate today = Instant.parse(result.path("updated_at").asText()).atOffset(ZoneOffset.UTC).toLocalDate();
        assertEquals("LIVE", result.path("source").asText());
        assertEquals(today.minusDays(29).toString(), result.path("window_start").asText());
        assertEquals(today.toString(), result.path("window_end").asText());
        assertEquals(30, result.path("window_days").asInt());
        assertEquals(0, result.path("sample_count").asInt());
        assertTrue(result.path("success_rate").isNull());
        JsonNode points = result.path("points");
        assertEquals(30, points.size());
        for (int i = 0; i < points.size(); i++) {
            JsonNode point = points.get(i);
            assertEquals(today.minusDays(29 - i).toString(), point.path("date").asText());
            assertEquals(0, point.path("run_count").asInt());
            assertEquals(0, point.path("sample_count").asInt());
            assertTrue(point.path("p50_ms").isNull());
            assertTrue(point.path("p95_ms").isNull());
            assertTrue(point.path("success_rate").isNull());
        }
        verify(db).queryForList(contains("UNION ALL"), eq(17L), eq(today.minusDays(29).atStartOfDay()),
                eq(today.plusDays(1).atStartOfDay()), eq(17L), eq(today.minusDays(29).atStartOfDay()),
                eq(today.plusDays(1).atStartOfDay()));
    }

    @Test
    void analyticsUsesAllRunsAsTheSuccessRateDenominatorAndKeepsUsageTotals() {
        when(db.queryForList(contains("UNION ALL"), anyLong(), any(), any(), anyLong(), any(), any()))
                .thenAnswer(invocation -> {
                    var start = invocation.<java.time.LocalDateTime>getArgument(2).toLocalDate().toString();
                    return List.of(
                            Map.of("run_date", start, "scenario", "VIDEO_QA", "total_ms", 100L,
                                    "job_status", "SUCCEEDED", "usage_status", "REPORTED",
                                    "input_tokens", 100, "output_tokens", 20, "cached_tokens", 25),
                            Map.of("run_date", start, "scenario", "VIDEO_QA", "total_ms", 250L,
                                    "error_count", 1, "usage_status", "UNREPORTED", "input_tokens", 999),
                            Map.of("run_date", start, "scenario", "VIDEO_QA", "total_ms", 1L, "job_status", "BLOCKED"));
                });
        JsonNode result = mapper.valueToTree(studio.analytics(7L));
        assertEquals(3, result.path("sample_count").asInt());
        assertEquals(1, result.path("succeeded_count").asInt());
        assertEquals(1, result.path("failed_count").asInt());
        assertEquals(1, result.path("blocked_count").asInt());
        assertEquals(0.3333, result.path("success_rate").asDouble());
        assertEquals(0.3333, result.at("/points/0/success_rate").asDouble());
        assertEquals(100, result.at("/points/0/p50_ms").asInt());
        assertEquals(250, result.at("/points/0/p95_ms").asInt());
        assertEquals(1, result.at("/by_scenario/0/error_runs").asInt());
        assertEquals(120, result.path("total_reported_tokens").asInt());
        assertEquals(0.25, result.path("avg_prefix_hit_ratio").asDouble());
    }

    @Test
    void compareKeepsAliasesAndOnlyRanksComparableRuns() throws Exception {
        attempt("a", "VIDEO_QA", "LLM_PRIMARY", 1_000L);
        attempt("faster", "VIDEO_QA", "LLM_PRIMARY", 700L);
        attempt("similar", "VIDEO_QA", null, 1_040L);
        attempt("other-slot", "VIDEO_QA", "LLM_AUXILIARY", 700L);
        attempt("other-scenario", "REVIEW", "LLM_AUXILIARY", 700L);
        attempt("blank-scenario", "", "LLM_PRIMARY", 700L);

        JsonNode faster = mapper.valueToTree(studio.compare(7L, "a", "faster"));
        assertEquals(faster.path("attempt_a"), faster.path("baseline"));
        assertEquals(faster.path("attempt_b"), faster.path("candidate"));
        assertEquals(faster.at("/diff/total_ms_pct_change"), faster.at("/diff/total_ms_pct"));
        assertEquals(-30.0, faster.at("/diff/total_ms_pct").asDouble());
        assertEquals("FASTER", faster.at("/diff/verdict").asText());
        assertTrue(faster.at("/comparability/scenario_match").asBoolean());
        assertTrue(faster.at("/comparability/model_slot_match").asBoolean());
        assertTrue(faster.at("/comparability/reason").isNull());

        JsonNode similar = mapper.valueToTree(studio.compare(7L, "a", "similar"));
        assertTrue(similar.at("/comparability/comparable").asBoolean());
        assertFalse(similar.at("/comparability/model_slot_match").asBoolean());
        assertEquals("SIMILAR", similar.at("/diff/verdict").asText());
        assertDescriptive("other-slot", "MODEL_SLOT_MISMATCH", true);
        assertDescriptive("other-scenario", "SCENARIO_MISMATCH", false);
        assertDescriptive("blank-scenario", "SCENARIO_MISMATCH", false);
        assertEquals(HttpStatus.NOT_FOUND,
                assertThrows(ApiError.class, () -> studio.compare(8L, "a", "faster")).getStatusCode());
    }

    @Test
    void dagRetainsStructuredAndLegacyCausesAndOnlyLinksExistingBlockers() throws Exception {
        attempt("dag", "VIDEO_QA", null, 100L);
        studio.cacheInlineSpans(7L, "dag", "VIDEO_QA", List.of(
                Map.of("seq", 1, "type", "gate", "status", "blocked"),
                Map.of("seq", 2, "type", "tool", "status", "NOT_EXECUTED",
                        "reason_code", "OUT_OF_SCOPE", "blocked_by", "span-1"),
                Map.of("seq", 3, "type", "tool", "status", "not_executed", "error_code", "CIRCUIT_OPEN:span-1"),
                Map.of("seq", 4, "type", "tool", "status", "not_executed", "error_code", "CIRCUIT_OPEN:call-1"),
                Map.of("seq", 5, "type", "tool", "status", "not_executed", "error_code", "CIRCUIT_OPEN:private body")));
        JsonNode detail = mapper.valueToTree(studio.getDetail(7L, "dag"));
        assertEquals("OUT_OF_SCOPE", detail.at("/dag/nodes/1/reason_code").asText());
        assertEquals("span-1", detail.at("/dag/nodes/1/blocked_by").asText());
        assertEquals("CIRCUIT_OPEN", detail.at("/dag/nodes/2/reason_code").asText());
        assertEquals("span-1", detail.at("/dag/nodes/2/blocked_by").asText());
        assertEquals("call-1", detail.at("/dag/nodes/3/blocked_by").asText());
        assertFalse(detail.toString().contains("private body"));
        assertEquals(4, detail.at("/dag/not_executed_tool_calls").asInt());
        var causalEdges = java.util.stream.StreamSupport.stream(detail.at("/dag/edges").spliterator(), false)
                .filter(edge -> "BLOCKED_BY".equals(edge.path("relation").asText())).toList();
        assertEquals(List.of(
                mapper.valueToTree(Map.of("from", "span-1", "to", "span-2", "relation", "BLOCKED_BY")),
                mapper.valueToTree(Map.of("from", "span-1", "to", "span-3", "relation", "BLOCKED_BY"))), causalEdges);
    }

    private void assertDescriptive(String attemptId, String reason, boolean scenarioMatch) throws Exception {
        JsonNode result = mapper.valueToTree(studio.compare(7L, "a", attemptId));
        assertEquals("DESCRIPTIVE_ONLY", result.at("/diff/verdict").asText());
        assertFalse(result.at("/comparability/comparable").asBoolean());
        assertEquals(scenarioMatch, result.at("/comparability/scenario_match").asBoolean());
        assertEquals(reason, result.at("/comparability/reason").asText());
    }

    private void attempt(String id, String scenario, String slot, long duration) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("owner_id", 7L);
        row.put("scenario", scenario);
        row.put("model_slot", slot);
        row.put("total_ms", duration);
        row.put("trace_object_key", null);
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq(id))).thenReturn(List.of(row));
    }
}
