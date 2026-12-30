package dev.pitayaflow.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.agent.DirectFeedExecutionGateway;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.credentials.UserCredentialService;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DirectFeedExecutionGatewayTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private HttpServer server;
    private String url;
    private final AtomicReference<String> lastRequestBody = new AtomicReference<>("");
    private final AtomicReference<String> nextResponseContent = new AtomicReference<>(
            "```json\n{\"source_id\":\"s1\",\"questions\":[{\"id\":\"q1\",\"question_refs\":[{\"segment_id\":\"seg1\"}],\"answer_refs\":[]}],\"unassigned_refs\":[]}\n```");
    private volatile long responseDelayMs = 0L;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                lastRequestBody.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                if (responseDelayMs > 0) {
                    try { Thread.sleep(responseDelayMs); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
                byte[] body = MAPPER.writeValueAsBytes(Map.of("model", "mock-model",
                        "choices", List.of(Map.of("message", Map.of("content", nextResponseContent.get()))),
                        "usage", Map.of("prompt_tokens", 3, "completion_tokens", 4, "total_tokens", 7)));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void directFeedUsesGuardSendsMaxTokensAndValidatesReviewContract() throws Exception {
        var outbound = OutboundHttpGateway.withClient(new OutboundUrlGuard(true), OutboundHttpGateway.newClient(java.time.Duration.ofSeconds(2)));
        var ledger = mock(DurableCallLedgerService.class);
        when(ledger.prepareCall(anyLong(), anyString(), isNull(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyString()))
                .thenReturn("call-1");
        when(ledger.markDispatching(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        var gateway = new DirectFeedExecutionGateway(MAPPER, outbound, new OutboundUrlGuard(true), ledger, true, 2_000);
        var result = gateway.execute(new DirectFeedExecutionGateway.Request(1, "interview-review", "system", "evidence",
                url, "fixture-key", "fixture-model"));
        assertThat(result.content()).contains("\"questions\"");
        assertThat(result.totalTokens()).isEqualTo(7L);
        assertThat(result.usageStatus()).isEqualTo("REPORTED");
        assertThat(result.totalMs()).isGreaterThanOrEqualTo(0);
        JsonNode sent = MAPPER.readTree(lastRequestBody.get());
        assertThat(sent.path("max_tokens").asInt()).isEqualTo(4096);
        verify(ledger).stageResult(eq("call-1"), anyString(), eq(1L), eq("REPORTED"), eq(3L), eq(4L), eq(7L),
                eq("mock-model"), anyInt(), anyInt());
        verify(ledger).commitCall(eq("call-1"), anyString(), eq(1L), eq(1L));
    }

    @Test
    void directFeedValidatesVideoQaContractAndSupportsByokPrimaryFallback() throws Exception {
        nextResponseContent.set("{\"status\":\"ANSWERED\",\"sentences\":[{\"text\":\"幂等去重\",\"cites\":[{\"unit_id\":\"u1\"}]}]}");
        var outbound = OutboundHttpGateway.withClient(new OutboundUrlGuard(true), OutboundHttpGateway.newClient(java.time.Duration.ofSeconds(2)));
        var ledger = mock(DurableCallLedgerService.class);
        when(ledger.prepareCall(anyLong(), anyString(), isNull(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyString()))
                .thenReturn("call-qa");
        when(ledger.markDispatching(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        var creds = mock(UserCredentialService.class);
        when(creds.resolveActive(7L, UserCredentialService.SCOPE_LLM_PRIMARY)).thenReturn(Optional.of(
                new UserCredentialService.ResolvedCredential(7L, UserCredentialService.SCOPE_LLM_PRIMARY,
                        "custom-test", url, "byok-model", "byok-secret", "fp", 1)));
        var gateway = new DirectFeedExecutionGateway(MAPPER, outbound, new OutboundUrlGuard(true), ledger, creds, true, 2_000);
        var result = gateway.execute(new DirectFeedExecutionGateway.Request(7L, "video-qa", "system", "evidence",
                "", "", ""));
        assertThat(result.content()).contains("\"ANSWERED\"");
        JsonNode sent = MAPPER.readTree(lastRequestBody.get());
        assertThat(sent.path("max_tokens").asInt()).isEqualTo(1200);
        assertThat(sent.path("model").asText()).isEqualTo("byok-model");
    }

    @Test
    void malformedContractAndTimeoutSettleLedgerOnceWithoutDoubleMarkUnknown() {
        var outbound = OutboundHttpGateway.withClient(new OutboundUrlGuard(true), OutboundHttpGateway.newClient(java.time.Duration.ofSeconds(2)));
        var ledger = mock(DurableCallLedgerService.class);
        when(ledger.prepareCall(anyLong(), anyString(), isNull(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyString()))
                .thenReturn("call-bad");
        when(ledger.markDispatching(anyString(), anyString(), anyLong(), any())).thenReturn(true);

        nextResponseContent.set("{\"ok\":true}");
        var gateway = new DirectFeedExecutionGateway(MAPPER, outbound, new OutboundUrlGuard(true), ledger, true, 2_000);
        var bad = assertThrows(IllegalStateException.class, () -> gateway.execute(
                new DirectFeedExecutionGateway.Request(1, "interview-review", "system", "evidence", url, "key", "model")));
        assertThat(bad.getMessage()).isEqualTo("MODEL_CONTRACT_INVALID");

        reset(ledger);
        when(ledger.prepareCall(anyLong(), anyString(), isNull(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyString()))
                .thenReturn("call-to");
        when(ledger.markDispatching(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        responseDelayMs = 400L;
        var fastTimeoutGateway = new DirectFeedExecutionGateway(MAPPER, outbound, new OutboundUrlGuard(true), ledger, true, 120);
        assertThrows(TimeoutException.class, () -> fastTimeoutGateway.execute(
                new DirectFeedExecutionGateway.Request(1, "interview-review", "system", "evidence", url, "key", "model")));
        verify(ledger, times(1)).markUnknown(eq("call-to"), anyString(), eq(1L), eq("DIRECT_FEED_TIMEOUT"));
        verify(ledger, never()).markUnknown(eq("call-to"), anyString(), eq(1L), eq("DIRECT_FEED_ERROR"));
    }

    @Test
    void disabledByDefaultFailsClosed() {
        var outbound = OutboundHttpGateway.withClient(new OutboundUrlGuard(true), OutboundHttpGateway.newClient(java.time.Duration.ofSeconds(2)));
        var gateway = new DirectFeedExecutionGateway(MAPPER, outbound, new OutboundUrlGuard(true),
                mock(DurableCallLedgerService.class), false, 2_000);
        assertThrows(IllegalStateException.class, () -> gateway.execute(
                new DirectFeedExecutionGateway.Request(1, "video-qa", "system", "evidence", url, "key", "model")));
    }
}
