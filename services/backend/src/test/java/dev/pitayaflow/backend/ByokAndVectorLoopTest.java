package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.credentials.ByokCipher;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.credentials.UserCredentialService;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.retrieval.DenseEmbeddingProvider;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import dev.pitayaflow.backend.retrieval.LocalHybridVectorRetriever;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
import dev.pitayaflow.backend.watch.CommentWatchDraftGateway;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Unit tests for user-level BYOK encryption/isolation and S2 vector auto-indexing + VideoQa hybrid recall.
 */
class ByokAndVectorLoopTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void byokCipherEnforcesAesGcmAndAadScopeIsolation() {
        ByokCipher cipher = new ByokCipher("pf-test-master-secret-at-least-32-bytes-long");
        assertTrue(cipher.isConfigured());

        String secret = "sk-user-owned-live-key-987654";
        var binding = new ByokCipher.Binding(42L, "LLM_PRIMARY", "deepseek-official", "https://api.deepseek.com", "flash", 2);
        ByokCipher.Sealed sealed = cipher.encrypt(secret, binding);
        assertNotEquals(secret, sealed.ciphertextB64());
        assertEquals(secret, cipher.decrypt(sealed.ciphertextB64(), sealed.ivB64(), binding));
        for (var changed : List.of(
                new ByokCipher.Binding(99L, "LLM_PRIMARY", "deepseek-official", binding.baseUrl(), "flash", 2),
                new ByokCipher.Binding(42L, "EMBEDDING", "deepseek-official", binding.baseUrl(), "flash", 2),
                new ByokCipher.Binding(42L, "LLM_PRIMARY", "other", binding.baseUrl(), "flash", 2),
                new ByokCipher.Binding(42L, "LLM_PRIMARY", "deepseek-official", "https://other.example", "flash", 2),
                new ByokCipher.Binding(42L, "LLM_PRIMARY", "deepseek-official", binding.baseUrl(), "other", 2),
                new ByokCipher.Binding(42L, "LLM_PRIMARY", "deepseek-official", binding.baseUrl(), "flash", 3))) {
            var failure = assertThrows(IllegalStateException.class, () -> cipher.decrypt(sealed.ciphertextB64(), sealed.ivB64(), changed));
            assertTrue(failure.getCause() instanceof javax.crypto.AEADBadTagException);
        }

        assertEquals("sk-••••7654", ByokCipher.maskFingerprint(secret));
        assertEquals("••••", ByokCipher.maskFingerprint("shortkey"));
    }

    @Test
    void byokServiceRejectsUnconfiguredMasterKeyAndSsrfEndpoints() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();

        UserCredentialService unconfigured = new UserCredentialService(db, tx, new ByokCipher(""), false);
        assertFalse(unconfigured.isEncryptionEnabled());
        ApiError unconfiguredErr = assertThrows(ApiError.class, () ->
                unconfigured.upsert(1L, "LLM_PRIMARY", "deepseek-official", null, "deepseek-flash", "sk-1234567890"));
        assertEquals(503, unconfiguredErr.getStatusCode().value());

        UserCredentialService strict = new UserCredentialService(
                db, tx, new ByokCipher("pf-strict-master-key-32-chars-minimum"), false);
        assertThrows(ApiError.class, () -> strict.upsert(
                1L, "LLM_PRIMARY", "openai-compatible", "http://api.example.com/v1", "m", "sk-1234567890"));
        assertThrows(ApiError.class, () -> strict.upsert(
                1L, "LLM_PRIMARY", "openai-compatible", "https://127.0.0.1:8080/v1", "m", "sk-1234567890"));
        assertThrows(ApiError.class, () -> strict.upsert(
                1L, "LLM_PRIMARY", "openai-compatible", "https://10.0.0.1/v1", "m", "sk-1234567890"));
        assertThrows(ApiError.class, () -> strict.upsert(
                1L, "LLM_PRIMARY", "openai-compatible", "https://user:pass@api.example.com/v1", "m", "sk-1234567890"));
    }

    @ParameterizedTest
    @CsvSource({"LLM_PRIMARY,other,", "LLM_PRIMARY,deepseek-official,https://8.8.8.8/v1",
            "ASR,deepgram,", "EMBEDDING,openai-compatible,https://8.8.8.8/v1"})
    void rejectsMismatchedOrUnwiredSlotsBeforeWrite(String scope, String provider, String baseUrl) {
        JdbcTemplate db = mock(JdbcTemplate.class);
        var service = new UserCredentialService(db, passThroughTransaction(), new ByokCipher("synthetic-master-key"), false);
        ApiError error = assertThrows(ApiError.class, () -> service.upsert(
                77L, scope, provider, baseUrl, null, "synthetic-user-key"));
        assertEquals(400, error.getStatusCode().value());
        verifyNoInteractions(db);
    }

    @Test
    void exposesRuntimeWiringEvenForEmptySlots() {
        var service = new UserCredentialService(mock(JdbcTemplate.class), passThroughTransaction(),
                new ByokCipher("synthetic-master-key"), false);
        var items = MAPPER.valueToTree(service.listMasked(77)).path("items");
        assertEquals(4, items.size());
        for (var item : items) {
            assertTrue(item.path("runtime_wired").isBoolean());
            assertEquals(item.path("slot_scope").asText().startsWith("LLM_"), item.path("runtime_wired").asBoolean());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://[fd00::1]/v1", "https://[fc00::1]/v1", "https://100.64.0.1/v1",
            "https://[::ffff:169.254.169.254]/v1", "https://service.internal/v1", "https://store.local/v1",
            "https://foo.localhost/v1", "https://localhost./v1", "https://127.0.0.2/v1", "https://0.1.2.3"})
    void rejectsRestrictedAuxiliaryEndpointsEvenWithLoopbackEnabled(String uri) {
        var service = new UserCredentialService(mock(JdbcTemplate.class), passThroughTransaction(),
                new ByokCipher("synthetic-master-key"), true);
        ApiError error = assertThrows(ApiError.class, () -> service.upsert(
                77L, "LLM_AUXILIARY", "openai-compatible", uri, null, "synthetic-user-key"));
        assertEquals(400, error.getStatusCode().value());
    }

    @Test
    void blocksPrivateOverrideBeforeSendingAnyRequest() {
        HttpClient client = mock(HttpClient.class);
        var gateway = new CommentWatchDraftGateway(MAPPER, new CommentWatchGuard(), client,
                "", "", "deepseek-flash", 4000, null);
        var result = gateway.draftForNeedsReply("课程", "怎么推导？", "QUESTION", null,
                new CommentWatchDraftGateway.EndpointOverride("https://10.0.0.1/v1", "synthetic-key", "model"));
        assertEquals("TEMPLATE_FALLBACK", result.draftSource());
        assertEquals("MODEL_CONFIG_INVALID", result.fallbackReason());
        verifyNoInteractions(client);
    }

    @Test
    void agentServiceInjectsUserByokOnlyIntoLiveChildEnvAndNeverIntoSpec() throws Exception {
        UserCredentialService creds = mock(UserCredentialService.class);
        when(creds.resolveActive(77L, UserCredentialService.SCOPE_LLM_PRIMARY)).thenReturn(Optional.of(
                new UserCredentialService.ResolvedCredential(
                        77L, UserCredentialService.SCOPE_LLM_PRIMARY, "deepseek-official",
                        null, "deepseek-flash", "sk-byok-ephemeral-7777", "sk-••••7777", 2)));

        AgentService service = new AgentService(
                mock(JdbcTemplate.class), passThroughTransaction(), mock(SyntheticSourceService.class),
                mock(JobLease.class), MAPPER, new AgentProtocol(MAPPER, "../../packages/contracts"),
                "", "node", "http://127.0.0.1:18080", "../../packages/contracts", "success", 0,
                mock(PolicySnapshots.class), mock(AttemptTraceService.class), null, creds);

        Map<String, String> scriptedEnv = new HashMap<>();
        var scriptedSpec = MAPPER.createObjectNode().put("mode", "review").put("owner_id", "77");
        assertFalse(service.applyUserModelEnv(scriptedSpec, scriptedEnv));
        assertNull(scriptedEnv.get("PF_MODEL_API_KEY"));

        Map<String, String> liveEnv = new HashMap<>();
        var liveSpec = MAPPER.createObjectNode().put("mode", "review-live").put("owner_id", "77");
        assertTrue(service.applyUserModelEnv(liveSpec, liveEnv));
        assertEquals("sk-byok-ephemeral-7777", liveEnv.get("PF_MODEL_API_KEY"));
        assertFalse(liveSpec.toString().contains("sk-byok-ephemeral-7777"));

        Map<String, String> parent = new HashMap<>();
        parent.put("PATH", "/usr/bin");
        parent.put("LANG", "C.UTF-8");
        parent.put("PF_MODEL_API_KEY", "system-live-key");
        for (String secret : List.of("PF_DB_PASSWORD", "PF_DB_ROOT_PASSWORD", "PF_REDIS_PASSWORD",
                "PF_MINIO_SECRET_KEY", "PF_ASR_API_KEY", "PF_BOOTSTRAP_TOKEN", "PF_BYOK_MASTER_KEY", "DEEPSEEK_API_KEY")) {
            parent.put(secret, "must-not-cross");
        }
        parent.put("HOME", "/private/home");
        Map<String, String> childEnv = AgentService.buildChildEnv(liveSpec, parent);
        assertEquals("/usr/bin", childEnv.get("PATH"));
        assertEquals("system-live-key", childEnv.get("PF_MODEL_API_KEY"));
        for (String secret : List.of("PF_DB_PASSWORD", "PF_DB_ROOT_PASSWORD", "PF_REDIS_PASSWORD",
                "PF_MINIO_SECRET_KEY", "PF_ASR_API_KEY", "PF_BOOTSTRAP_TOKEN", "PF_BYOK_MASTER_KEY", "DEEPSEEK_API_KEY", "HOME")) {
            assertFalse(childEnv.containsKey(secret), secret + " must not be inherited by the bridge");
        }

        for (var invalid : List.of(
                new UserCredentialService.ResolvedCredential(77L, "LLM_PRIMARY", "other", null, null, "foreign", "masked", 1),
                new UserCredentialService.ResolvedCredential(77L, "LLM_PRIMARY", "deepseek-official",
                        "https://third.example/v1", null, "foreign", "masked", 1))) {
            when(creds.resolveActive(77L, "LLM_PRIMARY")).thenReturn(Optional.of(invalid));
            liveEnv.clear();
            assertFalse(service.applyUserModelEnv(liveSpec, liveEnv));
            assertFalse(liveEnv.containsKey("PF_MODEL_API_KEY"));
        }
    }

    @Test
    void commentWatchDraftGatewayUsesCreatorByokOverride() throws Exception {
        AtomicReference<String> seenAuth = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"感谢提问！这一段的状态转移方程可以结合 01:20 处的板书一起看。\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            // System-level gateway has no API key; creator BYOK override provides endpoint + key.
            CommentWatchDraftGateway gateway = new CommentWatchDraftGateway(
                    MAPPER, new CommentWatchGuard(), null, "", "", "deepseek-flash", 4000, null, new OutboundUrlGuard(true));
            assertFalse(gateway.isModelConfigured());

            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            CommentWatchDraftGateway.DraftResult result = gateway.draftForNeedsReply(
                    "动态规划入门",
                    "请问状态转移方程怎么推出来的？",
                    "QUESTION",
                    null,
                    new CommentWatchDraftGateway.EndpointOverride(endpoint, "sk-creator-byok-4455", "deepseek-flash"));
            assertEquals(CommentWatchDraftGateway.SOURCE_MODEL_GENERATED, result.draftSource());
            assertEquals("Bearer sk-creator-byok-4455", seenAuth.get());
            assertTrue(result.draftReply().contains("状态转移方程"));

            seenAuth.set(null);
            JdbcTemplate db = mock(JdbcTemplate.class);
            when(db.queryForList(anyString(), eq("vid"), eq(88L))).thenReturn(List.of(
                    Map.of("title", "动态规划", "source_version", 1L)));
            when(db.queryForList(anyString(), eq(1L), eq("item"), eq("vid"), eq(88L))).thenReturn(List.of(
                    Map.of("lane", "NEEDS_REPLY", "status", "PENDING", "comment_body", "怎么推导？")));
            when(db.update(anyString(), any(Object[].class))).thenReturn(1);
            var creds = mock(UserCredentialService.class);
            when(creds.resolveActive(88L, "LLM_AUXILIARY")).thenReturn(Optional.of(
                    new UserCredentialService.ResolvedCredential(88L, "LLM_AUXILIARY", "openai-compatible",
                            endpoint, "deepseek-flash", "synthetic-creator", "masked", 1)));
            var watch = new CommentWatchService(db, passThroughTransaction(), MAPPER,
                    new CommentWatchFastPath(new CommentWatchGuard()), java.time.Clock.systemUTC(), gateway, creds);
            assertEquals("MODEL_GENERATED", watch.regenerateDraft(88L, "vid", "item").get("draft_source"));
            assertEquals("Bearer synthetic-creator", seenAuth.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void narrationPostCommitAutoIndexesVectorUnitsAndVideoQaSupportsHybridRecall() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(anyString(), eq("vid-s2"))).thenReturn(List.of(Map.of("status", "PUBLISHED", "source_version", 1L)));
        when(db.queryForList(anyString(), eq("vid-s2"), eq(1L))).thenReturn(List.of(
                Map.of("id", 101L, "start_ms", 1000L, "end_ms", 4000L, "source_type", "NARRATION",
                        "text_content", "梯度下降沿着损失函数负梯度方向更新模型权重"),
                Map.of("id", 102L, "start_ms", 5000L, "end_ms", 9000L, "source_type", "NARRATION",
                        "text_content", "布隆过滤器使用多个哈希函数和位数组快速判定不存在")));

        LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(new AnalysisModeRouter(), null);
        PublicVideoNarration narration = new PublicVideoNarration(
                db, passThroughTransaction(), mock(ObjectStore.class), mock(Probe.class), mock(ProbeTempFiles.class),
                mock(JobLease.class), mock(DeepgramAsr.class), MAPPER, mock(PolicySnapshots.class),
                "ffmpeg", () -> {}, null, null, retriever);

        narration.autoIndexNarrationUnits("vid-s2", 1L);

        List<RetrievalPort.VectorCandidate> hits = retriever.search("vid-s2", 1L, "布隆过滤器 哈希位数组", 5);
        assertFalse(hits.isEmpty());
        assertEquals("102", hits.getFirst().documentId());

        // HybridRetrievalService fuses lexical + vector and VideoQaService can consume it safely.
        HybridRetrievalService hybrid = new HybridRetrievalService(
                null, new AnalysisModeRouter(), mock(PersonalMemoryService.class),
                (vid, ver, q, lim) -> List.of(), retriever);
        RetrievalPort.HybridSearchResult fused = hybrid.searchHybrid(new RetrievalPort.HybridSearchRequest(
                10L, "vid-s2", 1L, "梯度下降 损失函数", 5, false, List.of(), 0, null));
        assertFalse(fused.videoHits().isEmpty());
        assertEquals("101", fused.videoHits().getFirst().documentId());
    }

    @Test
    void commentWatchServiceEnqueuesAsyncDraftWhenCreatorHasByokEvenWithoutSystemModel() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(anyString(), eq(88L), eq("vid-byok"))).thenReturn(List.of());
        UserCredentialService creds = mock(UserCredentialService.class);
        when(creds.hasActive(88L, UserCredentialService.SCOPE_LLM_AUXILIARY)).thenReturn(true);
        CommentWatchDraftGateway unconfiguredGateway = new CommentWatchDraftGateway(
                MAPPER, new CommentWatchGuard(), null, "", "", "deepseek-flash", 4000, null);

        CommentWatchService service = new CommentWatchService(
                db, passThroughTransaction(), MAPPER, new CommentWatchFastPath(new CommentWatchGuard()),
                java.time.Clock.systemUTC(), unconfiguredGateway, creds);
        service.onCommentPublished("vid-byok", 88L, "cmt-byok-1", 99L, "请问这里怎么推导？");

        // Enqueues async retry row for worker even though system gateway has no API key.
        verify(db).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO pf_comment_watch_retry"),
                eq("cmt-byok-1"), eq("vid-byok"));
    }

    @ParameterizedTest
    @CsvSource({"WITHDRAWN,1", "DRAFT,2"})
    void staleNarrationCannotWriteAfterEmbedding(String status, long version) {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(anyString(), eq("vid"), eq(1L))).thenReturn(List.of(
                Map.of("id", 1L, "start_ms", 0L, "end_ms", 500L, "source_type", "NARRATION", "text_content", "讲解")));
        DenseEmbeddingProvider provider = mock(DenseEmbeddingProvider.class);
        when(provider.isConfigured()).thenReturn(true);
        when(provider.embedBatch(List.of("讲解"))).thenReturn(List.of(new float[]{1f}));
        when(provider.modelNamespace(1)).thenAnswer(call -> {
            when(db.queryForList(anyString(), eq("vid"))).thenReturn(List.of(Map.of("status", status, "source_version", version)));
            return "synthetic";
        });
        var retriever = new LocalHybridVectorRetriever(db, MAPPER, new AnalysisModeRouter(), provider);
        var narration = new PublicVideoNarration(db, passThroughTransaction(), mock(ObjectStore.class),
                mock(Probe.class), mock(ProbeTempFiles.class), mock(JobLease.class), mock(DeepgramAsr.class),
                MAPPER, mock(PolicySnapshots.class), "ffmpeg", () -> {}, null, null, retriever);
        narration.autoIndexNarrationUnits("vid", 1L);
        verify(provider).modelNamespace(1);
        verify(db, never()).update(anyString(), any(Object[].class));
    }

    private static TransactionTemplate passThroughTransaction() {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        return tx;
    }
}
