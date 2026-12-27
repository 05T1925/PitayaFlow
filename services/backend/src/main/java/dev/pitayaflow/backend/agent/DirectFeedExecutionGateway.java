package dev.pitayaflow.backend.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.credentials.UserCredentialService;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/** In-process, single-request execution path used by the E2 direct-feed arm. */
@Service
public final class DirectFeedExecutionGateway {
    private static final int INTERVIEW_REVIEW_MAX_TOKENS = 4096;
    private static final int VIDEO_QA_MAX_TOKENS = 1200;
    private static final Set<String> VALID_VIDEO_QA_STATUSES = Set.of("ANSWERED", "NO_EVIDENCE");

    private final ObjectMapper mapper;
    private final OutboundHttpGateway outbound;
    private final OutboundUrlGuard guard;
    private final DurableCallLedgerService ledger;
    @Nullable
    private final UserCredentialService credentials;
    private final boolean enabled;
    private final long timeoutMs;

    public record Request(long ownerId, String mode, String systemPrompt, String evidenceContext,
                          String baseUrl, String apiKey, String model) {}

    public record Result(String content, String responseModel, long ttftMs, long totalMs,
                         Long promptTokens, Long completionTokens, Long totalTokens, String usageStatus) {}

    @Autowired
    public DirectFeedExecutionGateway(ObjectMapper mapper, OutboundHttpGateway outbound, OutboundUrlGuard guard,
            DurableCallLedgerService ledger,
            @Nullable UserCredentialService credentials,
            @Value("${pf.agent.direct-feed-enabled:false}") boolean enabled,
            @Value("${pf.agent.direct-feed-timeout-ms:120000}") long timeoutMs) {
        this.mapper = mapper;
        this.outbound = outbound;
        this.guard = guard;
        this.ledger = ledger;
        this.credentials = credentials;
        this.enabled = enabled;
        this.timeoutMs = Math.clamp(timeoutMs, 100, 300_000);
    }

    public DirectFeedExecutionGateway(ObjectMapper mapper, OutboundHttpGateway outbound, OutboundUrlGuard guard,
            DurableCallLedgerService ledger, boolean enabled, long timeoutMs) {
        this(mapper, outbound, guard, ledger, null, enabled, timeoutMs);
    }

    public Result execute(Request request) throws Exception {
        if (!enabled) throw new IllegalStateException("DIRECT_FEED_DISABLED");
        if (request == null || request.ownerId() <= 0) throw new IllegalArgumentException("MODEL_UNCONFIGURED");
        if (!"interview-review".equals(request.mode()) && !"video-qa".equals(request.mode())) {
            throw new IllegalArgumentException("DIRECT_FEED_MODE_UNSUPPORTED");
        }
        String resolvedBaseUrl = request.baseUrl() == null ? "" : request.baseUrl().strip();
        String resolvedApiKey = request.apiKey() == null ? "" : request.apiKey().strip();
        String resolvedModel = request.model() == null ? "" : request.model().strip();
        if (resolvedApiKey.isBlank() && credentials != null) {
            var byok = credentials.resolveActive(request.ownerId(), UserCredentialService.SCOPE_LLM_PRIMARY);
            if (byok.isPresent() && byok.get().ownerId() == request.ownerId()) {
                var cred = byok.get();
                resolvedApiKey = cred.apiKey();
                if (resolvedBaseUrl.isBlank() && cred.baseUrl() != null && !cred.baseUrl().isBlank()) {
                    resolvedBaseUrl = cred.baseUrl().strip();
                } else if (resolvedBaseUrl.isBlank()) {
                    resolvedBaseUrl = UserCredentialService.DEEPSEEK_URL;
                }
                if (resolvedModel.isBlank() && cred.modelName() != null && !cred.modelName().isBlank()) {
                    resolvedModel = cred.modelName().strip();
                }
            }
        }
        if (resolvedBaseUrl.isBlank() || resolvedApiKey.isBlank() || resolvedModel.isBlank()) {
            throw new IllegalArgumentException("MODEL_UNCONFIGURED");
        }
        String prompt = request.evidenceContext() == null ? "" : request.evidenceContext();
        String endpointText = resolvedBaseUrl.replaceFirst("/+$", "");
        if (!endpointText.endsWith("/chat/completions")) {
            endpointText += endpointText.endsWith("/v1") ? "/chat/completions" : "/v1/chat/completions";
        }
        URI endpoint = guard.validate(URI.create(endpointText));
        int maxTokens = "interview-review".equals(request.mode()) ? INTERVIEW_REVIEW_MAX_TOKENS : VIDEO_QA_MAX_TOKENS;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", resolvedModel);
        payload.put("temperature", 0);
        payload.put("max_tokens", maxTokens);
        payload.put("response_format", Map.of("type", "json_object"));
        payload.put("messages", List.of(
                Map.of("role", "system", "content", request.systemPrompt()),
                Map.of("role", "user", "content", prompt)));
        String body = mapper.writeValueAsString(payload);
        String attempt = UUID.randomUUID().toString();
        String callId = beginLedger(request.ownerId(), request.mode(), resolvedModel, attempt, body);
        long started = System.nanoTime();
        boolean settled = false;
        try {
            HttpRequest httpRequest = HttpRequest.newBuilder(endpoint).timeout(Duration.ofMillis(timeoutMs))
                    .header("Authorization", "Bearer " + resolvedApiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var pending = outbound.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofString(), Duration.ofMillis(timeoutMs));
            HttpResponse<String> response;
            try {
                response = pending.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException error) {
                pending.cancel(true);
                markUnknown(callId, attempt, "DIRECT_FEED_TIMEOUT");
                settled = true;
                throw error;
            } catch (java.util.concurrent.ExecutionException error) {
                if (error.getCause() instanceof java.net.http.HttpTimeoutException
                        || error.getCause() instanceof TimeoutException) {
                    pending.cancel(true);
                    markUnknown(callId, attempt, "DIRECT_FEED_TIMEOUT");
                    settled = true;
                    TimeoutException timeout = new TimeoutException("DIRECT_FEED_TIMEOUT");
                    timeout.initCause(error.getCause());
                    throw timeout;
                }
                throw error;
            }
            long elapsed = Duration.ofNanos(System.nanoTime() - started).toMillis();
            long ttft = response.headers().firstValue("x-ttft-ms").flatMap(value -> {
                try { return java.util.Optional.of(Long.parseLong(value)); }
                catch (NumberFormatException ignored) { return java.util.Optional.empty(); }
            }).orElse(elapsed);
            if (response.statusCode() != 200) {
                markUnknown(callId, attempt, "MODEL_HTTP_" + response.statusCode());
                settled = true;
                throw new IllegalStateException("MODEL_HTTP_" + response.statusCode());
            }
            JsonNode envelope = mapper.readTree(response.body());
            JsonNode content = envelope.at("/choices/0/message/content");
            if (!content.isTextual() || content.textValue().isBlank()) {
                markUnknown(callId, attempt, "MODEL_INVALID_JSON");
                settled = true;
                throw new IllegalStateException("MODEL_INVALID_JSON");
            }
            String output = stripJsonFence(content.textValue());
            JsonNode report = mapper.readTree(output);
            if (!report.isObject()) {
                markUnknown(callId, attempt, "MODEL_INVALID_JSON");
                settled = true;
                throw new IllegalStateException("MODEL_INVALID_JSON");
            }
            validateContract(request.mode(), report);
            JsonNode usage = envelope.path("usage");
            Long inputTokens = token(usage, "prompt_tokens");
            Long outputTokens = token(usage, "completion_tokens");
            Long totalTokens = token(usage, "total_tokens");
            settle(callId, attempt, envelope.path("model").asText(resolvedModel), inputTokens, outputTokens, totalTokens, ttft, elapsed);
            settled = true;
            return new Result(output, envelope.path("model").asText(resolvedModel), ttft, elapsed,
                    inputTokens, outputTokens, totalTokens, inputTokens != null && outputTokens != null && totalTokens != null
                            ? "REPORTED" : "UNKNOWN");
        } catch (Exception error) {
            if (!settled && callId != null) markUnknown(callId, attempt, "DIRECT_FEED_ERROR");
            throw error;
        }
    }

    private String beginLedger(long ownerId, String mode, String model, String attempt, String body) {
        String scope = "DIRECT_FEED_" + mode;
        ledger.ensureBudget(ownerId, scope, 1_000_000L);
        String call = ledger.prepareCall(ownerId, scope, null, attempt, 1, 1,
                sha256(body), "direct-feed", model);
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

    static void validateContract(String mode, JsonNode report) {
        if ("interview-review".equals(mode)) {
            JsonNode questions = report.path("questions");
            JsonNode unassigned = report.path("unassigned_refs");
            if (!questions.isArray() || questions.isEmpty() || !unassigned.isArray()) {
                throw new IllegalStateException("MODEL_CONTRACT_INVALID");
            }
            for (JsonNode q : questions) {
                if (!q.isObject() || !q.path("id").isTextual() || q.path("id").asText().isBlank()
                        || !q.path("question_refs").isArray() || !q.path("answer_refs").isArray()) {
                    throw new IllegalStateException("MODEL_CONTRACT_INVALID");
                }
                validateRefList(q.path("question_refs"));
                validateRefList(q.path("answer_refs"));
            }
            validateRefList(unassigned);
            return;
        }
        if ("video-qa".equals(mode)) {
            String status = report.path("status").asText("").trim().toUpperCase(Locale.ROOT);
            JsonNode sentences = report.path("sentences");
            if (!VALID_VIDEO_QA_STATUSES.contains(status) || !sentences.isArray()) {
                throw new IllegalStateException("MODEL_CONTRACT_INVALID");
            }
            int validSentences = 0;
            for (JsonNode sentence : sentences) {
                if (!sentence.isObject() || !sentence.path("cites").isArray() || sentence.path("cites").isEmpty()) {
                    throw new IllegalStateException("MODEL_CITATION_INVALID");
                }
                for (JsonNode cite : sentence.path("cites")) {
                    String uid = cite.isTextual() ? cite.asText() : cite.path("unit_id").asText("");
                    if (uid == null || uid.isBlank()) {
                        throw new IllegalStateException("MODEL_CITATION_INVALID");
                    }
                }
                validSentences++;
            }
            if ("ANSWERED".equals(status) && validSentences == 0) {
                throw new IllegalStateException("MODEL_CONTRACT_INVALID");
            }
        }
    }

    private static void validateRefList(JsonNode refs) {
        for (JsonNode ref : refs) {
            if (!ref.isObject() || !ref.path("segment_id").isTextual() || ref.path("segment_id").asText().isBlank()) {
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
