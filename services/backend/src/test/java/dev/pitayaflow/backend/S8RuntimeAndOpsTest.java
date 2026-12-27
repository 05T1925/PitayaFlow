package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * S8-04 regression tests: request correlation MDC, genuine NULL unreported metrics,
 * and real bridge usage settlement into DurableCallLedgerService.
 */
final class S8RuntimeAndOpsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void requestIdFilterPropagatesSafeIdRejectsUnsafeAndCleansMdc() throws Exception {
        RequestIdFilter filter = new RequestIdFilter();

        MockHttpServletRequest validReq = new MockHttpServletRequest("GET", "/api/v1/health");
        validReq.addHeader(RequestIdFilter.HEADER, "req-2026.trace_01");
        MockHttpServletResponse validRes = new MockHttpServletResponse();
        final String[] insideMdc = new String[1];
        filter.doFilter(validReq, validRes, (req, res) -> insideMdc[0] = MDC.get(RequestIdFilter.MDC_KEY));
        assertEquals("req-2026.trace_01", insideMdc[0]);
        assertEquals("req-2026.trace_01", validRes.getHeader(RequestIdFilter.HEADER));
        assertNull(MDC.get(RequestIdFilter.MDC_KEY), "MDC must always be cleared after request");

        MockHttpServletRequest unsafeReq = new MockHttpServletRequest("GET", "/api/v1/health");
        unsafeReq.addHeader(RequestIdFilter.HEADER, "bad\r\nheader-injection");
        MockHttpServletResponse unsafeRes = new MockHttpServletResponse();
        filter.doFilter(unsafeReq, unsafeRes, new MockFilterChain());
        String generated = unsafeRes.getHeader(RequestIdFilter.HEADER);
        assertNotNull(generated);
        assertTrue(generated.matches("^[0-9a-f-]{36}$"), "unsafe request ID must be replaced with UUID");
        assertNull(MDC.get(RequestIdFilter.MDC_KEY));
    }

    @Test
    void traceStudioPersistsAndReadsGenuineNullsForUnreportedMetrics() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TraceStudioService service = new TraceStudioService(db, MAPPER, null);

        service.recordMetrics(new TraceStudioService.AttemptMetricsInput(
                "att-unreported", 7L, "interview-review", null, 880L,
                null, null, null, null, "UNREPORTED", null,
                "interview-review", "high", null, null));

        verify(db).update(
                contains("INSERT INTO pf_attempt_metrics"),
                eq("att-unreported"), eq(7L), eq("interview-review"), isNull(), eq(880L),
                isNull(), isNull(), isNull(), isNull(), eq("UNREPORTED"),
                isNull(), eq("interview-review"), eq("high"), isNull(), isNull());

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("attempt_id", "att-unreported");
        row.put("owner_id", 7L);
        row.put("scenario", "interview-review");
        row.put("ttft_ms", null);
        row.put("total_ms", 880L);
        row.put("input_tokens", null);
        row.put("output_tokens", null);
        row.put("cached_tokens", null);
        row.put("prefix_hit_ratio", null);
        row.put("usage_status", "UNREPORTED");
        row.put("cap_reduced", null);
        when(db.queryForList(contains("WHERE m.attempt_id=?"), eq("att-unreported"))).thenReturn(List.of(row));

        Map<String, Object> detail = service.getDetail(7L, "att-unreported");
        @SuppressWarnings("unchecked")
        Map<String, Object> tokens = (Map<String, Object>) detail.get("tokens");
        assertNull(tokens.get("input_tokens"));
        assertNull(tokens.get("output_tokens"));
        assertNull(tokens.get("total_tokens"));
        assertNull(tokens.get("cached_tokens"));
        assertNull(tokens.get("prefix_hit_ratio"));
        assertEquals("UNREPORTED", tokens.get("usage_status"));
        assertNull(detail.get("cap_reduced"));
    }

    @Test
    void agentServiceSettleForwardsObservedUsageAndLatenciesToLedger() throws Exception {
        DurableCallLedgerService ledger = mock(DurableCallLedgerService.class);
        AgentService service = new AgentService(
                mock(JdbcTemplate.class), null, null, null, MAPPER, null,
                "", "node", "http://127.0.0.1:18080", "../../packages/contracts", "success", 0,
                null, null, null, null, ledger);

        JsonNode spec = MAPPER.readTree("{\"mode\":\"review-live\"}");
        JsonNode bridge = MAPPER.readTree("""
                {
                  "response_model": "deepseek-flash",
                  "runtime_metrics": {
                    "usage_status": "REPORTED",
                    "input_tokens": 1200,
                    "output_tokens": 350,
                    "ttft_ms": 210,
                    "total_ms": 1450
                  }
                }
                """);

        var ctor = Class.forName("dev.pitayaflow.backend.AgentService$Dispatch")
                .getDeclaredConstructor(String.class, String.class, long.class);
        ctor.setAccessible(true);
        Object dispatch = ctor.newInstance("call-99", "att-99", 2L);
        var settle = AgentService.class.getDeclaredMethod("settle",
                Class.forName("dev.pitayaflow.backend.AgentService$Dispatch"), JsonNode.class, JsonNode.class);
        settle.setAccessible(true);
        settle.invoke(service, dispatch, spec, bridge);

        verify(ledger).stageResult(
                "call-99", "att-99", 2L, "REPORTED",
                1200L, 350L, 1550L, "deepseek-flash", 210, 1450);
        verify(ledger).commitCall("call-99", "att-99", 2L, 1L);
    }
}
