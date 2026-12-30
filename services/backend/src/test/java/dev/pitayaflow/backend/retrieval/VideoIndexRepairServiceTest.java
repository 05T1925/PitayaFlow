package dev.pitayaflow.backend.retrieval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.evidence.HybridEvidenceVerifier;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Unit tests for {@link VideoIndexRepairService} and {@link RetrievalController} index-gap /
 * idempotent repair endpoints.
 */
class VideoIndexRepairServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void diagnoseIsStrictlyReadOnlyAndClassifiesGapsAccurately() {
        InMemoryIndexJdbc db = new InMemoryIndexJdbc();
        db.putVideo("vid-1", 10L, "PUBLISHED", 2L, 3L);
        // 3 quotable segments (id 101 intact, 102 text changed, 103 missing) + 3 non-quotable
        db.addSegment(101L, "vid-1", 2L, 0L, 10_000L, "NARRATION", "ASR", "两阶段提交准备阶段");
        db.addSegment(102L, "vid-1", 2L, 11_000L, 20_000L, "NARRATION", "AUTHOR_FILE", "本地消息表修订后正文");
        db.addSegment(103L, "vid-1", 2L, 21_000L, 30_000L, "VISUAL", "OCR", "事务状态机示意图");
        db.addSegment(104L, "vid-1", 2L, 31_000L, 32_000L, "INTERACTION", "DANMU", "观众弹幕");
        db.addSegment(105L, "vid-1", 2L, 33_000L, 34_000L, "VISUAL", "KEYFRAME", "关键帧占位");
        db.addSegment(106L, "vid-1", 2L, 35_000L, 36_000L, "VISUAL", "OCR_FAILED", "识别失败");

        // Embeddings: 101 matches, 102 has stale text, 999 is orphan, plus stale version & mismatched namespace
        db.putEmbedding("vid-1", 2L, "101", "dense:test-model:d4", "两阶段提交准备阶段");
        db.putEmbedding("vid-1", 2L, "102", "dense:test-model:d4", "旧正文");
        db.putEmbedding("vid-1", 2L, "999", "dense:test-model:d4", "已删除旧段");
        db.putEmbedding("vid-1", 2L, "101", LocalHybridVectorRetriever.LOCAL_NGRAM_NAMESPACE, "两阶段提交准备阶段");
        db.putEmbedding("vid-1", 1L, "50", "dense:test-model:d4", "旧版本段");

        AtomicInteger embedCalls = new AtomicInteger();
        DenseEmbeddingProvider dense = new DenseEmbeddingProvider() {
            @Override
            public boolean isConfigured() {
                return true;
            }

            @Override
            public String modelNamespace() {
                return "dense:test-model";
            }

            @Override
            public List<float[]> embedBatch(List<String> texts) {
                embedCalls.incrementAndGet();
                throw new AssertionError("diagnose must never call remote embedding provider");
            }
        };

        LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(db, MAPPER, new AnalysisModeRouter(), dense);
        VideoIndexRepairService service = new VideoIndexRepairService(db, directTx(), retriever, MAPPER, dense, null, null);

        Map<String, Object> diag = service.diagnose(10L, false, "vid-1");
        assertEquals(0, embedCalls.get(), "read-only diagnose must make zero external embedding calls");
        assertEquals("vid-1", diag.get("video_id"));
        assertEquals(2L, diag.get("source_version"));
        assertEquals(3L, diag.get("evidence_revision"));
        assertEquals("PUBLISHED", diag.get("video_status"));
        assertEquals(RetrievalPort.MODE_DENSE_VECTOR_HYBRID, diag.get("retrieval_mode"));
        assertEquals("dense:test-model:d4", diag.get("active_namespace"));
        assertEquals(3, diag.get("eligible_segments"));
        assertEquals(3, diag.get("non_quotable_segments"));
        assertEquals(1, diag.get("indexed_segments"));
        assertEquals(2, diag.get("missing_segments"));
        assertEquals(1, diag.get("orphan_embeddings"));
        assertEquals(1, diag.get("stale_version_embeddings"));
        assertEquals(true, diag.get("needs_repair"));
        List<String> reasons = (List<String>) diag.get("gap_reasons");
        assertTrue(reasons.contains(VideoIndexRepairService.GAP_NOT_INDEXED));
        assertTrue(reasons.contains(VideoIndexRepairService.GAP_ORPHAN_EMBEDDINGS));
        assertTrue(reasons.contains(VideoIndexRepairService.GAP_STALE_VERSION));
        assertTrue(reasons.contains(VideoIndexRepairService.GAP_NAMESPACE_MISMATCH));
    }

    @Test
    @SuppressWarnings("unchecked")
    void diagnoseEnforcesOwnershipAndReportsWithdrawnNonQuotableAndHealthy() {
        InMemoryIndexJdbc db = new InMemoryIndexJdbc();
        db.putVideo("vid-w", 10L, "WITHDRAWN", 1L, 1L);
        db.putVideo("vid-nq", 10L, "DRAFT", 1L, 1L);
        db.addSegment(1L, "vid-nq", 1L, 0L, 5_000L, "INTERACTION", "DANMU", "弹幕互动");
        db.putVideo("vid-ok", 10L, "PUBLISHED", 1L, 1L);
        db.addSegment(2L, "vid-ok", 1L, 0L, 5_000L, "NARRATION", "ASR", "索引健康内容");
        db.putEmbedding("vid-ok", 1L, "2", LocalHybridVectorRetriever.LOCAL_NGRAM_NAMESPACE, "索引健康内容");

        LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(db, MAPPER, new AnalysisModeRouter(), null);
        VideoIndexRepairService service = new VideoIndexRepairService(db, directTx(), retriever, MAPPER);

        // Non-owner non-admin gets 404
        ApiError err = assertThrows(ApiError.class, () -> service.diagnose(99L, false, "vid-ok"));
        assertEquals(404, err.getStatusCode().value());

        // Admin can diagnose another owner's video
        Map<String, Object> adminView = service.diagnose(99L, true, "vid-ok");
        assertEquals(false, adminView.get("needs_repair"));
        assertEquals(List.of(VideoIndexRepairService.GAP_HEALTHY), adminView.get("gap_reasons"));

        // Withdrawn video reports VIDEO_WITHDRAWN and needs_repair=false
        Map<String, Object> withdrawn = service.diagnose(10L, false, "vid-w");
        assertEquals(false, withdrawn.get("needs_repair"));
        assertEquals(List.of(VideoIndexRepairService.GAP_VIDEO_WITHDRAWN), withdrawn.get("gap_reasons"));

        // Non-quotable only reports NON_QUOTABLE_ONLY and needs_repair=false
        Map<String, Object> nonQuotable = service.diagnose(10L, false, "vid-nq");
        assertEquals(false, nonQuotable.get("needs_repair"));
        assertEquals(0, nonQuotable.get("eligible_segments"));
        assertEquals(1, nonQuotable.get("non_quotable_segments"));
        assertEquals(List.of(VideoIndexRepairService.GAP_NON_QUOTABLE_ONLY), nonQuotable.get("gap_reasons"));
    }

    @Test
    void repairNowLocalModeComputesMissingOnlyCleansOrphansAndStaleWithZeroExternalCalls() {
        InMemoryIndexJdbc db = new InMemoryIndexJdbc();
        db.putVideo("vid-local", 10L, "PUBLISHED", 2L, 4L);
        db.addSegment(11L, "vid-local", 2L, 0L, 5_000L, "NARRATION", "ASR", "已索引保持一致");
        db.addSegment(12L, "vid-local", 2L, 6_000L, 12_000L, "NARRATION", "PUBLISHER_ASR", "新增字幕缺失段");
        db.addSegment(13L, "vid-local", 2L, 13_000L, 18_000L, "VISUAL", "OCR", "修订后的屏幕公式");
        db.addSegment(14L, "vid-local", 2L, 19_000L, 20_000L, "INTERACTION", "DANMU", "不应被索引的弹幕");

        db.putEmbedding("vid-local", 2L, "11", LocalHybridVectorRetriever.LOCAL_NGRAM_NAMESPACE, "已索引保持一致");
        db.putEmbedding("vid-local", 2L, "13", LocalHybridVectorRetriever.LOCAL_NGRAM_NAMESPACE, "旧公式文本");
        db.putEmbedding("vid-local", 2L, "888", LocalHybridVectorRetriever.LOCAL_NGRAM_NAMESPACE, "已删孤儿段");
        db.putEmbedding("vid-local", 1L, "1", LocalHybridVectorRetriever.LOCAL_NGRAM_NAMESPACE, "旧版本残留");

        LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(db, MAPPER, new AnalysisModeRouter(), null);
        VideoIndexRepairService service = new VideoIndexRepairService(db, directTx(), retriever, MAPPER);

        Map<String, Object> result = service.repairNow(10L, false, "vid-local");
        assertEquals("SYNC", result.get("mode"));
        assertEquals("REPAIRED", result.get("status"));
        assertEquals(2, result.get("repaired_segments"));
        assertEquals(1, result.get("removed_orphans"));
        assertEquals(1, result.get("removed_stale_versions"));
        assertEquals(0, result.get("external_calls"));
        assertEquals(LocalHybridVectorRetriever.LOCAL_NGRAM_NAMESPACE, result.get("active_namespace"));

        // After repair, diagnosis must be HEALTHY and second repair must be NOOP.
        Map<String, Object> after = service.diagnose(10L, false, "vid-local");
        assertEquals(false, after.get("needs_repair"));
        assertEquals(List.of(VideoIndexRepairService.GAP_HEALTHY), after.get("gap_reasons"));
        assertEquals(3, after.get("indexed_segments"));
        assertEquals(0, after.get("missing_segments"));
        assertEquals(0, after.get("orphan_embeddings"));
        assertEquals(0, after.get("stale_version_embeddings"));

        Map<String, Object> second = service.repairNow(10L, false, "vid-local");
        assertEquals("NOOP", second.get("status"));
        assertEquals(0, second.get("repaired_segments"));
    }

    @Test
    void repairNowDenseModeEmbedsOnlyMissingSegmentsAndRecordsLedger() {
        InMemoryIndexJdbc db = new InMemoryIndexJdbc();
        db.putVideo("vid-dense", 10L, "PUBLISHED", 1L, 2L);
        db.addSegment(21L, "vid-dense", 1L, 0L, 5_000L, "NARRATION", "ASR", "已存在一致段");
        db.addSegment(22L, "vid-dense", 1L, 6_000L, 12_000L, "NARRATION", "ASR", "待补建向量段");
        db.putEmbedding("vid-dense", 1L, "21", "dense:bge-test:d4", "已存在一致段");

        List<String> embeddedTexts = new ArrayList<>();
        DenseEmbeddingProvider dense = new DenseEmbeddingProvider() {
            @Override
            public boolean isConfigured() {
                return true;
            }

            @Override
            public String modelNamespace() {
                return "dense:bge-test";
            }

            @Override
            public List<float[]> embedBatch(List<String> texts) {
                embeddedTexts.addAll(texts);
                return texts.stream().map(t -> new float[]{0.5f, 0.5f, 0.5f, 0.5f}).toList();
            }
        };

        DurableCallLedgerService ledger = mock(DurableCallLedgerService.class);
        when(ledger.prepareCall(eq(10L), eq("EMBEDDING"), any(), anyString(), eq(1L), eq(1L), anyString(), eq("embedding"), eq("dense:bge-test")))
                .thenReturn("call-1");
        when(ledger.markDispatching(eq("call-1"), anyString(), eq(1L), any())).thenReturn(true);
        when(ledger.stageAndCommitCall(eq("call-1"), anyString(), eq(1L), eq("UNKNOWN"), any(), any(), any(), eq("dense:bge-test"), any(), any(), eq(1L)))
                .thenReturn(true);

        LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(db, MAPPER, new AnalysisModeRouter(), dense);
        VideoIndexRepairService service = new VideoIndexRepairService(db, directTx(), retriever, MAPPER, dense, null, ledger);

        Map<String, Object> repaired = service.repairNow(10L, false, "vid-dense");
        assertEquals("REPAIRED", repaired.get("status"));
        assertEquals(1, repaired.get("repaired_segments"));
        assertEquals(1, repaired.get("external_calls"));
        assertEquals("dense:bge-test:d4", repaired.get("active_namespace"));
        assertEquals(List.of("待补建向量段"), embeddedTexts, "must only embed missing/changed segments");
        verify(ledger).ensureBudget(eq(10L), eq("EMBEDDING"), anyLong());
        verify(ledger).stageAndCommitCall(eq("call-1"), anyString(), eq(1L), eq("UNKNOWN"), any(), any(), any(), eq("dense:bge-test"), any(), any(), eq(1L));
    }

    @Test
    void executeRepairJobAbortsWithZeroStaleWritesOnConcurrentVersionEvidenceOrWithdrawChange() {
        InMemoryIndexJdbc db = new InMemoryIndexJdbc();
        db.putVideo("vid-race", 10L, "PUBLISHED", 1L, 1L);
        db.addSegment(31L, "vid-race", 1L, 0L, 5_000L, "NARRATION", "ASR", "竞态测试段落");

        LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(db, MAPPER, new AnalysisModeRouter(), null);
        VideoIndexRepairService service = new VideoIndexRepairService(db, directTx(), retriever, MAPPER);

        // Case 1: evidence_revision changes right before commit transaction
        service.setBeforeCommitHook(() -> db.putVideo("vid-race", 10L, "PUBLISHED", 1L, 2L));
        Map<String, Object> resRev = service.executeRepairJob("job-1", "vid-race", 1L, 1L, 10L, null, () -> true);
        assertEquals("STALE_ABORTED", resRev.get("status"));
        assertEquals(0, resRev.get("repaired_segments"));
        assertEquals(0, db.embeddingCount("vid-race"), "stale evidence_revision must produce zero writes");

        // Case 2: source_version bumps right before commit transaction
        db.putVideo("vid-race", 10L, "PUBLISHED", 1L, 2L);
        service.setBeforeCommitHook(() -> db.putVideo("vid-race", 10L, "PUBLISHED", 2L, 2L));
        Map<String, Object> resVer = service.executeRepairJob("job-2", "vid-race", 1L, 2L, 10L, null, () -> true);
        assertEquals("STALE_ABORTED", resVer.get("status"));
        assertEquals(0, db.embeddingCount("vid-race"), "stale source_version must produce zero writes");

        // Case 3: video withdrawn right before commit transaction
        db.putVideo("vid-race", 10L, "PUBLISHED", 2L, 2L);
        db.addSegment(32L, "vid-race", 2L, 0L, 5_000L, "NARRATION", "ASR", "新版竞态段落");
        service.setBeforeCommitHook(() -> db.putVideo("vid-race", 10L, "WITHDRAWN", 2L, 2L));
        Map<String, Object> resWithdrawn = service.executeRepairJob("job-3", "vid-race", 2L, 2L, 10L, null, () -> true);
        assertEquals("STALE_ABORTED", resWithdrawn.get("status"));
        assertEquals(0, db.embeddingCount("vid-race"), "withdrawn video must produce zero writes");
    }

    @Test
    void enqueueRepairJobDeduplicatesAndHandlesWithdrawnNoopAndInvalidKey() {
        InMemoryIndexJdbc db = new InMemoryIndexJdbc();
        db.putVideo("vid-q", 10L, "PUBLISHED", 1L, 2L);
        db.addSegment(41L, "vid-q", 1L, 0L, 5_000L, "NARRATION", "ASR", "待异步修复段");
        db.putVideo("vid-w", 10L, "WITHDRAWN", 1L, 1L);
        db.putVideo("vid-h", 10L, "PUBLISHED", 1L, 1L);
        db.addSegment(42L, "vid-h", 1L, 0L, 5_000L, "NARRATION", "ASR", "已健康");
        db.putEmbedding("vid-h", 1L, "42", LocalHybridVectorRetriever.LOCAL_NGRAM_NAMESPACE, "已健康");

        LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(db, MAPPER, new AnalysisModeRouter(), null);
        VideoIndexRepairService service = new VideoIndexRepairService(db, directTx(), retriever, MAPPER);
        List<String> policyRecorded = new ArrayList<>();
        service.bindPolicyRecorder(policyRecorded::add);

        // First enqueue inserts pf_job + pf_outbox + policy snapshot
        Map<String, Object> first = service.enqueueRepairJob(10L, false, "vid-q", null);
        assertEquals("QUEUED", first.get("status"));
        assertEquals(false, first.get("deduplicated"));
        String taskId = String.valueOf(first.get("task_id"));
        assertNotNull(taskId);
        assertEquals(1, db.jobs.size());
        assertEquals(1, db.outboxJobIds.size());
        assertEquals(List.of(taskId), policyRecorded);
        assertEquals(2L, service.extractExpectedEvidenceRevision(String.valueOf(first.get("idempotency_key")), 99L));

        // Repeated enqueue with default deterministic key deduplicates
        Map<String, Object> second = service.enqueueRepairJob(10L, false, "vid-q", null);
        assertEquals(taskId, second.get("task_id"));
        assertEquals(true, second.get("deduplicated"));
        assertEquals(1, db.jobs.size());

        // Different explicit key for same active version/revision also deduplicates
        Map<String, Object> third = service.enqueueRepairJob(10L, false, "vid-q", "manual_repair_key_001");
        assertEquals(taskId, third.get("task_id"));
        assertEquals(true, third.get("deduplicated"));
        assertEquals(1, db.jobs.size());

        // Invalid idempotency key -> 400
        ApiError badKey = assertThrows(ApiError.class, () -> service.enqueueRepairJob(10L, false, "vid-q", "bad"));
        assertEquals(400, badKey.getStatusCode().value());

        // Withdrawn -> SKIPPED_WITHDRAWN
        Map<String, Object> withdrawn = service.enqueueRepairJob(10L, false, "vid-w", null);
        assertEquals("SKIPPED_WITHDRAWN", withdrawn.get("status"));
        assertEquals(false, withdrawn.get("queued"));

        // Healthy -> NOOP
        Map<String, Object> noop = service.enqueueRepairJob(10L, false, "vid-h", null);
        assertEquals("NOOP", noop.get("status"));
        assertEquals(false, noop.get("queued"));
    }

    @Test
    void retrievalControllerExposesIndexGapAndRepairRoutes() throws Exception {
        InMemoryIndexJdbc db = new InMemoryIndexJdbc();
        db.putVideo("vid-http", 10L, "PUBLISHED", 1L, 1L);
        db.addSegment(51L, "vid-http", 1L, 0L, 5_000L, "NARRATION", "ASR", "控制器路由验证段");

        LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(db, MAPPER, new AnalysisModeRouter(), null);
        VideoIndexRepairService repairService = new VideoIndexRepairService(db, directTx(), retriever, MAPPER);
        RetrievalPort port = mock(RetrievalPort.class);
        RetrievalController controller = new RetrievalController(
                port, new HybridEvidenceVerifier(new EvidenceVerificationService()), repairService);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(get("/api/v1/retrieval/videos/vid-http/index-gap").requestAttr("pf_user_id", 10L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.video_id").value("vid-http"))
                .andExpect(jsonPath("$.missing_segments").value(1))
                .andExpect(jsonPath("$.needs_repair").value(true));

        mvc.perform(post("/api/v1/retrieval/videos/vid-http/index-repair")
                        .requestAttr("pf_user_id", 10L)
                        .header("Idempotency-Key", "http_repair_key_001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"async\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("ASYNC"))
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.queued").value(true));

        mvc.perform(post("/api/v1/retrieval/videos/vid-http/index-repair")
                        .requestAttr("pf_user_id", 10L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"async\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("SYNC"))
                .andExpect(jsonPath("$.status").value("REPAIRED"))
                .andExpect(jsonPath("$.repaired_segments").value(1));
    }

    private static TransactionTemplate directTx() {
        return new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(null);
            }
        };
    }

    /** Lightweight in-memory JdbcTemplate backing pf_public_video, pf_video_segment, pf_video_embedding, pf_job, pf_outbox. */
    private static final class InMemoryIndexJdbc extends JdbcTemplate {
        private final Map<String, Map<String, Object>> videos = new LinkedHashMap<>();
        private final List<Map<String, Object>> segments = new ArrayList<>();
        private final Map<String, Map<String, Object>> embeddings = new LinkedHashMap<>();
        private final List<Map<String, Object>> jobs = new ArrayList<>();
        private final List<String> outboxJobIds = new ArrayList<>();

        void putVideo(String id, long ownerId, String status, long sourceVersion, long evidenceRevision) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id);
            row.put("owner_id", ownerId);
            row.put("status", status);
            row.put("source_version", sourceVersion);
            row.put("evidence_revision", evidenceRevision);
            videos.put(id, row);
        }

        void addSegment(long id, String videoId, long sourceVersion, long startMs, long endMs,
                String sourceType, String origin, String text) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id);
            row.put("video_id", videoId);
            row.put("source_version", sourceVersion);
            row.put("start_ms", startMs);
            row.put("end_ms", endMs);
            row.put("source_type", sourceType);
            row.put("origin", origin);
            row.put("text_content", text);
            segments.add(row);
        }

        void putEmbedding(String videoId, long sourceVersion, String unitId, String namespace, String text) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("video_id", videoId);
            row.put("source_version", sourceVersion);
            row.put("unit_id", unitId);
            row.put("model_namespace", namespace);
            row.put("text_content", text);
            embeddings.put(embKey(videoId, sourceVersion, unitId, namespace), row);
        }

        int embeddingCount(String videoId) {
            return (int) embeddings.values().stream()
                    .filter(r -> videoId.equals(r.get("video_id")))
                    .count();
        }

        private static String embKey(String videoId, long sourceVersion, String unitId, String namespace) {
            return videoId + "|" + sourceVersion + "|" + unitId + "|" + namespace;
        }

        @Override
        public List<Map<String, Object>> queryForList(String sql, @Nullable Object... args) {
            if (sql.contains("FROM pf_public_video WHERE id=?")) {
                Map<String, Object> row = videos.get(String.valueOf(args[0]));
                return row == null ? List.of() : List.of(new LinkedHashMap<>(row));
            }
            if (sql.contains("FROM pf_video_segment WHERE video_id=? AND source_version=?")) {
                String vid = String.valueOf(args[0]);
                long ver = ((Number) args[1]).longValue();
                return segments.stream()
                        .filter(r -> vid.equals(r.get("video_id")) && ((Number) r.get("source_version")).longValue() == ver)
                        .toList();
            }
            if (sql.contains("FROM pf_video_embedding") && sql.contains("model_namespace=?")) {
                String vid = String.valueOf(args[0]);
                long ver = ((Number) args[1]).longValue();
                String ns = String.valueOf(args[2]);
                return embeddings.values().stream()
                        .filter(r -> vid.equals(r.get("video_id"))
                                && ((Number) r.get("source_version")).longValue() == ver
                                && ns.equals(r.get("model_namespace")))
                        .toList();
            }
            if (sql.contains("FROM pf_video_embedding") && sql.contains("model_namespace LIKE ?")) {
                String vid = String.valueOf(args[0]);
                long ver = ((Number) args[1]).longValue();
                String prefix = String.valueOf(args[2]).replace("%", "");
                return embeddings.values().stream()
                        .filter(r -> vid.equals(r.get("video_id"))
                                && ((Number) r.get("source_version")).longValue() == ver
                                && String.valueOf(r.get("model_namespace")).startsWith(prefix))
                        .toList();
            }
            if (sql.contains("FROM pf_job") && sql.contains("idempotency_key=?")) {
                long owner = ((Number) args[0]).longValue();
                String op = String.valueOf(args[1]);
                String mediaId = String.valueOf(args[2]);
                long mediaVer = ((Number) args[3]).longValue();
                String idem = String.valueOf(args[4]);
                String kind = String.valueOf(args[5]);
                return jobs.stream()
                        .filter(j -> ((Number) j.get("owner_id")).longValue() == owner
                                && op.equals(j.get("operation"))
                                && mediaId.equals(j.get("media_id"))
                                && ((Number) j.get("media_version")).longValue() == mediaVer
                                && idem.equals(j.get("idempotency_key"))
                                && kind.equals(j.get("subject_kind")))
                        .toList();
            }
            if (sql.contains("FROM pf_job") && sql.contains("request_digest=?")) {
                String op = String.valueOf(args[0]);
                String kind = String.valueOf(args[1]);
                String mediaId = String.valueOf(args[2]);
                long mediaVer = ((Number) args[3]).longValue();
                String digest = String.valueOf(args[4]);
                return jobs.stream()
                        .filter(j -> op.equals(j.get("operation"))
                                && kind.equals(j.get("subject_kind"))
                                && mediaId.equals(j.get("media_id"))
                                && ((Number) j.get("media_version")).longValue() == mediaVer
                                && digest.equals(j.get("request_digest"))
                                && Set.of("QUEUED", "RUNNING").contains(j.get("status")))
                        .toList();
            }
            return List.of();
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> queryForList(String sql, Class<T> elementType, @Nullable Object... args) {
            if (sql.contains("SELECT role FROM pf_user")) {
                return List.of();
            }
            if (sql.contains("SELECT DISTINCT model_namespace FROM pf_video_embedding")) {
                String vid = String.valueOf(args[0]);
                long ver = ((Number) args[1]).longValue();
                Set<String> namespaces = new TreeSet<>();
                for (Map<String, Object> r : embeddings.values()) {
                    if (vid.equals(r.get("video_id")) && ((Number) r.get("source_version")).longValue() == ver) {
                        namespaces.add(String.valueOf(r.get("model_namespace")));
                    }
                }
                return (List<T>) new ArrayList<>(namespaces);
            }
            return List.of();
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T queryForObject(String sql, Class<T> requiredType, @Nullable Object... args) {
            if (sql.contains("FROM pf_video_embedding WHERE video_id=? AND source_version<>?")) {
                String vid = String.valueOf(args[0]);
                long ver = ((Number) args[1]).longValue();
                int count = (int) embeddings.values().stream()
                        .filter(r -> vid.equals(r.get("video_id")) && ((Number) r.get("source_version")).longValue() != ver)
                        .count();
                return (T) Integer.valueOf(count);
            }
            return (T) Integer.valueOf(0);
        }

        @Override
        public int update(String sql, @Nullable Object... args) {
            if (sql.startsWith("INSERT INTO pf_video_embedding")) {
                putEmbedding(
                        String.valueOf(args[0]),
                        ((Number) args[1]).longValue(),
                        String.valueOf(args[2]),
                        String.valueOf(args[3]),
                        String.valueOf(args[7]));
                return 1;
            }
            if (sql.startsWith("DELETE FROM pf_video_embedding") && sql.contains("unit_id=?")) {
                String key = embKey(
                        String.valueOf(args[0]),
                        ((Number) args[1]).longValue(),
                        String.valueOf(args[3]),
                        String.valueOf(args[2]));
                return embeddings.remove(key) != null ? 1 : 0;
            }
            if (sql.startsWith("DELETE FROM pf_video_embedding") && sql.contains("model_namespace<>?")) {
                String vid = String.valueOf(args[0]);
                long ver = ((Number) args[1]).longValue();
                String keepNs = String.valueOf(args[2]);
                int before = embeddings.size();
                embeddings.values().removeIf(r -> vid.equals(r.get("video_id"))
                        && ((Number) r.get("source_version")).longValue() == ver
                        && !keepNs.equals(r.get("model_namespace")));
                return before - embeddings.size();
            }
            if (sql.startsWith("DELETE FROM pf_video_embedding") && sql.contains("source_version<>?")) {
                String vid = String.valueOf(args[0]);
                long ver = ((Number) args[1]).longValue();
                int before = embeddings.size();
                embeddings.values().removeIf(r -> vid.equals(r.get("video_id"))
                        && ((Number) r.get("source_version")).longValue() != ver);
                return before - embeddings.size();
            }
            if (sql.startsWith("INSERT INTO pf_job(")) {
                Map<String, Object> job = new LinkedHashMap<>();
                job.put("id", String.valueOf(args[0]));
                job.put("owner_id", ((Number) args[1]).longValue());
                job.put("media_id", String.valueOf(args[2]));
                job.put("media_version", ((Number) args[3]).longValue());
                job.put("operation", String.valueOf(args[4]));
                job.put("idempotency_key", String.valueOf(args[5]));
                job.put("request_digest", String.valueOf(args[6]));
                job.put("status", "QUEUED");
                job.put("subject_kind", String.valueOf(args[7]));
                jobs.add(job);
                return 1;
            }
            if (sql.startsWith("INSERT INTO pf_outbox(")) {
                outboxJobIds.add(String.valueOf(args[0]));
                return 1;
            }
            return 0;
        }
    }
}
