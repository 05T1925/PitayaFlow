package dev.pitayaflow.backend.credentials;

import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Single outbound HTTP boundary. Every production request resolves DNS once through
 * {@link OutboundUrlGuard#validateAndResolve(URI)} and pins the TCP/TLS socket to the verified IP
 * address (preserving Host header, TLS SNI, and HTTPS hostname verification) to prevent DNS
 * rebinding TOCTOU attacks across all {@link HttpResponse.BodyHandler} types (String, InputStream,
 * byte[], etc.).
 */
@Component
public final class OutboundHttpGateway {
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final long MAX_RESPONSE_BYTES = 32L * 1024 * 1024;

    private final HttpClient client;
    private final OutboundUrlGuard guard;
    private final boolean ownsClient;
    private final ExecutorService pinnedExecutor;

    @Autowired
    public OutboundHttpGateway(OutboundUrlGuard guard) {
        this.guard = guard;
        this.client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MS)).build();
        this.ownsClient = true;
        this.pinnedExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    public OutboundHttpGateway(OutboundUrlGuard guard, HttpClient client) {
        this.guard = guard;
        this.client = client;
        this.ownsClient = false;
        this.pinnedExecutor = null;
    }

    public static HttpClient newClient(Duration connectTimeout) {
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(connectTimeout).build();
    }

    public URI validate(URI uri) {
        return guard.validate(uri);
    }

    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler, Duration timeout)
            throws IOException, InterruptedException {
        CheckedRequest checked = prepare(request, timeout);
        if (ownsClient) {
            return executePinned(checked.request(), handler, checked.endpoint(), timeout);
        }
        return client.send(checked.request(), handler);
    }

    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest request, HttpResponse.BodyHandler<T> handler, Duration timeout) {
        CheckedRequest checked = prepare(request, timeout);
        if (ownsClient) {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return executePinned(checked.request(), handler, checked.endpoint(), timeout);
                } catch (IOException error) {
                    throw new java.io.UncheckedIOException(error);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(interrupted);
                }
            }, pinnedExecutor);
        }
        return client.sendAsync(checked.request(), handler);
    }

    private record CheckedRequest(HttpRequest request, OutboundUrlGuard.ResolvedEndpoint endpoint) {}

    private CheckedRequest prepare(HttpRequest request, Duration timeout) {
        URI original = request.uri();
        URI destination = original;
        if (original.getRawQuery() != null) {
            try {
                destination = new URI(original.getScheme(), original.getRawAuthority(), original.getRawPath(), null, null);
            } catch (URISyntaxException error) {
                throw new IllegalArgumentException("invalid outbound URI", error);
            }
        }
        OutboundUrlGuard.ResolvedEndpoint endpoint = guard.validateAndResolve(destination);
        URI validated = endpoint == null ? guard.validate(destination) : endpoint.uri();
        URI uri = original.getRawQuery() == null
                ? validated
                : URI.create(validated.toString() + "?" + original.getRawQuery());
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .method(request.method(), request.bodyPublisher().orElse(HttpRequest.BodyPublishers.noBody()));
        request.headers().map().forEach((name, values) -> values.forEach(value -> builder.header(name, value)));
        if (timeout != null) builder.timeout(timeout);
        return new CheckedRequest(builder.build(), endpoint);
    }

    /** Executes an HTTP/HTTPS request strictly over the pre-validated IP address (zero second DNS lookup). */
    <T> HttpResponse<T> executePinned(
            HttpRequest request,
            HttpResponse.BodyHandler<T> handler,
            OutboundUrlGuard.ResolvedEndpoint endpoint,
            Duration timeout)
            throws IOException, InterruptedException {
        if (endpoint == null || endpoint.addresses().isEmpty()) {
            return client.send(request, handler);
        }
        InetAddress pinnedAddress = endpoint.addresses().getFirst();
        URI uri = request.uri();
        int readTimeoutMs = timeout == null ? 30_000 : (int) Math.min(Integer.MAX_VALUE, Math.max(100L, timeout.toMillis()));
        int connectTimeoutMs = Math.min(CONNECT_TIMEOUT_MS, readTimeoutMs);

        HttpURLConnection conn;
        if ("https".equalsIgnoreCase(uri.getScheme())) {
            HttpsURLConnection https = (HttpsURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
            https.setSSLSocketFactory(new PinnedSslSocketFactory(
                    (SSLSocketFactory) SSLSocketFactory.getDefault(), pinnedAddress, endpoint.host(), connectTimeoutMs));
            conn = https;
        } else {
            String ipHost = pinnedAddress.getHostAddress();
            String literalAuthority = ipHost.contains(":") ? "[" + ipHost + "]" : ipHost;
            if (uri.getPort() > 0) literalAuthority += ":" + uri.getPort();
            String pathAndQuery = (uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                    + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
            URI ipUri = URI.create(uri.getScheme() + "://" + literalAuthority + pathAndQuery);
            conn = (HttpURLConnection) ipUri.toURL().openConnection(Proxy.NO_PROXY);
            String hostHeader = uri.getPort() > 0 ? endpoint.host() + ":" + uri.getPort() : endpoint.host();
            conn.setRequestProperty("Host", hostHeader);
        }

        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(connectTimeoutMs);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestMethod(request.method());
        request.headers().map().forEach((name, values) -> {
            if (!"host".equalsIgnoreCase(name)) {
                for (String value : values) conn.addRequestProperty(name, value);
            }
        });

        try {
            byte[] bodyBytes = request.bodyPublisher().isPresent() ? drainBody(request.bodyPublisher().get()) : null;
            if (bodyBytes != null && bodyBytes.length > 0) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(bodyBytes.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(bodyBytes);
                }
            }

            int status = conn.getResponseCode();
            Map<String, List<String>> headerMap = new LinkedHashMap<>();
            conn.getHeaderFields().forEach((key, values) -> {
                if (key != null && values != null) {
                    headerMap.put(key.toLowerCase(Locale.ROOT), List.copyOf(values));
                }
            });
            HttpHeaders responseHeaders = HttpHeaders.of(headerMap, (k, v) -> true);
            SSLSession sslSession = conn instanceof HttpsURLConnection https ? safeSslSession(https) : null;
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();

            HttpResponse.ResponseInfo info = new HttpResponse.ResponseInfo() {
                @Override public int statusCode() { return status; }
                @Override public HttpHeaders headers() { return responseHeaders; }
                @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
            };
            HttpResponse.BodySubscriber<T> subscriber = handler.apply(info);
            PinnedStreamSubscription<T> subscription = new PinnedStreamSubscription<>(
                    stream, conn, subscriber, pinnedExecutor);
            subscriber.onSubscribe(subscription);
            if (stream == null) {
                subscription.finishEmpty();
            }

            T body;
            try {
                body = subscriber.getBody().toCompletableFuture().get(readTimeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeoutEx) {
                subscription.cancel();
                throw new IOException("outbound response timed out", timeoutEx);
            } catch (ExecutionException execEx) {
                subscription.cancel();
                Throwable cause = execEx.getCause();
                if (cause instanceof IOException ioEx) throw ioEx;
                throw new IOException("failed reading outbound response", cause);
            } catch (InterruptedException interrupted) {
                subscription.cancel();
                throw interrupted;
            }
            return new PinnedHttpResponse<>(status, request, responseHeaders, body, uri, Optional.ofNullable(sslSession));
        } catch (IOException | InterruptedException | RuntimeException ex) {
            conn.disconnect();
            throw ex;
        }
    }

    private static SSLSession safeSslSession(HttpsURLConnection https) {
        try { return https.getSSLSession().orElse(null); } catch (Exception ignored) { return null; }
    }

    private static byte[] drainBody(HttpRequest.BodyPublisher publisher) throws IOException, InterruptedException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CountDownLatch latch = new CountDownLatch(1);
        final Throwable[] errorRef = new Throwable[1];
        publisher.subscribe(new Flow.Subscriber<>() {
            private Flow.Subscription subscription;
            @Override public void onSubscribe(Flow.Subscription sub) { this.subscription = sub; sub.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer item) {
                byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                out.writeBytes(chunk);
            }
            @Override public void onError(Throwable throwable) { errorRef[0] = throwable; latch.countDown(); }
            @Override public void onComplete() { latch.countDown(); }
        });
        if (!latch.await(15, TimeUnit.SECONDS)) throw new IOException("timed out draining outbound request body");
        if (errorRef[0] != null) throw new IOException("failed reading outbound request body", errorRef[0]);
        return out.toByteArray();
    }

    private static final class PinnedStreamSubscription<T> implements Flow.Subscription {
        private final InputStream stream;
        private final HttpURLConnection conn;
        private final HttpResponse.BodySubscriber<T> subscriber;
        private final ExecutorService executor;
        private final AtomicLong demand = new AtomicLong(0);
        private final AtomicLong totalBytes = new AtomicLong(0);
        private final AtomicBoolean draining = new AtomicBoolean(false);
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean completed = new AtomicBoolean(false);
        private final AtomicBoolean closed = new AtomicBoolean(false);

        PinnedStreamSubscription(
                InputStream stream,
                HttpURLConnection conn,
                HttpResponse.BodySubscriber<T> subscriber,
                ExecutorService executor) {
            this.stream = stream;
            this.conn = conn;
            this.subscriber = subscriber;
            this.executor = executor;
        }

        void finishEmpty() {
            if (completed.compareAndSet(false, true)) {
                closeResources();
                subscriber.onComplete();
            }
        }

        @Override
        public void request(long n) {
            if (cancelled.get() || completed.get()) return;
            if (n <= 0) {
                cancel();
                subscriber.onError(new IllegalArgumentException("non-positive demand"));
                return;
            }
            demand.accumulateAndGet(n, (cur, add) -> {
                long sum = cur + add;
                return sum < 0 ? Long.MAX_VALUE : sum;
            });
            scheduleDrain();
        }

        @Override
        public void cancel() {
            cancelled.set(true);
            closeResources();
        }

        private void scheduleDrain() {
            if (stream == null || cancelled.get() || completed.get()) return;
            if (!draining.compareAndSet(false, true)) return;
            executor.execute(this::drainLoop);
        }

        private void drainLoop() {
            byte[] buf = new byte[8192];
            try {
                while (!cancelled.get() && !completed.get()) {
                    while (!cancelled.get() && !completed.get() && demand.get() > 0) {
                        int read = stream.read(buf);
                        if (read == -1) {
                            if (completed.compareAndSet(false, true)) {
                                closeResources();
                                subscriber.onComplete();
                            }
                            return;
                        }
                        if (read == 0) continue;
                        if (totalBytes.addAndGet(read) > MAX_RESPONSE_BYTES) {
                            if (completed.compareAndSet(false, true)) {
                                closeResources();
                                subscriber.onError(new IOException("outbound response exceeded size ceiling"));
                            }
                            return;
                        }
                        demand.decrementAndGet();
                        subscriber.onNext(List.of(ByteBuffer.wrap(Arrays.copyOf(buf, read))));
                    }
                    draining.set(false);
                    if (cancelled.get() || completed.get() || demand.get() <= 0 || !draining.compareAndSet(false, true)) {
                        return;
                    }
                }
            } catch (Throwable failure) {
                if (completed.compareAndSet(false, true)) {
                    closeResources();
                    if (!cancelled.get()) {
                        subscriber.onError(failure);
                    }
                }
            } finally {
                draining.set(false);
            }
        }

        private void closeResources() {
            if (!closed.compareAndSet(false, true)) return;
            if (stream != null) {
                try { stream.close(); } catch (IOException ignored) { /* best effort */ }
            }
            conn.disconnect();
        }
    }

    private static final class PinnedSslSocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;
        private final InetAddress pinnedAddress;
        private final String sniHost;
        private final int connectTimeoutMs;

        PinnedSslSocketFactory(SSLSocketFactory delegate, InetAddress pinnedAddress, String sniHost, int connectTimeoutMs) {
            this.delegate = delegate;
            this.pinnedAddress = pinnedAddress;
            this.sniHost = sniHost;
            this.connectTimeoutMs = connectTimeoutMs;
        }

        private Socket connectPinned(int port) throws IOException {
            Socket raw = new Socket();
            raw.connect(new InetSocketAddress(pinnedAddress, port), connectTimeoutMs);
            SSLSocket ssl = (SSLSocket) delegate.createSocket(raw, sniHost, port, true);
            SSLParameters params = ssl.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            if (!sniHost.contains(":") && !sniHost.matches("\\d+(?:\\.\\d+){3}")) {
                params.setServerNames(List.of(new SNIHostName(sniHost)));
            }
            ssl.setSSLParameters(params);
            return ssl;
        }

        @Override public String[] getDefaultCipherSuites() { return delegate.getDefaultCipherSuites(); }
        @Override public String[] getSupportedCipherSuites() { return delegate.getSupportedCipherSuites(); }
        @Override public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            return delegate.createSocket(s, sniHost, port, autoClose);
        }
        @Override public Socket createSocket(String host, int port) throws IOException { return connectPinned(port); }
        @Override public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException { return connectPinned(port); }
        @Override public Socket createSocket(InetAddress host, int port) throws IOException { return connectPinned(port); }
        @Override public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException { return connectPinned(port); }
    }

    private record PinnedHttpResponse<T>(
            int statusCode,
            HttpRequest request,
            HttpHeaders headers,
            T body,
            URI uri,
            Optional<SSLSession> sslSession) implements HttpResponse<T> {
        @Override public Optional<HttpResponse<T>> previousResponse() { return Optional.empty(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    @PreDestroy
    void close() {
        if (pinnedExecutor != null) {
            pinnedExecutor.shutdown();
            try {
                if (!pinnedExecutor.awaitTermination(5, TimeUnit.SECONDS)) pinnedExecutor.shutdownNow();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                pinnedExecutor.shutdownNow();
            }
        }
        if (ownsClient) client.close();
    }
}
