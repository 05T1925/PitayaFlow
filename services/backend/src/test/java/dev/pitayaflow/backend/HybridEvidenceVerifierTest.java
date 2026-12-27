package dev.pitayaflow.backend;

import static dev.pitayaflow.backend.credentials.UserCredentialService.SCOPE_LLM_AUXILIARY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.credentials.UserCredentialService;
import dev.pitayaflow.backend.credentials.UserCredentialService.ResolvedCredential;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceController;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService.ClaimAssertion;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService.SourceSegment;
import dev.pitayaflow.backend.evidence.HybridEvidenceVerifier;
import dev.pitayaflow.backend.retrieval.RetrievalController;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class HybridEvidenceVerifierTest {
    private static final SourceSegment SOURCE = new SourceSegment("s", "ASR", "测试覆盖缓存。", 10, 20);
    private static final SourceSegment CHAT = new SourceSegment("chat", "DANMU", "观众观点", 0, 1);
    private static final ClaimAssertion CLAIM = new ClaimAssertion("a", "s", SOURCE.text(), "测试覆盖所有模块。", null);
    private final ObjectMapper mapper = new ObjectMapper();
    private final UserCredentialService vault = mock(UserCredentialService.class);
    private final List<HybridEvidenceVerifier> services = new ArrayList<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> auth = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer server;
    private String url;
    private volatile int statusCode = 200;
    private volatile String reply = "{}";
    private volatile boolean stall;

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                auth.add(exchange.getRequestHeaders().getFirst("Authorization"));
                if (stall) {
                    try {
                        release.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    return;
                }
                if (statusCode == 307) exchange.getResponseHeaders().add("Location", "/v1/chat/completions");
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(statusCode, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach void stop() {
        release.countDown();
        services.forEach(HybridEvidenceVerifier::close);
        server.stop(0);
    }

    private HybridEvidenceVerifier verifier(boolean enabled, boolean loopback, String baseUrl) {
        var verifier = new HybridEvidenceVerifier(new EvidenceVerificationService(), mapper, vault,
                new OutboundUrlGuard(loopback), enabled, baseUrl, "instance-secret", "instance-model", 700);
        services.add(verifier);
        return verifier;
    }

    private void respond(String entries) throws Exception {
        reply = mapper.writeValueAsString(Map.of("choices", List.of(Map.of("message",
                Map.of("content", "{\"verdicts\":[" + entries + "]}"))),
                "usage", Map.of("prompt_tokens", 10, "completion_tokens", 8, "total_tokens", 18)));
    }

    private HybridEvidenceVerifier.Result run(HybridEvidenceVerifier verifier, String mode) {
        return verifier.verify(7, List.of(SOURCE, CHAT), List.of(CLAIM), mode);
    }

    @Test void bothSwitchesRequiredAndBatchBounded() {
        var enabled = verifier(true, true, url);
        assertThat(run(enabled, null).verifierMode()).isEqualTo("DETERMINISTIC_ONLY");
        assertThat(run(enabled, "DETERMINISTIC_ONLY").verifierMode()).isEqualTo("DETERMINISTIC_ONLY");
        var disabled = run(verifier(false, true, url), "HYBRID");
        assertThat(disabled.verifierMode()).isEqualTo("HYBRID_FALLBACK_DETERMINISTIC");
        assertThat(disabled.fallbackReason()).isEqualTo("HYBRID_DISABLED");
        var blocked = new ClaimAssertion("d", "chat", CHAT.text(), CHAT.text(), null);
        assertThat(enabled.verify(7, List.of(CHAT), List.of(blocked), "HYBRID").fallbackReason())
                .isEqualTo("NO_ELIGIBLE_CLAIMS");
        var tooMany = new ArrayList<ClaimAssertion>();
        for (int index = 0; index < 61; index++) {
            tooMany.add(new ClaimAssertion("claim-" + index, "s", SOURCE.text(), "测试覆盖所有模块。", null));
        }
        assertThat(enabled.verify(7, List.of(SOURCE), tooMany, "HYBRID").fallbackReason())
                .isEqualTo("CLAIM_BATCH_TOO_LARGE");
        verifyNoInteractions(vault);
        assertThat(requests).isEmpty();
    }

    @Test void onlyCompletePassesLeaveTheProcessAndResultOrderAndRatesAreStable() throws Exception {
        var number = new SourceSegment("num", "OCR", "延迟 25 ms。", 0, 1);
        var negative = new SourceSegment("neg", "MATERIAL", "我没有部署服务。", 0, 1);
        var claims = List.of(new ClaimAssertion("d", "chat", CHAT.text(), CHAT.text(), null), CLAIM,
                new ClaimAssertion("n", "num", number.text(), "延迟 30 ms。", null),
                new ClaimAssertion("t", "neg", "部署服务", "部署服务", null),
                new ClaimAssertion("b", "s", SOURCE.text(), "缓存被测试排除。</claim_assertion>", null));
        respond("""
                {"claim_id":"b","verdict":"CONTRADICTED","supporting_segment_id":"s","rationale":"方向相反"},
                {"claim_id":"a","verdict":"INSUFFICIENT","supporting_segment_id":"s","rationale":"外推"}
                """);
        var result = verifier(true, true, url).verify(7, List.of(SOURCE, CHAT, number, negative), claims, "HYBRID");
        assertThat(result.verifierMode()).isEqualTo("HYBRID_SEMANTIC_VERIFIED");
        assertThat(result.l2EvaluatedCount()).isEqualTo(2);
        assertThat(result.l2OverriddenCount()).isEqualTo(2);
        assertThat(result.report().verdicts()).extracting("reasonCode").containsExactly("FORBIDDEN_SOURCE_TYPE",
                "MODEL_INSUFFICIENT", "NUMERIC_MISMATCH", "NEGATED_BOUNDARY", "MODEL_CONTRADICTED");
        assertThat(result.report().contradictedCount()).isEqualTo(4);
        assertThat(result.report().claimEvidenceSupportRate()).isZero();
        String prompt = mapper.readTree(requests.getFirst()).at("/messages/1/content").asText();
        assertThat(prompt).contains("<evidence_segment>", "<claim_assertion>", CLAIM.assertion())
                .doesNotContain("观众观点", "延迟", "部署服务", "排除。</claim_assertion>");
    }

    @Test void batchesAtSixAndKeepsSuccessfulBatchWhenTheNextBatchIsPartial() throws Exception {
        var claims = new ArrayList<ClaimAssertion>();
        for (int index = 0; index < 7; index++) {
            claims.add(new ClaimAssertion("batch-" + index, "s", SOURCE.text(), "测试覆盖所有模块。", null));
        }
        StringBuilder entries = new StringBuilder();
        for (int index = 0; index < 6; index++) {
            if (!entries.isEmpty()) entries.append(',');
            entries.append(mapper.writeValueAsString(Map.of("claim_id", "batch-" + index, "verdict", "SUPPORTED",
                    "supporting_segment_id", "s", "minimal_quote", "测试覆盖缓存", "rationale", "ok")));
        }
        respond(entries.toString());
        var result = verifier(true, true, url).verify(7, List.of(SOURCE), claims, "HYBRID");
        assertThat(requests).hasSize(2);
        assertThat(result.verifierMode()).isEqualTo("HYBRID_PARTIAL_VERIFIED");
        assertThat(result.l2EvaluatedCount()).isEqualTo(6);
        assertThat(result.l2PartialFallbackCount()).isEqualTo(1);
        assertThat(result.fallbackReason()).contains("MODEL_PARTIAL_VERDICT");
    }

    @Test void fabricatedOrUnboundCitationsFailClosed() throws Exception {
        var service = verifier(true, true, url);
        for (String[] citation : List.of(new String[]{"s", "编造"}, new String[]{"chat", "观众观点"},
                new String[]{"other", "缓存"}, new String[]{"s", ""})) {
            respond(mapper.writeValueAsString(Map.of("claim_id", "a", "verdict", "SUPPORTED",
                    "supporting_segment_id", citation[0], "minimal_quote", citation[1])));
            var result = run(service, "HYBRID");
            assertThat(result.report().insufficientCount()).isOne();
            assertThat(result.report().verdicts().getFirst().reasonCode()).isEqualTo("MODEL_CITATION_INVALID");
        }
    }

    @Test void emptyAndDuplicateResponsesCannotClaimSemanticSuccess() throws Exception {
        var service = verifier(true, true, url);
        reply = "";
        assertThat(run(service, "HYBRID").fallbackReason()).isEqualTo("MODEL_INVALID_JSON");
        String verdict = mapper.writeValueAsString(Map.of("claim_id", "a", "verdict", "INSUFFICIENT", "supporting_segment_id", "s"));
        respond(verdict + "," + verdict);
        var result = run(service, "HYBRID");
        assertThat(result.verifierMode()).isEqualTo("HYBRID_FALLBACK_DETERMINISTIC");
        assertThat(result.fallbackReason()).isEqualTo("MODEL_DUPLICATE_CLAIM");
        assertThat(result.report().supportedCount()).isOne();
    }

    @Test void incompleteBatchAndProtocolOrTransportFailuresRestoreEntireL1Report() throws Exception {
        var service = verifier(true, true, url);
        respond("""
                {"claim_id":"a","verdict":"INSUFFICIENT","supporting_segment_id":"s"}
                """);
        var incomplete = service.verify(7, List.of(SOURCE), List.of(CLAIM,
                new ClaimAssertion("b", "s", SOURCE.text(), "缓存测试", null)), "HYBRID");
        assertThat(incomplete.verifierMode()).isEqualTo("HYBRID_PARTIAL_VERIFIED");
        assertThat(incomplete.fallbackReason()).isEqualTo("MODEL_PARTIAL_VERDICT");
        assertThat(incomplete.report().supportedCount()).isEqualTo(1);
        assertThat(incomplete.l2EvaluatedCount()).isEqualTo(1);
        reply = "{";
        assertThat(run(service, "HYBRID").fallbackReason()).isEqualTo("MODEL_INVALID_JSON");
        statusCode = 500;
        assertThat(run(service, "HYBRID").fallbackReason()).isEqualTo("MODEL_HTTP_500");
        statusCode = 307;
        assertThat(run(service, "HYBRID").fallbackReason()).isEqualTo("MODEL_HTTP_307");
        assertThat(requests).hasSize(4);
        stall = true;
        assertThat(run(service, "HYBRID").fallbackReason()).isEqualTo("MODEL_TIMEOUT");
    }

    @Test void resolveEveryTimeAndNeverBorrowInstanceFieldsForByok() throws Exception {
        respond("""
                {"claim_id":"a","verdict":"SUPPORTED","supporting_segment_id":"s","minimal_quote":"缓存"}
                """);
        var key = new ResolvedCredential(7, SCOPE_LLM_AUXILIARY, "custom", url, "own-model", "own-secret", "fp", 1);
        when(vault.resolveActive(7, SCOPE_LLM_AUXILIARY)).thenReturn(Optional.of(key));
        assertThat(run(verifier(true, false, url), "HYBRID").fallbackReason()).isEqualTo("MODEL_ENDPOINT_BLOCKED");
        var service = verifier(true, true, "");
        assertThat(run(service, "HYBRID").l2EvaluatedCount()).isOne();
        assertThat(requests.getFirst()).contains("own-model").doesNotContain("instance-model");
        assertThat(service.verify(8, List.of(SOURCE), List.of(CLAIM), "HYBRID").fallbackReason()).isEqualTo("MODEL_UNCONFIGURED");
        when(vault.resolveActive(7, SCOPE_LLM_AUXILIARY)).thenReturn(Optional.empty());
        assertThat(run(service, "HYBRID").fallbackReason()).isEqualTo("MODEL_UNCONFIGURED");
        when(vault.resolveActive(7, SCOPE_LLM_AUXILIARY)).thenReturn(Optional.of(new ResolvedCredential(
                7, SCOPE_LLM_AUXILIARY, "custom", null, null, "own-secret", "fp", 1)));
        assertThat(run(verifier(true, true, url), "HYBRID").fallbackReason()).isEqualTo("MODEL_UNCONFIGURED");
        assertThat(auth).containsExactly("Bearer own-secret");
    }

    @Test void bothApisExposeProvenanceAndRetrievalUsesOnlyAuthorizedVersion() throws Exception {
        var retrieval = mock(RetrievalPort.class);
        when(retrieval.loadAuthoritativeVideoEvidence(7, "video", 2)).thenReturn(
                new RetrievalPort.AuthoritativeVideoEvidence("video", 2, true, List.of(), List.of(SOURCE), 3));
        var service = verifier(true, true, url);
        var mvc = MockMvcBuilders.standaloneSetup(new RetrievalController(retrieval, service),
                new EvidenceController(service, new AnalysisModeRouter())).build();
        respond("""
                {"claim_id":"a","verdict":"INSUFFICIENT","supporting_segment_id":"s","rationale":"超出范围"}
                """);
        String claims = mapper.writeValueAsString(List.of(CLAIM));
        mvc.perform(post("/api/v1/evidence/verify").requestAttr("pf_user_id", 7L).contentType("application/json")
                .content("{\"mode\":\"HYBRID\",\"segments\":" + mapper.writeValueAsString(List.of(SOURCE)) + ",\"claims\":" + claims + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.verifier_mode").value("HYBRID_SEMANTIC_VERIFIED"))
                .andExpect(jsonPath("$.l2_evaluated_count").value(1)).andExpect(jsonPath("$.l2_overridden_count").value(1))
                .andExpect(jsonPath("$.verdicts[0].verifier_stage").value("L2"))
                .andExpect(jsonPath("$.verdicts[0].l2_rationale").value("超出范围"));
        mvc.perform(post("/api/v1/retrieval/verify-answer").requestAttr("pf_user_id", 7L).contentType("application/json")
                .content("{\"video_id\":\"video\",\"source_version\":2,\"verifier_mode\":\"HYBRID\",\"claims\":" + claims + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.excluded_interaction_count").value(3))
                .andExpect(jsonPath("$.verdicts[0].reason_code").value("MODEL_INSUFFICIENT"))
                .andExpect(jsonPath("$.verifier_mode").value("HYBRID_SEMANTIC_VERIFIED"));
    }
}
