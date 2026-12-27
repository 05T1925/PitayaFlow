package dev.pitayaflow.backend.credentials;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Single outbound HTTP boundary. Every request is checked immediately before dispatch. */
@Component
public final class OutboundHttpGateway {
    private final HttpClient client;
    private final OutboundUrlGuard guard;
    private final boolean ownsClient;

    @Autowired
    public OutboundHttpGateway(OutboundUrlGuard guard) {
        this.guard = guard;
        this.client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5)).build();
        this.ownsClient = true;
    }

    public OutboundHttpGateway(OutboundUrlGuard guard, HttpClient client) {
        this.guard = guard;
        this.client = client;
        this.ownsClient = false;
    }

    public static HttpClient newClient(Duration connectTimeout) {
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(connectTimeout).build();
    }

    public URI validate(URI uri) { return guard.validate(uri); }

    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler, Duration timeout)
            throws java.io.IOException, InterruptedException {
        HttpRequest checked = checked(request, timeout);
        return client.send(checked, handler);
    }

    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler,
            Duration timeout) {
        return client.sendAsync(checked(request, timeout), handler);
    }

    private HttpRequest checked(HttpRequest request, Duration timeout) {
        URI original = request.uri();
        URI destination = original;
        if (original.getRawQuery() != null) {
            try {
                destination = new URI(original.getScheme(), original.getRawAuthority(), original.getRawPath(), null, null);
            } catch (java.net.URISyntaxException error) {
                throw new IllegalArgumentException("invalid outbound URI", error);
            }
        }
        URI validated = guard.validate(destination);
        URI uri = original.getRawQuery() == null
                ? validated
                : URI.create(validated.toString() + "?" + original.getRawQuery());
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri).method(request.method(), request.bodyPublisher().orElse(HttpRequest.BodyPublishers.noBody()));
        request.headers().map().forEach((name, values) -> values.forEach(value -> builder.header(name, value)));
        if (timeout != null) builder.timeout(timeout);
        return builder.build();
    }

    @PreDestroy
    void close() {
        if (ownsClient) client.shutdownNow();
    }
}
