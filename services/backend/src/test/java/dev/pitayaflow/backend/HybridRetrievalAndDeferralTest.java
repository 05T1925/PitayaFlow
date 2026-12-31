package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.resilience.ActiveTasksController;
import dev.pitayaflow.backend.resilience.ActiveTasksService;
import dev.pitayaflow.backend.resilience.ContentLeaseDeferralService;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import dev.pitayaflow.backend.retrieval.RetrievalController;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
import dev.pitayaflow.backend.trace.TraceStudioController;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class HybridRetrievalAndDeferralTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void hybridRetrievalFusesWithRrfExcludesInteractionAndDegradesCleanlyOnMissingOrFailingVector() {
        AnalysisModeRouter router = new AnalysisModeRouter();
        PersonalMemoryService memory = mock(PersonalMemoryService.class);

        RetrievalPort.LexicalRetriever lexical = (videoId, ver, query, limit) -> List.of(
                new RetrievalPort.LexicalCandidate("seg-1", 1_000, 4_000, "NARRATION", "Raft 选主机制介绍", 1, 0.9),
                new RetrievalPort.LexicalCandidate("seg-2", 5_000, 9_000, "NARRATION", "日志复制与提交索引", 2, 0.7),
                new RetrievalPort.LexicalCandidate("seg-danmu", 6_000, 7_000, "INTERACTION", "弹幕观点不可作事实", 3, 0.8));

        RetrievalPort.VectorRetriever healthyVector = new RetrievalPort.VectorRetriever() {
            @Override
            public List<RetrievalPort.VectorCandidate> search(String videoId, long ver, String query, int limit) {
                return List.of(
                        new RetrievalPort.VectorCandidate("seg-2", 5_000, 9_000, "NARRATION", "日志复制与提交索引", 1, 0.95),
                        new RetrievalPort.VectorCandidate("seg-3", 10_000, 14_000, "OCR", "CommitIndex 推进图示", 2, 0.88));
            }
        };

        HybridRetrievalService hybrid = new HybridRetrievalService(null, router, memory, lexical, healthyVector);
        RetrievalPort.HybridSearchResult result = hybrid.searchHybrid(new RetrievalPort.HybridSearchRequest(
                7L, "vid-1", 1L, "Raft 日志提交", 5, false, List.of(), 2048, null));

        assertEquals(RetrievalPort.DEGRADED_NONE, result.degradedMode());
        assertEquals(3, result.videoHits().size());
        // seg-2 appears in both lexical (rank 2) and vector (rank 1): 1/62 + 1/61 > 1/61 alone.
        assertEquals("seg-2", result.videoHits().get(0).documentId());
        assertEquals("HYBRID", result.videoHits().get(0).matchedBy());
        assertEquals(2, result.videoHits().get(0).lexicalRank());
        assertEquals(1, result.videoHits().get(0).vectorRank());
        assertTrue(result.videoHits().get(0).rrfScore() > result.videoHits().get(1).rrfScore());
        assertTrue(result.videoHits().stream().noneMatch(hit -> "seg-danmu".equals(hit.documentId())));

        // 1. Missing vector provider -> zero-error graceful degradation to LEXICAL_ONLY.
        HybridRetrievalService lexicalOnly = new HybridRetrievalService(null, router, memory, lexical, null);
        RetrievalPort.HybridSearchResult degradedNoProvider = lexicalOnly.searchHybrid(
                new RetrievalPort.HybridSearchRequest(7L, "vid-1", 1L, "Raft", 5, false, List.of(), 2048, null));
        assertEquals(RetrievalPort.DEGRADED_LEXICAL_ONLY, degradedNoProvider.degradedMode());
        assertEquals(2, degradedNoProvider.videoHits().size());
        assertEquals("seg-1", degradedNoProvider.videoHits().get(0).documentId());
        assertEquals("LEXICAL", degradedNoProvider.videoHits().get(0).matchedBy());

        // 2. Vector provider runtime timeout/failure -> zero-error graceful degradation to LEXICAL_ONLY.
        RetrievalPort.VectorRetriever failingVector = (videoId, ver, query, limit) -> {
            throw new RuntimeException("vector endpoint timeout");
        };
        HybridRetrievalService withFailingVector = new HybridRetrievalService(null, router, memory, lexical, failingVector);
        RetrievalPort.HybridSearchResult degradedOnError = withFailingVector.searchHybrid(
                new RetrievalPort.HybridSearchRequest(7L, "vid-1", 1L, "Raft", 5, false, List.of(), 2048, null));
        assertEquals(RetrievalPort.DEGRADED_LEXICAL_ONLY, degradedOnError.degradedMode());
        assertEquals(2, degradedOnError.videoHits().size());
        assertEquals("seg-1", degradedOnError.videoHits().get(0).documentId());
    }

    @Test
    void vectorIndexingGateBlocksIncompleteCoverageAndAllowsCompleteFactualSegments() {
        AnalysisModeRouter router = new AnalysisModeRouter();
        PersonalMemoryService memory = mock(PersonalMemoryService.class);
        RetrievalPort.VectorRetriever vector = mock(RetrievalPort.VectorRetriever.class);

        HybridRetrievalService service = new HybridRetrievalService(null, router, memory, null, vector);
        List<RetrievalPort.IndexDocument> docs = List.of(
                new RetrievalPort.IndexDocument("s1", "vid-1", 1L, 0, 3000, "NARRATION", "正文片段"),
                new RetrievalPort.IndexDocument("s2", "vid-1", 1L, 3000, 6000, "INTERACTION", "弹幕不应入向量库"));

        // Missing OCR branch -> vectorIndexAllowed = false -> MUST NOT write to vector store.
        AnalysisModeRouter.BranchCoverage incomplete = new AnalysisModeRouter.BranchCoverage(true, false, false, 1L);
        RetrievalPort.IndexWriteResult blocked = service.indexVideoSegments("vid-1", 1L, incomplete, docs);
        assertFalse(blocked.indexed());
        assertEquals("INCOMPLETE_EVIDENCE_CONTEXT", blocked.blockedReason());
        assertTrue(blocked.deferredBranches().contains("VECTOR"));
        assertEquals(0, blocked.documentCount());
        verify(vector, never()).upsertDocuments(anyString(), anyLong(), anyList());

        // Complete ASR + OCR -> allowed, and INTERACTION segments are filtered out.
        AnalysisModeRouter.BranchCoverage complete = new AnalysisModeRouter.BranchCoverage(true, true, false, 1L);
        RetrievalPort.IndexWriteResult written = service.indexVideoSegments("vid-1", 1L, complete, docs);
        assertTrue(written.indexed());
        assertNull(written.blockedReason());
        assertEquals(1, written.documentCount());
        verify(vector).upsertDocuments(eq("vid-1"), eq(1L), argThat(list ->
                list.size() == 1 && "s1".equals(list.getFirst().documentId())));
    }

    @Test
    void hybridRetrievalEnforcesRecallGuardedToFilterStaleAndRevokedMemoriesAndServesHttpEndpoint() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        PersonalMemoryService realMemory = new PersonalMemoryService(db, tx);
        AnalysisModeRouter router = new AnalysisModeRouter();

        Map<String, Object> activeMatch = memoryRow("mem-valid", 7L, "GOAL", "focus", "系统设计", 3L, "ACTIVE");
        Map<String, Object> staleInDb = memoryRow("mem-stale", 7L, "WEAKNESS", "algo", "动态规划", 5L, "ACTIVE");
        Map<String, Object> revokedInDb = memoryRow("mem-revoked", 7L, "BACKGROUND", "old", "已遗忘记忆", 4L, "REVOKED");
        Map<String, Object> foreignInDb = memoryRow("mem-foreign", 99L, "GOAL", "other", "他人隐私", 1L, "ACTIVE");

        when(db.queryForList(contains("FROM pf_public_video WHERE id=?"), eq("vid-9")))
                .thenReturn(List.of(Map.of("owner_id", 10L, "source_version", 2L, "status", "PUBLISHED")));
        when(db.queryForList(contains("AND m.id IN"), any(Object[].class)))
                .thenReturn(List.of(activeMatch, staleInDb, revokedInDb, foreignInDb));

        RetrievalPort.LexicalRetriever lexical = (videoId, ver, query, limit) -> List.of(
                new RetrievalPort.LexicalCandidate("seg-10", 2_000, 6_000, "NARRATION", "分布式事务两阶段提交", 1, 0.95));

        HybridRetrievalService service = new HybridRetrievalService(db, router, realMemory, lexical, null);

        var mvc = MockMvcBuilders.standaloneSetup(new RetrievalController(service))
                .setControllerAdvice(new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES))
                .build();

        String body = """
                {
                  "video_id": "vid-9",
                  "source_version": 2,
                  "query": "两阶段提交",
                  "top_k": 5,
                  "include_personal_memory": true,
                  "memory_candidates": [
                    {"memory_id": "mem-valid", "expected_version": 3},
                    {"memory_id": "mem-stale", "expected_version": 2},
                    {"memory_id": "mem-revoked", "expected_version": 4},
                    {"memory_id": "mem-foreign", "expected_version": 1}
                  ]
                }
                """;

        mvc.perform(post("/api/v1/retrieval/hybrid")
                        .requestAttr("pf_user_id", 7L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.video_id").value("vid-9"))
                .andExpect(jsonPath("$.degraded_mode").value("LEXICAL_ONLY"))
                .andExpect(jsonPath("$.video_hits.length()").value(1))
                .andExpect(jsonPath("$.video_hits[0].document_id").value("seg-10"))
                .andExpect(jsonPath("$.guarded_memories.length()").value(1))
                .andExpect(jsonPath("$.guarded_memories[0].id").value("mem-valid"))
                .andExpect(jsonPath("$.guarded_memories[0].version").value(3));

        // Unauthenticated call gets 401.
        mvc.perform(post("/api/v1/retrieval/hybrid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void contentLeaseDeferralDefersDuplicateShaOutboxWithoutIncrementingAttemptsAndOutboxSkipsSend() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        RocketMQTemplate mq = mock(RocketMQTemplate.class);
        String sharedHash = "a".repeat(64);

        // Two due outbox messages: job-dup shares content_sha256 with running peer job-peer; job-free is independent.
        Map<String, Object> dupOutbox = Map.of("id", 10L, "job_id", "job-dup", "delivery_seq", 0L, "attempts", 0);
        Map<String, Object> freeOutbox = Map.of("id", 11L, "job_id", "job-free", "delivery_seq", 0L, "attempts", 0);

        when(db.queryForList(contains("dead_lettered_at IS NULL"), eq(8)))
                .thenReturn(List.of(dupOutbox, freeOutbox));
        when(db.update(contains("SET delivery_seq = delivery_seq + 1"), eq(45), eq(10L), eq(0L))).thenReturn(1);
        when(db.update(contains("SET delivery_seq = delivery_seq + 1"), eq(45), eq(11L), eq(0L))).thenReturn(1);
        when(db.queryForList(contains("SELECT status FROM pf_job"), eq(String.class), anyString()))
                .thenReturn(List.of("QUEUED"));

        when(db.queryForList(contains("AS content_sha256"), eq("job-dup")))
                .thenReturn(List.of(Map.of("operation", "TRANSCRIBE", "content_sha256", sharedHash)));
        when(db.queryForList(contains("requested.owner_id = j.owner_id AND requested.subject_kind = j.subject_kind WHERE j.id <> requested.id AND j.operation = ?"), eq("job-dup"), eq("TRANSCRIBE"), eq(sharedHash)))
                .thenReturn(List.of(Map.of("id", "job-peer")));

        when(db.queryForList(contains("AS content_sha256"), eq("job-free")))
                .thenReturn(List.of(Map.of("operation", "TRANSCRIBE", "content_sha256", "b".repeat(64))));
        when(db.queryForList(contains("requested.owner_id = j.owner_id AND requested.subject_kind = j.subject_kind WHERE j.id <> requested.id AND j.operation = ?"), eq("job-free"), eq("TRANSCRIBE"), eq("b".repeat(64))))
                .thenReturn(List.of());

        ContentLeaseDeferralService deferral = new ContentLeaseDeferralService(db, () -> 12);
        OutboxPublisher publisher = new OutboxPublisher(db, mq, deferral);
        publisher.deliver();

        // job-dup MUST NOT be sent to MQ and MUST NOT increment attempts in pf_outbox.
        verify(mq, never()).syncSend(anyString(), eq("job-dup"), anyLong());
        verify(db).update(
                argThat((String sql) -> sql != null
                        && sql.contains("next_send_at = DATE_ADD(NOW(3), INTERVAL ? SECOND)")
                        && !sql.contains("attempts")),
                eq(12), eq(10L), eq(1L));

        // job-free proceeds normally in the same batch.
        verify(mq).syncSend("pf-s1-probe", "job-free", 3000);
        verify(db).update(contains("SET delivered_at = NOW(3)"), eq(11L), eq(1L));

        // Jitter clamping bounds check (outside 8..16 gets clamped into [8, 16]).
        ContentLeaseDeferralService lowClamp = new ContentLeaseDeferralService(db, () -> 2);
        ContentLeaseDeferralService.DeferralDecision clampedLow = lowClamp.checkAndDeferIfBusy(10L, 1L, "job-dup");
        assertTrue(clampedLow.deferred());
        assertEquals(ContentLeaseDeferralService.MIN_DEFERRAL_SECONDS, clampedLow.deferSeconds());
        assertEquals("job-peer", clampedLow.blockingJobId());

        ContentLeaseDeferralService highClamp = new ContentLeaseDeferralService(db, () -> 99);
        ContentLeaseDeferralService.DeferralDecision clampedHigh = highClamp.checkAndDeferIfBusy(10L, 1L, "job-dup");
        assertTrue(clampedHigh.deferred());
        assertEquals(ContentLeaseDeferralService.MAX_DEFERRAL_SECONDS, clampedHigh.deferSeconds());
    }

    @Test
    void activeTasksDetachIsIdempotentEnforcesCrossUser404AndSurfacesDetachedInSnapshot() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        ActiveTasksService service = new ActiveTasksService(db);

        Map<String, Object> activeJob = new LinkedHashMap<>();
        activeJob.put("id", "job-fg-1");
        activeJob.put("subject_kind", "MEDIA");
        activeJob.put("media_id", "m-1");
        activeJob.put("media_version", 1);
        activeJob.put("operation", "REVIEW");
        activeJob.put("status", "RUNNING");
        activeJob.put("cancel_requested", false);
        activeJob.put("detached", false);
        activeJob.put("detached_at", null);
        activeJob.put("failure_code", null);
        activeJob.put("created_at", "2026-12-24 12:00:00");
        activeJob.put("updated_at", "2026-12-24 12:01:00");

        when(db.queryForList(contains("FROM pf_job WHERE id=? AND owner_id=?"), eq("job-fg-1"), eq(7L)))
                .thenReturn(List.of(activeJob));

        Map<String, Object> first = service.detach(7L, "job-fg-1");
        assertEquals("job-fg-1", first.get("task_id"));
        assertEquals(true, first.get("detached"));
        verify(db).update(contains("UPDATE pf_job SET detached=TRUE"), eq("job-fg-1"), eq(7L));

        // Second call on already-detached job is idempotent (no duplicate UPDATE).
        Map<String, Object> alreadyDetached = new LinkedHashMap<>(activeJob);
        alreadyDetached.put("detached", true);
        alreadyDetached.put("detached_at", "2026-12-24 12:01:05");
        when(db.queryForList(contains("FROM pf_job WHERE id=? AND owner_id=?"), eq("job-fg-1"), eq(7L)))
                .thenReturn(List.of(alreadyDetached));

        Map<String, Object> second = service.detach(7L, "job-fg-1");
        assertEquals(true, second.get("detached"));
        verify(db).update(contains("UPDATE pf_job SET detached=TRUE"), eq("job-fg-1"), eq(7L));

        // Foreign user receives identical 404.
        when(db.queryForList(contains("FROM pf_job WHERE id=? AND owner_id=?"), eq("job-fg-1"), eq(99L)))
                .thenReturn(List.of());
        when(db.queryForList(contains("FROM pf_link_import WHERE id=? AND owner_id=?"), eq("job-fg-1"), eq(99L)))
                .thenReturn(List.of());
        ApiError foreign = assertThrows(ApiError.class, () -> service.detach(99L, "job-fg-1"));
        assertEquals(HttpStatus.NOT_FOUND, foreign.getStatusCode());

        // Snapshot exposes detached=true and HTTP endpoint wires cleanly.
        when(db.queryForList(contains("FROM pf_job WHERE owner_id=?"), eq(7L), eq(30)))
                .thenReturn(List.of(alreadyDetached));
        when(db.queryForList(contains("FROM pf_link_import WHERE owner_id=?"), eq(7L)))
                .thenReturn(List.of());

        var mvc = MockMvcBuilders.standaloneSetup(new ActiveTasksController(service))
                .setControllerAdvice(new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES))
                .build();

        mvc.perform(post("/api/v1/tasks/job-fg-1/detach").requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.task_id").value("job-fg-1"))
                .andExpect(jsonPath("$.detached").value(true));

        mvc.perform(post("/api/v1/tasks/job-fg-1/detach").requestAttr("pf_user_id", 99L))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        mvc.perform(get("/api/v1/tasks/active").requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tasks[0].detached").value(true));
    }

    @Test
    void agentServiceForwardsBridgeRuntimeMetricsToTraceStudioAndDetailExposesSlotAndFittedCap() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TraceStudioService studioMock = mock(TraceStudioService.class);
        AgentService agentService = new AgentService(
                db, null, null, null, MAPPER, null,
                "", "node", "http://127.0.0.1:18080", "../../packages/contracts", "success", 0,
                null, null, studioMock);

        JsonNode spec = MAPPER.readTree("""
                {"attempt_id":"att-w2","task_id":"job-w2","owner_id":"7","mode":"review"}
                """);
        JsonNode bridgeResult = MAPPER.readTree("""
                {
                  "attempt_id": "att-w2",
                  "runtime_metrics": {
                    "model_slot": "interview-review",
                    "slot_tier": "primary",
                    "reasoning_effort": "medium",
                    "ttft_ms": 420,
                    "total_ms": 1850,
                    "input_tokens": 2400,
                    "output_tokens": 680,
                    "cached_tokens": 1200,
                    "prefix_hit_ratio": 0.5,
                    "usage_status": "REPORTED",
                    "fitted_output_cap": 3072,
                    "cap_reduced": true,
                    "tool_circuit_trips": 0,
                    "projected_tool_results": 1,
                    "context_breakdown": {"system_prompt": 18, "evidence": 62, "tools": 12, "history": 8}
                  }
                }
                """);

        agentService.recordRuntimeMetrics(spec, bridgeResult);

        ArgumentCaptor<TraceStudioService.AttemptMetricsInput> captor =
                ArgumentCaptor.forClass(TraceStudioService.AttemptMetricsInput.class);
        verify(studioMock).recordMetrics(captor.capture());
        TraceStudioService.AttemptMetricsInput captured = captor.getValue();
        assertEquals("att-w2", captured.attemptId());
        assertEquals(7L, captured.ownerId());
        assertEquals(420L, captured.ttftMs());
        assertEquals(1850L, captured.totalMs());
        assertEquals(2400, captured.inputTokens());
        assertEquals(680, captured.outputTokens());
        assertEquals(1200, captured.cachedTokens());
        assertEquals(0.5, captured.prefixHitRatio());
        assertEquals("REPORTED", captured.usageStatus());
        assertEquals("interview-review", captured.modelSlot());
        assertEquals("medium", captured.reasoningEffort());
        assertEquals(3072, captured.fittedOutputCap());
        assertTrue(captured.capReduced());
        assertEquals(62, captured.contextBreakdown().get("evidence"));

        // Verify TraceStudioService persists slot/cap columns and exposes them on GET /api/v1/traces/{attemptId}.
        TraceStudioService realStudio = new TraceStudioService(db, MAPPER, null);
        realStudio.recordMetrics(captured);
        verify(db).update(
                contains("model_slot, reasoning_effort, fitted_output_cap, cap_reduced"),
                eq("att-w2"), eq(7L), eq("INTERVIEW_REVIEW"), eq(420L), eq(1850L),
                eq(2400), eq(680), eq(1200), eq(0.5), eq("REPORTED"),
                anyString(), eq("interview-review"), eq("medium"), eq(3072), eq(true));

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("attempt_id", "att-w2");
        row.put("owner_id", 7L);
        row.put("scenario", "interview-review");
        row.put("ttft_ms", 420L);
        row.put("total_ms", 1850L);
        row.put("input_tokens", 2400);
        row.put("output_tokens", 680);
        row.put("cached_tokens", 1200);
        row.put("prefix_hit_ratio", 0.5);
        row.put("usage_status", "REPORTED");
        row.put("context_breakdown_json", "{\"evidence\":62,\"history\":8,\"system_prompt\":18,\"tools\":12}");
        row.put("model_slot", "interview-review");
        row.put("reasoning_effort", "medium");
        row.put("fitted_output_cap", 3072);
        row.put("cap_reduced", true);
        row.put("created_at", "2026-12-24 14:30:00");
        row.put("job_status", "SUCCEEDED");
        when(db.queryForList(contains("WHERE m.attempt_id=?"), eq("att-w2"))).thenReturn(List.of(row));

        var traceMvc = MockMvcBuilders.standaloneSetup(new TraceStudioController(realStudio)).build();
        traceMvc.perform(get("/api/v1/traces/att-w2").requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model_slot").value("interview-review"))
                .andExpect(jsonPath("$.reasoning_effort").value("medium"))
                .andExpect(jsonPath("$.fitted_output_cap").value(3072))
                .andExpect(jsonPath("$.cap_reduced").value(true))
                .andExpect(jsonPath("$.latency.ttft_ms").value(420))
                .andExpect(jsonPath("$.tokens.cached_tokens").value(1200));
    }

    private static Map<String, Object> memoryRow(
            String id, long ownerId, String category, String factKey, String content, long version, String status) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("owner_id", ownerId);
        row.put("category", category);
        row.put("fact_key", factKey);
        row.put("content", content);
        row.put("source_kind", "USER_MANUAL");
        row.put("version", version);
        row.put("status", status);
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
