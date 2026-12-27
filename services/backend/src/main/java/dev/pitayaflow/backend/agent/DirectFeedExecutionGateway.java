package dev.pitayaflow.backend.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** In-process, single-request execution path used by the E2 direct-feed arm. */
@Service
public final class DirectFeedExecutionGateway {
    private final ObjectMapper mapper;
    private final OutboundHttpGateway outbound;
    private final OutboundUrlGuard guard;
    private final DurableCallLedgerService ledger;
    private final boolean enabled;
    private final long timeoutMs;

    public record Request(long ownerId, String mode, String systemPrompt, String evidenceContext,
                          String baseUrl, String apiKey, String model) {}

    public record Result(String content, String responseModel, long ttftMs, long totalMs,
                         Long promptTokens, Long completionTokens, Long totalTokens, String usageStatus) {}

    @Autowired
    public DirectFeedExecutionGateway(ObjectMapper mapper, OutboundHttpGateway outbound, OutboundUrlGuard guard,
            DurableCallLedgerService ledger,
            @Value("${pf.agent.direct-feed-enabled:false}") boolean enabled,
            @Value("${pf.agent.direct-feed-timeout-ms:120000}") long timeoutMs) {
        this.mapper = mapper;
        this.outbound = outbound;
        this.guard = guard;
        this.ledger = ledger;
        this.enabled = enabled;
        this.timeoutMs = Math.clamp(timeoutMs, 100, 300_000);
    }

    public Result execute(Request request) throws Exception {
        if (!enabled) throw new IllegalStateException("DIRECT_FEED_DISABLED");
        if (request == null || request.baseUrl() == null || request.baseUrl().isBlank()
                || request.apiKey() == null || request.apiKey().isBlank() || request.model() == null
                || request.model().isBlank() || request.ownerId() <= 0) throw new IllegalArgumentException("MODEL_UNCONFIGURED");
        if (!"interview-review".equals(request.mode()) && !"video-qa".equals(request.mode())) {
            throw new IllegalArgumentException("DIRECT_FEED_MODE_UNSUPPORTED");
        }
        String prompt = request.evidenceContext() == null ? "" : request.evidenceContext();
        String endpointText = request.baseUrl().strip().replaceFirst("/+$", "");
        if (!endpointText.endsWith("/chat/completions")) {
            endpointText += endpointText.endsWith("/v1") ? "/chat/completions" : "/v1/chat/completions";
        }
        URI endpoint = guard.validate(URI.create(endpointText));
        String body = mapper.writeValueAsString(Map.of("model", request.model(), "temperature", 0,
                "response_format", Map.of("type", "json_object"),
                "messages", List.of(Map.of("role", "system", "content", request.systemPrompt()),
                        Map.of("role", "user", "content", prompt))));
        String attempt = UUID.randomUUID().toString();
        String callId = beginLedger(request, attempt, body);
        long started = System.nanoTime();
        boolean settled = false;
        try {
            HttpRequest httpRequest = HttpRequest.newBuilder(endpoint).timeout(Duration.ofMillis(timeoutMs))
                    .header("Authorization", "Bearer " + request.apiKey())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var pending = outbound.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofString(), Duration.ofMillis(timeoutMs));
            HttpResponse<String> response;
            try {
                response = pending.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException error) {
                pending.cancel(true);
                markUnknown(callId, attempt, "DIRECT_FEED_TIMEOUT");
                throw error;
            }
            long elapsed = Duration.ofNanos(System.nanoTime() - started).toMillis();
            long ttft = response.headers().firstValue("x-ttft-ms").flatMap(value -> {
                try { return java.util.Optional.of(Long.parseLong(value)); }
                catch (NumberFormatException ignored) { return java.util.Optional.empty(); }
            }).orElse(elapsed);
            if (response.statusCode() != 200) {
                markUnknown(callId, attempt, "MODEL_HTTP_" + response.statusCode());
                throw new IllegalStateException("MODEL_HTTP_" + response.statusCode());
            }
            JsonNode envelope = mapper.readTree(response.body());
            JsonNode content = envelope.at("/choices/0/message/content");
            if (!content.isTextual() || content.textValue().isBlank()) {
                markUnknown(callId, attempt, "MODEL_INVALID_JSON");
                throw new IllegalStateException("MODEL_INVALID_JSON");
            }
            String output = stripJsonFence(content.textValue());
            JsonNode report = mapper.readTree(output);
            if (!report.isObject()) throw new IllegalStateException("MODEL_INVALID_JSON");
            validateCitations(report);
            JsonNode usage = envelope.path("usage");
            Long inputTokens = token(usage, "prompt_tokens");
            Long outputTokens = token(usage, "completion_tokens");
            Long totalTokens = token(usage, "total_tokens");
            settle(callId, attempt, envelope.path("model").asText(request.model()), inputTokens, outputTokens, totalTokens, ttft, elapsed);
            settled = true;
            return new Result(output, envelope.path("model").asText(request.model()), ttft, elapsed,
                    inputTokens, outputTokens, totalTokens, inputTokens != null && outputTokens != null && totalTokens != null
                            ? "REPORTED" : "UNKNOWN");
        } catch (Exception error) {
            if (!settled && callId != null) markUnknown(callId, attempt, "DIRECT_FEED_ERROR");
            throw error;
        }
    }

    private String beginLedger(Request request, String attempt, String body) {
        String scope = "DIRECT_FEED_" + request.mode();
        ledger.ensureBudget(request.ownerId(), scope, 1_000_000L);
        String call = ledger.prepareCall(request.ownerId(), scope, null, attempt, 1, 1,
                sha256(body), "direct-feed", request.model());
        if (!ledger.markDispatching(call, attempt, 1, Duration.ofMillis(timeoutMs + 5_000))) {
            ledger.releasePreparedOrFailedBeforeDispatch(call, attempt, 1, "DISPATCH_NOT_GRANTED");
            throw new IllegalStateException("DISPATCH_NOT_GRANTED");
        }
        return call;
    }

    private void markUnknown(String call, String attempt, String code) {
        ledger.markUnknown(call, attempt, 1, code);
    }

    private void settle(String call, String attempt, String model, Long input, Long output, Long total,
            long ttft, long duration) {
        String status = input != null && output != null && total != null ? "REPORTED" : "UNKNOWN";
        ledger.stageResult(call, attempt, 1, status, input, output, total, model, Math.toIntExact(Math.min(Integer.MAX_VALUE, ttft)),
                Math.toIntExact(Math.min(Integer.MAX_VALUE, duration)));
        ledger.commitCall(call, attempt, 1, 1);
    }

    private static Long token(JsonNode usage, String name) {
        return usage != null && usage.path(name).canConvertToLong() ? usage.path(name).asLong() : null;
    }

    static String stripJsonFence(String content) {
        String trimmed = content == null ? "" : content.trim();
        if (!trimmed.startsWith("```")) return trimmed;
        int firstLine = trimmed.indexOf('\n');
        int end = trimmed.lastIndexOf("```");
        return firstLine >= 0 && end > firstLine ? trimmed.substring(firstLine + 1, end).trim() : trimmed;
    }

    private static void validateCitations(JsonNode report) {
        JsonNode citations = report.path("citations");
        if (!citations.isArray()) return;
        for (JsonNode citation : citations) {
            if (!citation.isObject() || !citation.path("segment_id").isTextual()
                    || citation.path("segment_id").asText().isBlank()
                    || !citation.path("quote").isTextual() || citation.path("quote").asText().isBlank()) {
                throw new IllegalStateException("MODEL_CITATION_INVALID");
            }
        }
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
