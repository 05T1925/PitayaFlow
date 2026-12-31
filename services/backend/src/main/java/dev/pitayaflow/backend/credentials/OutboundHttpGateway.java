package dev.pitayaflow.backend.credentials;

import jakarta.annotation.PreDestroy;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
    private static final Logger log = LoggerFactory.getLogger(OutboundHttpGateway.class);
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final long MAX_RESPONSE_BYTES = 32L * 1024 * 1024;
    private static final int MAX_FALLBACK_ADDRESSES = 4;
    private static final int MAX_SSL_FACTORY_CACHE = 256;
    private static final int STREAM_CHUNK_SIZE = 64 * 1024;

    private final HttpClient client;
    private final OutboundUrlGuard guard;
    private final boolean ownsClient;
    private final ExecutorService pinnedExecutor;
    private final ConcurrentHashMap<SslFactoryKey, PinnedSslSocketFactory> sslFactoryCache = new ConcurrentHashMap<>();

    @Autowired
    public OutboundHttpGateway(OutboundUrlGuard guard) {
        this.guard = guard;
        this.client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MS)).build();
        this.ownsClient = true;
        this.pinnedExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    OutboundHttpGateway(OutboundUrlGuard guard, HttpClient client) {
        this.guard = guard;
        this.client = client;
        this.ownsClient = false;
        this.pinnedExecutor = null;
    }

    public static OutboundHttpGateway withClient(OutboundUrlGuard guard, HttpClient client) {
        return new OutboundHttpGateway(guard, client);
    }

    public static HttpClient newClient(Duration connectTimeout) {
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(connectTimeout).build();
    }

    /** For immutable application-owned files that remain available until the request and retries complete. */
    public static HttpRequest.BodyPublisher fileBody(Path file) throws FileNotFoundException {
        return new ReplayableFileBody(file);
    }

    public URI validate(URI uri) {
        return guard.validate(uri);
    }

    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler, Duration timeout)
            throws IOException, InterruptedException {
        CheckedRequest checked = prepare(request, timeout);
        if (ownsClient) {
            return executePinned(checked.request(), handler, checked.endpoint(), timeout, () -> false);
        }
        return client.send(checked.request(), handler);
    }

    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest request, HttpResponse.BodyHandler<T> handler, Duration timeout) {
        CheckedRequest checked = prepare(request, timeout);
        if (ownsClient) {
            CompletableFuture<HttpResponse<T>> future = new CompletableFuture<>();
            pinnedExecutor.execute(() -> {
                if (future.isCancelled()) return;
                try {
                    var response = executePinned(checked.request(), handler, checked.endpoint(), timeout, future::isCancelled);
                    // Cancellation can win after the last upload block while response headers are in flight.
                    if (!future.complete(response)) closeUnclaimedStream(response);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    future.completeExceptionally(interrupted);
                } catch (Throwable error) {
                    future.completeExceptionally(error);
                }
            });
            return future;
        }
        return client.sendAsync(checked.request(), handler);
    }

    /**
     * Called only when abandoning a response before taking ownership of its stream. If completion
     * wins the race, closing is the caller's responsibility. Otherwise the pinned sender owns it.
     */
    public static void abandonStream(CompletableFuture<HttpResponse<InputStream>> future) {
        if (!future.cancel(true)) future.thenAccept(OutboundHttpGateway::closeUnclaimedStream);
    }

    private static void closeUnclaimedStream(HttpResponse<?> response) {
        if (response.body() instanceof InputStream input) {
            try {
                input.close();
            } catch (IOException closeFailure) {
                log.debug("unclaimed_response_close_failed type={}", closeFailure.getClass().getSimpleName());
            }
        }
    }

    private record CheckedRequest(HttpRequest request, OutboundUrlGuard.ResolvedEndpoint endpoint) {}

    private record SslFactoryKey(InetAddress address, String sniHost, int connectTimeoutMs) {}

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

    /** Executes an HTTP/HTTPS request strictly over pre-validated IP addresses (zero second DNS lookup). */
    private <T> HttpResponse<T> executePinned(
            HttpRequest request,
            HttpResponse.BodyHandler<T> handler,
            OutboundUrlGuard.ResolvedEndpoint endpoint,
            Duration timeout,
            BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        if (endpoint == null || endpoint.addresses().isEmpty()) {
            return client.send(request, handler);
        }
        URI uri = request.uri();
        long readTimeoutMsLong = timeout == null ? 30_000L : Math.max(100L, timeout.toMillis());
        int readTimeoutMs = (int) Math.min(Integer.MAX_VALUE, readTimeoutMsLong);
        int connectTimeoutMs = Math.min(CONNECT_TIMEOUT_MS, readTimeoutMs);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readTimeoutMsLong);

        List<InetAddress> candidates = endpoint.addresses();
        int maxTries = Math.min(candidates.size(), MAX_FALLBACK_ADDRESSES);
        HttpURLConnection conn = null;
        IOException lastConnectError = null;
        for (int i = 0; i < maxTries; i++) {
            InetAddress candidate = candidates.get(i);
            long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            int stepConnectTimeout = (int) Math.min(connectTimeoutMs, remainingMs);
            HttpURLConnection attempt = openConnection(uri, endpoint.host(), candidate, request, stepConnectTimeout, readTimeoutMs);
            try {
                attempt.connect();
                conn = attempt;
                break;
            } catch (IOException connectEx) {
                attempt.disconnect();
                lastConnectError = connectEx;
                if (i == maxTries - 1 || System.nanoTime() >= deadlineNanos) {
                    throw translateTimeout(connectEx, "outbound connect timed out");
                }
            }
        }
        if (conn == null) {
            throw translateTimeout(lastConnectError, "outbound connect timed out");
        }

        try {
            if (request.bodyPublisher().isPresent()) {
                streamBody(request.bodyPublisher().get(), conn, deadlineNanos, cancelled);
            }

            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0) {
                throw new HttpTimeoutException("outbound response timed out");
            }
            conn.setReadTimeout((int) Math.min(Integer.MAX_VALUE, remainingMs));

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
            long waitMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            try {
                body = subscriber.getBody().toCompletableFuture().get(waitMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeoutEx) {
                subscription.cancel();
                throw new HttpTimeoutException("outbound response timed out");
            } catch (ExecutionException execEx) {
                subscription.cancel();
                Throwable cause = execEx.getCause();
                if (cause instanceof IOException ioEx) throw translateTimeout(ioEx, "outbound response timed out");
                throw new IOException("failed reading outbound response", cause);
            } catch (InterruptedException interrupted) {
                subscription.cancel();
                throw interrupted;
            }
            return new PinnedHttpResponse<>(status, request, responseHeaders, body, uri, Optional.ofNullable(sslSession));
        } catch (IOException ex) {
            conn.disconnect();
            throw translateTimeout(ex, "outbound request timed out");
        } catch (InterruptedException | RuntimeException ex) {
            conn.disconnect();
            throw ex;
        }
    }

    private HttpURLConnection openConnection(
            URI uri,
            String originalHost,
            InetAddress pinnedAddress,
            HttpRequest request,
            int connectTimeoutMs,
            int readTimeoutMs)
            throws IOException {
        HttpURLConnection conn;
        if ("https".equalsIgnoreCase(uri.getScheme())) {
            HttpsURLConnection https = (HttpsURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
            https.setSSLSocketFactory(cachedSslSocketFactory(pinnedAddress, originalHost, connectTimeoutMs));
            conn = https;
        } else {
            String ipHost = pinnedAddress.getHostAddress();
            String literalAuthority = ipHost.contains(":") ? "[" + ipHost + "]" : ipHost;
            if (uri.getPort() > 0) literalAuthority += ":" + uri.getPort();
            String pathAndQuery = (uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                    + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
            URI ipUri = URI.create(uri.getScheme() + "://" + literalAuthority + pathAndQuery);
            conn = (HttpURLConnection) ipUri.toURL().openConnection(Proxy.NO_PROXY);
            String hostHeader = uri.getPort() > 0 ? originalHost + ":" + uri.getPort() : originalHost;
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
        if (request.bodyPublisher().isPresent()) {
            long contentLength = request.bodyPublisher().get().contentLength();
            if (contentLength > 0) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(contentLength);
            } else if (contentLength < 0) {
                conn.setDoOutput(true);
                conn.setChunkedStreamingMode(STREAM_CHUNK_SIZE);
            }
        }
        return conn;
    }

    private PinnedSslSocketFactory cachedSslSocketFactory(InetAddress pinnedAddress, String sniHost, int connectTimeoutMs) {
        if (sslFactoryCache.size() >= MAX_SSL_FACTORY_CACHE) {
            sslFactoryCache.clear();
        }
        SslFactoryKey key = new SslFactoryKey(pinnedAddress, sniHost, connectTimeoutMs);
        return sslFactoryCache.computeIfAbsent(key, ignored -> new PinnedSslSocketFactory(
                (SSLSocketFactory) SSLSocketFactory.getDefault(), pinnedAddress, sniHost, connectTimeoutMs));
    }

    private static IOException translateTimeout(IOException ex, String fallbackMessage) {
        if (ex == null) {
            return new IOException(fallbackMessage);
        }
        if (ex instanceof HttpTimeoutException) {
            return ex;
        }
        if (ex instanceof SocketTimeoutException) {
            HttpTimeoutException timeout = new HttpTimeoutException(
                    ex.getMessage() == null || ex.getMessage().isBlank() ? fallbackMessage : ex.getMessage());
            timeout.initCause(ex);
            return timeout;
        }
        return ex;
    }

    private static SSLSession safeSslSession(HttpsURLConnection https) {
        try { return https.getSSLSession().orElse(null); } catch (Exception ignored) { return null; }
    }

    /**
     * Streams request body chunks directly into {@code conn.getOutputStream()} with demand-driven
     * backpressure instead of buffering multi-hundred-megabyte uploads in JVM heap.
     */
    private static void streamBody(HttpRequest.BodyPublisher publisher, HttpURLConnection conn, long deadlineNanos,
            BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        if (publisher.contentLength() == 0) {
            return;
        }
        if (!conn.getDoOutput()) {
            return;
        }
        try (OutputStream out = conn.getOutputStream()) {
            if (publisher instanceof ReplayableFileBody file) {
                file.writeTo(out, deadlineNanos, cancelled);
                return;
            }
            CountDownLatch latch = new CountDownLatch(1);
            final Throwable[] errorRef = new Throwable[1];
            final Flow.Subscription[] subRef = new Flow.Subscription[1];
            publisher.subscribe(new Flow.Subscriber<>() {
                private Flow.Subscription subscription;
                @Override
                public void onSubscribe(Flow.Subscription sub) {
                    this.subscription = sub;
                    subRef[0] = sub;
                    sub.request(1);
                }

                @Override
                public void onNext(ByteBuffer item) {
                    if (System.nanoTime() > deadlineNanos) {
                        errorRef[0] = new HttpTimeoutException("timed out streaming outbound request body");
                        subscription.cancel();
                        latch.countDown();
                        return;
                    }
                    try {
                        if (item.hasArray()) {
                            out.write(item.array(), item.arrayOffset() + item.position(), item.remaining());
                            item.position(item.limit());
                        } else {
                            byte[] chunk = new byte[item.remaining()];
                            item.get(chunk);
                            out.write(chunk);
                        }
                        subscription.request(1);
                    } catch (IOException writeEx) {
                        errorRef[0] = writeEx;
                        subscription.cancel();
                        latch.countDown();
                    }
                }

                @Override
                public void onError(Throwable throwable) {
                    errorRef[0] = throwable;
                    latch.countDown();
                }

                @Override
                public void onComplete() {
                    latch.countDown();
                }
            });

            long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            if (!latch.await(remainingMs, TimeUnit.MILLISECONDS)) {
                if (subRef[0] != null) subRef[0].cancel();
                throw new HttpTimeoutException("timed out streaming outbound request body");
            }
            if (errorRef[0] != null) {
                if (errorRef[0] instanceof IOException ioEx) {
                    throw translateTimeout(ioEx, "timed out streaming outbound request body");
                }
                throw new IOException("failed streaming outbound request body", errorRef[0]);
            }
            out.flush();
        }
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
                        Throwable mapped = failure instanceof IOException ioEx
                                ? translateTimeout(ioEx, "outbound stream read timed out")
                                : failure;
                        subscriber.onError(mapped);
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
        sslFactoryCache.clear();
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
