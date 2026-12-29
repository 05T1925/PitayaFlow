package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.community.CommentWatchIntake;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.retrieval.DenseEmbeddingProvider;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import dev.pitayaflow.backend.retrieval.LocalHybridVectorRetriever;
import dev.pitayaflow.backend.retrieval.OpenAiCompatibleEmbeddingProvider;
import dev.pitayaflow.backend.retrieval.RetrievalController;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
import dev.pitayaflow.backend.watch.CommentWatchController;
import dev.pitayaflow.backend.watch.CommentWatchDraftGateway;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Verifies Deliverables 2 & 3:
 * <ul>
 *   <li>LocalHybridVectorRetriever honest retrieval_mode labeling, namespace isolation,
 *       incomplete-branch write blocking, real OpenAI-compatible dense embedding provider,
 *       and POST /api/v1/retrieval/verify-answer excluding danmu.</li>
 *   <li>CommentWatchDraftGateway honest TEMPLATE_FALLBACK vs MODEL_GENERATED, 280-char cap,
 *       guard enforcement, pf_comment_watch_retry durable compensation on intake failure,
 *       and regenerate-draft endpoint.</li>
 * </ul>
 */
class VectorAndDraftClosureTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void localHybridVectorRetrieverLabelsNgramModeHonestlyBlocksIncompleteCoverageAndIsolatesNamespaces() {
        AnalysisModeRouter router = new AnalysisModeRouter();
        PersonalMemoryService memory = mock(PersonalMemoryService.class);
        JdbcTemplate db = mock(JdbcTemplate.class);

        // Unconfigured dense provider -> must transparently operate in LEXICAL_NGRAM_HYBRID (never DENSE).
        OpenAiCompatibleEmbeddingProvider unconfiguredDense = new OpenAiCompatibleEmbeddingProvider(
                MAPPER, null, "", "", "BAAI/bge-m3", 3000);
        assertFalse(unconfiguredDense.isConfigured());

        LocalHybridVectorRetriever localRetriever = new LocalHybridVectorRetriever(router, unconfiguredDense);
        assertFalse(localRetriever.isDenseActive());
        assertEquals(RetrievalPort.MODE_LEXICAL_NGRAM_HYBRID, localRetriever.retrievalMode());

        List<RetrievalPort.IndexDocument> docs = List.of(
                new RetrievalPort.IndexDocument("u1", "vid-raft", 1L, 0, 10_000, "NARRATION",
                        "Raft 协议通过任期号与心跳机制完成领导者选举，保证强一致性。"),
                new RetrievalPort.IndexDocument("u2", "vid-raft", 1L, 10_000, 20_000, "OCR",
                        "MySQL InnoDB 使用 MVCC 与 ReadView 实现可重复读隔离级别。"),
                new RetrievalPort.IndexDocument("u-danmu", "vid-raft", 1L, 12_000, 13_000, "INTERACTION",
                        "弹幕：Raft 选举超简单"));

        // Incomplete branch coverage (OCR missing) -> STRICTLY blocked before writing any vector.
        AnalysisModeRouter.BranchCoverage incomplete = new AnalysisModeRouter.BranchCoverage(true, false, false, 1L);
        RetrievalPort.IndexWriteResult blocked = localRetriever.upsertWithCoverageGate("vid-raft", 1L, incomplete, docs);
        assertFalse(blocked.indexed());
        assertEquals("INCOMPLETE_EVIDENCE_CONTEXT", blocked.blockedReason());
        assertEquals(0, blocked.documentCount());
        assertTrue(localRetriever.indexedNamespaces("vid-raft", 1L).isEmpty());

        // Complete ASR + OCR -> allowed, INTERACTION filtered out, written under local-ngram namespace.
        AnalysisModeRouter.BranchCoverage complete = new AnalysisModeRouter.BranchCoverage(true, true, false, 1L);
        RetrievalPort.IndexWriteResult written = localRetriever.upsertWithCoverageGate("vid-raft", 1L, complete, docs);
        assertTrue(written.indexed());
        assertEquals(2, written.documentCount());
        assertTrue(localRetriever.indexedNamespaces("vid-raft", 1L).contains(LocalHybridVectorRetriever.LOCAL_NGRAM_NAMESPACE));

        // Search via HybridRetrievalService reports honest LEXICAL_NGRAM_HYBRID (NOT NONE / NOT DENSE).
        RetrievalPort.LexicalRetriever lexical = (vid, ver, q, lim) -> List.of(
                new RetrievalPort.LexicalCandidate("u1", 0, 10_000, "NARRATION", docs.getFirst().text(), 1, 0.9));
        HybridRetrievalService hybrid = new HybridRetrievalService(null, router, memory, lexical, localRetriever);
        RetrievalPort.HybridSearchResult res = hybrid.searchHybrid(new RetrievalPort.HybridSearchRequest(
                7L, "vid-raft", 1L, "Raft 领导者选举", 5, false, List.of(), 2048, complete));

        assertEquals(RetrievalPort.MODE_LEXICAL_NGRAM_HYBRID, res.retrievalMode());
        assertEquals(RetrievalPort.DEGRADED_LEXICAL_NGRAM_HYBRID, res.degradedMode());
        assertEquals("u1", res.videoHits().getFirst().documentId());
        assertEquals("HYBRID", res.videoHits().getFirst().matchedBy());
        assertTrue(res.videoHits().stream().noneMatch(h -> "u-danmu".equals(h.documentId())));

        // Namespace isolation: switching model/dimension creates distinct model_namespace partitions.
        DenseEmbeddingProvider modelA = stubDenseProvider("dense:model-a", 3, new float[]{1f, 0f, 0f});
        DenseEmbeddingProvider modelB = stubDenseProvider("dense:model-b", 4, new float[]{0f, 1f, 0f, 0f});
        LocalHybridVectorRetriever retrieverA = new LocalHybridVectorRetriever(db, MAPPER, router, modelA);
        LocalHybridVectorRetriever retrieverB = new LocalHybridVectorRetriever(db, MAPPER, router, modelB);
        assertEquals(RetrievalPort.MODE_DENSE_VECTOR_HYBRID, retrieverA.retrievalMode());

        when(db.queryForList(contains("FROM pf_video_embedding"), any(), any(), any())).thenReturn(List.of());
        retrieverA.upsertDocuments("vid-ns", 1L, List.of(docs.getFirst()));
        retrieverB.upsertDocuments("vid-ns", 1L, List.of(docs.get(1)));

        verify(db).update(contains("INSERT INTO pf_video_embedding"),
                eq("vid-ns"), eq(1L), eq("u1"), eq("dense:model-a:d3"),
                eq(0L), eq(10_000L), eq("NARRATION"), anyString(), eq(3), anyString());
        verify(db).update(contains("INSERT INTO pf_video_embedding"),
                eq("vid-ns"), eq(1L), eq("u2"), eq("dense:model-b:d4"),
                eq(10_000L), eq(20_000L), eq("OCR"), anyString(), eq(4), anyString());
    }

    @Test
    void openAiCompatibleEmbeddingProviderCallsLocalHttpEndpointAndEnablesDenseVectorHybrid() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> authHeader = new AtomicReference<>();
        server.createContext("/v1/embeddings", exchange -> {
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if ("Bearer sk-bad-key".equals(authHeader.get())) {
                byte[] err = "{\"error\":\"invalid api key\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(401, err.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String resp;
            if (reqBody.contains("查询向量")) {
                resp = "{\"data\":[{\"index\":0,\"embedding\":[0.9,0.1,0.0]}]}";
            } else {
                resp = "{\"data\":["
                        + "{\"index\":0,\"embedding\":[0.95,0.05,0.0]},"
                        + "{\"index\":1,\"embedding\":[0.0,0.0,1.0]}"
                        + "]}";
            }
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            OpenAiCompatibleEmbeddingProvider dense = new OpenAiCompatibleEmbeddingProvider(
                    MAPPER, null, baseUrl, "sk-test-embed-secret", "BAAI/bge-m3", 5_000);
            assertTrue(dense.isConfigured());

            AnalysisModeRouter router = new AnalysisModeRouter();
            LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(router, dense);
            assertEquals(RetrievalPort.MODE_DENSE_VECTOR_HYBRID, retriever.retrievalMode());

            List<RetrievalPort.IndexDocument> docs = List.of(
                    new RetrievalPort.IndexDocument("u-match", "vid-dense", 1L, 0, 5_000, "NARRATION", "语义高度相关的讲解"),
                    new RetrievalPort.IndexDocument("u-other", "vid-dense", 1L, 5_000, 10_000, "NARRATION", "完全无关的其他主题"));
            retriever.upsertDocuments("vid-dense", 1L, docs);

            HybridRetrievalService hybrid = new HybridRetrievalService(
                    null, router, mock(PersonalMemoryService.class), (v, ver, q, l) -> List.of(), retriever);
            RetrievalPort.HybridSearchResult result = hybrid.searchHybrid(new RetrievalPort.HybridSearchRequest(
                    7L, "vid-dense", 1L, "查询向量", 5, false, List.of(), 1024, null));

            assertEquals("Bearer sk-test-embed-secret", authHeader.get());
            assertEquals(RetrievalPort.DEGRADED_NONE, result.degradedMode());
            assertEquals(RetrievalPort.MODE_DENSE_VECTOR_HYBRID, result.retrievalMode());
            assertEquals(1, result.videoHits().size());
            assertEquals("u-match", result.videoHits().getFirst().documentId());

            // HTTP 401 classifies as EMBED_AUTH_FAILED and never exposes the raw API key.
            OpenAiCompatibleEmbeddingProvider badKey = new OpenAiCompatibleEmbeddingProvider(
                    MAPPER, null, baseUrl, "sk-bad-key", "BAAI/bge-m3", 5_000);
            DenseEmbeddingProvider.EmbeddingException authEx = assertThrows(
                    DenseEmbeddingProvider.EmbeddingException.class, () -> badKey.embed("test"));
            assertEquals("EMBED_AUTH_FAILED", authEx.errorCode());
            assertFalse(authEx.getMessage().contains("sk-bad-key"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void verifyAnswerEndpointVerifiesAgainstAuthoritativeVideoSegmentsAndExcludesDanmu() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        AnalysisModeRouter router = new AnalysisModeRouter();
        HybridRetrievalService retrieval = new HybridRetrievalService(
                db, router, mock(PersonalMemoryService.class), null, null);
        EvidenceVerificationService verifier = new EvidenceVerificationService();

        when(db.queryForList(contains("FROM pf_public_video WHERE id=?"), eq("vid-qa")))
                .thenReturn(List.of(Map.of("owner_id", 10L, "source_version", 2L, "status", "PUBLISHED")));
        when(db.queryForList(contains("FROM pf_video_unit"), eq("vid-qa"), eq(2L)))
                .thenReturn(List.of(Map.of(
                        "modality", "NARRATION", "unit_key", "audio-0",
                        "start_ms", 0L, "end_ms", 60_000L, "status", "SUCCEEDED")));
        when(db.queryForList(contains("FROM pf_video_segment"), eq("vid-qa"), eq(2L)))
                .thenReturn(List.of(
                        Map.of("id", 101L, "start_ms", 1_000L, "end_ms", 8_000L, "source_type", "NARRATION",
                                "text_content", "系统采用异步队列处理导出任务，延迟控制在 200ms 以内。", "unit_key", "asr:seg-00001"),
                        Map.of("id", 999L, "start_ms", 9_000L, "end_ms", 10_000L, "source_type", "INTERACTION",
                                "text_content", "弹幕说系统用了同步阻塞队列。", "unit_key", "")));

        var mvc = MockMvcBuilders.standaloneSetup(new RetrievalController(retrieval, verifier))
                .setControllerAdvice(new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES))
                .build();

        String body = """
                {
                  "video_id": "vid-qa",
                  "source_version": 2,
                  "claims": [
                    {
                      "claim_id": "c-ok",
                      "segment_id": "asr:seg-00001",
                      "quote": "系统采用异步队列处理导出任务，延迟控制在 200ms 以内。",
                      "assertion": "系统使用异步队列处理导出任务，延迟控制在 200ms 以内。"
                    },
                    {
                      "claim_id": "c-antonym",
                      "segment_id": "101",
                      "quote": "系统采用异步队列处理导出任务，延迟控制在 200ms 以内。",
                      "assertion": "系统采用同步方式处理导出任务。"
                    },
                    {
                      "claim_id": "c-danmu",
                      "segment_id": "999",
                      "quote": "弹幕说系统用了同步阻塞队列。",
                      "assertion": "系统用了同步阻塞队列。"
                    }
                  ]
                }
                """;

        mvc.perform(post("/api/v1/retrieval/verify-answer")
                        .requestAttr("pf_user_id", 7L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.video_id").value("vid-qa"))
                .andExpect(jsonPath("$.danmu_excluded").value(true))
                .andExpect(jsonPath("$.narration_covered").value(true))
                .andExpect(jsonPath("$.supported_count").value(1))
                .andExpect(jsonPath("$.contradicted_count").value(1))
                .andExpect(jsonPath("$.insufficient_count").value(1))
                .andExpect(jsonPath("$.verdicts[0].status").value("SUPPORTED"))
                .andExpect(jsonPath("$.verdicts[1].status").value("CONTRADICTED"))
                .andExpect(jsonPath("$.verdicts[1].reason_code").value("ANTONYM_CONFLICT"))
                .andExpect(jsonPath("$.verdicts[2].status").value("INSUFFICIENT"))
                .andExpect(jsonPath("$.verdicts[2].reason_code").value("SEGMENT_NOT_FOUND"));
    }

    @Test
    void commentWatchDraftGatewayHonestFallbackRealHttpModel280CapAndRetryCompensation() throws Exception {
        CommentWatchGuard guard = new CommentWatchGuard();
        CommentWatchDraftGateway.SlotConfig slot = new CommentWatchDraftGateway.SlotConfig(
                "comment-watch", "auxiliary", "off", 1024);

        // 1. Without configured key -> honest TEMPLATE_FALLBACK with null modelSlot.
        CommentWatchDraftGateway unconfigured = new CommentWatchDraftGateway(
                MAPPER, guard, null, "", "", "deepseek-flash", 3000, slot);
        assertFalse(unconfigured.isModelConfigured());
        CommentWatchDraftGateway.DraftResult fallback = unconfigured.draftForNeedsReply(
                "Redis 锁实战", "请问 Redisson WatchDog 默认多久续期一次？", "AUDIENCE_QUESTION", "TECHNICAL_OR_LEARNING_INQUIRY");
        assertEquals(CommentWatchDraftGateway.SOURCE_TEMPLATE_FALLBACK, fallback.draftSource());
        assertNull(fallback.modelSlot());
        assertEquals("MODEL_UNCONFIGURED", fallback.fallbackReason());
        assertFalse(fallback.draftReply().isBlank());

        // 2. With mock local OpenAI-compatible HTTP endpoint -> MODEL_GENERATED, model_slot="comment-watch", <= 280 chars.
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> capturedBody = new AtomicReference<>();
        String longReply = "默认锁过期时间是 30 秒，WatchDog 每隔 10 秒自动续期一次。" + "详".repeat(320);
        server.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedBody.set(reqBody);
            String replyContent = reqBody.contains("触发外链拦截测试")
                    ? "完整答案请点这个短链 b23.tv/abc123 查看"
                    : longReply;
            String resp = MAPPER.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", replyContent)))));
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            CommentWatchDraftGateway liveGateway = new CommentWatchDraftGateway(
                    MAPPER, guard, null, baseUrl, "sk-watch-secret", "deepseek-flash", 5_000, slot);
            assertTrue(liveGateway.isModelConfigured());

            CommentWatchDraftGateway.DraftResult generated = liveGateway.draftForNeedsReply(
                    "Redis 锁实战", "请问 Redisson WatchDog 默认多久续期一次？", "AUDIENCE_QUESTION", "TECHNICAL_OR_LEARNING_INQUIRY");
            assertEquals(CommentWatchDraftGateway.SOURCE_MODEL_GENERATED, generated.draftSource());
            assertEquals("comment-watch", generated.modelSlot());
            assertNull(generated.fallbackReason());
            assertEquals(CommentWatchDraftGateway.MAX_DRAFT_CHARS,
                    generated.draftReply().codePointCount(0, generated.draftReply().length()));
            assertTrue(capturedBody.get().contains("<viewer_comment>"));

            // Guard rejects any unsafe model output (e.g., leaked short link) and falls back honestly.
            CommentWatchDraftGateway.DraftResult rejectedOutput = liveGateway.draftForNeedsReply(
                    "Redis 锁实战", "请问触发外链拦截测试怎么处理？", "AUDIENCE_QUESTION", "TECHNICAL_OR_LEARNING_INQUIRY");
            assertEquals(CommentWatchDraftGateway.SOURCE_TEMPLATE_FALLBACK, rejectedOutput.draftSource());
            assertNull(rejectedOutput.modelSlot());
            assertEquals("MODEL_OUTPUT_REJECTED", rejectedOutput.fallbackReason());

            // 3. CommunityService intake failure persists into pf_comment_watch_retry; CommentWatchService compensates.
            JdbcTemplate db = mock(JdbcTemplate.class);
            TransactionTemplate tx = passThroughTransaction();
            CommentWatchIntake failingIntake = mock(CommentWatchIntake.class);
            doThrow(new RuntimeException("transient db hiccup Bearer secret-xyz"))
                    .when(failingIntake).onCommentPublished(anyString(), eq(10L), anyString(), eq(21L), anyString());

            when(db.queryForList(contains("SELECT id, owner_id, source_version FROM pf_public_video"), eq("vid-1")))
                    .thenReturn(List.of(Map.of("id", "vid-1", "owner_id", 10L, "source_version", 1L)));

            CommunityService community = new CommunityService(db, tx, failingIntake);
            Map<String, Object> posted = community.postComment(21L, "vid-1", 1L, "请问 WatchDog 怎么续期？", null, null);
            String commentId = String.valueOf(posted.get("comment_id"));

            verify(db).update(
                    contains("INSERT INTO pf_comment_watch_retry"),
                    eq(commentId),
                    eq("vid-1"),
                    org.mockito.ArgumentMatchers.argThat((String err) ->
                            err != null && err.contains("***") && !err.contains("secret-xyz")));

            // Scheduled retry compensation replays the comment into watch inbox and resolves the retry row.
            CommentWatchService watchService = new CommentWatchService(
                    db, tx, MAPPER, new CommentWatchFastPath(guard),
                    Clock.fixed(Instant.parse("2026-12-25T08:00:00Z"), ZoneOffset.UTC), liveGateway);

            when(db.queryForList(contains("FROM pf_comment_watch_retry r"), eq(CommentWatchService.MAX_INTAKE_RETRY_ATTEMPTS), anyInt()))
                    .thenReturn(List.of(Map.of(
                            "comment_id", commentId, "body_revision", 1L,
                            "video_id", "vid-1",
                            "attempts", 0,
                            "comment_author_id", 21L,
                            "comment_body", "请问 WatchDog 怎么续期？",
                            "comment_status", "ACTIVE",
                            "video_owner_id", 10L,
                            "video_status", "PUBLISHED")));
            when(db.update(contains("SET claim_token = ?, claim_until = DATE_ADD(NOW(3), INTERVAL 60 SECOND)"),
                    anyString(), eq(commentId)))
                    .thenReturn(1);
            when(db.queryForList(contains("FROM pf_comment_watch_config"), eq(10L), eq("vid-1")))
                    .thenReturn(List.of());
            when(db.queryForList(contains("SELECT title FROM pf_public_video"), eq("vid-1")))
                    .thenReturn(List.of(Map.of("title", "Redis 锁实战")));

            when(db.queryForList(contains("SELECT draft_revision FROM pf_comment_watch_item"),
                    eq(commentId), eq("vid-1"), eq(1L), anyString())).thenReturn(List.of(Map.of("draft_revision", 1L)));
            int resolvedCount = watchService.processRetryQueue();
            assertEquals(1, resolvedCount);
            verify(db).update(
                    contains("INSERT INTO pf_comment_watch_item"),
                    anyString(), eq("vid-1"), eq(10L), eq(commentId),
                    eq("NEEDS_REPLY"), eq("AUDIENCE_QUESTION"), anyString(), eq(80), eq("NONE"), anyString(),
                    anyString(), eq("TEMPLATE_FALLBACK"), eq(null), eq("PENDING"),
                    eq(1L), eq(commentId), eq("vid-1"), eq(21L), eq(10L));
            verify(db).update(
                    contains("UPDATE pf_comment_watch_item SET draft_reply = ?, draft_source = ?, model_slot = ?"),
                    anyString(), eq("MODEL_GENERATED"), eq("comment-watch"), eq(commentId), eq("vid-1"), eq(1L), eq(1L), anyString());
            verify(db).update(
                    contains("UPDATE pf_comment_watch_retry SET resolved_at = NOW(3)"),
                    eq(commentId), anyString());

            // 4. POST /api/v1/creator/watch/videos/{videoId}/items/{itemId}/regenerate-draft
            when(db.queryForList(contains("FROM pf_public_video WHERE id = ? AND owner_id = ?"), eq("vid-1"), eq(10L)))
                    .thenReturn(List.of(Map.of(
                            "id", "vid-1", "owner_id", 10L, "title", "Redis 锁实战",
                            "source_version", 1L, "feedback_revision", 1L, "duration_ms", 60_000L, "status", "PUBLISHED")));
            when(db.queryForList(contains("FROM pf_public_video WHERE id = ? AND owner_id = ?"), eq("vid-1"), eq(99L)))
                    .thenReturn(List.of());
            when(db.queryForList(contains("FROM pf_comment_watch_item i JOIN pf_video_comment c"),
                    eq(1L), eq("item-1"), eq("vid-1"), eq(10L)))
                    .thenReturn(List.of(Map.of(
                            "id", "item-1", "comment_id", commentId, "lane", "NEEDS_REPLY", "body_revision", 1L, "draft_revision", 1L,
                            "primary_reason", "AUDIENCE_QUESTION", "secondary_reason", "TECHNICAL_OR_LEARNING_INQUIRY",
                            "status", "PENDING", "comment_body", "请问 WatchDog 怎么续期？")));
            when(db.update(contains("UPDATE pf_comment_watch_item SET draft_reply = ?, draft_source = ?"),
                    any(Object[].class)))
                    .thenReturn(1);

            var mvc = MockMvcBuilders.standaloneSetup(new CommentWatchController(watchService))
                    .setControllerAdvice(new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES))
                    .build();

            mvc.perform(post("/api/v1/creator/watch/videos/vid-1/items/item-1/regenerate-draft")
                            .requestAttr("pf_user_id", 10L))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.item_id").value("item-1"))
                    .andExpect(jsonPath("$.draft_source").value("MODEL_GENERATED"))
                    .andExpect(jsonPath("$.model_slot").value("comment-watch"));

            // Non-owner receives 404.
            mvc.perform(post("/api/v1/creator/watch/videos/vid-1/items/item-1/regenerate-draft")
                            .requestAttr("pf_user_id", 99L))
                    .andExpect(status().isNotFound());
        } finally {
            server.stop(0);
        }
    }

    private static DenseEmbeddingProvider stubDenseProvider(String namespacePrefix, int dim, float[] fixed) {
        return new DenseEmbeddingProvider() {
            @Override
            public boolean isConfigured() {
                return true;
            }

            @Override
            public String modelNamespace() {
                return namespacePrefix;
            }

            @Override
            public List<float[]> embedBatch(List<String> texts) {
                return texts.stream().map(ignored -> fixed.clone()).toList();
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static TransactionTemplate passThroughTransaction() {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any(TransactionCallback.class))).thenAnswer(inv -> {
            TransactionCallback<Object> cb = inv.getArgument(0);
            return cb.doInTransaction(null);
        });
        return tx;
    }
}
