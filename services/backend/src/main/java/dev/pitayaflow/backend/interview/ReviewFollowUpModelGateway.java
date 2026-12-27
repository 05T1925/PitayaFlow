package dev.pitayaflow.backend.interview;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Controlled Track B model call. Invalid or unavailable output is reported as empty for fallback. */
@Service
public final class ReviewFollowUpModelGateway {
    private static final String SCOPE = "REVIEW_FOLLOW_UP";
    private static final long BUDGET_UNITS = 1_000_000L;
    private static final long RESERVE_UNITS = 1L;
    private final ObjectMapper mapper;
    private final OutboundUrlGuard guard;
    private final DurableCallLedgerService ledger;
    private final OutboundHttpGateway outbound;
    private final boolean enabled;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final long timeoutMs;

    @Autowired
    ReviewFollowUpModelGateway(ObjectMapper mapper, OutboundUrlGuard guard, DurableCallLedgerService ledger,
            @Value("$" + "{pf.review.model-mode-enabled:false}") boolean enabled,
            @Value("$" + "{pf.review.model.base-url:$" + "{pf.watch.model.base-url:$" + "{pf.agent.model.base-url:}}}") String baseUrl,
            @Value("$" + "{pf.review.model.api-key:$" + "{pf.watch.model.api-key:$" + "{pf.agent.model.api-key:}}}") String apiKey,
            @Value("$" + "{pf.review.model.name:$" + "{pf.watch.model.name:$" + "{pf.agent.model.name:deepseek-flash}}}") String model,
            @Value("$" + "{pf.review.model.timeout-ms:12000}") long timeoutMs, OutboundHttpGateway outbound) {
        this.mapper = mapper;
        this.guard = guard;
        this.ledger = ledger;
        this.outbound = outbound;
        this.enabled = enabled;
        this.baseUrl = clean(baseUrl);
        this.apiKey = clean(apiKey);
        this.model = clean(model);
        this.timeoutMs = Math.clamp(timeoutMs <= 0 ? 12_000L : timeoutMs, 500L, 30_000L);
    }

    public Map<String, Object> generate(long ownerId, JsonNode question, String answer, List<Map<String, Object>> history) {
        if (!enabled || baseUrl.isBlank() || apiKey.isBlank() || model.isBlank()) return Map.of();
        Dispatch dispatch = null;
        try {
            URI endpoint = endpoint();
            String prompt = prompt(question, answer, history);
            dispatch = beginDispatch(ownerId, prompt);
            String requestBody = mapper.writeValueAsString(Map.of(
                    "model", model, "temperature", 0, "max_tokens", 700,
                    "response_format", Map.of("type", "json_object"),
                    "messages", List.of(
                            Map.of("role", "system", "content", "只返回 JSON，字段为 next_follow_up、coaching_points、evidence_warnings。"),
                            Map.of("role", "user", "content", prompt))));
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8)).build();
            HttpResponse<String> response = outbound.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8),
                    Duration.ofMillis(timeoutMs)).get(timeoutMs, TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) {
                fail(dispatch, "MODEL_HTTP_" + response.statusCode());
                return Map.of();
            }
            JsonNode root = mapper.readTree(response.body());
            JsonNode content = root.path("choices").path(0).path("message").path("content");
            JsonNode output = content.isTextual() ? mapper.readTree(stripJsonFence(content.textValue())) : content;
            Map<String, Object> result = validate(output);
            if (result.isEmpty()) { fail(dispatch, "MODEL_INVALID_STRUCTURE"); return result; }
            settle(dispatch, root.path("usage"), root.path("model").asText(model));
            return result;
        } catch (Exception error) {
            fail(dispatch, "MODEL_NETWORK_ERROR");
            return Map.of();
        }
    }

    private URI endpoint() {
        String value = baseUrl.replaceFirst("/+$", "");
        if (!value.endsWith("/chat/completions")) value += value.endsWith("/v1") ? "/chat/completions" : "/v1/chat/completions";
        return guard.validate(URI.create(value));
    }

    private String prompt(JsonNode question, String answer, List<Map<String, Object>> history) throws Exception {
        return mapper.writeValueAsString(Map.of("question", question, "gaps", question.path("gaps"),
                "answer", clip(answer, 2000), "history", history == null ? List.of() : history));
    }

    private Map<String, Object> validate(JsonNode output) {
        if (output == null || !output.isObject() || !output.path("next_follow_up").isTextual()) return Map.of();
        String next = clip(output.path("next_follow_up").asText(), 500);
        if (next.isBlank()) return Map.of();
        List<String> coaching = strings(output.path("coaching_points"), 4, 240);
        List<String> warnings = strings(output.path("evidence_warnings"), 4, 240);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("generation_mode", "MODEL_GENERATED");
        result.put("next_follow_up", next);
        result.put("coaching_points", coaching);
        result.put("evidence_warnings", warnings);
        return result;
    }

    private static List<String> strings(JsonNode value, int maxItems, int maxChars) {
        List<String> result = new ArrayList<>();
        if (value != null && value.isArray()) for (JsonNode item : value) {
            if (result.size() >= maxItems || !item.isTextual()) continue;
            String text = clip(item.asText(), maxChars);
            if (!text.isBlank()) result.add(text);
        }
        return result;
    }

    private Dispatch beginDispatch(long ownerId, String prompt) {
        ledger.ensureBudget(ownerId, SCOPE, BUDGET_UNITS);
        String attempt = UUID.randomUUID().toString();
        String call = ledger.prepareCall(ownerId, SCOPE, null, attempt, 1, RESERVE_UNITS, sha256(prompt), "review-model", model);
        if (!ledger.markDispatching(call, attempt, 1, Duration.ofSeconds(Math.max(15, timeoutMs / 1000 + 5)))) {
            ledger.releasePreparedOrFailedBeforeDispatch(call, attempt, 1, "DISPATCH_NOT_GRANTED");
            throw new IllegalStateException("dispatch not granted");
        }
        return new Dispatch(call, attempt);
    }

    private void settle(Dispatch dispatch, JsonNode usage, String responseModel) {
        Long input = usage.path("prompt_tokens").canConvertToLong() ? usage.path("prompt_tokens").asLong() : null;
        Long output = usage.path("completion_tokens").canConvertToLong() ? usage.path("completion_tokens").asLong() : null;
        Long total = usage.path("total_tokens").canConvertToLong() ? usage.path("total_tokens").asLong() : null;
        String status = input != null && output != null && total != null ? "REPORTED" : "UNKNOWN";
        ledger.stageResult(dispatch.callId(), dispatch.attemptId(), 1, status, input, output, total, responseModel, null, null);
        ledger.commitCall(dispatch.callId(), dispatch.attemptId(), 1, RESERVE_UNITS);
    }

    private void fail(Dispatch dispatch, String reason) {
        if (dispatch != null) ledger.markUnknown(dispatch.callId(), dispatch.attemptId(), 1, reason);
    }

    private record Dispatch(String callId, String attemptId) {}
    private static String clean(String value) { return value == null ? "" : value.strip(); }
    private static String stripJsonFence(String raw) {
        String text = clean(raw);
        if (text.startsWith("```")) {
            int nl = text.indexOf('\n');
            text = nl >= 0 ? text.substring(nl + 1) : text.substring(3);
            if (text.endsWith("```")) text = text.substring(0, text.length() - 3);
        }
        return text.strip();
    }
    private static String clip(String value, int max) {
        String text = clean(value);
        return text.length() <= max ? text : text.substring(0, Math.max(0, max - 1)) + "…";
    }
    private static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception error) { throw new IllegalStateException(error); }
    }
}
