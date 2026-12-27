package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import jakarta.servlet.FilterChain;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

final class S9HardeningTest {

    @Test
    void clientIpResolverEnforcesTrustedProxyCidrAndRejectsPublicSpoofing() {
        ClientIpResolver resolver = new ClientIpResolver(true, 1, "127.0.0.1/32,10.0.0.0/8,::1/128");

        MockHttpServletRequest fromTrustedProxy = new MockHttpServletRequest();
        fromTrustedProxy.setRemoteAddr("10.12.34.56");
        fromTrustedProxy.addHeader("X-Forwarded-For", "198.51.100.42");
        assertEquals("198.51.100.42", resolver.resolve(fromTrustedProxy));

        MockHttpServletRequest fromUntrustedPublic = new MockHttpServletRequest();
        fromUntrustedPublic.setRemoteAddr("203.0.113.77");
        fromUntrustedPublic.addHeader("X-Forwarded-For", "198.51.100.42");
        fromUntrustedPublic.addHeader("X-Real-IP", "198.51.100.99");
        assertEquals("203.0.113.77", resolver.resolve(fromUntrustedPublic),
                "Untrusted direct client must not spoof X-Forwarded-For or X-Real-IP");

        MockHttpServletRequest fromIpv6Loopback = new MockHttpServletRequest();
        fromIpv6Loopback.setRemoteAddr("0:0:0:0:0:0:0:1");
        fromIpv6Loopback.addHeader("X-Forwarded-For", "203.0.113.5");
        assertEquals("203.0.113.5", resolver.resolve(fromIpv6Loopback));
    }

    @Test
    void danmuRoomBroadcasterNeverLeaksGlobalOrIpSlotsUnderConcurrentChurn() {
        ExecutorService workersPool = Executors.newFixedThreadPool(8);
        ExecutorService fanoutPool = Executors.newVirtualThreadPerTaskExecutor();
        DanmuRoomBroadcaster broadcaster = new DanmuRoomBroadcaster(
                64, 128, 60_000L, 10, 100, 64, 16, timeout -> new SseEmitter(timeout) {
                    private volatile Runnable completion;
                    @Override
                    public void onCompletion(Runnable callback) {
                        this.completion = callback;
                        super.onCompletion(callback);
                    }
                    @Override
                    public synchronized void complete() {
                        super.complete();
                        Runnable cb = this.completion;
                        if (cb != null) {
                            this.completion = null;
                            cb.run();
                        }
                    }
                }, fanoutPool);
        try {
            List<CompletableFuture<Void>> workers = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final int workerId = t;
                workers.add(CompletableFuture.runAsync(() -> {
                    for (int i = 0; i < 40; i++) {
                        String videoId = "vid-churn-" + (i % 3);
                        String ip = "198.51.100." + (workerId + 1);
                        SseEmitter emitter = broadcaster.subscribe(videoId, null, ip);
                        broadcaster.publish(videoId, java.util.Map.of("id", i, "text", "hi"));
                        broadcaster.flushAll();
                        emitter.complete();
                    }
                }, workersPool));
            }
            CompletableFuture.allOf(workers.toArray(new CompletableFuture[0])).join();
            // Zero leak must hold strictly BEFORE shutdown()!
            assertEquals(0, broadcaster.totalSubscriberCount());
            assertEquals(0, broadcaster.activeRoomCount());
            for (int t = 0; t < 8; t++) {
                assertEquals(0, broadcaster.anonymousIpConnectionCount("198.51.100." + (t + 1)));
            }
        } finally {
            broadcaster.shutdown();
            workersPool.shutdownNow();
            fanoutPool.shutdownNow();
        }
    }

    @Test
    void identityFilterAllowsHealthProbesAndAnonymousPublicVideoCover() throws Exception {
        IdentityService identity = mock(IdentityService.class);
        IdentityFilter filter = new IdentityFilter(identity, IdentityFilterEnvelopeTest.CODES, new ObjectMapper());

        for (String probe : List.of("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness")) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", probe);
            MockHttpServletResponse res = new MockHttpServletResponse();
            FilterChain chain = mock(FilterChain.class);
            filter.doFilter(req, res, chain);
            verify(chain).doFilter(req, res);
            assertEquals(200, res.getStatus(), probe);
        }

        MockHttpServletRequest coverReq = new MockHttpServletRequest("GET", "/api/v1/videos/vid-123/cover");
        coverReq.setQueryString("sourceVersion=1");
        MockHttpServletResponse coverRes = new MockHttpServletResponse();
        FilterChain coverChain = mock(FilterChain.class);
        filter.doFilter(coverReq, coverRes, coverChain);
        verify(coverChain).doFilter(coverReq, coverRes);
        assertNull(coverReq.getAttribute("pf_user_id"), "Anonymous public cover request passes without auth");
    }

    @Test
    void deepgramAsrThrottlesLeaseCancellationChecksOnLargeResponses() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        StringBuilder json = new StringBuilder("{\"results\":{\"utterances\":[");
        for (int i = 0; i < 400; i++) {
            if (i > 0) json.append(',');
            json.append("{\"start\":").append(i * 0.1).append(",\"end\":").append(i * 0.1 + 0.08)
                    .append(",\"transcript\":\"").append("segment-text-").append("x".repeat(120)).append("\",\"speaker\":0}");
        }
        json.append("]}}");
        byte[] body = json.toString().getBytes(StandardCharsets.UTF_8);
        server.createContext("/v1/listen", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        Path wav = Files.createTempFile("pf-asr-throttle-", ".wav");
        try {
            Files.write(wav, new byte[] { 'R', 'I', 'F', 'F', 0, 0, 0, 0 });
            int port = server.getAddress().getPort();
            DeepgramAsr asr = new DeepgramAsr(
                    new ObjectMapper(), "http://127.0.0.1:" + port + "/v1/listen", "test-key", "nova-3", true);
            AtomicInteger checks = new AtomicInteger();
            DeepgramAsr.Result result = asr.transcribe(wav, Duration.ofSeconds(5), () -> {
                checks.incrementAndGet();
                return false;
            }, 60_000L);
            assertEquals(400, result.segments().size());
            assertTrue(checks.get() <= 5, "Expected <= 5 throttled cancel checks, got " + checks.get());
        } finally {
            Files.deleteIfExists(wav);
            server.stop(0);
        }
    }
}
