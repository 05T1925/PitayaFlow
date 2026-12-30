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
    void securityGuardOverridesSuccessfulJobInEveryProjectionAndNeverCountsAsSuccess() throws Exception {
        String date = LocalDate.now(ZoneOffset.UTC).toString();
        Map<String, Object> row = Map.of("attempt_id", "guard", "owner_id", 7L, "scenario", " companion ",
                "job_status", "SUCCEEDED", "run_date", date, "total_ms", 34L, "error_count", 0);
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq(7L), eq(30))).thenReturn(List.of(row));
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq("guard"))).thenReturn(List.of(row));
        when(db.queryForList(contains("UNION ALL"), anyLong(), any(), any(), anyLong(), any(), any()))
                .thenReturn(List.of(row));
        studio.cacheInlineSpans(7L, "guard", "companion-chat", List.of(Map.of(
                "type", "gate", "name", "security_guard", "status", "blocked", "error_code", "SECURITY_GUARD_BLOCKED")));
        attempt("ok", "COMPANION_CHAT", null, 680L);
        var recent = studio.listRecent(7L).getFirst();
        assertEquals("COMPANION_CHAT", recent.get("scenario"));
        assertEquals("BLOCKED", recent.get("status"));
        assertEquals(0, recent.get("error_count"));
        assertEquals("BLOCKED", studio.getDetail(7L, "guard").get("status"));
        JsonNode analytics = mapper.valueToTree(studio.analytics(7L));
        assertEquals(1, analytics.path("blocked_count").asInt());
        assertEquals(0, analytics.path("succeeded_count").asInt());
        assertEquals(0.0, analytics.path("success_rate").doubleValue());
        assertEquals(0.0, analytics.at("/points/29/success_rate").doubleValue());
        assertEquals("COMPANION_CHAT", analytics.at("/by_scenario/0/scenario").asText());
        JsonNode diff = mapper.valueToTree(studio.compare(7L, "ok", "guard"));
        assertEquals("BLOCKED", diff.at("/candidate/status").asText());
        assertEquals("DESCRIPTIVE_ONLY", diff.at("/diff/verdict").asText());
        assertFalse(diff.at("/comparability/comparable").asBoolean());
        assertEquals("OUTCOME_MISMATCH", diff.at("/comparability/incomparable_reasons/0").asText());
        assertEquals("DESCRIPTIVE_ONLY", studio.compare(7L, "guard", "guard").get("verdict"));
    }

    @Test
    void distinctToolNodesRemainAddressableEvenWhenNamesMatch() throws Exception {
        attempt("plan", "video-qa", "video-qa", 100L);
        List<String> statuses = List.of("ok", "error", "not_executed", "BLOCKED", "skipped");
        studio.cacheInlineSpans(7L, "plan", "video-qa", statuses.stream()
                .map(status -> Map.<String, Object>of("type", "tool", "name", "read", "status", status)).toList());
        JsonNode detail = mapper.valueToTree(studio.getDetail(7L, "plan"));
        assertEquals("BLOCKED", detail.path("status").asText());
        assertEquals("VIDEO_QA", detail.path("scenario").asText());
        assertEquals("video-qa", detail.path("model_slot").asText());
        assertEquals(detail.path("tool_plan"), detail.at("/dag/tool_plan"));
        Map.of("planned", List.of("span-1", "span-2", "span-3", "span-4", "span-5"),
                "executed", List.of("span-1", "span-2"), "not_executed", List.of("span-3"),
                "blocked", List.of("span-4"), "skipped", List.of("span-5")).forEach((group, nodes) -> {
                    assertEquals(mapper.valueToTree(nodes), detail.at("/tool_plan/" + group));
                    assertEquals(nodes.size(), detail.at("/tool_plan/counts/" + group).asInt());
                    assertEquals(nodes.size(), detail.path(group + "_tool_calls").asInt());
                });
    }

    @Test
    void comparisonRejectsInconsistentOutcomesAndUsageAfterNormalizingAliases() throws Exception {
        for (String raw : List.of("interview-review", "video-qa", "comment-watch", "companion-chat", "video-asr", "evidence-audit")) {
            assertEquals(raw.toUpperCase(java.util.Locale.ROOT).replace('-', '_'), TraceStudioService.normalizeScenario(" " + raw + " "));
        }
        attempt("a", "interview-review", null, 1_000L);
        for (String outcome : List.of("FAILED", "CANCELLED", "INCOMPLETE")) {
            attempt(outcome, "INTERVIEW_REVIEW", null, 120L);
            String status = switch (outcome) {
                case "FAILED" -> "error";
                case "CANCELLED" -> "cancelled";
                default -> "interrupted";
            };
            studio.cacheInlineSpans(7L, outcome, "INTERVIEW_REVIEW", List.of(Map.of("type", "tool", "status", status)));
            assertEquals(outcome, studio.getDetail(7L, outcome).get("status"));
            assertDescriptive(outcome, "OUTCOME_MISMATCH", true);
        }
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq("partial"))).thenReturn(List.of(Map.of(
                "owner_id", 7L, "scenario", "INTERVIEW_REVIEW", "usage_status", "PARTIAL", "input_tokens", 100)));
        assertDescriptive("partial", "USAGE_STATUS_MISMATCH", true);
    }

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
        attempt("similar", "VIDEO_QA", "LLM_PRIMARY", 1_040L);
        attempt("missing-slot", "VIDEO_QA", null, 1_040L);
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
        assertTrue(similar.at("/comparability/model_slot_match").asBoolean());
        assertEquals("SIMILAR", similar.at("/diff/verdict").asText());
        assertDescriptive("missing-slot", "MODEL_SLOT_MISMATCH", true);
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

    @Test
    void jobReceiptsIncludeOtherAttemptsAndKeepOwnerScope() throws Exception {
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq("attempt"))).thenReturn(List.of(
                Map.of("owner_id", 7L, "trace_job_id", "task", "scenario", "REVIEW", "total_ms", 321L)));
        when(db.queryForList(contains("owner_id=? AND (attempt_id=? OR job_id=?)"), eq(7L), eq("attempt"), eq("task")))
                .thenReturn(List.of(Map.of("call_id", "call", "attempt_id", "earlier", "job_id", "task",
                        "state", "UNKNOWN", "failure_code", "ASR_NETWORK", "usage_status", "UNKNOWN")));
        JsonNode detail = mapper.valueToTree(studio.getDetail(7L, "attempt"));
        assertEquals("task", detail.path("job_id").asText());
        assertEquals("earlier", detail.at("/call_ledger/0/attempt_id").asText());
        assertEquals("ASR_NETWORK", detail.at("/call_ledger/0/failure_code").asText());
        assertFalse(detail.has("window_stages"));
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ApiError.class, () -> studio.getDetail(8L, "attempt")).getStatusCode());
    }

    @Test
    void currentNarrationSnapshotOverridesStaleCacheAndFollowsReconciliation() throws Exception {
        attempt("task", "VIDEO_ASR", null, 200L);
        studio.cacheInlineSpans(7L, "task", "VIDEO_ASR", List.of(
                Map.of("seq", 1, "type", "gate", "name", "publish_captions", "status", "ok")));
        String result = """
                {"captions_published":true,"window_stages":[
                  {"window_index":0,"start_ms":0,"end_ms":1200000,"status":"COMPLETED","reused":true},
                  {"window_index":1,"start_ms":1195000,"end_ms":2400000,"status":"UNKNOWN","call_id":"call",
                   "ledger_state":"UNKNOWN","failure_code":"ASR_TIMEOUT","text":"never expose"},
                  {"window_index":2,"start_ms":2395000,"end_ms":3600000,"status":"NOT_EXECUTED"}]}
                """;
        when(db.queryForList(contains("j.operation='VIDEO_ASR'"), eq("task"), eq(7L))).thenReturn(List.of(
                Map.of("status", "FAILED", "failure_code", "ASR_TIMEOUT", "result_json", result)));
        when(db.queryForList(contains("owner_id=? AND (attempt_id=? OR job_id=?)"), eq(7L), eq("task"), eq("task")))
                .thenReturn(List.of(Map.of("call_id", "call", "attempt_id", "subrequest", "job_id", "task",
                        "state", "UNKNOWN_CHARGED", "usage_status", "UNKNOWN", "failure_code", "ASR_TIMEOUT")));
        JsonNode detail = mapper.valueToTree(studio.getDetail(7L, "task"));
        assertFalse(detail.toString().contains("never expose"));
        assertFalse(detail.path("captions_published").asBoolean());
        assertEquals("UNKNOWN_CHARGED", detail.at("/window_stages/1/ledger_state").asText());
        assertEquals(1, detail.at("/call_ledger_summary/unknown_charged_calls").asInt());
        assertEquals(1, detail.at("/call_ledger_summary/reused_windows").asInt());
        assertEquals("UNREPORTED", detail.at("/call_ledger_summary/usage_status").asText());
        assertEquals("HIT", detail.at("/timeline/0/cache_state").asText());
        assertEquals("PROVIDER_OUTCOME_UNKNOWN", detail.at("/timeline/1/error_code").asText());
        assertEquals("span-2", detail.at("/timeline/2/blocked_by").asText());
        assertEquals("span-2", detail.at("/timeline/3/blocked_by").asText());
        assertEquals("not_executed", detail.at("/timeline/3/status").asText());
        assertEquals(1, detail.path("not_executed_tool_calls").asInt());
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
