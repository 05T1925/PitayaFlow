package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class S32AsrTransferTest {
    @Test void transientRetryReopensTheWholeFileAndCountsBothCalls(@TempDir Path dir) throws Exception {
        byte[] payload = new byte[300_009];
        new Random(32).nextBytes(payload);
        Path file = Files.write(dir.resolve("fixture.wav"), payload);
        byte[] receipt = """
                {"metadata":{"duration":1.5,"request_id":"fixture-32"},
                 "results":{"utterances":[{"start":0.25,"end":1.25,"transcript":"fixture"}]}}
                """.getBytes(StandardCharsets.UTF_8);
        AtomicInteger calls = new AtomicInteger();
        var fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/v1/listen", exchange -> {
            try (exchange) {
                int call = calls.incrementAndGet();
                if (!"audio/wav".equals(exchange.getRequestHeaders().getFirst("Content-Type"))
                        || !Arrays.equals(payload, exchange.getRequestBody().readAllBytes())) {
                    exchange.sendResponseHeaders(400, -1);
                } else if (call == 1) {
                    exchange.sendResponseHeaders(429, -1);
                } else {
                    exchange.sendResponseHeaders(200, receipt.length);
                    exchange.getResponseBody().write(receipt);
                }
            }
        });
        fixture.start();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(OutboundUrlGuard.class, () -> new OutboundUrlGuard(true));
            context.register(OutboundHttpGateway.class);
            context.refresh();
            String endpoint = "http://127.0.0.1:" + fixture.getAddress().getPort() + "/v1/listen";
            var asr = new DeepgramAsr(new ObjectMapper(), endpoint, "fixture", "nova-3",
                    true, "multi", "zh,en", false, context.getBean(OutboundHttpGateway.class));
            var result = asr.transcribe(file, Duration.ofSeconds(6), () -> false, 1_500, true);
            assertEquals(2, calls.get());
            assertEquals(2, result.httpAttempts());
            assertEquals(1_500L, result.providerDurationMs());
            assertEquals("fixture-32", result.providerRequestId());
            assertEquals(1, result.segments().size());
            Files.delete(file);
        } finally {
            fixture.stop(0);
        }
    }

    @Test void lostClaimAfterFutureCompletionClosesUnclaimedBody(@TempDir Path dir) throws Exception {
        var gateway = mock(OutboundHttpGateway.class);
        HttpResponse<InputStream> response = mock();
        var stream = mock(InputStream.class);
        when(response.body()).thenReturn(stream);
        when(gateway.<InputStream>sendAsync(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        var asr = new DeepgramAsr(new ObjectMapper(), "http://127.0.0.1:1/v1/listen", "fixture", "nova-3",
                true, "multi", "zh,en", false, gateway);
        var checks = new AtomicInteger();
        Path file = Files.write(dir.resolve("fixture.wav"), new byte[]{1, 2, 3});
        var failure = assertThrows(DeepgramAsr.Failure.class, () -> asr.transcribe(file, Duration.ofSeconds(5),
                () -> checks.incrementAndGet() > 1, 1_500L, true));
        assertEquals("ASR_CANCELLED", failure.code);
        assertEquals(1, failure.httpAttempts());
        verify(stream).close();
    }
}
