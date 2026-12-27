package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.memory.PersonalMemoryController;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.memory.PersonalMemoryService.RecalledMemory;
import dev.pitayaflow.backend.trace.TraceStudioController;
import dev.pitayaflow.backend.trace.TraceStudioService;
import dev.pitayaflow.backend.trace.TraceStudioService.AttemptMetricsInput;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class MemoryAndTraceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void memoryLifecycleUpgradesVersionsWritesAuditAndSupportsPauseResumeRevoke() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        PersonalMemoryService service = new PersonalMemoryService(db, tx);

        // 1. Create new memory item (version = 1).
        when(db.queryForList(contains("FROM pf_memory_item WHERE owner_id=? AND fact_key=? FOR UPDATE"),
                eq(7L), eq("target_role")))
                .thenReturn(List.of());
        Map<String, Object> created = service.upsert(7L, "goal", "target_role", "准备后端高级工程师面试", "USER_MANUAL", null);
        String memId = String.valueOf(created.get("id"));
        assertNotNull(memId);
        assertEquals("GOAL", created.get("category"));
        assertEquals(1L, created.get("version"));
        assertEquals("ACTIVE", created.get("status"));
        assertEquals(true, created.get("created"));
        verify(db).update(contains("INSERT INTO pf_memory_item"),
                eq(memId), eq(7L), eq("GOAL"), eq("target_role"), eq("准备后端高级工程师面试"), eq("USER_MANUAL"), eq(null));
        verify(db).update(contains("INSERT INTO pf_memory_audit"),
                eq(memId), eq(7L), eq("CREATED"), eq(null), eq(1L), eq(null), eq("ACTIVE"));

        // 2. Upgrade existing fact_key (version 1 -> 2).
        Map<String, Object> existingV1 = memoryRow(memId, 7L, "GOAL", "target_role", "准备后端高级工程师面试", "USER_MANUAL", 1L, "ACTIVE");
        when(db.queryForList(contains("FROM pf_memory_item WHERE owner_id=? AND fact_key=? FOR UPDATE"),
                eq(7L), eq("target_role")))
                .thenReturn(List.of(existingV1));
        Map<String, Object> upgraded = service.upsert(7L, "GOAL", "target_role", "准备分布式系统架构师面试", "USER_MANUAL", "note-1");
        assertEquals(memId, upgraded.get("id"));
        assertEquals(2L, upgraded.get("version"));
        assertEquals(false, upgraded.get("created"));
        verify(db).update(contains("INSERT INTO pf_memory_audit"),
                eq(memId), eq(7L), eq("UPGRADED"), eq(1L), eq(2L), eq("ACTIVE"), eq("ACTIVE"));

        // 3. Update content by id (version 2 -> 3).
        Map<String, Object> existingV2 = memoryRow(memId, 7L, "GOAL", "target_role", "准备分布式系统架构师面试", "USER_MANUAL", 2L, "ACTIVE");
        when(db.queryForList(contains("FROM pf_memory_item WHERE id=? AND owner_id=? FOR UPDATE"),
                eq(memId), eq(7L)))
                .thenReturn(List.of(existingV2));
        Map<String, Object> updated = service.update(7L, memId, "重点攻克分布式一致性与存储引擎", null);
        assertEquals(3L, updated.get("version"));
        verify(db).update(contains("INSERT INTO pf_memory_audit"),
                eq(memId), eq(7L), eq("UPDATED"), eq(2L), eq(3L), eq("ACTIVE"), eq("ACTIVE"));

        // 4. Pause (version 3 -> 4) and Resume (version 4 -> 5).
        Map<String, Object> existingV3 = memoryRow(memId, 7L, "GOAL", "target_role", "重点攻克分布式一致性与存储引擎", "USER_MANUAL", 3L, "ACTIVE");
        when(db.queryForList(contains("FROM pf_memory_item WHERE id=? AND owner_id=? FOR UPDATE"),
                eq(memId), eq(7L)))
                .thenReturn(List.of(existingV3));
        Map<String, Object> paused = service.pause(7L, memId);
        assertEquals("PAUSED", paused.get("status"));
        assertEquals(4L, paused.get("version"));

        Map<String, Object> existingV4 = memoryRow(memId, 7L, "GOAL", "target_role", "重点攻克分布式一致性与存储引擎", "USER_MANUAL", 4L, "PAUSED");
        when(db.queryForList(contains("FROM pf_memory_item WHERE id=? AND owner_id=? FOR UPDATE"),
                eq(memId), eq(7L)))
                .thenReturn(List.of(existingV4));
        Map<String, Object> resumed = service.resume(7L, memId);
        assertEquals("ACTIVE", resumed.get("status"));
        assertEquals(5L, resumed.get("version"));

        // 5. Revoke (version 5 -> 6).
        Map<String, Object> existingV5 = memoryRow(memId, 7L, "GOAL", "target_role", "重点攻克分布式一致性与存储引擎", "USER_MANUAL", 5L, "ACTIVE");
        when(db.queryForList(contains("FROM pf_memory_item WHERE id=? AND owner_id=? FOR UPDATE"),
                eq(memId), eq(7L)))
                .thenReturn(List.of(existingV5));
        Map<String, Object> revoked = service.revoke(7L, memId);
        assertEquals("REVOKED", revoked.get("status"));
        assertEquals(6L, revoked.get("version"));
        verify(db).update(contains("INSERT INTO pf_memory_audit"),
                eq(memId), eq(7L), eq("REVOKED"), eq(5L), eq(6L), eq("ACTIVE"), eq("REVOKED"));

        // 6. Foreign owner update returns 404.
        when(db.queryForList(contains("FROM pf_memory_item WHERE id=? AND owner_id=? FOR UPDATE"),
                eq(memId), eq(99L)))
                .thenReturn(List.of());
        ApiError foreign = assertThrows(ApiError.class, () -> service.update(99L, memId, "tamper", null));
        assertEquals(HttpStatus.NOT_FOUND, foreign.getStatusCode());

        // 7. Controller endpoints wire cleanly via MockMvc.
        when(db.queryForList(contains("AND category=?"), eq(7L), eq("GOAL"))).thenReturn(List.of(existingV5));
        var mvc = MockMvcBuilders.standaloneSetup(new PersonalMemoryController(service)).build();
        mvc.perform(get("/api/v1/memory?category=GOAL").requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.items[0].fact_key").value("target_role"));

        when(db.queryForList(contains("FROM pf_memory_item WHERE id=? AND owner_id=? FOR UPDATE"),
                eq(memId), eq(7L))).thenReturn(List.of(existingV5));
        mvc.perform(put("/api/v1/memory/" + memId)
                        .requestAttr("pf_user_id", 7L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"更新后的记忆内容\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(6));

        when(db.queryForList(contains("FROM pf_memory_item WHERE id=? AND owner_id=? FOR UPDATE"),
                eq(memId), eq(7L))).thenReturn(List.of(existingV5));
        mvc.perform(post("/api/v1/memory/" + memId + "/pause").requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));

        when(db.queryForList(contains("FROM pf_memory_item WHERE id=? AND owner_id=? FOR UPDATE"),
                eq(memId), eq(7L))).thenReturn(List.of(existingV4));
        mvc.perform(post("/api/v1/memory/" + memId + "/resume").requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        when(db.queryForList(contains("FROM pf_memory_item WHERE id=? AND owner_id=? FOR UPDATE"),
                eq(memId), eq(7L))).thenReturn(List.of(existingV5));
        mvc.perform(delete("/api/v1/memory/" + memId).requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"));
    }

    @Test
    void recallGuardedFiltersStaleVersionsPausedRevokedCrossUserAndRespectsByteBudget() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        PersonalMemoryService service = new PersonalMemoryService(db, passThroughTransaction());

        Map<String, Object> validFirst = memoryRow("m-ok-1", 7L, "PREFERENCE", "style", "concise", "USER_MANUAL", 3L, "ACTIVE");
        Map<String, Object> staleVersion = memoryRow("m-stale", 7L, "WEAKNESS", "algo", "dp", "USER_MANUAL", 4L, "ACTIVE");
        Map<String, Object> paused = memoryRow("m-paused", 7L, "GOAL", "g1", "pause-me", "USER_MANUAL", 2L, "PAUSED");
        Map<String, Object> revoked = memoryRow("m-revoked", 7L, "BACKGROUND", "b1", "gone", "USER_MANUAL", 5L, "REVOKED");
        Map<String, Object> foreign = memoryRow("m-foreign", 88L, "GOAL", "other", "secret", "USER_MANUAL", 1L, "ACTIVE");
        Map<String, Object> overBudget = memoryRow("m-big", 7L, "BACKGROUND", "b2", "x".repeat(200), "USER_MANUAL", 1L, "ACTIVE");
        Map<String, Object> validSecond = memoryRow("m-ok-2", 7L, "WEAKNESS", "sql", "indexes", "USER_MANUAL", 2L, "ACTIVE");

        when(db.queryForList(contains("WHERE owner_id=? AND status='ACTIVE' AND id IN"), any(Object[].class)))
                .thenReturn(List.of(validFirst, staleVersion, paused, revoked, foreign, overBudget, validSecond));

        List<String> candidates = List.of("m-ok-1", "m-stale", "m-paused", "m-revoked", "m-foreign", "m-big", "m-ok-2");
        Map<String, Long> expectedVersions = Map.of(
                "m-ok-1", 3L,
                "m-stale", 2L,   // stale cache references v2 while DB is already v4
                "m-paused", 2L,
                "m-revoked", 5L,
                "m-foreign", 1L,
                "m-big", 1L,
                "m-ok-2", 2L);

        List<RecalledMemory> recalled = service.recallGuarded(7L, candidates, expectedVersions, 30);

        assertEquals(2, recalled.size());
        assertEquals("m-ok-1", recalled.get(0).id());
        assertEquals(3L, recalled.get(0).version());
        assertEquals("m-ok-2", recalled.get(1).id());
        assertEquals(2L, recalled.get(1).version());
    }

    @Test
    @SuppressWarnings("unchecked")
    void traceStudioListsRunsBuildsDagLatencyBreakdownAndEnforcesCrossUser404() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        AttemptTraceService attemptTraces = mock(AttemptTraceService.class);
        TraceStudioService service = new TraceStudioService(db, MAPPER, attemptTraces);

        // Verify sanitized metrics write rejects unsafe keys or bad usage_status.
        service.recordMetrics(new AttemptMetricsInput(
                "att-1", 7L, "question-review", 240L, 1200L, 1800, 420, 900, 0.75, "REPORTED",
                Map.of("system", 400, "evidence", 1200, "history", 200)));
        verify(db).update(contains("INSERT INTO pf_attempt_metrics"),
                eq("att-1"), eq(7L), eq("question-review"), eq(240L), eq(1200L),
                eq(1800), eq(420), eq(900), eq(0.5), eq("REPORTED"),
                eq("{\"evidence\":1200,\"history\":200,\"system\":400}"));
        assertThrows(ApiError.class, () -> service.recordMetrics(new AttemptMetricsInput(
                "att-bad", 7L, "review", 100L, 200L, 10, 10, 0, 0.5, "BOGUS", null)));

        // List recent traces for owner 7.
        Map<String, Object> summaryRow = new LinkedHashMap<>();
        summaryRow.put("attempt_id", "att-1");
        summaryRow.put("job_id", "job-1");
        summaryRow.put("scenario", "question-review");
        summaryRow.put("job_status", "SUCCEEDED");
        summaryRow.put("ttft_ms", 240L);
        summaryRow.put("total_ms", 1200L);
        summaryRow.put("input_tokens", 1800);
        summaryRow.put("output_tokens", 420);
        summaryRow.put("cached_tokens", 900);
        summaryRow.put("usage_status", "REPORTED");
        summaryRow.put("prefix_hit_ratio", 0.75);
        summaryRow.put("span_count", 3);
        summaryRow.put("tool_count", 1);
        summaryRow.put("model_count", 1);
        summaryRow.put("error_count", 0);
        summaryRow.put("created_at", "2026-12-24 12:00:00");

        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq(7L), eq(30)))
                .thenReturn(List.of(summaryRow));

        // Detail for owner 7 with metrics + allow-listed JSONL spans.
        Map<String, Object> detailRow = new LinkedHashMap<>();
        detailRow.put("attempt_id", "att-1");
        detailRow.put("owner_id", 7L);
        detailRow.put("scenario", "question-review");
        detailRow.put("ttft_ms", 240L);
        detailRow.put("total_ms", 1200L);
        detailRow.put("input_tokens", 1800);
        detailRow.put("output_tokens", 420);
        detailRow.put("cached_tokens", 900);
        detailRow.put("prefix_hit_ratio", 0.75);
        detailRow.put("usage_status", "REPORTED");
        detailRow.put("context_breakdown_json", "{\"system\":400,\"evidence\":1200,\"history\":400}");
        detailRow.put("created_at", "2026-12-24 12:00:00");
        detailRow.put("job_status", "SUCCEEDED");

        when(db.queryForList(contains("WHERE m.attempt_id=?"), eq("att-1")))
                .thenReturn(List.of(detailRow));

        List<JsonNode> spans = List.of(
                MAPPER.readTree("{\"seq\":1,\"type\":\"model\",\"name\":\"deepseek-flash\",\"at_ms\":0,\"duration_ms\":240,\"status\":\"ok\",\"bytes\":512}"),
                MAPPER.readTree("{\"seq\":2,\"type\":\"tool\",\"name\":\"read_review_transcript\",\"at_ms\":250,\"duration_ms\":180,\"status\":\"ok\"}"),
                MAPPER.readTree("{\"seq\":3,\"type\":\"turn\",\"name\":\"turn\",\"at_ms\":1200,\"status\":\"ok\"}"));
        when(attemptTraces.read("att-1", 7L)).thenReturn(Map.of(
                "meta", Map.of("attempt_id", "att-1", "job_id", "job-1", "total_ms", 1200L),
                "spans", spans));

        Map<String, Object> detail = service.getDetail(7L, "att-1");
        Map<String, Object> latency = (Map<String, Object>) detail.get("latency");
        assertEquals(240L, latency.get("ttft_ms"));
        assertEquals(960L, latency.get("generation_ms"));
        assertEquals(1200L, latency.get("total_ms"));
        assertEquals(0.2, latency.get("ttft_ratio"));

        Map<String, Object> breakdown = (Map<String, Object>) detail.get("context_breakdown");
        assertEquals(2000L, breakdown.get("total_context_tokens"));
        List<Map<String, Object>> segments = (List<Map<String, Object>>) breakdown.get("segments");
        assertEquals(3, segments.size());
        assertEquals(20.0, segments.get(0).get("percent"));
        assertEquals(60.0, segments.get(1).get("percent"));

        Map<String, Object> dag = (Map<String, Object>) detail.get("dag");
        List<Map<String, Object>> edges = (List<Map<String, Object>>) dag.get("edges");
        assertEquals(2, edges.size());
        assertEquals("TOOL_DISPATCH", edges.get(0).get("relation"));
        assertEquals("SEQUENCE", edges.get(1).get("relation"));

        // Cross-user access and missing attempt MUST both return identical 404.
        ApiError foreign = assertThrows(ApiError.class, () -> service.getDetail(99L, "att-1"));
        assertEquals(HttpStatus.NOT_FOUND, foreign.getStatusCode());

        when(db.queryForList(contains("WHERE m.attempt_id=?"), eq("att-missing"))).thenReturn(List.of());
        when(attemptTraces.read(eq("att-missing"), anyLong())).thenThrow(ApiError.missing());
        ApiError missing = assertThrows(ApiError.class, () -> service.getDetail(7L, "att-missing"));
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
        assertEquals(foreign.getReason(), missing.getReason());

        // MockMvc check including unified ErrorEnvelopeAdvice 404 response.
        var mvc = MockMvcBuilders.standaloneSetup(new TraceStudioController(service))
                .setControllerAdvice(new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES))
                .build();
        mvc.perform(get("/api/v1/traces").requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.items[0].attempt_id").value("att-1"))
                .andExpect(jsonPath("$.items[0].prefix_hit_ratio").value(0.5));

        mvc.perform(get("/api/v1/traces/att-1").requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.latency.ttft_ms").value(240))
                .andExpect(jsonPath("$.latency.generation_ms").value(960))
                .andExpect(jsonPath("$.tokens.usage_status").value("REPORTED"))
                .andExpect(jsonPath("$.dag.span_count").value(3));

        mvc.perform(get("/api/v1/traces/att-1").requestAttr("pf_user_id", 99L))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        mvc.perform(get("/api/v1/traces/att-missing").requestAttr("pf_user_id", 7L))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        assertFalse(MAPPER.writeValueAsString(detail).contains("SECRET"));
        assertTrue((boolean) detail.get("spans_available"));
        assertEquals("2026-12-24T12:00:00Z", detail.get("created_at"));
    }

    @Test
    void traceUnreportedUsageDoesNotExposeAnOldEstimatedHitRatioOrFabricatedLatencySplit() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TraceStudioService service = new TraceStudioService(db, MAPPER, null);
        Map<String, Object> row = Map.of(
                "attempt_id", "partial", "owner_id", 7L, "total_ms", 450L,
                "usage_status", "PARTIAL", "input_tokens", 100, "cached_tokens", 10, "prefix_hit_ratio", 0.8);
        when(db.queryForList(contains("WHERE m.attempt_id=?"), eq("partial"))).thenReturn(List.of(row));
        Map<String, Object> detail = service.getDetail(7L, "partial");
        assertNull(((Map<?, ?>) detail.get("tokens")).get("prefix_hit_ratio"));
        Map<?, ?> latency = (Map<?, ?>) detail.get("latency");
        assertNull(latency.get("ttft_ms"));
        assertNull(latency.get("generation_ms"));
        assertNull(latency.get("ttft_ratio"));
        assertEquals(450L, latency.get("total_ms"));
    }

    @Test
    void traceStudioListRecentFallsBackToAttemptTraceRowsAndFormatsIsoUtcTimestamps() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TraceStudioService service = new TraceStudioService(db, MAPPER, null);

        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq(7L), eq(30)))
                .thenReturn(List.of());
        Map<String, Object> traceOnlyRow = new LinkedHashMap<>();
        traceOnlyRow.put("attempt_id", "att-trace-only");
        traceOnlyRow.put("job_id", "job-9");
        traceOnlyRow.put("span_count", 4);
        traceOnlyRow.put("tool_count", 2);
        traceOnlyRow.put("model_count", 1);
        traceOnlyRow.put("error_count", 0);
        traceOnlyRow.put("total_ms", 850L);
        traceOnlyRow.put("operation", "REVIEW");
        traceOnlyRow.put("job_status", "SUCCEEDED");
        traceOnlyRow.put("created_at", "2026-12-24 13:15:30");
        when(db.queryForList(contains("FROM pf_attempt_trace t"), eq(7L), eq(30)))
                .thenReturn(List.of(traceOnlyRow));

        List<Map<String, Object>> recent = service.listRecent(7L);
        assertEquals(1, recent.size());
        assertEquals("att-trace-only", recent.getFirst().get("attempt_id"));
        assertEquals("REVIEW", recent.getFirst().get("scenario"));
        assertEquals("UNREPORTED", recent.getFirst().get("usage_status"));
        assertNull(recent.getFirst().get("prefix_hit_ratio"));
        assertEquals(850L, recent.getFirst().get("total_ms"));
        assertEquals("2026-12-24T13:15:30Z", recent.getFirst().get("created_at"));
    }

    private static Map<String, Object> memoryRow(
            String id,
            long ownerId,
            String category,
            String factKey,
            String content,
            String sourceKind,
            long version,
            String status) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("owner_id", ownerId);
        row.put("category", category);
        row.put("fact_key", factKey);
        row.put("content", content);
        row.put("source_kind", sourceKind);
        row.put("source_ref", null);
        row.put("version", version);
        row.put("status", status);
        row.put("created_at", "2026-12-24 12:00:00");
        row.put("updated_at", "2026-12-24 12:00:00");
        return row;
    }

    @SuppressWarnings("unchecked")
    private static TransactionTemplate passThroughTransaction() {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any(TransactionCallback.class))).thenAnswer(inv -> {
            TransactionCallback<Object> callback = inv.getArgument(0);
            return callback.doInTransaction(null);
        });
        return tx;
    }
}
