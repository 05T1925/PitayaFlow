package dev.pitayaflow.backend.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.AttemptTraceService;
import dev.pitayaflow.backend.UtcTimestamps;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore.NarrationSnapshot;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore.WindowStage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Enhanced Trace Studio diagnostics over {@code pf_attempt_metrics} and {@link AttemptTraceService}.
 *
 * <p>All endpoints enforce owner-scoped access where missing and foreign-owned attempts return the
 * exact same HTTP 404 to prevent existence oracles. Only numeric latencies, token ledgers, context
 * percentage distributions, and allow-listed structural spans leave this service—never raw text.
 */
@Service
public final class TraceStudioService {
    public static final int RECENT_LIMIT = 30;
    private static final int ANALYTICS_WINDOW_DAYS = 30;
    private static final Logger log = LoggerFactory.getLogger(TraceStudioService.class);
    private static final Set<String> VALID_USAGE_STATUS = Set.of("REPORTED", "PARTIAL", "UNREPORTED");
    private static final Set<String> VALID_REASONING_EFFORTS = Set.of("off", "low", "medium", "high");
    private static final Set<String> VALID_SPAN_STATUSES = Set.of(
            "BLOCKED", "FAILED", "CANCELLED", "INCOMPLETE", "SUCCEEDED");
    private static final Pattern SAFE_BUCKET_KEY = Pattern.compile("^[A-Za-z][A-Za-z0-9_-]{0,31}$");
    // The reserved key cannot be supplied by a context bucket and never participates in token totals.
    private static final String SPAN_STATUS_SQL = "IF(JSON_VALID(m.context_breakdown_json), "
            + "JSON_UNQUOTE(JSON_EXTRACT(m.context_breakdown_json, '$._span_status')), NULL)";
    private static final String UPDATE_BREAKDOWN = "context_breakdown_json=IF("
            + "JSON_EXTRACT(IF(JSON_VALID(context_breakdown_json), context_breakdown_json, '{}'), '$._span_status') IS NOT NULL, "
            + "JSON_MERGE_PATCH(JSON_OBJECT('_span_status',JSON_EXTRACT(context_breakdown_json,'$._span_status')),"
            + "COALESCE(VALUES(context_breakdown_json),JSON_OBJECT())),VALUES(context_breakdown_json))";

    public record AttemptMetricsInput(
            String attemptId,
            long ownerId,
            String scenario,
            @Nullable Long ttftMs,
            long totalMs,
            @Nullable Integer inputTokens,
            @Nullable Integer outputTokens,
            @Nullable Integer cachedTokens,
            @Nullable Double prefixHitRatio,
            String usageStatus,
            @Nullable Map<String, Integer> contextBreakdown,
            @Nullable String modelSlot,
            @Nullable String reasoningEffort,
            @Nullable Integer fittedOutputCap,
            @Nullable Boolean capReduced,
            @Nullable String spanStatus) {
        public AttemptMetricsInput(
                String attemptId,
                long ownerId,
                String scenario,
                @Nullable Long ttftMs,
                long totalMs,
                @Nullable Integer inputTokens,
                @Nullable Integer outputTokens,
                @Nullable Integer cachedTokens,
                @Nullable Double prefixHitRatio,
                String usageStatus,
                @Nullable Map<String, Integer> contextBreakdown,
                @Nullable String modelSlot,
                @Nullable String reasoningEffort,
                @Nullable Integer fittedOutputCap,
                @Nullable Boolean capReduced) {
            this(attemptId, ownerId, scenario, ttftMs, totalMs, inputTokens, outputTokens, cachedTokens,
                    prefixHitRatio, usageStatus, contextBreakdown, modelSlot, reasoningEffort, fittedOutputCap,
                    capReduced, null);
        }

        public AttemptMetricsInput(
                String attemptId,
                long ownerId,
                String scenario,
                @Nullable Long ttftMs,
                long totalMs,
                @Nullable Integer inputTokens,
                @Nullable Integer outputTokens,
                @Nullable Integer cachedTokens,
                @Nullable Double prefixHitRatio,
                String usageStatus,
                @Nullable Map<String, Integer> contextBreakdown) {
            this(attemptId, ownerId, scenario, ttftMs, totalMs, inputTokens, outputTokens, cachedTokens,
                    prefixHitRatio, usageStatus, contextBreakdown, null, null, null, null, null);
        }
    }

    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    @Nullable
    private final AttemptTraceService attemptTraces;
    @Nullable
    private final org.springframework.data.redis.core.StringRedisTemplate redis;
    private final PipelineCheckpointStore checkpoints;
    private final boolean segmentedCourseEnabled;
    private final boolean mqEnabled;

    @org.springframework.beans.factory.annotation.Autowired
    public TraceStudioService(JdbcTemplate db, ObjectMapper mapper, @Nullable AttemptTraceService attemptTraces,
            @Nullable org.springframework.data.redis.core.StringRedisTemplate redis, PipelineCheckpointStore checkpoints,
            @org.springframework.beans.factory.annotation.Value("${pf.asr.segmented-course-enabled:true}") boolean segmentedCourseEnabled,
            @org.springframework.beans.factory.annotation.Value("${pf.mq.enabled:true}") boolean mqEnabled) {
        this.db = db;
        this.mapper = mapper;
        this.attemptTraces = attemptTraces;
        this.redis = redis;
        this.checkpoints = checkpoints;
        this.segmentedCourseEnabled = segmentedCourseEnabled;
        this.mqEnabled = mqEnabled;
    }

    public TraceStudioService(JdbcTemplate db, ObjectMapper mapper, @Nullable AttemptTraceService attemptTraces,
            @Nullable org.springframework.data.redis.core.StringRedisTemplate redis, PipelineCheckpointStore checkpoints,
            boolean segmentedCourseEnabled) {
        this(db, mapper, attemptTraces, redis, checkpoints, segmentedCourseEnabled, true);
    }

    public TraceStudioService(JdbcTemplate db, ObjectMapper mapper, @Nullable AttemptTraceService attemptTraces) {
        this(db, mapper, attemptTraces, null, new PipelineCheckpointStore(db), true, true);
    }

    public TraceStudioService(JdbcTemplate db, ObjectMapper mapper, @Nullable AttemptTraceService attemptTraces,
            @Nullable org.springframework.data.redis.core.StringRedisTemplate redis) {
        this(db, mapper, attemptTraces, redis, new PipelineCheckpointStore(db), true, true);
    }

    private static String scenarioAlias(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return "UNKNOWN";
        String value = raw.strip().replaceAll("\\s+", "_");
        if ("companion".equalsIgnoreCase(value)) return "COMPANION_CHAT";
        if ("review".equalsIgnoreCase(value)) return "INTERVIEW_REVIEW";
        return value.length() > 64 ? value.substring(0, 64) : value;
    }

    public static String normalizeScenario(@Nullable String raw) {
        return scenarioAlias(raw).replace('-', '_').toUpperCase(Locale.ROOT);
    }

    /** Persist sanitized numeric metrics for an attempt (zero raw text). */
    public void recordMetrics(AttemptMetricsInput input) {
        if (input == null || input.attemptId() == null || input.attemptId().isBlank() || input.ownerId() <= 0) {
            throw ApiError.bad("attemptId and ownerId are required");
        }
        // Canonicalize the scenario column at insertion, retaining the original slot binding.
        String scenario = scenarioAlias(input.scenario());
        String usageStatus = input.usageStatus() == null
                ? "UNREPORTED"
                : input.usageStatus().trim().toUpperCase(Locale.ROOT);
        if (!VALID_USAGE_STATUS.contains(usageStatus)) {
            throw ApiError.bad("usageStatus must be REPORTED, PARTIAL, or UNREPORTED");
        }
        // S8-04 (V41): unobserved usage and cap contraction persist as genuine SQL NULL.
        boolean unreported = "UNREPORTED".equals(usageStatus);
        Integer inputTokens = unreported || input.inputTokens() == null ? null : Math.max(0, input.inputTokens());
        Integer outputTokens = unreported || input.outputTokens() == null ? null : Math.max(0, input.outputTokens());
        Integer cachedTokens = unreported || input.cachedTokens() == null ? null : Math.max(0, input.cachedTokens());
        Double clampedRatio = "REPORTED".equals(usageStatus) && inputTokens != null && inputTokens > 0 && cachedTokens != null
                ? round4(Math.clamp((double) cachedTokens / inputTokens, 0.0, 1.0)) : null;
        var inline = immutableTraceCache.get(input.ownerId() + ":" + input.attemptId().trim());
        String explicitSpanStatus = normalizeSpanStatus(input.spanStatus());
        String resolvedSpanStatus = "VIDEO_ASR".equals(normalizeScenario(scenario))
                ? null
                : (explicitSpanStatus != null ? explicitSpanStatus
                        : (inline == null ? null : spanStatus(extractSpans(inline))));
        String breakdownJson = serializeBreakdown(input.contextBreakdown(), resolvedSpanStatus);
        String modelSlot = normalizeModelSlot(input.modelSlot());
        String reasoningEffort = normalizeReasoningEffort(input.reasoningEffort());
        Integer fittedOutputCap = normalizeFittedOutputCap(input.fittedOutputCap());
        Boolean capReduced = input.capReduced();
        boolean hasSlotMetadata = modelSlot != null || reasoningEffort != null || fittedOutputCap != null || capReduced != null;

        if (!hasSlotMetadata) {
            db.update(
                    "INSERT INTO pf_attempt_metrics(attempt_id, owner_id, scenario, ttft_ms, total_ms, input_tokens, "
                            + "output_tokens, cached_tokens, prefix_hit_ratio, usage_status, context_breakdown_json) "
                            + "VALUES(?,?,UPPER(REPLACE(?, '-', '_')),?,?,?,?,?,?,?,?) "
                            + "ON DUPLICATE KEY UPDATE scenario=VALUES(scenario), ttft_ms=VALUES(ttft_ms), "
                            + "total_ms=VALUES(total_ms), input_tokens=VALUES(input_tokens), "
                            + "output_tokens=VALUES(output_tokens), cached_tokens=VALUES(cached_tokens), "
                            + "prefix_hit_ratio=VALUES(prefix_hit_ratio), usage_status=VALUES(usage_status), "
                            + UPDATE_BREAKDOWN,
                    input.attemptId().trim(),
                    input.ownerId(),
                    scenario,
                    input.ttftMs(),
                    Math.max(0L, input.totalMs()),
                    inputTokens,
                    outputTokens,
                    cachedTokens,
                    clampedRatio,
                    usageStatus,
                    breakdownJson);
            return;
        }

        db.update(
                "INSERT INTO pf_attempt_metrics(attempt_id, owner_id, scenario, ttft_ms, total_ms, input_tokens, "
                        + "output_tokens, cached_tokens, prefix_hit_ratio, usage_status, context_breakdown_json, "
                        + "model_slot, reasoning_effort, fitted_output_cap, cap_reduced) "
                        + "VALUES(?,?,UPPER(REPLACE(?, '-', '_')),?,?,?,?,?,?,?,?,?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE scenario=VALUES(scenario), ttft_ms=VALUES(ttft_ms), "
                        + "total_ms=VALUES(total_ms), input_tokens=VALUES(input_tokens), "
                        + "output_tokens=VALUES(output_tokens), cached_tokens=VALUES(cached_tokens), "
                        + "prefix_hit_ratio=VALUES(prefix_hit_ratio), usage_status=VALUES(usage_status), "
                        + UPDATE_BREAKDOWN + ", "
                        + "model_slot=VALUES(model_slot), reasoning_effort=VALUES(reasoning_effort), "
                        + "fitted_output_cap=VALUES(fitted_output_cap), cap_reduced=VALUES(cap_reduced)",
                input.attemptId().trim(),
                input.ownerId(),
                scenario,
                input.ttftMs(),
                Math.max(0L, input.totalMs()),
                inputTokens,
                outputTokens,
                cachedTokens,
                clampedRatio,
                usageStatus,
                breakdownJson,
                modelSlot,
                reasoningEffort,
                fittedOutputCap,
                capReduced);
    }

    /** List the owner's 30 most recent runs with latency, usage, and prefix cache metrics. */
    public List<Map<String, Object>> listRecent(long ownerId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT m.attempt_id, m.scenario, m.ttft_ms, m.total_ms, m.input_tokens, m.output_tokens, "
                        + "m.cached_tokens, m.prefix_hit_ratio, m.usage_status, "
                        + "m.model_slot, m.reasoning_effort, m.fitted_output_cap, m.cap_reduced, m.created_at, "
                        + "t.job_id, t.span_count, t.tool_count, t.model_count, t.error_count, "
                        + "j.status AS job_status, t.object_key AS trace_object_key, " + SPAN_STATUS_SQL + " AS span_status "
                        + "FROM pf_attempt_metrics m "
                        + "LEFT JOIN pf_attempt_trace t ON t.attempt_id = m.attempt_id AND t.owner_id=m.owner_id "
                        + "LEFT JOIN pf_job j ON j.id = COALESCE(t.job_id, IF(m.scenario='VIDEO_ASR', m.attempt_id, NULL)) "
                        + "AND j.owner_id=m.owner_id "
                        + "WHERE m.owner_id=? "
                        + "ORDER BY m.created_at DESC, m.attempt_id DESC LIMIT ?",
                ownerId, RECENT_LIMIT);

        List<Map<String, Object>> fallbackRows = db.queryForList(
                "SELECT t.attempt_id, t.job_id, t.span_count, t.tool_count, t.model_count, t.error_count, "
                        + "t.total_ms, t.created_at, j.operation, j.status AS job_status, t.object_key AS trace_object_key "
                        + "FROM pf_attempt_trace t "
                        + "LEFT JOIN pf_attempt_metrics m ON m.attempt_id = t.attempt_id AND m.owner_id=t.owner_id "
                        + "LEFT JOIN pf_job j ON j.id = t.job_id AND j.owner_id=t.owner_id "
                        + "WHERE t.owner_id=? AND m.attempt_id IS NULL "
                        + "ORDER BY t.created_at DESC, t.attempt_id DESC LIMIT ?",
                ownerId, RECENT_LIMIT);

        List<Map<String, Object>> items = new ArrayList<>(rows.size() + fallbackRows.size());
        Set<String> seenAttemptIds = new HashSet<>();
        var allRows = new ArrayList<>(rows);
        allRows.addAll(fallbackRows);
        for (Map<String, Object> row : allRows) {
            String attemptId = String.valueOf(row.get("attempt_id"));
            if (!seenAttemptIds.add(attemptId)) continue;
            int errorCount = intOrZero(row.get("error_count"));
            RunOutcome outcome = summarizeRun(ownerId, row);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("attempt_id", attemptId);
            if (row.get("job_id") != null) item.put("job_id", row.get("job_id"));
            item.put("scenario", outcome.scenario());
            item.put("status", outcome.status());
            String rowUsageStatus = row.get("usage_status") == null ? "UNREPORTED" : String.valueOf(row.get("usage_status"));
            boolean rowUnreported = "UNREPORTED".equals(rowUsageStatus);
            item.put("ttft_ms", nullableLong(row.get("ttft_ms")));
            item.put("total_ms", longOrZero(row.get("total_ms")));
            item.put("input_tokens", rowUnreported ? null : nullableInt(row.get("input_tokens")));
            item.put("output_tokens", rowUnreported ? null : nullableInt(row.get("output_tokens")));
            item.put("cached_tokens", rowUnreported ? null : nullableInt(row.get("cached_tokens")));
            item.put("usage_status", rowUsageStatus);
            item.put("prefix_hit_ratio", cacheHitRatio(row));
            if (row.get("model_slot") != null) item.put("model_slot", row.get("model_slot"));
            if (row.get("reasoning_effort") != null) item.put("reasoning_effort", row.get("reasoning_effort"));
            if (row.get("fitted_output_cap") != null) item.put("fitted_output_cap", nullableInt(row.get("fitted_output_cap")));
            item.put("cap_reduced", nullableBoolean(row.get("cap_reduced")));
            item.put("span_count", intOrZero(row.get("span_count")));
            item.put("tool_count", intOrZero(row.get("tool_count")));
            item.put("model_count", intOrZero(row.get("model_count")));
            item.put("error_count", errorCount);
            if (row.get("created_at") != null) item.put("created_at", UtcTimestamps.format(row.get("created_at")));
            items.add(item);
        }
        items.sort((left, right) -> {
            String leftAt = left.get("created_at") == null ? "" : String.valueOf(left.get("created_at"));
            String rightAt = right.get("created_at") == null ? "" : String.valueOf(right.get("created_at"));
            int cmp = rightAt.compareTo(leftAt);
            if (cmp != 0) return cmp;
            return String.valueOf(right.get("attempt_id")).compareTo(String.valueOf(left.get("attempt_id")));
        });
        return items.size() > RECENT_LIMIT ? List.copyOf(items.subList(0, RECENT_LIMIT)) : items;
    }

    private static final int IMMUTABLE_TRACE_CACHE_MAX = 512;
    private final Map<String, Map<String, Object>> immutableTraceCache = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Map<String, Object>> eldest) {
                    return size() > IMMUTABLE_TRACE_CACHE_MAX;
                }
            });

    private static final String REDIS_INLINE_TRACE_PREFIX = "pf:trace:inline:";

    /** Pre-warm owner-scoped local + Redis (60s) trace cache right as an inline run completes while MinIO persists asynchronously. */
    public void cacheInlineSpans(long ownerId, String attemptId, String scenario, List<Map<String, Object>> spans) {
        if (ownerId <= 0 || attemptId == null || attemptId.isBlank() || spans == null || spans.isEmpty()) {
            return;
        }
        try {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("kind", "meta");
            meta.put("schema", 2);
            meta.put("scenario", scenario == null || scenario.isBlank() ? "AGENT" : normalizeScenario(scenario));
            List<JsonNode> spanNodes = new ArrayList<>(spans.size());
            for (Map<String, Object> s : spans) {
                spanNodes.add(mapper.valueToTree(s));
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("meta", meta);
            payload.put("spans", spanNodes);
            String key = ownerId + ":" + attemptId.trim();
            immutableTraceCache.put(key, payload);
            if (redis != null) {
                try {
                    redis.opsForValue().set(
                            REDIS_INLINE_TRACE_PREFIX + key,
                            mapper.writeValueAsString(payload),
                            java.time.Duration.ofSeconds(60));
                } catch (Exception ignored) {
                    // Best-effort multi-instance Redis bridge.
                }
            }
        } catch (Exception ignored) {
            // Cache pre-warm is best-effort; MinIO remains the durable backing store.
        }
    }

    @SuppressWarnings("unchecked")
    @Nullable
    private Map<String, Object> readInlineTraceFromRedis(String cacheKey) {
        if (redis == null) {
            return null;
        }
        try {
            String raw = redis.opsForValue().get(REDIS_INLINE_TRACE_PREFIX + cacheKey);
            if (raw == null || raw.isBlank()) {
                return null;
            }
            JsonNode tree = mapper.readTree(raw);
            JsonNode metaNode = tree.path("meta");
            JsonNode spansNode = tree.path("spans");
            if (!spansNode.isArray()) {
                return null;
            }
            Map<String, Object> meta = mapper.convertValue(metaNode, Map.class);
            List<JsonNode> spans = new ArrayList<>(spansNode.size());
            for (JsonNode n : spansNode) {
                spans.add(n);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("meta", meta == null ? Map.of() : meta);
            payload.put("spans", spans);
            return payload;
        } catch (Exception ignored) {
            return null;
        }
    }

    @Nullable
    private Map<String, Object> loadTrace(long ownerId, String attemptId, @Nullable Map<String, Object> row)
            throws Exception {
        String key = ownerId + ":" + attemptId;
        Map<String, Object> payload = immutableTraceCache.get(key);
        if (payload != null) return payload;
        payload = readInlineTraceFromRedis(key);
        boolean metricsOnly = row != null && row.containsKey("trace_object_key")
                && row.get("trace_object_key") == null && row.get("trace_created_at") == null;
        if (payload == null && !metricsOnly) payload = readSpansIfAvailable(attemptId, ownerId);
        if (payload != null) immutableTraceCache.put(key, payload);
        return payload;
    }

    private record RunOutcome(String scenario, String status) {}

    private record NarrationProjection(
            NarrationSnapshot narration, List<JsonNode> spans, Object jobStatus, boolean unknownLedger) {}

    private RunOutcome summarizeRun(long ownerId, Map<String, Object> row) {
        String rawScenario = (String) row.get("scenario");
        String attemptId = row.get("attempt_id") instanceof String id ? id : null;
        String preliminary = rawScenario != null ? normalizeScenario(rawScenario)
                : (row.get("operation") != null ? normalizeScenario((String) row.get("operation")) : null);
        Map<String, Object> payload = null;
        String observed = null;
        // Legacy rows and trace-only writes have no summary. Use the same owner-checked source as detail.
        if (!"VIDEO_ASR".equals(preliminary) && row.get("span_status") == null && attemptId != null) {
            try {
                payload = loadTrace(ownerId, attemptId, row);
                if (rawScenario == null) rawScenario = (String) extractMeta(payload).get("scenario");
                observed = observedStatus(row, payload, extractSpans(payload));
            } catch (Exception failure) {
                log.warn("trace_summary_unavailable attempt_id={} type={}", attemptId, failure.getClass().getSimpleName());
                observed = "INCOMPLETE";
            }
        }
        String scenario = normalizeScenario(rawScenario == null ? (String) row.get("operation") : rawScenario);
        if ("VIDEO_ASR".equals(scenario)) {
            return new RunOutcome(scenario, summarizeVideoAsrStatus(ownerId, row, attemptId, payload));
        }
        return new RunOutcome(scenario, deriveUnifiedStatus(row.get("job_status"), intOrZero(row.get("error_count")),
                row.get("span_status"), observed, scenario));
    }

    private String summarizeVideoAsrStatus(long ownerId, Map<String, Object> row,
            @Nullable String attemptId, @Nullable Map<String, Object> cachedPayload) {
        Object linkedJob = row.get("job_id");
        if (linkedJob == null) linkedJob = extractMeta(cachedPayload).get("job_id");
        if (linkedJob == null) linkedJob = attemptId;
        String resolvedJobId = linkedJob == null ? null : String.valueOf(linkedJob);
        Object jobStatus = row.get("job_status");
        List<Map<String, Object>> ledgerRows = resolvedJobId == null
                ? List.of()
                : DurableCallLedgerService.callsByJob(db, ownerId, resolvedJobId, attemptId);
        boolean unknownLedger = hasUnknownLedgerCall(ledgerRows, resolvedJobId, attemptId);
        if (resolvedJobId != null && (isActiveJobStatus(jobStatus) || "FAILED".equals(jobStatus)
                || unknownLedger || jobStatus == null)) {
            Map<String, Object> job = loadNarrationJobOrNull(resolvedJobId, ownerId);
            if (job != null) {
                return projectNarrationStatus(job, resolvedJobId, ledgerRows, longOrZero(row.get("total_ms")));
            }
            if ("FAILED".equals(jobStatus) || unknownLedger) {
                return "FAILED";
            }
            if (isActiveJobStatus(jobStatus)) {
                return String.valueOf(jobStatus);
            }
        }
        String observed = null;
        if (row.get("span_status") == null && attemptId != null) {
            try {
                Map<String, Object> payload = cachedPayload != null ? cachedPayload : loadTrace(ownerId, attemptId, row);
                observed = observedStatus(row, payload, extractSpans(payload));
            } catch (Exception failure) {
                log.warn("trace_summary_unavailable attempt_id={} type={}", attemptId, failure.getClass().getSimpleName());
                observed = "INCOMPLETE";
            }
        }
        return deriveUnifiedStatus(jobStatus, intOrZero(row.get("error_count")),
                row.get("span_status"), observed, "VIDEO_ASR");
    }

    private static boolean isActiveJobStatus(@Nullable Object status) {
        return "QUEUED".equals(status) || "RUNNING".equals(status);
    }

    private static boolean hasUnknownLedgerCall(List<Map<String, Object>> ledgerRows,
            @Nullable String jobId, @Nullable String attemptId) {
        for (Map<String, Object> call : ledgerRows) {
            Object callJobId = call.get("job_id");
            boolean matches = (jobId != null && jobId.equals(callJobId))
                    || (callJobId == null && attemptId != null && attemptId.equals(call.get("attempt_id")));
            if (matches && ("UNKNOWN".equals(call.get("state")) || "UNKNOWN_CHARGED".equals(call.get("state")))) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private static String observedStatus(Map<String, Object> row, @Nullable Map<String, Object> payload,
            List<JsonNode> spans) {
        if (payload == null && spans.isEmpty() && row.get("span_status") == null
                && row.get("trace_object_key") != null && intOrZero(row.get("span_count")) > 0) {
            return "INCOMPLETE";
        }
        return spanStatus(spans);
    }

    /**
     * Read complete owner-verified diagnostics for one attempt: execution DAG/timeline,
     * TTFT vs generation latency split, context composition percentages, and token/prefix metrics.
     */
    public Map<String, Object> getDetail(long ownerId, String attemptId) throws Exception {
        if (attemptId == null || attemptId.isBlank() || attemptId.length() > 64) {
            throw ApiError.missing();
        }
        String cleanAttemptId = attemptId.trim();

        // Consolidated single-join metadata query (replaces 4 separate lookups per trace detail request).
        List<Map<String, Object>> metricsRows = db.queryForList(
                "SELECT m.attempt_id, m.owner_id, m.scenario, m.ttft_ms, m.total_ms, m.input_tokens, "
                        + "m.output_tokens, m.cached_tokens, m.prefix_hit_ratio, m.usage_status, "
                        + "m.context_breakdown_json, m.model_slot, m.reasoning_effort, "
                        + "m.fitted_output_cap, m.cap_reduced, m.created_at, "
                        + "t.error_count, t.span_count, " + SPAN_STATUS_SQL + " AS span_status, "
                        + "t.job_id AS trace_job_id, t.created_at AS trace_created_at, t.object_key AS trace_object_key, "
                        + "j.id AS job_id, j.status AS job_status, j.failure_code AS job_failure_code, "
                        + "j.created_at AS job_created_at, j.updated_at AS job_updated_at, "
                        + "o.id AS outbox_id, "
                        + "o.created_at AS outbox_created_at, o.delivered_at AS outbox_delivered_at, "
                        + "o.dead_lettered_at AS outbox_dead_lettered_at "
                        + "FROM pf_attempt_metrics m "
                        + "LEFT JOIN pf_attempt_trace t ON t.attempt_id = m.attempt_id AND t.owner_id=m.owner_id "
                        + "LEFT JOIN pf_job j ON j.id = t.job_id AND j.owner_id=m.owner_id "
                        + "LEFT JOIN pf_outbox o ON o.job_id = j.id "
                        + "WHERE m.attempt_id=? LIMIT 1",
                cleanAttemptId);

        Map<String, Object> metricsRow = null;
        if (!metricsRows.isEmpty()) {
            Map<String, Object> candidate = metricsRows.getFirst();
            // Foreign owner receives the exact same 404 as a non-existent attempt.
            if (!(candidate.get("owner_id") instanceof Number ownerNum) || ownerNum.longValue() != ownerId) {
                throw ApiError.missing();
            }
            metricsRow = candidate;
        }

        Map<String, Object> tracePayload = loadTrace(ownerId, cleanAttemptId, metricsRow);
        List<JsonNode> spans = extractSpans(tracePayload);
        Map<String, Object> traceMeta = extractMeta(tracePayload);
        String scenario = normalizeScenario((String) (metricsRow == null ? traceMeta.get("scenario")
                : metricsRow.get("scenario")));
        // The task id is already visible during admission, before the first span can be persisted.
        Map<String, Object> narrationJob = null;
        if (metricsRow == null && tracePayload == null) {
            narrationJob = loadNarrationJob(cleanAttemptId, ownerId);
            scenario = "VIDEO_ASR";
        }
        Object linkedJob = metricsRow == null ? null : metricsRow.get("trace_job_id");
        if (linkedJob == null && metricsRow != null) linkedJob = metricsRow.get("job_id");
        if (linkedJob == null) linkedJob = traceMeta.get("job_id");
        if (linkedJob == null && "VIDEO_ASR".equals(scenario)) linkedJob = cleanAttemptId;
        String resolvedJobId = linkedJob == null ? null : linkedJob.toString();
        List<Map<String, Object>> ledgerRawRows = DurableCallLedgerService.callsByJob(db, ownerId, resolvedJobId, cleanAttemptId);
        if (resolvedJobId == null && !ledgerRawRows.isEmpty() && ledgerRawRows.getFirst().get("job_id") != null) {
            resolvedJobId = String.valueOf(ledgerRawRows.getFirst().get("job_id"));
            ledgerRawRows = DurableCallLedgerService.callsByJob(db, ownerId, resolvedJobId, cleanAttemptId);
        }

        Long ttftMs = metricsRow == null ? null : nullableLong(metricsRow.get("ttft_ms"));
        long totalMs = metricsRow != null
                ? longOrZero(metricsRow.get("total_ms"))
                : longOrZero(traceMeta.get("total_ms"));
        Long generationMs = ttftMs == null ? null : Math.max(0L, totalMs - ttftMs);
        Double ttftRatio = (totalMs > 0 && ttftMs != null) ? round4((double) ttftMs / totalMs) : null;

        String usageStatus = metricsRow == null || metricsRow.get("usage_status") == null
                ? "UNREPORTED"
                : String.valueOf(metricsRow.get("usage_status")).trim().toUpperCase(Locale.ROOT);
        boolean detailUnreported = "UNREPORTED".equals(usageStatus);
        Integer inputTokens = metricsRow == null || detailUnreported ? null : nullableInt(metricsRow.get("input_tokens"));
        Integer outputTokens = metricsRow == null || detailUnreported ? null : nullableInt(metricsRow.get("output_tokens"));
        Integer cachedTokens = metricsRow == null || detailUnreported ? null : nullableInt(metricsRow.get("cached_tokens"));
        Integer totalTokens = inputTokens != null && outputTokens != null ? inputTokens + outputTokens : null;
        Double prefixHitRatio = metricsRow == null ? null : cacheHitRatio(metricsRow);

        NarrationSnapshot narration = null;
        NarrationProjection narrationProjection = null;
        Object jobStatus = metricsRow == null ? null : metricsRow.get("job_status");
        if (metricsRow == null && linkedJob != null && !"VIDEO_ASR".equals(scenario)) {
            var jobs = db.queryForList("SELECT status FROM pf_job WHERE id=? AND owner_id=?", linkedJob, ownerId);
            if (!jobs.isEmpty()) jobStatus = jobs.getFirst().get("status");
        }
        if ("VIDEO_ASR".equals(scenario) && resolvedJobId != null) {
            var job = narrationJob == null ? loadNarrationJob(resolvedJobId, ownerId) : narrationJob;
            narrationProjection = projectNarration(job, resolvedJobId, ledgerRawRows, totalMs);
            jobStatus = narrationProjection.jobStatus();
            narration = narrationProjection.narration();
            // Inline snapshots are mutable across workers. Project the current DAG even on an older cache hit.
            if (!narrationProjection.spans().isEmpty()) {
                spans = narrationProjection.spans();
            }
        }
        Map<String, Object> dag = buildExecutionDag(spans);
        Map<String, Object> summary = metricsRow == null ? traceMeta : metricsRow;
        String status = narrationProjection != null
                ? deriveNarrationStatus(narrationProjection)
                : deriveUnifiedStatus(jobStatus, intOrZero(summary.get("error_count")),
                        summary.get("span_status"), observedStatus(summary, tracePayload, spans), scenario);
        String deliveryPath = resolveDeliveryPath(ownerId, resolvedJobId, metricsRow, jobStatus);
        String failureCode = metricsRow == null ? null : nullableText(metricsRow.get("job_failure_code"));
        if (failureCode == null && metricsRow != null) failureCode = nullableText(metricsRow.get("failure_code"));
        if (failureCode == null && narrationJob != null) failureCode = nullableText(narrationJob.get("failure_code"));

        Long modelDurationMs = sumModelSpanMs(spans);
        Long modelDecodeMs = (modelDurationMs != null && ttftMs != null && modelDurationMs >= ttftMs)
                ? Long.valueOf(Math.max(0L, modelDurationMs - ttftMs))
                : generationMs;

        Map<String, Object> latency = new LinkedHashMap<>();
        latency.put("ttft_ms", ttftMs);
        latency.put("generation_ms", generationMs);
        latency.put("model_decode_ms", modelDecodeMs);
        latency.put("total_ms", totalMs);
        latency.put("ttft_ratio", ttftRatio);
        Double decodeTps = (outputTokens != null && outputTokens > 0 && modelDecodeMs != null && modelDecodeMs > 0)
                ? round2((outputTokens * 1000.0) / modelDecodeMs)
                : null;
        latency.put("decode_tokens_per_sec", decodeTps);

        Map<String, Object> tokens = new LinkedHashMap<>();
        tokens.put("input_tokens", inputTokens);
        tokens.put("output_tokens", outputTokens);
        tokens.put("total_tokens", totalTokens);
        tokens.put("cached_tokens", cachedTokens);
        tokens.put("prefix_hit_ratio", prefixHitRatio);
        tokens.put("usage_status", usageStatus);

        Map<String, Object> breakdown = parseContextBreakdown(
                metricsRow == null ? null : (String) metricsRow.get("context_breakdown_json"));

        Object rawModelSlot = metricsRow == null ? traceMeta.get("model_slot") : metricsRow.get("model_slot");
        String modelSlot = rawModelSlot == null ? null : String.valueOf(rawModelSlot);
        String reasoningEffort = metricsRow == null || metricsRow.get("reasoning_effort") == null
                ? null
                : String.valueOf(metricsRow.get("reasoning_effort"));
        Integer fittedOutputCap = metricsRow == null ? null : nullableInt(metricsRow.get("fitted_output_cap"));
        Boolean capReduced = metricsRow == null ? null : nullableBoolean(metricsRow.get("cap_reduced"));

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("attempt_id", cleanAttemptId);
        if (resolvedJobId != null) detail.put("job_id", resolvedJobId);
        detail.put("scenario", scenario);
        detail.put("model_slot", modelSlot);
        detail.put("reasoning_effort", reasoningEffort);
        detail.put("fitted_output_cap", fittedOutputCap);
        detail.put("cap_reduced", capReduced);
        detail.put("status", status);
        detail.put("spans_available", tracePayload != null || !spans.isEmpty());
        if (metricsRow != null && metricsRow.get("created_at") != null) {
            detail.put("created_at", UtcTimestamps.format(metricsRow.get("created_at")));
        } else if (traceMeta.get("created_at") != null) {
            detail.put("created_at", UtcTimestamps.format(traceMeta.get("created_at")));
        }
        detail.put("latency", latency);
        detail.put("tokens", tokens);
        detail.put("context_breakdown", breakdown);
        detail.put("timeline", dag.get("nodes"));
        detail.put("dag", dag);
        detail.put("planned_tool_calls", dag.get("planned_tool_calls"));
        detail.put("executed_tool_calls", dag.get("executed_tool_calls"));
        detail.put("interrupted_tool_calls", dag.get("interrupted_tool_calls"));
        detail.put("not_executed_tool_calls", dag.get("not_executed_tool_calls"));
        detail.put("blocked_tool_calls", dag.get("blocked_tool_calls"));
        detail.put("skipped_tool_calls", dag.get("skipped_tool_calls"));
        detail.put("tool_plan", dag.get("tool_plan"));
        Map<String, Object> stageBreakdown = stageBreakdown(ownerId, cleanAttemptId, metricsRow, tracePayload, spans, ledgerRawRows);
        stageBreakdown.put("delivery_path", deliveryPath);
        detail.put("stage_breakdown", stageBreakdown);
        detail.put("delivery_path", deliveryPath);
        detail.put("call_ledger", toCallLedgerViews(ledgerRawRows));
        if (narration != null) narration.addTo(detail, resolvedJobId);
        detail.put("lifecycle_envelope", buildLifecycleEnvelope(
                scenario, modelSlot, resolvedJobId, deliveryPath, status, totalMs, ttftMs, usageStatus,
                ownerId, cleanAttemptId, failureCode, spans, narration, ledgerRawRows));
        return detail;
    }

    private String resolveDeliveryPath(long ownerId, @Nullable String jobId,
            @Nullable Map<String, Object> metricsRow, @Nullable Object jobStatus) {
        Map<String, Object> delivery = metricsRow;
        boolean outboxColumnsMissing = delivery == null
                || (!delivery.containsKey("outbox_id") && !delivery.containsKey("outbox_created_at"));
        if (outboxColumnsMissing && jobId != null && !jobId.isBlank()) {
            List<Map<String, Object>> rows = db.queryForList("""
                    SELECT j.status AS job_status, o.id AS outbox_id,
                           o.created_at AS outbox_created_at,
                           o.delivered_at AS outbox_delivered_at,
                           o.dead_lettered_at AS outbox_dead_lettered_at
                    FROM pf_job j LEFT JOIN pf_outbox o ON o.job_id=j.id
                    WHERE j.id=? AND j.owner_id=? LIMIT 1
                    """, jobId, ownerId);
            if (!rows.isEmpty()) {
                delivery = rows.getFirst();
                if (jobStatus == null) jobStatus = delivery.get("job_status");
            }
        }
        if (delivery != null && delivery.get("outbox_delivered_at") != null) {
            return "BROKER_ACK";
        }
        if (delivery != null && delivery.get("outbox_dead_lettered_at") != null) {
            return "DEAD_LETTERED";
        }
        boolean outboxPresent = delivery != null
                && (delivery.get("outbox_id") != null || delivery.get("outbox_created_at") != null);
        if (!outboxPresent || jobId == null || jobId.isBlank()) {
            return "DIRECT";
        }
        String status = jobStatus == null ? null : String.valueOf(jobStatus);
        if (status != null && Set.of("RUNNING", "SUCCEEDED", "FAILED", "CANCELLED").contains(status)) {
            return mqEnabled ? "RECOVERY_CONSUMED" : "LOCAL_CONSUMED";
        }
        if ("QUEUED".equals(status)) {
            return mqEnabled ? "BROKER_PENDING" : "LOCAL_QUEUED";
        }
        return "DIRECT";
    }

    private Map<String, Object> buildLifecycleEnvelope(
            String scenario, @Nullable String modelSlot, @Nullable String jobId, String deliveryPath,
            String status, long totalMs, @Nullable Long ttftMs, String usageStatus,
            long ownerId, String attemptId, @Nullable String failureCode,
            List<JsonNode> spans,
            @Nullable NarrationSnapshot narration, List<Map<String, Object>> ledgerRows) {
        Map<String, Object> prepared = new LinkedHashMap<>();
        prepared.put("scenario", scenario);
        prepared.put("model_slot", modelSlot);
        prepared.put("job_id", jobId);
        prepared.put("delivery_path", deliveryPath);
        prepared.put("policy_bound", jobId != null);

        List<WindowStage> stages = narration == null ? List.of() : narration.stages();
        int unitCount = stages.isEmpty() ? 1 : stages.size();
        int completedUnits = 0;
        int failedUnits = 0;
        int unknownUnits = 0;
        if (stages.isEmpty()) {
            if ("SUCCEEDED".equals(status)) {
                completedUnits = 1;
            } else if ("UNKNOWN".equals(status)) {
                unknownUnits = 1;
            } else if (!"DIRECT".equals(deliveryPath) || !"SUCCEEDED".equals(status)) {
                failedUnits = 1;
            }
        } else {
            for (WindowStage stage : stages) {
                switch (stage.status()) {
                    case "COMPLETED" -> completedUnits++;
                    case "UNKNOWN" -> unknownUnits++;
                    case "FAILED" -> failedUnits++;
                    default -> {
                        // Pending, running, and not-executed windows remain incomplete without being failed.
                    }
                }
            }
        }
        Map<String, Object> execution = new LinkedHashMap<>();
        execution.put("status", status);
        execution.put("total_ms", totalMs);
        execution.put("ttft_ms", ttftMs);
        execution.put("unit_count", unitCount);
        execution.put("completed_units", completedUnits);
        execution.put("failed_units", failedUnits);
        execution.put("unknown_units", unknownUnits);

        long unknownLedgerCalls = ledgerRows.stream()
                .filter(row -> "UNKNOWN".equals(row.get("state")) || "UNKNOWN_CHARGED".equals(row.get("state")))
                .count();
        boolean providerUnknown = unknownLedgerCalls > 0 || unknownUnits > 0;
        boolean incomplete = "INCOMPLETE".equals(status) || stages.stream().anyMatch(stage ->
                Set.of("PENDING", "RUNNING", "NOT_EXECUTED").contains(stage.status()));
        boolean securityBlocked = "BLOCKED".equals(status) || scenario.endsWith("_BLOCKED")
                || spans.stream().anyMatch(span -> "blocked".equalsIgnoreCase(span.path("status").asText()))
                || (failureCode != null && (failureCode.startsWith("SECURITY")
                        || "VIDEO_WITHDRAWN".equals(failureCode) || "WITHDRAWN".equals(failureCode)));
        boolean videoAsr = "VIDEO_ASR".equals(scenario);
        boolean captionsPublished = narration != null && narration.published();
        boolean publishEligible = "SUCCEEDED".equals(status) && !providerUnknown
                && (!videoAsr || captionsPublished);
        String blockedReason = null;
        String evidenceStatus;
        if (securityBlocked) {
            evidenceStatus = "BLOCKED";
            blockedReason = "SECURITY_BLOCKED";
        } else if (providerUnknown) {
            evidenceStatus = "PARTIAL";
            blockedReason = "PROVIDER_OUTCOME_UNKNOWN";
        } else if (videoAsr && "SUCCEEDED".equals(status) && !captionsPublished) {
            evidenceStatus = "PARTIAL";
            blockedReason = "CAPTIONS_NOT_PUBLISHED";
        } else if (incomplete) {
            evidenceStatus = "PARTIAL";
            blockedReason = "INCOMPLETE_TRACE";
        } else if ("SUCCEEDED".equals(status)) {
            evidenceStatus = "VERIFIED";
        } else {
            evidenceStatus = "UNVERIFIED";
            blockedReason = "EXECUTION_FAILED";
        }
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("status", evidenceStatus);
        evidence.put("publish_eligible", publishEligible);
        evidence.put("blocked_reason", blockedReason);

        String normalizedUsage = lifecycleUsageStatus(usageStatus, narration, ledgerRows);
        if (providerUnknown) normalizedUsage = "PARTIAL";
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("status", normalizedUsage);
        usage.put("response_model_recorded", hasResponseModelRecorded(
                ownerId, jobId, attemptId, ledgerRows, spans));
        usage.put("ledger_unknown_calls", unknownLedgerCalls);

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("prepared", prepared);
        envelope.put("execution", execution);
        envelope.put("evidence_completion", evidence);
        envelope.put("usage", usage);
        return envelope;
    }

    private static String lifecycleUsageStatus(String baseStatus, @Nullable NarrationSnapshot narration,
            List<Map<String, Object>> ledgerRows) {
        String candidate = baseStatus;
        if (narration != null && narration.summary().get("usage_status") != null) {
            candidate = String.valueOf(narration.summary().get("usage_status"));
        } else if (!ledgerRows.isEmpty()) {
            boolean reported = false;
            boolean partial = false;
            for (Map<String, Object> row : ledgerRows) {
                String status = String.valueOf(row.get("usage_status"));
                if ("REPORTED".equals(status)) reported = true;
                if ("ESTIMATED".equals(status) || "UNKNOWN".equals(status)) partial = true;
            }
            if (reported && !partial) candidate = "REPORTED";
            if (partial) candidate = "PARTIAL";
        }
        return switch (candidate) {
            case "REPORTED" -> "REPORTED";
            case "PARTIAL", "ESTIMATED" -> "PARTIAL";
            default -> "UNREPORTED";
        };
    }

    private boolean hasResponseModelRecorded(long ownerId, @Nullable String jobId, String attemptId,
            List<Map<String, Object>> ledgerRows, List<JsonNode> spans) {
        for (Map<String, Object> row : ledgerRows) {
            if (isRecordedModel(row.get("response_model"))) return true;
        }
        List<Map<String, Object>> usageRows = db.queryForList("""
                SELECT s.response_model
                FROM pf_agent_usage_slot s JOIN pf_agent_call_ledger c ON c.call_id=s.call_id
                WHERE c.owner_id=? AND (c.job_id=? OR c.attempt_id=?)
                """, ownerId, jobId, attemptId);
        for (Map<String, Object> row : usageRows) {
            if (isRecordedModel(row.get("response_model"))) return true;
        }
        for (JsonNode span : spans) {
            if ("model".equalsIgnoreCase(span.path("type").asText())
                    && isRecordedModel(span.path("response_model").asText(null))) return true;
        }
        return false;
    }

    private static boolean isRecordedModel(@Nullable Object value) {
        if (value == null) return false;
        String model = String.valueOf(value).trim();
        return !model.isEmpty() && !"unrecorded".equalsIgnoreCase(model);
    }

    private Map<String, Object> loadNarrationJob(String jobId, long ownerId) {
        Map<String, Object> job = loadNarrationJobOrNull(jobId, ownerId);
        if (job == null) throw ApiError.missing();
        return job;
    }

    @Nullable
    private Map<String, Object> loadNarrationJobOrNull(String jobId, long ownerId) {
        var jobs = db.queryForList("SELECT j.status,j.epoch,j.result_json,j.failure_code, "
                + "CASE WHEN v.source_version=j.media_version AND v.status='DRAFT' AND v.owner_id=j.owner_id "
                + "THEN v.duration_ms END AS current_duration FROM pf_job j JOIN pf_public_video v ON v.id=j.media_id "
                + "WHERE j.id=? AND j.owner_id=? AND j.operation='VIDEO_ASR' AND j.subject_kind='PUBLIC_VIDEO'",
                jobId, ownerId);
        return jobs.size() == 1 ? jobs.getFirst() : null;
    }

    private NarrationProjection projectNarration(Map<String, Object> job, String taskId,
            List<Map<String, Object>> ledgerRawRows, long totalMs) throws Exception {
        Object jobStatus = job.get("status");
        Long duration = nullableLong(job.get("current_duration"));
        JsonNode result = job.get("result_json") == null ? null : mapper.readTree((String) job.get("result_json"));
        var calls = ledgerRawRows.stream().filter(row -> taskId.equals(row.get("job_id"))).toList();
        NarrationSnapshot narration = PipelineCheckpointStore.readNarration(mapper, checkpoints, taskId,
                String.valueOf(jobStatus), result, PipelineCheckpointStore.windows(duration, segmentedCourseEnabled),
                longOrZero(job.get("epoch")), calls);
        List<JsonNode> projectedSpans = narration.stages().isEmpty()
                ? List.of()
                : narrationSpans(narration.stages(), narration.published(), totalMs, (String) job.get("failure_code"))
                        .stream().map(mapper::<JsonNode>valueToTree).toList();
        boolean unknownLedger = hasUnknownLedgerCall(ledgerRawRows, taskId, taskId);
        return new NarrationProjection(narration, projectedSpans, jobStatus, unknownLedger);
    }

    private String deriveNarrationStatus(NarrationProjection projection) {
        if (!projection.spans().isEmpty()) {
            int projectedErrors = 0;
            for (JsonNode span : projection.spans()) {
                if ("error".equalsIgnoreCase(span.path("status").asText())) {
                    projectedErrors++;
                }
            }
            return deriveUnifiedStatus(projection.jobStatus(), projectedErrors, null,
                    spanStatus(projection.spans()), "VIDEO_ASR");
        }
        if (projection.unknownLedger()) {
            return "FAILED";
        }
        return deriveUnifiedStatus(projection.jobStatus(), 0, null, null, "VIDEO_ASR");
    }

    private String projectNarrationStatus(Map<String, Object> job, String taskId,
            List<Map<String, Object>> ledgerRows, long totalMs) {
        try {
            return deriveNarrationStatus(projectNarration(job, taskId, ledgerRows, totalMs));
        } catch (Exception failure) {
            log.warn("video_asr_projection_failed job_id={} type={}", taskId, failure.getClass().getSimpleName());
            if ("FAILED".equals(job.get("status")) || hasUnknownLedgerCall(ledgerRows, taskId, taskId)) {
                return "FAILED";
            }
            return "INCOMPLETE";
        }
    }

    public static List<Map<String, Object>> narrationSpans(List<WindowStage> stages, boolean published,
            long totalMs, @Nullable String failureCode) {
        List<Map<String, Object>> spans = new ArrayList<>(stages.size() + 1);
        int failedSeq = 0;
        for (var stage : stages) {
            int seq = spans.size() + 1;
            Map<String, Object> span = new LinkedHashMap<>();
            span.put("seq", seq);
            span.put("type", "tool");
            span.put("name", "window_" + stage.window().index());
            span.put("at_ms", stage.atMs());
            span.put("duration_ms", stage.durationMs());
            switch (stage.status()) {
                case "COMPLETED" -> {
                    span.put("status", "ok");
                    if (stage.reused()) span.put("cache_state", "HIT");
                }
                case "FAILED", "UNKNOWN" -> {
                    span.put("status", "error");
                    span.put("error_code", "UNKNOWN".equals(stage.status())
                            ? "PROVIDER_OUTCOME_UNKNOWN" : WindowStage.safeCode(stage.failureCode()));
                    if (failedSeq == 0) failedSeq = seq;
                }
                case "RUNNING" -> span.put("status", "running");
                default -> notExecuted(span, failedSeq, "NOT_EXECUTED");
            }
            spans.add(span);
        }
        Map<String, Object> publish = new LinkedHashMap<>();
        publish.put("seq", spans.size() + 1);
        publish.put("type", "gate");
        publish.put("name", "publish_captions");
        publish.put("at_ms", totalMs);
        publish.put("duration_ms", 0L);
        if (published) {
            publish.put("status", "ok");
        } else {
            boolean cancelled = "CANCELLED".equals(failureCode) || "ASR_CANCELLED".equals(failureCode);
            notExecuted(publish, failedSeq, cancelled ? "USER_CANCELLED" : "NOT_EXECUTED");
        }
        spans.add(publish);
        return spans;
    }

    private static void notExecuted(Map<String, Object> span, int failedSeq, String reason) {
        span.put("status", "not_executed");
        span.put("reason_code", reason);
        if (failedSeq > 0) span.put("blocked_by", "span-" + failedSeq);
    }

    /**
     * Return the six pipeline stage durations only when both endpoints are durable. A missing
     * timestamp stays null so the diagnostic view never turns an absent event into a made-up zero.
     */
    private Map<String, Object> stageBreakdown(
            long ownerId,
            String attemptId,
            @Nullable Map<String, Object> metricsRow,
            @Nullable Map<String, Object> tracePayload,
            List<JsonNode> spans,
            List<Map<String, Object>> ledgerRawRows) {
        Map<String, Long> result = new LinkedHashMap<>();
        result.put("accept", null);
        result.put("dispatch", null);
        result.put("claim", null);
        result.put("model", null);
        result.put("validate", null);
        result.put("publish", null);

        Map<String, Object> traceMeta = extractMeta(tracePayload);
        String resolvedJobId = traceMeta.get("job_id") == null ? null : String.valueOf(traceMeta.get("job_id"));
        Long traceAt = timestampMillis(traceMeta.get("created_at"));

        if (metricsRow != null) {
            if (resolvedJobId == null && metricsRow.get("trace_job_id") != null) {
                resolvedJobId = String.valueOf(metricsRow.get("trace_job_id"));
            }
            if (traceAt == null) {
                traceAt = timestampMillis(metricsRow.get("trace_created_at"));
            }
        } else {
            List<Map<String, Object>> traceRows = db.queryForList(
                    "SELECT job_id, created_at FROM pf_attempt_trace WHERE attempt_id=? AND owner_id=? LIMIT 1",
                    attemptId, ownerId);
            if (!traceRows.isEmpty()) {
                if (resolvedJobId == null && traceRows.getFirst().get("job_id") != null) {
                    resolvedJobId = String.valueOf(traceRows.getFirst().get("job_id"));
                }
                if (traceAt == null) {
                    traceAt = timestampMillis(traceRows.getFirst().get("created_at"));
                }
            }
        }

        Long claimAt = null;
        if (!ledgerRawRows.isEmpty()) {
            Map<String, Object> firstLedger = ledgerRawRows.getFirst();
            if (resolvedJobId == null && firstLedger.get("job_id") != null) {
                resolvedJobId = String.valueOf(firstLedger.get("job_id"));
            }
            claimAt = timestampMillis(firstLedger.get("created_at"));
        }

        Long resultAt = null;
        Long jobUpdatedAt = null;
        String jobStatus = null;
        if (resolvedJobId != null && !resolvedJobId.isBlank()) {
            List<Map<String, Object>> reviewRows = db.queryForList(
                    "SELECT r.job_id, r.created_at FROM pf_review_result r JOIN pf_job j ON j.id=r.job_id WHERE r.attempt_id=? AND j.owner_id=? LIMIT 1",
                    attemptId, ownerId);
            if (!reviewRows.isEmpty()) {
                resultAt = timestampMillis(reviewRows.getFirst().get("created_at"));
            }
            if (metricsRow != null && metricsRow.get("job_created_at") != null) {
                result.put("accept", elapsed(metricsRow.get("job_created_at"), metricsRow.get("outbox_created_at")));
                result.put("dispatch", elapsed(metricsRow.get("outbox_created_at"), metricsRow.get("outbox_delivered_at")));
                result.put("claim", elapsed(timestampMillis(metricsRow.get("outbox_delivered_at")), claimAt));
                jobUpdatedAt = timestampMillis(metricsRow.get("job_updated_at"));
                jobStatus = metricsRow.get("job_status") == null ? null : String.valueOf(metricsRow.get("job_status"));
            } else {
                List<Map<String, Object>> jobRows = db.queryForList("""
                        SELECT j.created_at AS accepted_at, j.updated_at AS job_updated_at, j.status AS job_status,
                               o.created_at AS dispatch_at, o.delivered_at AS delivered_at
                        FROM pf_job j
                        LEFT JOIN pf_outbox o ON o.job_id=j.id
                        WHERE j.id=? AND j.owner_id=?
                        LIMIT 1
                        """, resolvedJobId, ownerId);
                if (!jobRows.isEmpty()) {
                    Map<String, Object> jobRow = jobRows.getFirst();
                    result.put("accept", elapsed(jobRow.get("accepted_at"), jobRow.get("dispatch_at")));
                    result.put("dispatch", elapsed(jobRow.get("dispatch_at"), jobRow.get("delivered_at")));
                    result.put("claim", elapsed(timestampMillis(jobRow.get("delivered_at")), claimAt));
                    jobUpdatedAt = timestampMillis(jobRow.get("job_updated_at"));
                    jobStatus = jobRow.get("job_status") == null ? null : String.valueOf(jobRow.get("job_status"));
                }
            }
        }

        Long modelEnd = null;
        long modelDuration = 0L;
        boolean hasModelSpan = false;
        for (JsonNode span : spans) {
            String name = span.path("name").asText("").toLowerCase(Locale.ROOT);
            String type = span.path("type").asText("").toLowerCase(Locale.ROOT);
            if (("model".equals(type) || name.contains("model")) && span.path("duration_ms").isNumber()) {
                hasModelSpan = true;
                modelDuration += Math.max(0L, span.path("duration_ms").asLong());
                if (traceAt != null && span.path("at_ms").isNumber()) {
                    modelEnd = Math.max(modelEnd == null ? Long.MIN_VALUE : modelEnd,
                            traceAt + span.path("at_ms").asLong() + span.path("duration_ms").asLong());
                }
            }
            for (String stage : result.keySet()) {
                if (stage.equals(name) && span.path("duration_ms").isNumber()) {
                    result.put(stage, Math.max(0L, span.path("duration_ms").asLong()));
                }
            }
        }
        if (hasModelSpan && result.get("model") == null) {
            result.put("model", modelDuration);
        }
        if (result.get("validate") == null) {
            result.put("validate", elapsed(modelEnd, resultAt));
        }
        if (result.get("publish") == null && "SUCCEEDED".equals(jobStatus)) {
            result.put("publish", elapsed(resultAt, jobUpdatedAt));
        }
        return new LinkedHashMap<>(result);
    }

    @Nullable
    private static Long elapsed(@Nullable Object start, @Nullable Object end) {
        return elapsed(timestampMillis(start), timestampMillis(end));
    }

    @Nullable
    private static Long elapsed(@Nullable Long start, @Nullable Long end) {
        if (start == null || end == null || end < start) return null;
        return end - start;
    }

    private List<Map<String, Object>> toCallLedgerViews(List<Map<String, Object>> rows) {
        List<Map<String, Object>> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("call_id", row.get("call_id"));
            item.put("attempt_id", row.get("attempt_id"));
            item.put("state", row.get("state"));
            item.put("usage_status", row.get("usage_status"));
            item.put("failure_code", row.get("failure_code"));
            item.put("reserved_units", longOrZero(row.get("reserved_units")));
            item.put("settled_units", longOrZero(row.get("settled_units")));
            item.put("input_tokens", nullableLong(row.get("input_tokens")));
            item.put("output_tokens", nullableLong(row.get("output_tokens")));
            item.put("total_tokens", nullableLong(row.get("total_tokens")));
            result.add(item);
        }
        return result;
    }

    /** Owner-scoped read-only health snapshot for budgets, usage and outbox backlog. */
    public Map<String, Object> health(long ownerId) {
        List<Map<String, Object>> budgetRows = db.queryForList("""
                SELECT scope,SUM(budget_units) AS budget_units,SUM(reserved_units) AS reserved_units,
                       SUM(used_units) AS used_units,SUM(unknown_charged_units) AS unknown_charged_units
                FROM pf_budget_ledger WHERE owner_id=? GROUP BY scope ORDER BY scope
                """, ownerId);
        List<Map<String, Object>> budgets = new ArrayList<>(budgetRows.size());
        for (Map<String, Object> row : budgetRows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("scope", row.get("scope"));
            item.put("budget_units", longOrZero(row.get("budget_units")));
            item.put("reserved_units", longOrZero(row.get("reserved_units")));
            item.put("used_units", longOrZero(row.get("used_units")));
            item.put("unknown_charged_units", longOrZero(row.get("unknown_charged_units")));
            budgets.add(item);
        }

        Map<String, Object> ledger = new LinkedHashMap<>();
        ledger.put("by_state", countRows(db.queryForList("SELECT state,COUNT(*) AS count FROM pf_agent_call_ledger WHERE owner_id=? GROUP BY state ORDER BY state", ownerId)));
        ledger.put("by_usage_status", countRows(db.queryForList("SELECT usage_status,COUNT(*) AS count FROM pf_agent_call_ledger WHERE owner_id=? GROUP BY usage_status ORDER BY usage_status", ownerId)));

        List<Map<String, Object>> outboxRows = db.queryForList("""
                SELECT
                  SUM(CASE WHEN j.status = 'QUEUED' AND o.delivered_at IS NULL AND o.dead_lettered_at IS NULL AND o.attempts=0 THEN 1 ELSE 0 END) AS pending_count,
                  SUM(CASE WHEN j.status = 'QUEUED' AND o.delivered_at IS NULL AND o.dead_lettered_at IS NULL AND o.attempts>0 THEN 1 ELSE 0 END) AS retrying_count,
                  SUM(CASE WHEN o.dead_lettered_at IS NOT NULL THEN 1 ELSE 0 END) AS dead_lettered_count,
                  MIN(CASE WHEN j.status = 'QUEUED' AND o.delivered_at IS NULL AND o.dead_lettered_at IS NULL THEN o.created_at END) AS oldest_pending_at,
                  SUM(CASE WHEN o.delivered_at IS NOT NULL THEN 1 ELSE 0 END) AS broker_acked_count,
                  SUM(CASE WHEN o.delivered_at IS NULL AND o.dead_lettered_at IS NULL
                           AND j.status IN ('RUNNING','SUCCEEDED','FAILED','CANCELLED') THEN 1 ELSE 0 END) AS local_consumed_count,
                  SUM(CASE WHEN o.delivered_at IS NULL AND o.dead_lettered_at IS NULL
                           AND j.status IN ('RUNNING','SUCCEEDED','FAILED','CANCELLED') THEN 1 ELSE 0 END) AS recovery_consumed_count,
                  SUM(CASE WHEN j.status = 'QUEUED' AND o.delivered_at IS NULL AND o.dead_lettered_at IS NULL
                           AND o.attempts=0 THEN 1 ELSE 0 END) AS local_queued_count
                FROM pf_outbox o JOIN pf_job j ON j.id = o.job_id WHERE j.owner_id = ?
                """, ownerId);
        Map<String, Object> outbox = new LinkedHashMap<>();
        Map<String, Object> outboxRow = outboxRows.isEmpty() ? Map.of() : outboxRows.getFirst();
        long pendingCount = longOrZero(outboxRow.get("pending_count"));
        outbox.put("pending_count", mqEnabled ? pendingCount : 0L);
        outbox.put("retrying_count", longOrZero(outboxRow.get("retrying_count")));
        outbox.put("dead_lettered_count", longOrZero(outboxRow.get("dead_lettered_count")));
        Long oldest = timestampMillis(outboxRow.get("oldest_pending_at"));
        outbox.put("oldest_pending_age_ms", oldest == null ? null : Math.max(0L, System.currentTimeMillis() - oldest));
        outbox.put("delivery_mode", mqEnabled ? "ROCKETMQ_OUTBOX" : "LOCAL_POLLING");
        outbox.put("broker_acked_count", longOrZero(outboxRow.get("broker_acked_count")));
        outbox.put("local_consumed_count", longOrZero(outboxRow.get("local_consumed_count")));
        outbox.put("local_queued_count", mqEnabled ? 0L : longOrZero(outboxRow.get("local_queued_count")));
        outbox.put("recovery_consumed_count", mqEnabled ? longOrZero(outboxRow.get("recovery_consumed_count")) : 0L);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("budgets", budgets);
        result.put("call_ledger", ledger);
        result.put("outbox", outbox);
        return result;
    }

    private static Map<String, Long> countRows(List<Map<String, Object>> rows) {
        Map<String, Long> result = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Object key = row.get("state") != null ? row.get("state") : row.get("usage_status");
            if (key != null) result.put(String.valueOf(key), longOrZero(row.get("count")));
        }
        return result;
    }

    @Nullable
    private static Long timestampMillis(@Nullable Object value) {
        if (value instanceof Long millis) return millis;
        if (value instanceof java.time.Instant instant) return instant.toEpochMilli();
        if (value instanceof Timestamp stamp) return stamp.getTime();
        if (value instanceof LocalDateTime local) return local.toInstant(ZoneOffset.UTC).toEpochMilli();
        return null;
    }

    @Nullable
    private Map<String, Object> readSpansIfAvailable(String attemptId, long ownerId)
            throws Exception {
        if (attemptTraces == null) {
            return null;
        }
        try {
            return attemptTraces.read(attemptId, ownerId);
        } catch (ApiError error) {
            if (error.getStatusCode() == HttpStatus.NOT_FOUND) {
                log.debug("trace_spans_not_recorded attempt_id={}", attemptId);
                return null;
            }
            throw error;
        }
    }

    public static String toolGroup(String status) {
        String normalized = status.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "not_executed", "blocked", "skipped" -> normalized;
            default -> "executed";
        };
    }

    private Map<String, Object> buildExecutionDag(List<JsonNode> spans) {
        List<Map<String, Object>> nodes = new ArrayList<>(spans.size());
        List<Map<String, Object>> edges = new ArrayList<>();
        Set<String> precedingNodeIds = new HashSet<>();
        String lastNodeId = null;
        String lastModelNodeId = null;
        int modelCount = 0;
        Map<String, List<String>> tools = new LinkedHashMap<>();
        for (String group : List.of("planned", "executed", "interrupted", "not_executed", "blocked", "skipped")) {
            tools.put(group, new ArrayList<>());
        }
        int errorCount = 0;
        int blockedCount = 0;
        String bottleneckNodeId = null;
        long bottleneckMs = -1L;
        long sumDurationMs = 0L;

        for (int index = 0; index < spans.size(); index++) {
            JsonNode span = spans.get(index);
            int seq = span.path("seq").asInt(index + 1);
            String type = span.path("type").asText("unknown");
            String name = span.path("name").asText(type);
            long atMs = span.path("at_ms").asLong(0L);
            String status = span.path("status").asText("ok");
            boolean notExecuted = "not_executed".equalsIgnoreCase(status);
            String baseNodeId = "span-" + seq;
            String nodeId = baseNodeId;
            int duplicateSuffix = 2;
            while (precedingNodeIds.contains(nodeId)) {
                nodeId = baseNodeId + "-" + duplicateSuffix++;
            }

            if ("model".equals(type)) modelCount++;
            if ("tool".equals(type)) {
                tools.get("planned").add(nodeId);
                tools.get(toolGroup(status)).add(nodeId);
                if (isInterruptedTool(status, span)) {
                    tools.get("interrupted").add(nodeId);
                }
            }
            if ("error".equalsIgnoreCase(status)) errorCount++;
            if ("blocked".equalsIgnoreCase(status)) blockedCount++;

            long dur = span.has("duration_ms") && span.path("duration_ms").isNumber()
                    ? Math.max(0L, span.path("duration_ms").asLong()) : 0L;
            if (!"turn".equals(type) && !notExecuted) {
                sumDurationMs += dur;
                if (dur > bottleneckMs && !"skipped".equals(status)) {
                    bottleneckMs = dur;
                    bottleneckNodeId = nodeId;
                }
            }

            String parentId;
            String relation;
            if (span.has("parent_seq") && span.path("parent_seq").isNumber() && span.path("parent_seq").asInt() > 0) {
                parentId = "span-" + span.path("parent_seq").asInt();
                relation = span.has("edge_type") && span.path("edge_type").isTextual()
                        ? span.path("edge_type").asText("SEQUENCE")
                        : ("tool".equals(type) ? "TOOL_DISPATCH" : "CHILD");
            } else {
                parentId = ("tool".equals(type) && lastModelNodeId != null) ? lastModelNodeId : lastNodeId;
                relation = ("tool".equals(type) && lastModelNodeId != null) ? "TOOL_DISPATCH" : "SEQUENCE";
            }

            Map<String, Object> node = new LinkedHashMap<>();
            node.put("node_id", nodeId);
            node.put("parent_id", parentId);
            node.put("seq", seq);
            node.put("type", type);
            node.put("name", name);
            node.put("at_ms", atMs);
            if (span.has("duration_ms") && span.path("duration_ms").isNumber()) {
                node.put("duration_ms", span.path("duration_ms").asLong());
            }
            node.put("status", status);
            copySpanCause(span, node);
            if (span.has("bytes") && span.path("bytes").isNumber()) {
                node.put("bytes", span.path("bytes").asLong());
            }
            if (span.has("cache_state") && span.path("cache_state").isTextual()) {
                node.put("cache_state", span.path("cache_state").asText());
            }
            if (span.has("hit_count") && span.path("hit_count").isNumber()) {
                node.put("hit_count", span.path("hit_count").asInt());
            }
            nodes.add(node);

            Object blocker = node.get("blocked_by");
            boolean hasBlocker = blocker instanceof String && precedingNodeIds.contains(blocker) && !nodeId.equals(blocker);
            if (parentId != null && !(hasBlocker && parentId.equals(blocker))) {
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("from", parentId);
                edge.put("to", nodeId);
                edge.put("relation", relation);
                edges.add(edge);
            }
            if (hasBlocker) {
                edges.add(Map.of("from", blocker, "to", nodeId, "relation", "BLOCKED_BY"));
            }
            precedingNodeIds.add(nodeId);
            if ("model".equals(type)) {
                lastModelNodeId = nodeId;
            }
            lastNodeId = nodeId;
        }

        List<String> criticalPath = new ArrayList<>();
        for (Map<String, Object> n : nodes) {
            String st = String.valueOf(n.get("status"));
            long dur = n.get("duration_ms") instanceof Number num ? num.longValue() : 0L;
            boolean isBottleneck = bottleneckNodeId != null && bottleneckNodeId.equals(n.get("node_id"));
            n.put("is_bottleneck", isBottleneck);
            if (!"skipped".equals(st) && !"not_executed".equalsIgnoreCase(st)
                    && (isBottleneck || "error".equals(st) || "blocked".equals(st)
                    || (sumDurationMs > 0 && dur * 4 >= sumDurationMs))) {
                criticalPath.add(String.valueOf(n.get("node_id")));
            }
        }
        Map<String, Object> dag = new LinkedHashMap<>();
        dag.put("nodes", nodes);
        dag.put("edges", edges);
        dag.put("span_count", nodes.size());
        dag.put("model_count", modelCount);
        dag.put("tool_count", tools.get("planned").size());
        Map<String, Object> plan = new LinkedHashMap<>(tools);
        Map<String, Integer> counts = new LinkedHashMap<>();
        tools.forEach((kind, ids) -> {
            counts.put(kind, ids.size());
            dag.put(kind + "_tool_calls", ids.size());
        });
        plan.put("counts", counts);
        dag.put("tool_plan", plan);
        dag.put("error_count", errorCount);
        dag.put("blocked_count", blockedCount);
        dag.put("bottleneck_node_id", bottleneckNodeId);
        dag.put("bottleneck_ms", bottleneckMs >= 0 ? bottleneckMs : null);
        dag.put("bottleneck_share_pct", (bottleneckMs > 0 && sumDurationMs > 0)
                ? round2((bottleneckMs * 100.0) / sumDurationMs) : null);
        dag.put("critical_path_node_ids", criticalPath);
        return dag;
    }

    private static boolean isInterruptedTool(String status, JsonNode span) {
        return "interrupted".equalsIgnoreCase(status)
                || "TOOL_RESULT_MISSING".equals(span.path("error_code").asText());
    }

    private static void copySpanCause(JsonNode span, Map<String, Object> node) {
        String legacy = span.path("error_code").textValue();
        if (!"not_executed".equalsIgnoreCase(span.path("status").asText())) {
            if (legacy != null) node.put("error_code", legacy);
            return;
        }
        String reason = span.path("reason_code").textValue();
        String blocker = span.path("blocked_by").textValue();
        if (legacy != null) {
            if (TraceSpanCause.isLegacyCode(legacy)) node.put("error_code", legacy);
            int split = legacy.indexOf(':');
            String legacyReason = split < 0 ? legacy : legacy.substring(0, split);
            if (!TraceSpanCause.isReason(reason)) reason = legacyReason;
            if (split >= 0 && TraceSpanCause.isReason(legacyReason) && !TraceSpanCause.isBlocker(blocker)) {
                blocker = legacy.substring(split + 1);
            }
        }
        if (TraceSpanCause.isReason(reason)) node.put("reason_code", reason);
        if (TraceSpanCause.isBlocker(blocker)) node.put("blocked_by", blocker);
    }

    @Nullable
    private static Long sumModelSpanMs(List<JsonNode> spans) {
        long sum = 0L;
        boolean found = false;
        for (JsonNode span : spans) {
            if ("model".equals(span.path("type").asText("")) && "ok".equals(span.path("status").asText(""))
                    && span.path("duration_ms").isNumber()) {
                found = true;
                sum += Math.max(0L, span.path("duration_ms").asLong());
            }
        }
        return found ? sum : null;
    }

    /** Owner-scoped Trace Analytics over calendar days in UTC, independent of the recent list cap. */
    public Map<String, Object> analytics(long ownerId) {
        Instant updatedAt = Instant.now();
        LocalDate today = updatedAt.atOffset(ZoneOffset.UTC).toLocalDate();
        LocalDate start = today.minusDays(ANALYTICS_WINDOW_DAYS - 1L);
        LocalDateTime from = start.atStartOfDay();
        LocalDateTime until = today.plusDays(1).atStartOfDay();
        // The database session is pinned to UTC. Each branch uses its owner/created_at index.
        List<Map<String, Object>> runs = db.queryForList("""
                SELECT CAST(DATE(m.created_at) AS CHAR) AS run_date, m.scenario, m.total_ms,
                       m.input_tokens, m.output_tokens, m.cached_tokens, m.usage_status, t.error_count,
                       j.status AS job_status, m.attempt_id, t.job_id, t.object_key AS trace_object_key,
                       %s AS span_status, NULL AS operation, t.span_count
                FROM pf_attempt_metrics m
                LEFT JOIN pf_attempt_trace t ON t.attempt_id=m.attempt_id AND t.owner_id=m.owner_id
                LEFT JOIN pf_job j ON j.id=COALESCE(t.job_id, IF(m.scenario='VIDEO_ASR', m.attempt_id, NULL))
                      AND j.owner_id=m.owner_id
                WHERE m.owner_id=? AND m.created_at>=? AND m.created_at<?
                UNION ALL
                SELECT CAST(DATE(t.created_at) AS CHAR), NULL, t.total_ms,
                       NULL, NULL, NULL, 'UNREPORTED', t.error_count, j.status, t.attempt_id, t.job_id, t.object_key,
                       NULL, j.operation, t.span_count
                FROM pf_attempt_trace t
                LEFT JOIN pf_attempt_metrics m ON m.attempt_id=t.attempt_id AND m.owner_id=t.owner_id
                LEFT JOIN pf_job j ON j.id=t.job_id AND j.owner_id=t.owner_id
                WHERE t.owner_id=? AND t.created_at>=? AND t.created_at<? AND m.attempt_id IS NULL
                """.formatted(SPAN_STATUS_SQL), ownerId, from, until, ownerId, from, until);
        Map<String, List<Long>> durationsByDay = new LinkedHashMap<>();
        Map<String, Integer> successesByDay = new LinkedHashMap<>();
        Map<String, List<Long>> durationsByScenario = new LinkedHashMap<>();
        Map<String, Integer> errorsByScenario = new LinkedHashMap<>();
        List<Long> allDurations = new ArrayList<>(runs.size());
        long totalTokens = 0L;
        int succeeded = 0;
        int failed = 0;
        int blocked = 0;
        int incomplete = 0;
        int cancelled = 0;
        double prefixSum = 0.0;
        int prefixCount = 0;

        for (Map<String, Object> item : runs) {
            RunOutcome outcome = summarizeRun(ownerId, item);
            String scenario = outcome.scenario();
            String date = String.valueOf(item.get("run_date"));
            long dur = longOrZero(item.get("total_ms"));
            String st = outcome.status();
            allDurations.add(dur);
            durationsByDay.computeIfAbsent(date, k -> new ArrayList<>()).add(dur);
            durationsByScenario.computeIfAbsent(scenario, k -> new ArrayList<>()).add(dur);
            if ("FAILED".equals(st)) {
                failed++;
                errorsByScenario.merge(scenario, 1, Integer::sum);
            } else if ("BLOCKED".equals(st)) {
                blocked++;
            } else if ("INCOMPLETE".equals(st)) {
                incomplete++;
            } else if ("CANCELLED".equals(st)) {
                cancelled++;
            } else if ("SUCCEEDED".equals(st)) {
                succeeded++;
                successesByDay.merge(date, 1, Integer::sum);
            }
            if (!"UNREPORTED".equals(item.get("usage_status"))) {
                totalTokens += longOrZero(item.get("input_tokens")) + longOrZero(item.get("output_tokens"));
            }
            Double ratio = cacheHitRatio(item);
            if (ratio != null) {
                prefixSum += ratio;
                prefixCount++;
            }
        }

        List<Map<String, Object>> byScenario = new ArrayList<>();
        for (Map.Entry<String, List<Long>> e : durationsByScenario.entrySet()) {
            List<Long> vals = e.getValue();
            java.util.Collections.sort(vals);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("scenario", e.getKey());
            row.put("runs", vals.size());
            row.put("error_runs", errorsByScenario.getOrDefault(e.getKey(), 0));
            row.put("p50_ms", percentileMs(vals, 0.50));
            row.put("p95_ms", percentileMs(vals, 0.95));
            byScenario.add(row);
        }
        List<Map<String, Object>> points = new ArrayList<>(ANALYTICS_WINDOW_DAYS);
        for (int i = 0; i < ANALYTICS_WINDOW_DAYS; i++) {
            String date = start.plusDays(i).toString();
            List<Long> vals = durationsByDay.getOrDefault(date, List.of());
            if (!vals.isEmpty()) java.util.Collections.sort(vals);
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("date", date);
            point.put("run_count", vals.size());
            point.put("sample_count", vals.size());
            point.put("p50_ms", percentileMs(vals, 0.50));
            point.put("p95_ms", percentileMs(vals, 0.95));
            point.put("success_rate", successRate(successesByDay.getOrDefault(date, 0), vals.size()));
            points.add(point);
        }
        java.util.Collections.sort(allDurations);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", "LIVE");
        out.put("window_days", ANALYTICS_WINDOW_DAYS);
        out.put("window_start", start.toString());
        out.put("window_end", today.toString());
        out.put("updated_at", updatedAt.toString());
        out.put("sample_count", runs.size());
        out.put("succeeded_count", succeeded);
        out.put("failed_count", failed);
        out.put("blocked_count", blocked);
        out.put("incomplete_count", incomplete);
        out.put("cancelled_count", cancelled);
        out.put("success_rate", successRate(succeeded, runs.size()));
        out.put("p50_ms", percentileMs(allDurations, 0.50));
        out.put("p95_ms", percentileMs(allDurations, 0.95));
        out.put("total_reported_tokens", totalTokens);
        out.put("avg_prefix_hit_ratio", prefixCount > 0 ? round4(prefixSum / prefixCount) : null);
        out.put("by_scenario", byScenario);
        out.put("points", points);
        return out;
    }

    @Nullable
    private static Double successRate(int succeeded, int samples) {
        return samples > 0 ? round4((double) succeeded / samples) : null;
    }

    /** S14: Strict dual-owner-verified Before/After trace diff for comparing two attempts side-by-side. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> compare(long ownerId, String attemptIdA, String attemptIdB) throws Exception {
        if (attemptIdA == null || attemptIdA.isBlank() || attemptIdB == null || attemptIdB.isBlank()) {
            throw ApiError.bad("both attempt a and b are required");
        }
        Map<String, Object> a = getDetail(ownerId, attemptIdA);
        Map<String, Object> b = getDetail(ownerId, attemptIdB);
        Map<String, Object> latA = (Map<String, Object>) a.get("latency");
        Map<String, Object> latB = (Map<String, Object>) b.get("latency");
        long totalA = longOrZero(latA.get("total_ms"));
        long totalB = longOrZero(latB.get("total_ms"));
        Long ttftA = nullableLong(latA.get("ttft_ms"));
        Long ttftB = nullableLong(latB.get("ttft_ms"));
        Map<String, Object> tokA = (Map<String, Object>) a.get("tokens");
        Map<String, Object> tokB = (Map<String, Object>) b.get("tokens");
        Integer totalTokA = nullableInt(tokA.get("total_tokens"));
        Integer totalTokB = nullableInt(tokB.get("total_tokens"));

        Map<String, Object> stageA = (Map<String, Object>) a.get("stage_breakdown");
        Map<String, Object> stageB = (Map<String, Object>) b.get("stage_breakdown");
        Map<String, Object> stageDiff = new LinkedHashMap<>();
        for (String stage : List.of("accept", "dispatch", "claim", "model", "validate", "publish")) {
            Long va = stageA == null ? null : nullableLong(stageA.get(stage));
            Long vb = stageB == null ? null : nullableLong(stageB.get(stage));
            Map<String, Object> sItem = new LinkedHashMap<>();
            sItem.put("a_ms", va);
            sItem.put("b_ms", vb);
            sItem.put("delta_ms", (va != null && vb != null) ? (vb - va) : null);
            stageDiff.put(stage, sItem);
        }

        boolean scenarioMatch = !"UNKNOWN".equals(a.get("scenario")) && a.get("scenario").equals(b.get("scenario"));
        Object slotA = a.get("model_slot");
        Object slotB = b.get("model_slot");
        boolean slotAKnown = nonBlank(slotA);
        boolean slotBKnown = nonBlank(slotB);
        boolean bothSlotsKnown = slotAKnown && slotBKnown;
        boolean anySlotKnown = slotAKnown || slotBKnown;
        boolean modelSlotMatch = bothSlotsKnown && slotA.equals(slotB);
        boolean outcomeMatch = a.get("status").equals(b.get("status"));
        boolean usageMatch = tokA.get("usage_status").equals(tokB.get("usage_status"));
        List<String> reasons = new ArrayList<>();
        if (!scenarioMatch) reasons.add("SCENARIO_MISMATCH");
        if (anySlotKnown && !modelSlotMatch) reasons.add("MODEL_SLOT_MISMATCH");
        if (!outcomeMatch) {
            reasons.add("OUTCOME_MISMATCH");
        } else if (!"SUCCEEDED".equals(a.get("status"))) {
            reasons.add("OUTCOME_NOT_SUCCEEDED");
        }
        if (!usageMatch) reasons.add("USAGE_STATUS_MISMATCH");
        boolean comparable = reasons.isEmpty();
        Map<String, Object> comparability = new LinkedHashMap<>();
        comparability.put("comparable", comparable);
        comparability.put("scenario_match", scenarioMatch);
        comparability.put("model_slot_match", modelSlotMatch);
        comparability.put("outcome_match", outcomeMatch);
        comparability.put("usage_status_match", usageMatch);
        comparability.put("reason", comparable ? null : reasons.getFirst());
        comparability.put("incomparable_reasons", reasons);

        long deltaTotal = totalB - totalA;
        String verdict = !comparable ? "DESCRIPTIVE_ONLY" : Math.abs(deltaTotal) <= Math.max(5L, totalA / 20L)
                ? "SIMILAR" : (deltaTotal < 0 ? "FASTER" : "SLOWER");
        Double totalPct = totalA > 0 ? round2((deltaTotal * 100.0) / totalA) : null;
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("total_ms_delta", deltaTotal);
        diff.put("total_ms_pct_change", totalPct);
        diff.put("total_ms_pct", totalPct);
        diff.put("ttft_ms_delta", (ttftA != null && ttftB != null) ? (ttftB - ttftA) : null);
        diff.put("total_tokens_delta", (usageMatch && totalTokA != null && totalTokB != null) ? (totalTokB - totalTokA) : null);
        diff.put("verdict", verdict);
        diff.put("stage_diff", stageDiff);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("attempt_a", a);
        out.put("attempt_b", b);
        out.put("baseline", a);
        out.put("candidate", b);
        out.put("comparability", comparability);
        out.put("comparable", comparable);
        out.put("incomparable_reasons", reasons);
        out.put("verdict", verdict);
        out.put("diff", diff);
        return out;
    }

    private static boolean nonBlank(@Nullable Object value) {
        return value instanceof String text && !text.isBlank();
    }

    @Nullable
    private static Long percentileMs(List<Long> sorted, double p) {
        if (sorted.isEmpty()) return null;
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        return sorted.get(Math.clamp(idx, 0, sorted.size() - 1));
    }

    private Map<String, Object> parseContextBreakdown(@Nullable String rawJson) {
        List<Map<String, Object>> segments = new ArrayList<>();
        long totalTokens = 0L;
        if (rawJson != null && !rawJson.isBlank()) {
            try {
                JsonNode root = mapper.readTree(rawJson);
                if (root != null && root.isObject()) {
                    Map<String, Long> cleanBuckets = new LinkedHashMap<>();
                    Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
                    while (fields.hasNext()) {
                        Map.Entry<String, JsonNode> entry = fields.next();
                        String key = entry.getKey();
                        JsonNode val = entry.getValue();
                        if (SAFE_BUCKET_KEY.matcher(key).matches() && val.isNumber() && val.asLong() >= 0L) {
                            long tokens = val.asLong();
                            cleanBuckets.put(key, tokens);
                            totalTokens += tokens;
                        }
                    }
                    for (Map.Entry<String, Long> entry : cleanBuckets.entrySet()) {
                        double pct = totalTokens > 0L ? round2((entry.getValue() * 100.0) / totalTokens) : 0.0;
                        Map<String, Object> seg = new LinkedHashMap<>();
                        seg.put("name", entry.getKey());
                        seg.put("tokens", entry.getValue());
                        seg.put("estimated_bytes", entry.getValue() * 4L);
                        seg.put("percent", pct);
                        segments.add(seg);
                    }
                }
            } catch (Exception malformed) {
                log.warn("trace_context_breakdown_malformed type={}", malformed.getClass().getSimpleName());
            }
        }
        Map<String, Object> breakdown = new LinkedHashMap<>();
        breakdown.put("total_context_tokens", totalTokens);
        breakdown.put("estimated_total_bytes", totalTokens * 4L);
        breakdown.put("segments", segments);
        return breakdown;
    }

    @Nullable
    private String serializeBreakdown(@Nullable Map<String, Integer> raw, @Nullable String spanStatus) {
        if (raw == null) raw = Map.of();
        if (raw.isEmpty() && spanStatus == null) return null;
        Map<String, Object> sanitized = new TreeMap<>();
        if (spanStatus != null) sanitized.put("_span_status", spanStatus);
        for (Map.Entry<String, Integer> entry : raw.entrySet()) {
            String key = entry.getKey();
            Integer value = entry.getValue();
            if (key == null || !SAFE_BUCKET_KEY.matcher(key).matches() || value == null || value < 0) {
                throw ApiError.bad("contextBreakdown must map safe keys to non-negative integers");
            }
            sanitized.put(key, value);
        }
        try {
            return mapper.writeValueAsString(sanitized);
        } catch (Exception ex) {
            throw new IllegalStateException("failed to serialize context breakdown", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<JsonNode> extractSpans(@Nullable Map<String, Object> tracePayload) {
        if (tracePayload == null) return List.of();
        Object raw = tracePayload.get("spans");
        if (raw instanceof List<?> list) {
            List<JsonNode> out = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item instanceof JsonNode node) out.add(node);
            }
            return out;
        }
        return List.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractMeta(@Nullable Map<String, Object> tracePayload) {
        if (tracePayload == null) return Map.of();
        Object raw = tracePayload.get("meta");
        if (raw instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return Map.of();
    }

    /** Span evidence only. A job may finish after these spans are recorded. */
    @Nullable
    public static String spanStatus(@Nullable List<JsonNode> spans) {
        if (spans == null || spans.isEmpty()) return null;
        boolean failed = false;
        boolean cancelled = false;
        boolean incomplete = false;
        for (JsonNode span : spans) {
            String status = span.path("status").asText("").toLowerCase(Locale.ROOT);
            if ("blocked".equals(status)) return "BLOCKED";
            if ("error".equals(status) || "failed".equals(status)) failed = true;
            if ("cancelled".equals(status) || "USER_CANCELLED".equals(span.path("reason_code").asText())) {
                cancelled = true;
            }
            if ("interrupted".equals(status) || "incomplete".equals(status) || "running".equals(status)
                    || "truncated".equals(status)
                    || "TOOL_RESULT_MISSING".equals(span.path("error_code").asText())) {
                incomplete = true;
            }
        }
        if (failed) return "FAILED";
        if (cancelled) return "CANCELLED";
        return incomplete ? "INCOMPLETE" : "SUCCEEDED";
    }

    @Nullable
    private static String normalizeSpanStatus(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        return VALID_SPAN_STATUSES.contains(normalized) ? normalized : null;
    }

    private static String deriveUnifiedStatus(@Nullable Object jobStatus, int errorCount,
            @Nullable Object persisted, @Nullable String observed, String scenario) {
        if ("BLOCKED".equals(jobStatus) || "BLOCKED".equals(persisted) || "BLOCKED".equals(observed)
                || "BLOCKED".equals(scenario) || scenario.endsWith("_BLOCKED")) {
            return "BLOCKED";
        }
        if (errorCount > 0 || "FAILED".equals(jobStatus) || "FAILED".equals(persisted) || "FAILED".equals(observed)) {
            return "FAILED";
        }
        if ("CANCELLED".equals(jobStatus) || "CANCELLED".equals(persisted) || "CANCELLED".equals(observed)) {
            return "CANCELLED";
        }
        if ("INCOMPLETE".equals(persisted) || "INCOMPLETE".equals(observed)
                || "INCOMPLETE".equals(jobStatus) || "INCOMPLETE".equals(scenario)) {
            return "INCOMPLETE";
        }
        return nonBlank(jobStatus) ? jobStatus.toString() : "SUCCEEDED";
    }

    private static int intOrZero(@Nullable Object value) {
        return value instanceof Number num ? num.intValue() : 0;
    }

    private static long longOrZero(@Nullable Object value) {
        return value instanceof Number num ? num.longValue() : 0L;
    }

    @Nullable
    private static String normalizeModelSlot(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        return trimmed.length() > 64 ? trimmed.substring(0, 64) : trimmed;
    }

    @Nullable
    private static String normalizeReasoningEffort(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_REASONING_EFFORTS.contains(normalized)) {
            throw ApiError.bad("reasoningEffort must be off, low, medium, or high");
        }
        return normalized;
    }

    @Nullable
    private static Integer normalizeFittedOutputCap(@Nullable Integer raw) {
        if (raw == null) return null;
        if (raw < 0) {
            throw ApiError.bad("fittedOutputCap must be non-negative");
        }
        return raw;
    }

    @Nullable
    private static Integer nullableInt(@Nullable Object value) {
        return value instanceof Number num ? num.intValue() : null;
    }

    @Nullable
    private static Boolean nullableBoolean(@Nullable Object value) {
        if (value == null) return null;
        if (value instanceof Boolean bool) return bool;
        if (value instanceof Number num) return num.intValue() != 0;
        return null;
    }

    @Nullable
    private static Long nullableLong(@Nullable Object value) {
        return value instanceof Number num ? num.longValue() : null;
    }

    @Nullable
    private static String nullableText(@Nullable Object value) {
        if (value == null) return null;
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    @Nullable
    private static Double cacheHitRatio(Map<String, Object> row) {
        Integer input = nullableInt(row.get("input_tokens"));
        Integer cached = nullableInt(row.get("cached_tokens"));
        if (!"REPORTED".equals(row.get("usage_status")) || input == null || input <= 0 || cached == null || cached < 0 || cached > input) {
            return null;
        }
        return round4((double) cached / input);
    }

    private static double round4(double value) {
        return Math.round(value * 10_000.0) / 10_000.0;
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
