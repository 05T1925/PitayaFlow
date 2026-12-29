package dev.pitayaflow.backend.visual;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Controlled HTTP OCR/VLM provider strictly routed through {@link OutboundHttpGateway}
 * and {@link OutboundUrlGuard}. Disabled by default until {@code pf.visual.ocr.endpoint} is configured.
 */
@Component
public final class HttpVisualOcrProvider implements VisualOcrProvider {
    private final ObjectMapper mapper;
    private final OutboundUrlGuard urlGuard;
    private final OutboundHttpGateway outbound;
    private final String endpoint;
    private final String apiKey;
    private final long timeoutMs;

    @Autowired
    public HttpVisualOcrProvider(
            ObjectMapper mapper,
            OutboundUrlGuard urlGuard,
            OutboundHttpGateway outbound,
            @Value("${pf.visual.ocr.endpoint:}") String endpoint,
            @Value("${pf.visual.ocr.api-key:}") String apiKey,
            @Value("${pf.visual.ocr.timeout-ms:10000}") long timeoutMs) {
        this.mapper = mapper;
        this.urlGuard = urlGuard;
        this.outbound = outbound;
        this.endpoint = endpoint == null ? "" : endpoint.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.timeoutMs = Math.clamp(timeoutMs <= 0 ? 10_000L : timeoutMs, 1000L, 30_000L);
    }

    @Override
    public boolean isConfigured() {
        return !endpoint.isBlank();
    }

    @Override
    public Optional<String> extractText(Path frameImage, long timestampMs) throws Exception {
        if (!isConfigured() || frameImage == null || !Files.isRegularFile(frameImage)) {
            return Optional.empty();
        }
        URI uri = urlGuard.validate(URI.create(endpoint));
        byte[] bytes = Files.readAllBytes(frameImage);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp_ms", timestampMs);
        body.put("image_base64", Base64.getEncoder().encodeToString(bytes));
        Duration timeout = Duration.ofMillis(timeoutMs);
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if (!apiKey.isBlank()) {
            req.header("Authorization", "Bearer " + apiKey);
        }
        HttpResponse<String> resp = outbound.send(req.build(), HttpResponse.BodyHandlers.ofString(), timeout);
        if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
            throw new java.io.IOException("OCR provider returned an invalid response");
        }
        JsonNode root = mapper.readTree(resp.body());
        if (!root.path("text").isTextual()) throw new java.io.IOException("OCR response is missing text");
        String text = root.path("text").asText("").strip();
        return text.isEmpty() ? Optional.empty() : Optional.of(text);
    }
}
