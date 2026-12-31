package dev.pitayaflow.backend.credentials;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReplayableFileBodyTest {
    @TempDir Path dir;

    private Path payload() throws IOException {
        byte[] data = new byte[385_273];
        new Random(19).nextBytes(data);
        return Files.write(dir.resolve("payload.bin"), data);
    }

    @Test void boundedUploadHonorsCancellationExpiryAndSizeChanges() throws Exception {
        Path path = payload();
        byte[] bytes = Files.readAllBytes(path);
        var body = new ReplayableFileBody(path);
        assertEquals(bytes.length, body.contentLength());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        var sink = new ByteArrayOutputStream();
        assertThrows(HttpTimeoutException.class, () -> body.writeTo(sink, System.nanoTime() - 1, () -> false));
        assertEquals(0, sink.size());
        assertThrows(InterruptedException.class, () -> body.writeTo(sink, deadline, () -> sink.size() > 0));
        assertTrue(sink.size() > 0 && sink.size() <= 128 * 1024);
        assertArrayEquals(Arrays.copyOf(bytes, sink.size()), sink.toByteArray());
        sink.reset();
        body.writeTo(sink, deadline, () -> false);
        assertArrayEquals(bytes, sink.toByteArray());
        sink.reset();
        Files.write(path, Arrays.copyOf(bytes, bytes.length - 1));
        assertThrows(IOException.class, () -> body.writeTo(sink, deadline, () -> false));
        Files.write(path, Arrays.copyOf(bytes, bytes.length + 1));
        assertThrows(IOException.class, () -> body.writeTo(sink, deadline, () -> false));
        assertEquals(0, sink.size());
        Files.delete(path);
    }

    @Test void pinnedSyncAndAsyncAttemptsReplayExactBytesAndLength() throws Exception {
        Path path = payload();
        byte[] bytes = Files.readAllBytes(path);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger accepted = new AtomicInteger();
        server.createContext("/fixture", exchange -> {
            try (exchange) {
                boolean valid = String.valueOf(bytes.length).equals(exchange.getRequestHeaders().getFirst("Content-Length"))
                        && Arrays.equals(bytes, exchange.getRequestBody().readAllBytes());
                if (valid) accepted.incrementAndGet();
                exchange.sendResponseHeaders(valid ? 200 : 400, -1);
            }
        });
        server.start();
        var gateway = new OutboundHttpGateway(new OutboundUrlGuard(true));
        try {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/fixture");
            var request = HttpRequest.newBuilder(uri).POST(OutboundHttpGateway.fileBody(path)).build();
            Duration timeout = Duration.ofSeconds(5);
            assertEquals(200, gateway.send(request, HttpResponse.BodyHandlers.discarding(), timeout).statusCode());
            assertEquals(200, gateway.sendAsync(request, HttpResponse.BodyHandlers.discarding(), timeout)
                    .get(5, TimeUnit.SECONDS).statusCode());
            assertEquals(2, accepted.get());
        } finally {
            gateway.close();
            server.stop(0);
        }
    }

    @Test void cancelledWhileWaitingForHeadersClosesTheLateStream() throws Exception {
        Path path = payload();
        var uploaded = new CountDownLatch(1);
        var allowHeaders = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/late", exchange -> {
            try (exchange) {
                exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
                uploaded.countDown();
                if (!allowHeaders.await(8, TimeUnit.SECONDS)) return;
                exchange.sendResponseHeaders(200, 1);
                exchange.getResponseBody().write(42);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        var gateway = new OutboundHttpGateway(new OutboundUrlGuard(true));
        try {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/late");
            var request = HttpRequest.newBuilder(uri).POST(OutboundHttpGateway.fileBody(path)).build();
            HttpResponse.BodyHandler<InputStream> handler = info -> HttpResponse.BodySubscribers.mapping(
                    HttpResponse.BodySubscribers.ofInputStream(), input -> new FilterInputStream(input) {
                        @Override public void close() throws IOException {
                            super.close();
                            closed.countDown();
                        }
                    });
            var future = gateway.sendAsync(request, handler, Duration.ofSeconds(10));
            assertTrue(uploaded.await(5, TimeUnit.SECONDS));
            OutboundHttpGateway.abandonStream(future);
            assertTrue(future.isCancelled());
            allowHeaders.countDown();
            assertTrue(closed.await(5, TimeUnit.SECONDS), "the sender must release the orphaned response");
        } finally {
            allowHeaders.countDown();
            gateway.close();
            server.stop(0);
        }
    }
}
