package dev.pitayaflow.backend.retrieval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.LogRedactor;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * OpenAI-compatible {@code /v1/embeddings} dense vector provider (supports DeepSeek, SiliconFlow,
 * and standard OpenAI endpoints) with strict timeouts and redacted error classification.
 */
@Component
public final class OpenAiCompatibleEmbeddingProvider implements DenseEmbeddingProvider {
    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleEmbeddingProvider.class);
    private static final long MIN_TIMEOUT_MS = 500L;
    private static final long MAX_TIMEOUT_MS = 60_000L;
    private static final int MAX_MODEL_NAMESPACE_LEN = 96;
    static final int MAX_BATCH_SIZE = 32;
    private static final int MAX_INPUT_CHARS = 8_000;

    private final ObjectMapper mapper;
    private final HttpClient httpClient;
    private final OutboundHttpGateway outbound;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final long timeoutMs;
    @Nullable private final DurableCallLedgerService ledger;
    private record Dispatch(String callId, String attemptId, long fence) {}

    @Autowired
    public OpenAiCompatibleEmbeddingProvider(
            ObjectMapper mapper,
            @Value("${pf.embedding.base-url:}") String baseUrl,
            @Value("${pf.embedding.api-key:}") String apiKey,
            @Value("${pf.embedding.model:BAAI/bge-m3}") String model,
            @Value("${pf.embedding.timeout-ms:10000}") long timeoutMs,
            OutboundHttpGateway outbound, @Nullable DurableCallLedgerService ledger) {
        this(mapper, null, baseUrl, apiKey, model, timeoutMs, outbound, ledger);
    }

    public OpenAiCompatibleEmbeddingProvider(
            ObjectMapper mapper,
            @Nullable HttpClient httpClient,
            String baseUrl,
            String apiKey,
            String model,
            long timeoutMs) {
        this(mapper, httpClient, baseUrl, apiKey, model, timeoutMs, null, null);
    }

    private OpenAiCompatibleEmbeddingProvider(
            ObjectMapper mapper,
            @Nullable HttpClient httpClient,
            String baseUrl,
            String apiKey,
            String model,
            long timeoutMs,
            @Nullable OutboundHttpGateway outboundGateway, @Nullable DurableCallLedgerService ledger) {
        this.mapper = mapper == null ? new ObjectMapper() : mapper;
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = (model == null || model.isBlank()) ? "BAAI/bge-m3" : model.trim();
        this.timeoutMs = Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, timeoutMs <= 0 ? 10_000L : timeoutMs));
        this.httpClient = httpClient != null ? httpClient
                : outboundGateway == null ? OutboundHttpGateway.newClient(Duration.ofMillis(Math.min(5_000L, this.timeoutMs))) : null;
        this.outbound = outboundGateway != null ? outboundGateway
                : OutboundHttpGateway.withClient(new OutboundUrlGuard(true), this.httpClient);
        this.ledger = ledger;
    }

    @Override
    public boolean isConfigured() {
        return !baseUrl.isBlank() && !apiKey.isBlank() && !model.isBlank();
    }

    @Override
    public String modelNamespace() {
        String safeModel = model.replaceAll("[^A-Za-z0-9._:/-]", "_");
        if (safeModel.length() > MAX_MODEL_NAMESPACE_LEN) {
            safeModel = safeModel.substring(0, MAX_MODEL_NAMESPACE_LEN);
        }
        return "dense:" + safeModel;
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        return embedBatch(0L, texts);
    }

    public List<float[]> embedBatch(long ownerId, List<String> texts) {
        if (!isConfigured()) {
            throw new EmbeddingException("EMBED_UNCONFIGURED", "dense embedding provider is not configured");
        }
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        URI endpoint = resolveEndpoint(baseUrl);
        List<float[]> allVectors = new ArrayList<>(texts.size());
        for (int offset = 0; offset < texts.size(); offset += MAX_BATCH_SIZE) {
            List<String> chunk = texts.subList(offset, Math.min(offset + MAX_BATCH_SIZE, texts.size())).stream()
                    .map(OpenAiCompatibleEmbeddingProvider::clipInput)
                    .toList();
            allVectors.addAll(sendSingleBatch(ownerId, endpoint, chunk));
        }
        return List.copyOf(allVectors);
    }

    private List<float[]> sendSingleBatch(long ownerId, URI endpoint, List<String> texts) {
        String payload;
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("input", texts);
            payload = mapper.writeValueAsString(body);
        } catch (Exception ex) {
            throw new EmbeddingException("EMBED_SERIALIZE_ERROR", "failed to serialize embedding request");
        }

        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();

        Dispatch dispatch = beginDispatch(ownerId, payload);
        HttpResponse<String> response;
        try {
            response = outbound.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), Duration.ofMillis(timeoutMs));
        } catch (HttpTimeoutException ex) {
            log.warn("embedding_request_timeout model={} timeout_ms={}", model, timeoutMs);
            markUnknown(dispatch, "EMBED_TIMEOUT"); throw new EmbeddingException("EMBED_TIMEOUT", "embedding provider request timed out");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            markUnknown(dispatch, "EMBED_INTERRUPTED"); throw new EmbeddingException("EMBED_INTERRUPTED", "embedding provider request interrupted");
        } catch (IOException ex) {
            String safeSummary = LogRedactor.redact(ex.getClass().getSimpleName() + ": " + ex.getMessage(), 160);
            log.warn("embedding_network_failure model={} detail={}", model, safeSummary);
            markUnknown(dispatch, "EMBED_NETWORK_ERROR"); throw new EmbeddingException("EMBED_NETWORK_ERROR", "embedding provider network error");
        }

        int status = response.statusCode();
        if (status != 200) markUnknown(dispatch, "EMBED_HTTP_" + status);
        if (status == 401 || status == 403) {
            log.warn("embedding_auth_failed model={} status={}", model, status);
            throw new EmbeddingException("EMBED_AUTH_FAILED", "embedding provider authentication rejected (" + status + ")");
        }
        if (status == 429) {
            log.warn("embedding_rate_limited model={}", model);
            throw new EmbeddingException("EMBED_RATE_LIMITED", "embedding provider rate limit reached");
        }
        if (status >= 500) {
            log.warn("embedding_upstream_error model={} status={}", model, status);
            throw new EmbeddingException("EMBED_UPSTREAM_5XX", "embedding provider upstream error (" + status + ")");
        }
        if (status != 200) {
            log.warn("embedding_bad_status model={} status={}", model, status);
            throw new EmbeddingException("EMBED_HTTP_" + status, "embedding provider rejected request (" + status + ")");
        }

        ParsedEmbedding parsed = parseEmbeddingsWithUsage(response.body(), texts.size());
        settle(dispatch, parsed.usage(), parsed.responseModel());
        return parsed.vectors();
    }

    private static String clipInput(@Nullable String raw) {
        if (raw == null) return "";
        return raw.length() <= MAX_INPUT_CHARS ? raw : raw.substring(0, MAX_INPUT_CHARS);
    }

    @Nullable
    private Dispatch beginDispatch(long ownerId, String payload) {
        if (ledger == null) return null;
        long effectiveOwner = Math.max(0L, ownerId);
        ledger.ensureBudget(effectiveOwner, "EMBEDDING", 1_000_000L);
        String attempt = java.util.UUID.randomUUID().toString();
        String call = ledger.prepareCall(effectiveOwner, "EMBEDDING", null, attempt, 1, 1, sha256(payload), "embedding", model);
        if (!ledger.markDispatching(call, attempt, 1, Duration.ofSeconds(Math.max(15, timeoutMs / 1000 + 5)))) {
            ledger.releasePreparedOrFailedBeforeDispatch(call, attempt, 1, "DISPATCH_NOT_GRANTED");
            throw new IllegalStateException("dispatch not granted");
        }
        return new Dispatch(call, attempt, 1);
    }
    private void markUnknown(@Nullable Dispatch dispatch, String code) {
        if (dispatch != null && ledger != null) ledger.markUnknown(dispatch.callId(), dispatch.attemptId(), dispatch.fence(), code);
    }
    private void settle(@Nullable Dispatch dispatch, @Nullable JsonNode usage, @Nullable String responseModel) {
        if (dispatch == null || ledger == null) return;
        Long prompt = usage != null && usage.path("prompt_tokens").canConvertToLong() ? usage.path("prompt_tokens").asLong() : null;
        Long total = usage != null && usage.path("total_tokens").canConvertToLong() ? usage.path("total_tokens").asLong() : prompt;
        String usageStatus = total != null ? "REPORTED" : "UNKNOWN";
        String effectiveModel = (responseModel == null || responseModel.isBlank()) ? model : responseModel;
        ledger.stageResult(dispatch.callId(), dispatch.attemptId(), dispatch.fence(), usageStatus, prompt, 0L, total, effectiveModel, null, null);
        ledger.commitCall(dispatch.callId(), dispatch.attemptId(), dispatch.fence(), 1);
    }
    private static String sha256(String value) {
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception error) { throw new IllegalStateException(error); }
    }

    private record ParsedEmbedding(List<float[]> vectors, @Nullable JsonNode usage, @Nullable String responseModel) {}

    private ParsedEmbedding parseEmbeddingsWithUsage(String responseBody, int expectedCount) {
        JsonNode root;
        try {
            root = mapper.readTree(responseBody == null ? "" : responseBody);
        } catch (Exception ex) {
            throw new EmbeddingException("EMBED_MALFORMED_RESPONSE", "embedding response is not valid JSON");
        }
        JsonNode data = root.path("data");
        if (!data.isArray() || data.size() != expectedCount) {
            throw new EmbeddingException("EMBED_MALFORMED_RESPONSE", "embedding vector count mismatch");
        }

        record IndexedVector(int index, float[] values) {}
        List<IndexedVector> parsed = new ArrayList<>(data.size());
        int expectedDim = -1;
        for (int i = 0; i < data.size(); i++) {
            JsonNode item = data.get(i);
            int idx = item.path("index").isInt() ? item.path("index").asInt() : i;
            JsonNode vecNode = item.path("embedding");
            if (!vecNode.isArray() || vecNode.isEmpty()) {
                throw new EmbeddingException("EMBED_MALFORMED_RESPONSE", "embedding vector is missing or empty");
            }
            int dim = vecNode.size();
            if (expectedDim < 0) {
                expectedDim = dim;
            } else if (dim != expectedDim) {
                throw new EmbeddingException("EMBED_DIMENSION_MISMATCH", "inconsistent vector dimensionality");
            }
            float[] raw = new float[dim];
            double normSq = 0.0;
            for (int d = 0; d < dim; d++) {
                JsonNode num = vecNode.get(d);
                if (!num.isNumber()) {
                    throw new EmbeddingException("EMBED_MALFORMED_RESPONSE", "non-numeric embedding value");
                }
                double v = num.asDouble();
                if (!Double.isFinite(v)) {
                    throw new EmbeddingException("EMBED_MALFORMED_RESPONSE", "non-finite embedding value");
                }
                raw[d] = (float) v;
                normSq += v * v;
            }
            if (normSq > 0.0) {
                float invNorm = (float) (1.0 / Math.sqrt(normSq));
                for (int d = 0; d < dim; d++) {
                    raw[d] *= invNorm;
                }
            }
            parsed.add(new IndexedVector(idx, raw));
        }

        parsed.sort(Comparator.comparingInt(IndexedVector::index));
        List<float[]> ordered = new ArrayList<>(parsed.size());
        for (IndexedVector item : parsed) {
            ordered.add(item.values());
        }
        JsonNode usage = root.path("usage").isObject() ? root.path("usage") : null;
        String responseModel = root.path("model").isTextual() ? root.path("model").asText() : null;
        return new ParsedEmbedding(List.copyOf(ordered), usage, responseModel);
    }

    static URI resolveEndpoint(String rawBaseUrl) {
        if (rawBaseUrl == null || rawBaseUrl.isBlank()) {
            throw new EmbeddingException("EMBED_UNCONFIGURED", "embedding base-url is blank");
        }
        String trimmed = rawBaseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        String target;
        if (trimmed.endsWith("/v1/embeddings")) {
            target = trimmed;
        } else if (trimmed.endsWith("/v1")) {
            target = trimmed + "/embeddings";
        } else {
            target = trimmed + "/v1/embeddings";
        }
        URI uri;
        try {
            uri = URI.create(target);
        } catch (IllegalArgumentException ex) {
            throw new EmbeddingException("EMBED_CONFIG_INVALID", "invalid embedding base-url");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        boolean loopback = "127.0.0.1".equals(host) || "localhost".equals(host);
        if (uri.getUserInfo() != null || host.isBlank()) {
            throw new EmbeddingException("EMBED_CONFIG_INVALID", "invalid embedding endpoint host");
        }
        if (!"https".equals(scheme) && !("http".equals(scheme) && loopback)) {
            throw new EmbeddingException("EMBED_CONFIG_INVALID", "embedding endpoint requires https or loopback http");
        }
        return uri;
    }
}
