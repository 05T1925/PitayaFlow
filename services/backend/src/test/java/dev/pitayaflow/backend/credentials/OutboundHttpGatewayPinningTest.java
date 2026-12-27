package dev.pitayaflow.backend.credentials;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class OutboundHttpGatewayPinningTest {

    @Test
    void pinsResolvedAddressOnceForStringAndInputStreamAndNeverFollowsRedirects() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", exchange -> {
            byte[] body = "{\"pinned\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().set("Location", "http://169.254.169.254/latest/meta-data/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            AtomicInteger resolveCalls = new AtomicInteger();
            OutboundUrlGuard guard = new OutboundUrlGuard(true, host -> {
                resolveCalls.incrementAndGet();
                return new InetAddress[] { InetAddress.getByAddress(host, new byte[] { 127, 0, 0, 1 }) };
            });
            OutboundHttpGateway gateway = new OutboundHttpGateway(guard);
            try {
                HttpRequest okReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/ok?v=1"))
                        .GET().build();
                HttpResponse<String> strRes = gateway.send(
                        okReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), Duration.ofSeconds(5));
                assertEquals(200, strRes.statusCode());
                assertEquals("{\"pinned\":true}", strRes.body());
                assertEquals(1, resolveCalls.get(), "String request must resolve DNS exactly once");

                HttpResponse<InputStream> streamRes = gateway.sendAsync(
                        okReq, HttpResponse.BodyHandlers.ofInputStream(), Duration.ofSeconds(5)).join();
                assertEquals(200, streamRes.statusCode());
                try (InputStream in = streamRes.body()) {
                    assertEquals("{\"pinned\":true}", new String(in.readAllBytes(), StandardCharsets.UTF_8));
                }
                assertEquals(2, resolveCalls.get(), "InputStream request must resolve DNS exactly once");

                HttpRequest redirReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/redirect"))
                        .GET().build();
                HttpResponse<String> redirRes = gateway.send(
                        redirReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), Duration.ofSeconds(5));
                assertEquals(302, redirRes.statusCode(), "Gateway must never auto-follow redirects");
                assertTrue(redirRes.headers().firstValue("location").orElse("").contains("169.254.169.254"));
            } finally {
                gateway.close();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsPrivateReboundAddressBeforeAnySocketOpen() {
        OutboundUrlGuard guard = new OutboundUrlGuard(false, host -> new InetAddress[] {
                InetAddress.getByAddress(host, new byte[] { 10, 0, 0, 42 })
        });
        OutboundHttpGateway gateway = new OutboundHttpGateway(guard);
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://rebind.example.com/v1/chat")).GET().build();
            assertThrows(IllegalArgumentException.class,
                    () -> gateway.send(req, HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(2)));
        } finally {
            gateway.close();
        }
    }

    @Test
    void streamsLargeUploadTranslatesTimeoutToHttpTimeoutAndFallsBackAcrossAddresses(@TempDir Path tempDir) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger receivedBytes = new AtomicInteger();
        server.createContext("/upload", exchange -> {
            byte[] all = exchange.getRequestBody().readAllBytes();
            receivedBytes.set(all.length);
            byte[] ok = ("size=" + all.length).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        server.createContext("/slow", exchange -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] ok = "late".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            Path payloadFile = tempDir.resolve("sample.bin");
            byte[] payload = new byte[128 * 1024];
            for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i % 251);
            Files.write(payloadFile, payload);

            OutboundUrlGuard guard = new OutboundUrlGuard(true, host -> new InetAddress[] {
                    InetAddress.getByAddress(host, new byte[] { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 }),
                    InetAddress.getByAddress(host, new byte[] { 127, 0, 0, 1 })
            });
            OutboundHttpGateway gateway = new OutboundHttpGateway(guard);
            try {
                HttpRequest uploadReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/upload"))
                        .header("Content-Type", "application/octet-stream")
                        .POST(HttpRequest.BodyPublishers.ofFile(payloadFile))
                        .build();
                HttpResponse<String> res = gateway.send(
                        uploadReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), Duration.ofSeconds(5));
                assertEquals(200, res.statusCode());
                assertEquals("size=" + payload.length, res.body());
                assertEquals(payload.length, receivedBytes.get());

                HttpRequest slowReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/slow"))
                        .GET().build();
                assertThrows(HttpTimeoutException.class, () -> gateway.send(
                        slowReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), Duration.ofMillis(120)));

                ExecutionException asyncErr = assertThrows(ExecutionException.class, () -> gateway.sendAsync(
                        slowReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), Duration.ofMillis(120)).get());
                assertTrue(asyncErr.getCause() instanceof HttpTimeoutException,
                        "Expected HttpTimeoutException directly on sendAsync, got: " + asyncErr.getCause());
            } finally {
                gateway.close();
            }
        } finally {
            server.stop(0);
        }
    }
}
