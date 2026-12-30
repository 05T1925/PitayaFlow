package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import dev.pitayaflow.backend.trace.TraceSpanCause;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * PF-TRACE-01 B: persist an attempt trace as summary columns plus a private JSONL object.
 *
 * <p>The JSONL is produced by {@code services/agent-runtime/trace.mjs}, which only emits
 * allow-listed span fields. This class never rewrites span bodies; it counts them, stores the
 * file under {@code trace/<attempt>.jsonl} in the existing private bucket and keeps the key.
 * That keeps a database dump free of prompts, transcripts and tool text.
 */
@Service
public final class AttemptTraceService {
    private static final Logger log = LoggerFactory.getLogger(AttemptTraceService.class);
    static final int MAX_TRACE_BYTES = 1024 * 1024;
    static final int MAX_TRACE_LINES = 2_000;
    /**
     * Defence in depth: allow only structural non-text metadata fields; refuse prompts, transcripts,
     * messages, or secrets at the persistence boundary.
     */
    private static final Set<String> SPAN_FIELDS = Set.of(
            "seq", "type", "name", "at_ms", "duration_ms", "status", "error_code", "bytes",
            "parent_seq", "edge_type", "cache_state", "hit_count", "reason_code", "blocked_by");
    private final JdbcTemplate db;
    private final ObjectStore store;
    private final ObjectMapper mapper;
    @Nullable
    private final ObjectProvider<TraceStudioService> traceStudioProvider;
    @Nullable
    private final TraceStudioService directTraceStudio;

    @Autowired
    AttemptTraceService(
            JdbcTemplate db,
            ObjectStore store,
            ObjectMapper mapper,
            ObjectProvider<TraceStudioService> traceStudioProvider) {
        this.db = db;
        this.store = store;
        this.mapper = mapper;
        this.traceStudioProvider = traceStudioProvider;
        this.directTraceStudio = null;
    }

    AttemptTraceService(
            JdbcTemplate db,
            ObjectStore store,
            ObjectMapper mapper,
            @Nullable TraceStudioService traceStudio) {
        this.db = db;
        this.store = store;
        this.mapper = mapper;
        this.traceStudioProvider = null;
        this.directTraceStudio = traceStudio;
    }

    AttemptTraceService(JdbcTemplate db, ObjectStore store, ObjectMapper mapper) {
        this(db, store, mapper, (TraceStudioService) null);
    }

    /** Best-effort write: callers log and continue, a trace must never fail a run. */
    void record(String attemptId, String jobId, long ownerId, Path file) throws Exception {
        if (attemptId == null || attemptId.isBlank() || jobId == null || jobId.isBlank() || ownerId <= 0 || file == null) return;
        if (!Files.isRegularFile(file)) return;
        byte[] payload;
        try (var input = Files.newInputStream(file)) {
            payload = input.readNBytes(MAX_TRACE_BYTES + 1);
        }
        if (payload.length > MAX_TRACE_BYTES) throw new IllegalStateException("trace exceeds byte limit");
        String jsonl = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
        List<String> lines = jsonl.lines().limit(MAX_TRACE_LINES + 1L).toList();
        if (lines.size() > MAX_TRACE_LINES) throw new IllegalStateException("trace exceeds line limit");
        if (lines.isEmpty()) return;
        ObjectReader reader = mapper.reader().with(
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        JsonNode header;
        try {
            header = reader.readTree(lines.getFirst());
        } catch (Exception malformed) {
            throw new IllegalStateException("trace meta line is not JSON", malformed);
        }
        if (!"meta".equals(header.path("kind").asText())) throw new IllegalStateException("trace meta line missing");
        List<JsonNode> spans = new ArrayList<>();
        for (int index = 1; index < lines.size(); index++) {
            String line = lines.get(index);
            if (line == null || line.isBlank()) continue;
            try {
                spans.add(reader.readTree(line));
            } catch (Exception malformed) {
                throw new IllegalStateException("trace span line is not JSON", malformed);
            }
        }
        int tools = 0;
        int models = 0;
        int errors = 0;
        long total = 0;
        Set<Integer> seenSeq = new HashSet<>();
        for (int index = 0; index < spans.size(); index++) {
            JsonNode span = spans.get(index);
            if (!span.isObject()) throw new IllegalStateException("trace span must be an object");
            var names = span.fieldNames();
            while (names.hasNext()) {
                String field = names.next();
                if (!SPAN_FIELDS.contains(field)) throw new IllegalStateException("trace span contains a non-structural field: " + field);
            }
            int seqValue;
            if (span.has("seq")) {
                JsonNode seqNode = span.get("seq");
                if (!seqNode.isIntegralNumber() || !seqNode.canConvertToInt() || seqNode.asInt() <= 0) {
                    throw new IllegalStateException("trace span seq must be a positive integer");
                }
                seqValue = seqNode.asInt();
            } else {
                seqValue = index + 1;
            }
            if (!seenSeq.add(seqValue)) {
                throw new IllegalStateException("trace span contains duplicate seq");
            }
            validateCause(span);
            String type = span.path("type").asText("");
            if ("tool".equals(type)) tools++;
            if ("model".equals(type)) models++;
            if ("error".equals(span.path("status").asText(""))) errors++;
            long at = span.path("at_ms").asLong(0);
            long duration = span.path("duration_ms").asLong(0);
            total = Math.max(total, at + (duration > 0 ? duration : 0));
        }
        String key = "trace/" + attemptId + ".jsonl";
        store.putBytes(key, payload);
        db.update(
                "INSERT INTO pf_attempt_trace(attempt_id,owner_id,job_id,span_count,tool_count,model_count,error_count,total_ms,object_key) "
                        + "VALUES(?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE span_count=VALUES(span_count),tool_count=VALUES(tool_count),model_count=VALUES(model_count),"
                        + "error_count=VALUES(error_count),total_ms=VALUES(total_ms),object_key=VALUES(object_key)",
                attemptId, ownerId, jobId, spans.size(), tools, models, errors, total, key);
        syncTraceStudioMetrics(attemptId, jobId, ownerId, header, total);
        saveSpanStatus(attemptId, ownerId, spans);
        log.info("agent_trace_recorded attempt_id={} spans={} tools={} models={} errors={} total_ms={}",
                attemptId, spans.size(), tools, models, errors, total);
    }

    /**
     * S12-01: persist structural spans directly for interactive non-job runs (such as COMPANION_CHAT)
     * enforcing the same structural allow-list (zero prompts, transcripts, or secrets persisted).
     */
    public void recordInlineSpans(
            String attemptId,
            @Nullable String jobId,
            long ownerId,
            String scenario,
            List<Map<String, Object>> rawSpans) throws Exception {
        if (attemptId == null || attemptId.isBlank() || ownerId <= 0 || rawSpans == null || rawSpans.isEmpty()) {
            return;
        }
        StringBuilder jsonl = new StringBuilder();
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("kind", "meta");
        header.put("schema", 2);
        header.put("scenario", scenario == null || scenario.isBlank() ? "AGENT" : TraceStudioService.normalizeScenario(scenario));
        jsonl.append(mapper.writeValueAsString(header)).append('\n');

        int tools = 0;
        int models = 0;
        int errors = 0;
        long total = 0L;
        int seq = 0;
        List<JsonNode> spans = new ArrayList<>(rawSpans.size());
        for (Map<String, Object> raw : rawSpans) {
            if (raw == null) {
                continue;
            }
            seq++;
            Map<String, Object> clean = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : raw.entrySet()) {
                if (!SPAN_FIELDS.contains(entry.getKey())) {
                    throw new IllegalStateException("trace span contains a non-structural field: " + entry.getKey());
                }
                if (entry.getValue() != null) {
                    clean.put(entry.getKey(), entry.getValue());
                }
            }
            clean.putIfAbsent("seq", seq);
            JsonNode span = mapper.valueToTree(clean);
            validateCause(span);
            spans.add(span);
            String type = String.valueOf(clean.getOrDefault("type", "turn"));
            if ("tool".equals(type)) tools++;
            if ("model".equals(type)) models++;
            if ("error".equals(String.valueOf(clean.getOrDefault("status", "ok")))) errors++;
            long at = clean.get("at_ms") instanceof Number n ? n.longValue() : 0L;
            long dur = clean.get("duration_ms") instanceof Number n ? n.longValue() : 0L;
            total = Math.max(total, at + Math.max(0L, dur));
            jsonl.append(mapper.writeValueAsString(clean)).append('\n');
        }
        if (seq == 0) {
            return;
        }
        String key = "trace/" + attemptId.trim() + ".jsonl";
        store.putBytes(key, jsonl.toString().getBytes(StandardCharsets.UTF_8));
        db.update(
                "INSERT INTO pf_attempt_trace(attempt_id,owner_id,job_id,span_count,tool_count,model_count,error_count,total_ms,object_key) "
                        + "VALUES(?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE span_count=VALUES(span_count),tool_count=VALUES(tool_count),"
                        + "model_count=VALUES(model_count),error_count=VALUES(error_count),total_ms=VALUES(total_ms),object_key=VALUES(object_key)",
                attemptId.trim(), ownerId, jobId, seq, tools, models, errors, total, key);
        saveSpanStatus(attemptId.trim(), ownerId, spans);
        log.info("inline_trace_recorded attempt_id={} scenario={} spans={} tools={} models={} total_ms={}",
                attemptId, scenario, seq, tools, models, total);
    }

    private void saveSpanStatus(String attemptId, long ownerId, List<JsonNode> spans) {
        String status = TraceStudioService.spanStatus(spans);
        if (status == null) return;
        db.update("""
                UPDATE pf_attempt_metrics SET context_breakdown_json = JSON_SET(
                    COALESCE(context_breakdown_json, JSON_OBJECT()), '$._span_status', ?)
                WHERE attempt_id=? AND owner_id=? AND (context_breakdown_json IS NULL OR JSON_VALID(context_breakdown_json))
                """, status, attemptId, ownerId);
    }

    private static void validateCause(JsonNode span) {
        boolean notExecuted = "not_executed".equalsIgnoreCase(span.path("status").asText());
        if (span.has("reason_code") && (!notExecuted || !TraceSpanCause.isReason(span.path("reason_code").textValue()))) {
            throw new IllegalStateException("trace reason_code is not a permitted reason");
        }
        if (span.has("blocked_by") && (!notExecuted || !TraceSpanCause.isBlocker(span.path("blocked_by").textValue()))) {
            throw new IllegalStateException("trace blocked_by is not a permitted identifier");
        }
        if (notExecuted && span.has("error_code") && !TraceSpanCause.isLegacyCode(span.path("error_code").textValue())) {
            throw new IllegalStateException("trace error_code is not a permitted cause");
        }
    }

    private void syncTraceStudioMetrics(
            String attemptId,
            String jobId,
            long ownerId,
            JsonNode header,
            long totalMs) {
        TraceStudioService studio = directTraceStudio != null
                ? directTraceStudio
                : (traceStudioProvider != null ? traceStudioProvider.getIfAvailable() : null);
        if (studio == null) {
            return;
        }
        try {
            String scenario = resolveScenario(header, jobId);
            studio.recordMetrics(new TraceStudioService.AttemptMetricsInput(
                    attemptId,
                    ownerId,
                    scenario,
                    null, // A span measures a whole call. Only the DSH stream can supply TTFT.
                    totalMs,
                    null,
                    null,
                    null,
                    null,
                    "UNREPORTED",
                    null));
        } catch (RuntimeException syncFailure) {
            log.warn("attempt_metrics_sync_failed attempt_id={} type={}",
                    attemptId, syncFailure.getClass().getSimpleName());
        }
    }

    private String resolveScenario(JsonNode header, String jobId) {
        String fromHeader = header.path("scenario").asText("");
        if (!fromHeader.isBlank()) return TraceStudioService.normalizeScenario(fromHeader);
        String fromMode = header.path("mode").asText("");
        if (!fromMode.isBlank()) return TraceStudioService.normalizeScenario(fromMode);
        if (db != null) {
            try {
                List<Map<String, Object>> jobs = db.queryForList("SELECT operation FROM pf_job WHERE id=?", jobId);
                if (!jobs.isEmpty() && jobs.getFirst().get("operation") != null) {
                    String op = String.valueOf(jobs.getFirst().get("operation")).trim();
                    if (!op.isEmpty()) return TraceStudioService.normalizeScenario(op);
                }
            } catch (RuntimeException ignored) {
                return "AGENT";
            }
        }
        return "AGENT";
    }

    public Map<String, Object> read(String attemptId, long owner) throws Exception {
        var rows = db.queryForList(
                "SELECT owner_id,job_id,span_count,tool_count,model_count,error_count,total_ms,object_key,created_at FROM pf_attempt_trace WHERE attempt_id=?",
                attemptId);
        // A non-owner gets the same 404 as a missing row: no existence oracle over attempt ids.
        if (rows.isEmpty() || ((Number) rows.getFirst().get("owner_id")).longValue() != owner) throw notRecorded();
        var row = rows.getFirst();
        byte[] payload;
        try {
            payload = store.get((String) row.get("object_key"));
        } catch (Exception missing) {
            throw new ApiError(HttpStatus.NOT_FOUND, "该 attempt 的追踪对象缺失");
        }
        List<JsonNode> spans = new ArrayList<>();
        JsonNode fileMeta = null;
        for (String line : new String(payload, StandardCharsets.UTF_8).split("\n")) {
            if (line == null || line.isBlank()) continue;
            JsonNode node;
            try {
                node = mapper.readTree(line);
            } catch (Exception malformed) {
                throw new IllegalStateException("stored trace is not JSONL", malformed);
            }
            if (fileMeta == null && "meta".equals(node.path("kind").asText())) {
                fileMeta = node;
                continue;
            }
            spans.add(node);
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("attempt_id", attemptId);
        meta.put("job_id", row.get("job_id"));
        meta.put("schema", fileMeta == null ? 1 : fileMeta.path("schema").asInt(1));
        String scenario = fileMeta == null ? "" : fileMeta.path("scenario").asText(fileMeta.path("mode").asText(""));
        if (scenario.matches("[A-Za-z0-9_-]{1,64}")) {
            meta.put("scenario", TraceStudioService.normalizeScenario(scenario));
        }
        if (row.get("job_id") != null && !meta.containsKey("scenario")) {
            var jobs = db.queryForList("SELECT operation FROM pf_job WHERE id=? AND owner_id=?", row.get("job_id"), owner);
            if (!jobs.isEmpty()) meta.put("scenario", TraceStudioService.normalizeScenario((String) jobs.getFirst().get("operation")));
        }
        meta.put("span_count", ((Number) row.get("span_count")).intValue());
        meta.put("tool_count", ((Number) row.get("tool_count")).intValue());
        Map<String, Integer> tools = new LinkedHashMap<>();
        for (JsonNode span : spans) {
            if (!"tool".equals(span.path("type").asText(""))) continue;
            tools.merge("planned", 1, Integer::sum);
            tools.merge(TraceStudioService.toolGroup(span.path("status").asText("")), 1, Integer::sum);
        }
        for (String group : List.of("planned", "executed", "not_executed", "blocked", "skipped")) {
            meta.put(group + "_tool_calls", tools.getOrDefault(group, 0));
        }
        meta.put("model_count", ((Number) row.get("model_count")).intValue());
        meta.put("error_count", ((Number) row.get("error_count")).intValue());
        meta.put("total_ms", ((Number) row.get("total_ms")).longValue());
        meta.put("created_at", UtcTimestamps.format(row.get("created_at")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("meta", meta);
        out.put("spans", spans);
        return out;
    }

    private static ApiError notRecorded() {
        return new ApiError(HttpStatus.NOT_FOUND, "该 attempt 未记录追踪");
    }
}
