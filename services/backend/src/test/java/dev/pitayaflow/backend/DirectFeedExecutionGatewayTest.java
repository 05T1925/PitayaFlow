package dev.pitayaflow.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.agent.DirectFeedExecutionGateway;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DirectFeedExecutionGatewayTest {
    private HttpServer server;
    private String url;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] body = new ObjectMapper().writeValueAsBytes(Map.of("model", "mock-model",
                        "choices", List.of(Map.of("message", Map.of("content", "```json\n{\"ok\":true}\n```"))),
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
    void directFeedUsesGuardAndParsesFenceAndUsage() throws Exception {
        var outbound = new OutboundHttpGateway(new OutboundUrlGuard(true), OutboundHttpGateway.newClient(java.time.Duration.ofSeconds(2)));
        var ledger = mock(DurableCallLedgerService.class);
        when(ledger.prepareCall(anyLong(), anyString(), isNull(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyString()))
                .thenReturn("call-1");
        when(ledger.markDispatching(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        var gateway = new DirectFeedExecutionGateway(new ObjectMapper(), outbound, new OutboundUrlGuard(true), ledger, true, 2_000);
        var result = gateway.execute(new DirectFeedExecutionGateway.Request(1, "interview-review", "system", "evidence",
                url, "fixture-key", "fixture-model"));
        assertThat(result.content()).isEqualTo("{\"ok\":true}");
        assertThat(result.totalTokens()).isEqualTo(7L);
        assertThat(result.usageStatus()).isEqualTo("REPORTED");
        assertThat(result.totalMs()).isGreaterThanOrEqualTo(0);
        verify(ledger).stageResult(eq("call-1"), anyString(), eq(1L), eq("REPORTED"), eq(3L), eq(4L), eq(7L),
                eq("mock-model"), anyInt(), anyInt());
        verify(ledger).commitCall(eq("call-1"), anyString(), eq(1L), eq(1L));
    }

    @Test
    void disabledByDefaultFailsClosed() {
        var outbound = new OutboundHttpGateway(new OutboundUrlGuard(true), OutboundHttpGateway.newClient(java.time.Duration.ofSeconds(2)));
        var gateway = new DirectFeedExecutionGateway(new ObjectMapper(), outbound, new OutboundUrlGuard(true),
                mock(DurableCallLedgerService.class), false, 2_000);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> gateway.execute(
                new DirectFeedExecutionGateway.Request(1, "video-qa", "system", "evidence", url, "key", "model")));
    }
}
