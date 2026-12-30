package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.assistant.CompanionAssistantService;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.interview.InterviewGapCourseLinkService;
import dev.pitayaflow.backend.interview.InterviewGapRepracticeService;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
import dev.pitayaflow.backend.search.GlobalSearchService;
import dev.pitayaflow.backend.trace.TraceStudioService;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * S30 unit verification for Trace Studio terminal status/scenario/DAG/compare unification
 * and positive {@link VideoSegmentOrigin} allowlist enforcement across all remaining segment entrypoints.
 */
final class S30TraceAndAllowlistUnitTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void spanStatusHandlesTruncatedAndEmptySpansWithoutFabricatingSuccess() throws Exception {
        assertNull(TraceStudioService.spanStatus(List.of()));
        assertNull(TraceStudioService.spanStatus(null));

        JsonNode truncated = MAPPER.readTree("{\"seq\":1,\"type\":\"model\",\"status\":\"truncated\"}");
        assertEquals("INCOMPLETE", TraceStudioService.spanStatus(List.of(truncated)));

        JsonNode cancelled = MAPPER.readTree("{\"seq\":1,\"type\":\"turn\",\"status\":\"cancelled\"}");
        assertEquals("CANCELLED", TraceStudioService.spanStatus(List.of(cancelled)));

        JdbcTemplate db = mock(JdbcTemplate.class);
        TraceStudioService studio = new TraceStudioService(db, MAPPER, null);
        Map<String, Object> runningRow = new LinkedHashMap<>();
        runningRow.put("attempt_id", "att-empty");
        runningRow.put("owner_id", 7L);
        runningRow.put("scenario", "AGENT");
        runningRow.put("job_status", "RUNNING");
        runningRow.put("total_ms", 10L);
        runningRow.put("error_count", 0);
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq("att-empty"))).thenReturn(List.of(runningRow));
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq(7L), eq(30))).thenReturn(List.of(runningRow));

        assertEquals("RUNNING", studio.getDetail(7L, "att-empty").get("status"));
        assertEquals("RUNNING", studio.listRecent(7L).getFirst().get("status"));
    }

    @Test
    void videoAsrSummarizeRunAlignsWithDetailOnActiveFailedAndUnknownLedgerCalls() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TraceStudioService studio = new TraceStudioService(db, MAPPER, null);
        String today = LocalDate.now(ZoneOffset.UTC).toString();

        // Stale cache claims publish_captions=ok, but live ledger has UNKNOWN call on job task-asr.
        studio.cacheInlineSpans(7L, "task-asr", "VIDEO_ASR", List.of(
                Map.of("seq", 1, "type", "gate", "name", "publish_captions", "status", "ok")));

        Map<String, Object> metricsRow = new LinkedHashMap<>();
        metricsRow.put("attempt_id", "task-asr");
        metricsRow.put("job_id", "task-asr");
        metricsRow.put("owner_id", 7L);
        metricsRow.put("scenario", "VIDEO_ASR");
        metricsRow.put("job_status", "SUCCEEDED");
        metricsRow.put("run_date", today);
        metricsRow.put("total_ms", 420L);
        metricsRow.put("error_count", 0);

        String resultJson = """
                {"captions_published":true,"window_stages":[
                  {"window_index":0,"start_ms":0,"end_ms":1200000,"status":"COMPLETED","call_id":"call-1"}
                ]}
                """;
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq(7L), eq(30))).thenReturn(List.of(metricsRow));
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq("task-asr"))).thenReturn(List.of(metricsRow));
        when(db.queryForList(contains("UNION ALL"), anyLong(), any(), any(), anyLong(), any(), any()))
                .thenReturn(List.of(metricsRow));
        when(db.queryForList(contains("j.operation='VIDEO_ASR'"), eq("task-asr"), eq(7L)))
                .thenReturn(List.of(Map.of("status", "SUCCEEDED", "epoch", 1L, "result_json", resultJson)));
        when(db.queryForList(contains("owner_id=? AND (attempt_id=? OR job_id=?)"), eq(7L), eq("task-asr"), eq("task-asr")))
                .thenReturn(List.of(Map.of("call_id", "call-1", "job_id", "task-asr", "attempt_id", "sub-1",
                        "state", "UNKNOWN", "usage_status", "UNKNOWN", "failure_code", "ASR_TIMEOUT")));

        assertEquals("FAILED", studio.getDetail(7L, "task-asr").get("status"));
        assertEquals("FAILED", studio.listRecent(7L).getFirst().get("status"));
        Map<String, Object> analytics = studio.analytics(7L);
        assertEquals(1, analytics.get("failed_count"));
        assertEquals(0, analytics.get("succeeded_count"));

        // Active RUNNING job with stale ok cache must project current active status, never SUCCEEDED.
        studio.cacheInlineSpans(7L, "task-live", "VIDEO_ASR", List.of(
                Map.of("seq", 1, "type", "gate", "name", "publish_captions", "status", "ok")));
        Map<String, Object> runningMetrics = new LinkedHashMap<>();
        runningMetrics.put("attempt_id", "task-live");
        runningMetrics.put("job_id", "task-live");
        runningMetrics.put("owner_id", 7L);
        runningMetrics.put("scenario", "VIDEO_ASR");
        runningMetrics.put("job_status", "RUNNING");
        runningMetrics.put("total_ms", 100L);
        runningMetrics.put("error_count", 0);
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq(7L), eq(30)))
                .thenReturn(List.of(runningMetrics));
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq("task-live")))
                .thenReturn(List.of(runningMetrics));
        when(db.queryForList(contains("j.operation='VIDEO_ASR'"), eq("task-live"), eq(7L)))
                .thenReturn(List.of(Map.of("status", "RUNNING", "epoch", 1L, "current_duration", 600_000L)));
        when(db.queryForList(contains("FROM pf_pipeline_checkpoint"), eq("task-live"), eq("VIDEO_ASR")))
                .thenReturn(List.of(Map.of("chunk_index", 0, "start_ms", 0L, "end_ms", 600_000L,
                        "status", "RUNNING", "units_json", "{\"epoch\":1}")));
        when(db.queryForList(contains("owner_id=? AND (attempt_id=? OR job_id=?)"), eq(7L), eq("task-live"), eq("task-live")))
                .thenReturn(List.of());

        assertEquals("INCOMPLETE", studio.getDetail(7L, "task-live").get("status"));
        assertEquals("INCOMPLETE", studio.listRecent(7L).getFirst().get("status"));
    }

    @Test
    void scenarioAliasMergesReviewAndInterviewReviewInAnalytics() {
        assertEquals("INTERVIEW_REVIEW", TraceStudioService.normalizeScenario("REVIEW"));
        assertEquals("INTERVIEW_REVIEW", TraceStudioService.normalizeScenario("review"));
        assertEquals("INTERVIEW_REVIEW", TraceStudioService.normalizeScenario("interview-review"));

        JdbcTemplate db = mock(JdbcTemplate.class);
        TraceStudioService studio = new TraceStudioService(db, MAPPER, null);
        String today = LocalDate.now(ZoneOffset.UTC).toString();
        when(db.queryForList(contains("UNION ALL"), anyLong(), any(), any(), anyLong(), any(), any()))
                .thenReturn(List.of(
                        Map.of("run_date", today, "operation", "REVIEW", "total_ms", 200L, "job_status", "SUCCEEDED"),
                        Map.of("run_date", today, "scenario", "INTERVIEW_REVIEW", "total_ms", 400L, "job_status", "SUCCEEDED")));

        JsonNode analytics = MAPPER.valueToTree(studio.analytics(7L));
        assertEquals(1, analytics.path("by_scenario").size());
        assertEquals("INTERVIEW_REVIEW", analytics.at("/by_scenario/0/scenario").asText());
        assertEquals(2, analytics.at("/by_scenario/0/runs").asInt());
    }

    @Test
    void toolPlanDistinguishesInterruptedNodesAndDagDeduplicatesRepeatedSeq() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TraceStudioService studio = new TraceStudioService(db, MAPPER, null);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("owner_id", 7L);
        row.put("scenario", "VIDEO_QA");
        row.put("total_ms", 300L);
        row.put("trace_object_key", null);
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq("att-dag"))).thenReturn(List.of(row));

        studio.cacheInlineSpans(7L, "att-dag", "VIDEO_QA", List.of(
                Map.of("seq", 1, "type", "model", "name", "deepseek", "status", "ok", "duration_ms", 50),
                Map.of("seq", 2, "type", "tool", "name", "read_video_units", "status", "ok", "duration_ms", 40),
                Map.of("seq", 2, "type", "tool", "name", "read_video_units", "status", "interrupted",
                        "error_code", "TOOL_RESULT_MISSING", "duration_ms", 80),
                Map.of("seq", 3, "type", "tool", "name", "read_video_units", "status", "not_executed",
                        "reason_code", "CIRCUIT_OPEN", "blocked_by", "span-2")));

        JsonNode detail = MAPPER.valueToTree(studio.getDetail(7L, "att-dag"));
        assertEquals("INCOMPLETE", detail.path("status").asText());
        assertEquals(4, detail.at("/dag/nodes").size());
        assertEquals("span-2", detail.at("/dag/nodes/1/node_id").asText());
        assertEquals("span-2-2", detail.at("/dag/nodes/2/node_id").asText());
        // Compatibility: executed_tool_calls still counts interrupted tools; interrupted group explicitly isolates them.
        assertEquals(2, detail.path("executed_tool_calls").asInt());
        assertEquals(1, detail.path("interrupted_tool_calls").asInt());
        assertEquals(1, detail.at("/tool_plan/counts/interrupted").asInt());
        assertEquals("span-2-2", detail.at("/tool_plan/interrupted/0").asText());
        assertEquals(3, detail.at("/tool_plan/counts/planned").asInt());
        assertEquals(1, detail.at("/tool_plan/counts/not_executed").asInt());
    }

    @Test
    void compareForcesDescriptiveOnlyOnOneSidedOrDifferentModelSlotWhileAllowingBothNull() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TraceStudioService studio = new TraceStudioService(db, MAPPER, null);
        stubMetrics(db, "slot-primary", "VIDEO_QA", "LLM_PRIMARY", 1000L);
        stubMetrics(db, "slot-null-a", "VIDEO_QA", null, 700L);
        stubMetrics(db, "slot-null-b", "VIDEO_QA", null, 500L);
        stubMetrics(db, "slot-aux", "VIDEO_QA", "LLM_AUXILIARY", 700L);

        JsonNode oneNull = MAPPER.valueToTree(studio.compare(7L, "slot-primary", "slot-null-a"));
        assertFalse(oneNull.at("/comparability/comparable").asBoolean());
        assertEquals("DESCRIPTIVE_ONLY", oneNull.at("/diff/verdict").asText());
        assertEquals("MODEL_SLOT_MISMATCH", oneNull.at("/comparability/reason").asText());

        JsonNode reverseNull = MAPPER.valueToTree(studio.compare(7L, "slot-null-a", "slot-primary"));
        assertFalse(reverseNull.at("/comparability/comparable").asBoolean());
        assertEquals("DESCRIPTIVE_ONLY", reverseNull.at("/diff/verdict").asText());
        assertEquals("MODEL_SLOT_MISMATCH", reverseNull.at("/comparability/reason").asText());

        JsonNode mismatched = MAPPER.valueToTree(studio.compare(7L, "slot-primary", "slot-aux"));
        assertFalse(mismatched.at("/comparability/comparable").asBoolean());
        assertEquals("MODEL_SLOT_MISMATCH", mismatched.at("/comparability/reason").asText());

        JsonNode bothNull = MAPPER.valueToTree(studio.compare(7L, "slot-null-a", "slot-null-b"));
        assertTrue(bothNull.at("/comparability/comparable").asBoolean());
        assertEquals("FASTER", bothNull.at("/diff/verdict").asText());
    }

    @Test
    @SuppressWarnings("unchecked")
    void companionTruncatedAndCancelledRunsPersistSpanStatusWithoutPrewarm() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TraceStudioService realStudio = new TraceStudioService(db, MAPPER, null);
        OutboundUrlGuard urlGuard = mock(OutboundUrlGuard.class);
        OutboundHttpGateway outbound = mock(OutboundHttpGateway.class);
        when(urlGuard.validate(any(URI.class))).thenAnswer(inv -> inv.getArgument(0));
        HttpResponse<String> truncatedResp = mock(HttpResponse.class);
        when(truncatedResp.statusCode()).thenReturn(200);
        when(truncatedResp.body()).thenReturn("""
                {"model":"deepseek-flash","choices":[{"message":{"content":"半截回答"},"finish_reason":"length"}]}
                """);
        when(outbound.send(any(), any(HttpResponse.BodyHandler.class), any())).thenReturn(truncatedResp);

        CompanionAssistantService companion = new CompanionAssistantService(
                MAPPER, null, null, null, null, urlGuard, outbound, null, realStudio, null,
                "https://api.example.test", "test-key", "deepseek-flash", 5_000L);
        try {
            Map<String, Object> aborted = companion.chat(7L, new CompanionAssistantService.ChatRequest(
                    "请讲解 Raft 选主", null, null, null, 0L, List.of(), null, false));
            assertEquals("MODEL_STREAM_TRUNCATED", aborted.get("status"));
            assertEquals(Boolean.FALSE, aborted.get("persisted"));

            ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
            verify(db).update(
                    contains("INSERT INTO pf_attempt_metrics"),
                    eq(aborted.get("attempt_id")), eq(7L), eq("COMPANION_CHAT"),
                    any(), anyLong(), any(), any(), any(), any(), eq("UNREPORTED"),
                    jsonCaptor.capture(), eq("companion-chat"), eq("off"), eq(512), eq(Boolean.FALSE));
            JsonNode persistedBreakdown = MAPPER.readTree(jsonCaptor.getValue());
            assertEquals("INCOMPLETE", persistedBreakdown.path("_span_status").asText());
        } finally {
            companion.shutdown();
        }

        // Thread interruption before commit must also write explicit interrupted terminal span status.
        JdbcTemplate dbCancel = mock(JdbcTemplate.class);
        TraceStudioService cancelStudio = new TraceStudioService(dbCancel, MAPPER, null);
        CompanionAssistantService offlineCompanion = new CompanionAssistantService(
                MAPPER, null, null, null, null, null, null, null, cancelStudio, null,
                "", "", "", 5_000L);
        try {
            Thread.currentThread().interrupt();
            Map<String, Object> interrupted = offlineCompanion.chat(7L, new CompanionAssistantService.ChatRequest(
                    "解释分布式锁", null, null, null, 0L, List.of(), null, false));
            assertTrue(Thread.interrupted());
            assertEquals("INTERRUPTED", interrupted.get("status"));
            assertEquals(Boolean.FALSE, interrupted.get("persisted"));

            ArgumentCaptor<String> cancelJson = ArgumentCaptor.forClass(String.class);
            verify(dbCancel).update(
                    contains("INSERT INTO pf_attempt_metrics"),
                    eq(interrupted.get("attempt_id")), eq(7L), eq("COMPANION_CHAT"),
                    any(), anyLong(), any(), any(), any(), any(), eq("UNREPORTED"),
                    cancelJson.capture());
            assertEquals("INCOMPLETE", MAPPER.readTree(cancelJson.getValue()).path("_span_status").asText());
        } finally {
            Thread.interrupted();
            offlineCompanion.shutdown();
        }
    }

    @Test
    void agentServiceRecordRuntimeMetricsPreservesBusinessScenarioSeparateFromModelSlot() throws Exception {
        TraceStudioService studioMock = mock(TraceStudioService.class);
        AgentService agentService = new AgentService(
                mock(JdbcTemplate.class), null, null, null, MAPPER, null,
                "", "node", "http://127.0.0.1:18080", "../../packages/contracts", "success", 0,
                null, null, studioMock);

        JsonNode reviewSpec = MAPPER.readTree("{\"attempt_id\":\"att-r1\",\"owner_id\":\"7\",\"mode\":\"review-live\"}");
        JsonNode reviewBridge = MAPPER.readTree("""
                {"runtime_metrics":{"model_slot":"primary-slot-alpha","usage_status":"UNREPORTED","total_ms":500}}
                """);
        agentService.recordRuntimeMetrics(reviewSpec, reviewBridge);

        JsonNode videoSpec = MAPPER.readTree("{\"attempt_id\":\"att-v1\",\"owner_id\":\"7\",\"mode\":\"video-qa\"}");
        JsonNode videoBridge = MAPPER.readTree("""
                {"runtime_metrics":{"model_slot":"fast-slot-beta","usage_status":"UNREPORTED","total_ms":300}}
                """);
        agentService.recordRuntimeMetrics(videoSpec, videoBridge);

        ArgumentCaptor<TraceStudioService.AttemptMetricsInput> captor =
                ArgumentCaptor.forClass(TraceStudioService.AttemptMetricsInput.class);
        verify(studioMock, org.mockito.Mockito.times(2)).recordMetrics(captor.capture());
        List<TraceStudioService.AttemptMetricsInput> recorded = captor.getAllValues();
        assertEquals("INTERVIEW_REVIEW", recorded.get(0).scenario());
        assertEquals("primary-slot-alpha", recorded.get(0).modelSlot());
        assertEquals("VIDEO_QA", recorded.get(1).scenario());
        assertEquals("fast-slot-beta", recorded.get(1).modelSlot());
    }

    @Test
    void attemptTraceServiceRejectsDuplicateSeqBeforeAnyPersistence() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        ObjectStore store = mock(ObjectStore.class);
        AttemptTraceService service = new AttemptTraceService(db, store, MAPPER);

        Path dupFile = tempDir.resolve("dup-seq.jsonl");
        String jsonl = "{\"kind\":\"meta\",\"attempt\":\"att-dup\",\"scenario\":\"interview-review\",\"schema\":1,\"spans\":2}\n"
                + "{\"seq\":1,\"type\":\"model\",\"name\":\"m\",\"at_ms\":0,\"status\":\"ok\"}\n"
                + "{\"seq\":1,\"type\":\"tool\",\"name\":\"t\",\"at_ms\":10,\"status\":\"ok\"}\n";
        Files.writeString(dupFile, jsonl, StandardCharsets.UTF_8);

        IllegalStateException err = assertThrows(IllegalStateException.class,
                () -> service.record("att-dup", "job-dup", 7L, dupFile));
        assertTrue(err.getMessage().contains("duplicate seq"));
        verifyNoInteractions(db, store);
    }

    @Test
    @SuppressWarnings("unchecked")
    void allFiveRemainingVideoSegmentEntrypointsEnforcePositiveAllowlist() {
        // 1. HybridRetrievalService (both authoritative evidence & lexical SQL)
        JdbcTemplate hybridDb = mock(JdbcTemplate.class);
        when(hybridDb.queryForList(contains("FROM pf_public_video WHERE id=?"), eq("vid-1")))
                .thenReturn(List.of(Map.of("owner_id", 7L, "source_version", 1L, "status", "PUBLISHED")));
        when(hybridDb.queryForList(contains("FROM pf_video_unit"), eq("vid-1"), eq(1L))).thenReturn(List.of());
        when(hybridDb.queryForList(contains("FROM pf_video_segment"), eq("vid-1"), eq(1L))).thenReturn(List.of());

        HybridRetrievalService hybrid = new HybridRetrievalService(
                hybridDb, new AnalysisModeRouter(), mock(PersonalMemoryService.class), null, null);
        hybrid.loadAuthoritativeVideoEvidence(7L, "vid-1", 1L);
        hybrid.searchHybrid(new RetrievalPort.HybridSearchRequest(
                7L, "vid-1", 1L, "Redis 缓存", 5, false, List.of(), 1024, null));

        ArgumentCaptor<String> hybridSql = ArgumentCaptor.forClass(String.class);
        verify(hybridDb, org.mockito.Mockito.times(3))
                .queryForList(hybridSql.capture(), eq("vid-1"), eq(1L));
        List<String> hybridSegSqls = hybridSql.getAllValues().stream()
                .filter(sql -> sql.contains("FROM pf_video_segment")).toList();
        assertEquals(2, hybridSegSqls.size());
        for (String sql : hybridSegSqls) {
            assertTrue(sql.contains(VideoSegmentOrigin.QUOTABLE_SQL), sql);
            assertFalse(sql.contains("NOT IN"), sql);
        }

        // 2. GlobalSearchService (FULLTEXT + LIKE fallback, plus origin & time_precision projection)
        JdbcTemplate searchDb = mock(JdbcTemplate.class);
        when(searchDb.queryForList(contains("MATCH(s.text_content) AGAINST"), anyString(), anyString(), eq(10)))
                .thenReturn(List.of(Map.ofEntries(
                        Map.entry("segment_id", 1L), Map.entry("video_id", "vid-1"), Map.entry("video_title", "并发课程"),
                        Map.entry("source_version", 1L), Map.entry("media_kind", "VIDEO"), Map.entry("duration_ms", 60_000L),
                        Map.entry("start_ms", 1000L), Map.entry("end_ms", 5000L), Map.entry("source_type", "NARRATION"),
                        Map.entry("origin", "SYNTHETIC"), Map.entry("snippet", "讲解线程池核心参数"), Map.entry("score", 1.5))));
        GlobalSearchService search = new GlobalSearchService(searchDb);
        Map<String, Object> ftRes = search.search(null, "线程池", "segments", 10);
        List<Map<String, Object>> ftSegs = (List<Map<String, Object>>) ftRes.get("segments");
        assertEquals(1, ftSegs.size());
        assertEquals("SYNTHETIC_SCRIPT", ftSegs.getFirst().get("origin"));
        assertEquals("SYNTHETIC", ftSegs.getFirst().get("time_precision"));

        ArgumentCaptor<String> ftSearchSql = ArgumentCaptor.forClass(String.class);
        verify(searchDb).queryForList(ftSearchSql.capture(), anyString(), anyString(), eq(10));
        assertTrue(ftSearchSql.getValue().contains(VideoSegmentOrigin.QUOTABLE_SQL));
        assertFalse(ftSearchSql.getValue().contains("NOT IN"));

        // Trigger LIKE fallback on GlobalSearchService
        JdbcTemplate likeSearchDb = mock(JdbcTemplate.class);
        when(likeSearchDb.queryForList(contains("MATCH(s.text_content) AGAINST"), anyString(), anyString(), eq(5)))
                .thenThrow(new DataAccessResourceFailureException("ft unavailable"));
        when(likeSearchDb.queryForList(contains("s.text_content LIKE"), anyString(), eq(5)))
                .thenReturn(List.of(Map.ofEntries(
                        Map.entry("segment_id", 2L), Map.entry("video_id", "vid-1"), Map.entry("video_title", "并发课程"),
                        Map.entry("source_version", 1L), Map.entry("media_kind", "VIDEO"), Map.entry("duration_ms", 60_000L),
                        Map.entry("start_ms", 6000L), Map.entry("end_ms", 9000L), Map.entry("source_type", "VISUAL"),
                        Map.entry("origin", "OCR"), Map.entry("time_precision", "KEYFRAME"),
                        Map.entry("snippet", "线程池队列"), Map.entry("score", 1.0))));
        Map<String, Object> likeRes = new GlobalSearchService(likeSearchDb).search(null, "线程池", "segments", 5);
        List<Map<String, Object>> likeSegs = (List<Map<String, Object>>) likeRes.get("segments");
        assertEquals("OCR", likeSegs.getFirst().get("origin"));
        assertEquals("KEYFRAME", likeSegs.getFirst().get("time_precision"));
        ArgumentCaptor<String> likeSearchSql = ArgumentCaptor.forClass(String.class);
        verify(likeSearchDb).queryForList(likeSearchSql.capture(), anyString(), eq(5));
        assertTrue(likeSearchSql.getValue().contains(VideoSegmentOrigin.QUOTABLE_SQL));
        assertFalse(likeSearchSql.getValue().contains("NOT IN"));

        // 3. InterviewGapCourseLinkService (FULLTEXT + fallback scan)
        JdbcTemplate linkDb = mock(JdbcTemplate.class);
        when(linkDb.queryForList(contains("MATCH(s.text_content)"), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new DataAccessResourceFailureException("ft unavailable"));
        when(linkDb.queryForList(contains("FROM pf_public_video v JOIN pf_video_segment s")))
                .thenReturn(List.of());
        new InterviewGapCourseLinkService(linkDb).findByQuery("Redis 缓存穿透", 3);

        ArgumentCaptor<String> linkFtSql = ArgumentCaptor.forClass(String.class);
        verify(linkDb).queryForList(linkFtSql.capture(), anyString(), anyString(), anyString(), anyString());
        assertTrue(linkFtSql.getValue().contains(VideoSegmentOrigin.QUOTABLE_SQL));
        assertFalse(linkFtSql.getValue().contains("'OCR','ASR'"));

        ArgumentCaptor<String> linkScanSql = ArgumentCaptor.forClass(String.class);
        verify(linkDb).queryForList(linkScanSql.capture());
        assertTrue(linkScanSql.getValue().contains(VideoSegmentOrigin.QUOTABLE_SQL));
        assertFalse(linkScanSql.getValue().contains("'OCR','ASR'"));

        // 4. LearningCardService (create + availability + batchAvailability)
        JdbcTemplate cardDb = mock(JdbcTemplate.class);
        TransactionTemplate cardTx = passThroughTransaction();
        when(cardDb.queryForList(contains("FROM pf_public_video WHERE id=? FOR UPDATE"), eq("vid-1")))
                .thenReturn(List.of(Map.of("status", "PUBLISHED", "source_version", 1L, "duration_ms", 60_000L)));
        when(cardDb.queryForList(contains("FROM pf_video_segment"), eq(99L), eq("vid-1"), eq(1L)))
                .thenReturn(List.of(Map.of("start_ms", 0L, "end_ms", 5000L, "source_type", "VISUAL", "origin", "KEYFRAME")));

        LearningCardService cards = new LearningCardService(cardDb, mock(PublicVideoService.class), cardTx);
        assertThrows(ApiError.class, () -> cards.create(7L, "vid-1", 1L, 99L, "q", "note"));
        ArgumentCaptor<String> createSegSql = ArgumentCaptor.forClass(String.class);
        verify(cardDb).queryForList(createSegSql.capture(), eq(99L), eq("vid-1"), eq(1L));
        assertTrue(createSegSql.getValue().contains(VideoSegmentOrigin.QUOTABLE_SQL));

        // Verify availability() and batchAvailability() SQL both embed QUOTABLE_SQL
        when(cardDb.query(contains("FROM pf_learning_card c"), any(RowMapper.class), eq("card-1"), eq(7L)))
                .thenAnswer(inv -> {
                    RowMapper<?> rm = inv.getArgument(1);
                    ResultSet rs = mockCardResultSet("card-1", 7L, "vid-1", 1L, 10L);
                    return List.of(rm.mapRow(rs, 0));
                });
        when(cardDb.query(contains("FROM pf_public_video v WHERE v.id=?"), any(RowMapper.class),
                eq(10L), eq("vid-1"), eq(1L), eq(0L), eq(5000L), eq("vid-1")))
                .thenReturn(List.of(Map.of("status", "PUBLISHED", "version", 1L, "seg_ok", 0)));
        assertEquals("SOURCE_STALE", cards.detail(7L, "card-1").get("source_status"));
        ArgumentCaptor<String> availSql = ArgumentCaptor.forClass(String.class);
        verify(cardDb).query(availSql.capture(), any(RowMapper.class),
                eq(10L), eq("vid-1"), eq(1L), eq(0L), eq(5000L), eq("vid-1"));
        assertTrue(availSql.getValue().contains(VideoSegmentOrigin.QUOTABLE_SQL));

        when(cardDb.query(contains("FROM pf_learning_card c"), any(RowMapper.class), any(Object[].class)))
                .thenAnswer(inv -> {
                    RowMapper<?> rm = inv.getArgument(1);
                    ResultSet rs = mockCardResultSet("card-1", 7L, "vid-1", 1L, 10L);
                    return List.of(rm.mapRow(rs, 0));
                });
        org.mockito.Mockito.doAnswer(inv -> {
            RowCallbackHandler rch = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString("status")).thenReturn("PUBLISHED");
            when(rs.getString("id")).thenReturn("vid-1");
            when(rs.getLong("source_version")).thenReturn(1L);
            rch.processRow(rs);
            return null;
        }).when(cardDb).query(contains("FROM pf_public_video WHERE id IN"), any(RowCallbackHandler.class), any(Object[].class));
        assertEquals("SOURCE_STALE", cards.list(7L).getFirst().get("source_status"));
        ArgumentCaptor<String> batchSql = ArgumentCaptor.forClass(String.class);
        verify(cardDb).query(batchSql.capture(), any(RowCallbackHandler.class), eq(10L));
        assertTrue(batchSql.getValue().contains(VideoSegmentOrigin.QUOTABLE_SQL));

        // 5. InterviewGapRepracticeService positive canQuote check
        JdbcTemplate repracticeDb = mock(JdbcTemplate.class);
        when(repracticeDb.queryForList(contains("FROM pf_media m"), eq("m-1"), eq(7L))).thenReturn(List.of(Map.of(
                "id", "m-1", "source_id", "src-1", "current_source_revision", 1L, "current_outline_revision", 1L)));
        when(repracticeDb.queryForList(contains("FROM pf_review_result rr"), eq("m-1"), eq(7L))).thenReturn(List.of(Map.of(
                "task_id", "job-1", "report_json", "{\"questions\":[{\"id\":\"q-1\",\"status\":\"too_brief\"}]}",
                "source_id", "src-1", "source_revision", 1L, "outline_revision", 1L,
                "selection_revision", 0L, "materials_json", "[]")));
        when(repracticeDb.queryForList(contains("FROM pf_review_selection"), eq("m-1"), eq(7L))).thenReturn(List.of());
        when(repracticeDb.queryForList(contains("FROM pf_practice_answer_revision"), eq("m-1"), eq("q-1"), eq(7L), eq(10)))
                .thenReturn(List.of());
        when(repracticeDb.queryForList(contains("FROM pf_learning_card c"), eq(7L), eq("m-1"), eq("q-1")))
                .thenReturn(List.of(
                        cardRow("c-ok-ocr", "VISUAL", "OCR"),
                        cardRow("c-bad-cross", "VISUAL", "ASR"),
                        cardRow("c-bad-empty", "VISUAL", "OCR_EMPTY"),
                        cardRow("c-bad-unknown", "NARRATION", "UNKNOWN")));
        InterviewGapRepracticeService repractice = new InterviewGapRepracticeService(repracticeDb, MAPPER, null);
        List<Map<String, Object>> boundCards = (List<Map<String, Object>>)
                repractice.contextForOwnedMedia(7L, "m-1", "q-1").get("course_cards");
        assertEquals("AVAILABLE", boundCards.get(0).get("availability"));
        assertEquals("SOURCE_STALE", boundCards.get(1).get("availability"));
        assertFalse(boundCards.get(1).containsKey("quote"));
        assertEquals("SOURCE_STALE", boundCards.get(2).get("availability"));
        assertEquals("SOURCE_STALE", boundCards.get(3).get("availability"));

        // 6. CommentWatchService feedback report anchors enforce QUOTABLE_SQL & canQuote
        JdbcTemplate watchDb = mock(JdbcTemplate.class);
        CommentWatchService watch = new CommentWatchService(
                watchDb, passThroughTransaction(), MAPPER, new CommentWatchFastPath(new CommentWatchGuard()),
                Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"), ZoneOffset.UTC));
        when(watchDb.queryForList(contains("FROM pf_public_video"), eq("vid-w"), eq(10L)))
                .thenReturn(List.of(Map.of("id", "vid-w", "owner_id", 10L, "title", "锁机制",
                        "source_version", 2L, "feedback_revision", 1L, "duration_ms", 60_000L, "status", "PUBLISHED")));
        when(watchDb.queryForList(contains("FROM pf_video_danmu"), eq("vid-w"), eq(2L))).thenReturn(List.of());
        when(watchDb.queryForList(contains("FROM pf_video_comment"), eq("vid-w"), eq(2L))).thenReturn(List.of());
        when(watchDb.queryForList(contains("FROM pf_video_stats"), eq(Long.class), eq("vid-w"))).thenReturn(List.of(0L));
        when(watchDb.queryForList(contains("FROM pf_video_segment"), eq("vid-w"), eq(2L))).thenReturn(List.of(
                Map.of("id", 1L, "start_ms", 0L, "end_ms", 5000L, "source_type", "NARRATION", "origin", "ASR", "text_content", "权威讲解"),
                Map.of("id", 2L, "start_ms", 5000L, "end_ms", 8000L, "source_type", "INTERACTION", "origin", "DANMU", "text_content", "弹幕不应混入"),
                Map.of("id", 3L, "start_ms", 8000L, "end_ms", 10000L, "source_type", "VISUAL", "origin", "KEYFRAME", "text_content", "关键帧占位")));

        Map<String, Object> report = watch.generateFeedbackReport(10L, "vid-w");
        List<Map<String, Object>> anchors = (List<Map<String, Object>>) report.get("video_anchors");
        assertEquals(1, anchors.size());
        assertEquals(1L, anchors.getFirst().get("id"));
        ArgumentCaptor<String> watchSegSql = ArgumentCaptor.forClass(String.class);
        verify(watchDb, org.mockito.Mockito.times(3)).queryForList(watchSegSql.capture(), eq("vid-w"), eq(2L));
        List<String> watchSegmentSqls = watchSegSql.getAllValues().stream()
                .filter(sql -> sql.contains("FROM pf_video_segment")).toList();
        assertEquals(1, watchSegmentSqls.size());
        assertTrue(watchSegmentSqls.getFirst().contains(VideoSegmentOrigin.QUOTABLE_SQL));
    }

    private static void stubMetrics(JdbcTemplate db, String id, String scenario, String slot, long totalMs) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("owner_id", 7L);
        row.put("scenario", scenario);
        row.put("model_slot", slot);
        row.put("total_ms", totalMs);
        row.put("trace_object_key", null);
        when(db.queryForList(contains("FROM pf_attempt_metrics m"), eq(id))).thenReturn(List.of(row));
    }

    private static Map<String, Object> cardRow(String id, String sourceType, String origin) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("video_id", "vid-1");
        row.put("source_version", 1L);
        row.put("segment_id", 10L);
        row.put("start_ms", 1000L);
        row.put("end_ms", 5000L);
        row.put("question", "q");
        row.put("note", "n");
        row.put("source_kind", "INTERVIEW_GAP");
        row.put("interview_gap_text", "gap");
        row.put("video_title", "标题");
        row.put("video_status", "PUBLISHED");
        row.put("current_video_version", 1L);
        row.put("live_segment_id", 10L);
        row.put("segment_text", "引文");
        row.put("segment_source_type", sourceType);
        row.put("segment_origin", origin);
        row.put("seg_start_ms", 1000L);
        row.put("seg_end_ms", 5000L);
        return row;
    }

    private static ResultSet mockCardResultSet(
            String id, long ownerId, String videoId, long sourceVersion, long segmentId) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("id")).thenReturn(id);
        when(rs.getLong("owner_id")).thenReturn(ownerId);
        when(rs.getString("video_id")).thenReturn(videoId);
        when(rs.getLong("source_version")).thenReturn(sourceVersion);
        when(rs.getLong("segment_id")).thenReturn(segmentId);
        when(rs.getLong("start_ms")).thenReturn(0L);
        when(rs.getLong("end_ms")).thenReturn(5000L);
        when(rs.getString("question")).thenReturn("q");
        when(rs.getString("note")).thenReturn("note");
        when(rs.getLong("current_revision")).thenReturn(1L);
        when(rs.getInt("mastery_level")).thenReturn(0);
        when(rs.getInt("review_count")).thenReturn(0);
        when(rs.getTimestamp("next_review_at")).thenReturn(null);
        when(rs.getString("source_kind")).thenReturn("VIDEO_SEGMENT");
        when(rs.getBoolean("is_due")).thenReturn(true);
        when(rs.getString("video_title")).thenReturn("标题");
        return rs;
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
