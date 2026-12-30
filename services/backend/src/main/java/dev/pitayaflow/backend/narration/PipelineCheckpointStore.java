package dev.pitayaflow.backend.narration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner.TranscriptionWindow;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Durable per-chunk checkpoint repository backed by {@code pf_pipeline_checkpoint}.
 * Allows 120-minute segmented ASR and visual OCR jobs to resume from the exact failed window
 * after a worker restart without re-spending provider credits on already-completed chunks.
 */
@Service
public final class PipelineCheckpointStore {
    private static final Set<String> VALID_STATUSES = Set.of("RUNNING", "COMPLETED", "FAILED", "UNKNOWN");
    private static final String WINDOW_METADATA = """
            CASE WHEN JSON_VALID(units_json) THEN JSON_OBJECT(
                'epoch', JSON_EXTRACT(units_json, '$.epoch'),
                'call_id', JSON_EXTRACT(units_json, '$.call_id'),
                'attempt_id', JSON_EXTRACT(units_json, '$.attempt_id'),
                'ledger_state', JSON_EXTRACT(units_json, '$.ledger_state'),
                'failure_code', JSON_EXTRACT(units_json, '$.failure_code'),
                'at_ms', JSON_EXTRACT(units_json, '$.at_ms'),
                'duration_ms', JSON_EXTRACT(units_json, '$.duration_ms'),
                'http_attempts', JSON_EXTRACT(units_json, '$.http_attempts'),
                'audio_seconds_sent', JSON_EXTRACT(units_json, '$.audio_seconds_sent'),
                'provider_duration_ms', JSON_EXTRACT(units_json, '$.provider_duration_ms'),
                'provider_request_id', JSON_EXTRACT(units_json, '$.provider_request_id'),
                'reused_from_job_id', JSON_EXTRACT(units_json, '$.reused_from_job_id')) END AS units_json
            """;

    public record ChunkCheckpoint(
            int chunkIndex,
            long startMs,
            long endMs,
            String status,
            @Nullable String unitsJson) {}

    private final JdbcTemplate db;

    @Autowired
    public PipelineCheckpointStore(JdbcTemplate db) {
        this.db = db;
    }

    public Map<Integer, ChunkCheckpoint> loadCompleted(String jobId, String stage) {
        return load(jobId, stage, " AND status = 'COMPLETED'", "units_json");
    }

    public Map<Integer, ChunkCheckpoint> loadAll(String jobId, String stage) {
        return load(jobId, stage, "", "units_json");
    }

    private Map<Integer, ChunkCheckpoint> load(String jobId, String stage, String filter, String payload) {
        var rows = db.queryForList("SELECT chunk_index, start_ms, end_ms, status, " + payload
                + " FROM pf_pipeline_checkpoint WHERE job_id = ? AND stage = ?" + filter
                + " ORDER BY chunk_index ASC", jobId, stage);
        Map<Integer, ChunkCheckpoint> out = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            int idx = ((Number) row.get("chunk_index")).intValue();
            long startMs = ((Number) row.get("start_ms")).longValue();
            long endMs = ((Number) row.get("end_ms")).longValue();
            String status = String.valueOf(row.get("status"));
            String unitsJson = row.get("units_json") == null ? null : String.valueOf(row.get("units_json"));
            out.put(idx, new ChunkCheckpoint(idx, startMs, endMs, status, unitsJson));
        }
        return out;
    }

    public void saveCompleted(String jobId, String stage, int chunkIndex, long startMs, long endMs, String unitsJson) {
        saveState(jobId, stage, chunkIndex, startMs, endMs, "COMPLETED", unitsJson);
    }

    public void saveState(String jobId, String stage, int chunkIndex, long startMs, long endMs,
            String status, @Nullable String unitsJson) {
        if (status == null || !VALID_STATUSES.contains(status)) {
            throw new IllegalArgumentException("invalid pipeline checkpoint status");
        }
        db.update(
                "INSERT INTO pf_pipeline_checkpoint(job_id, stage, chunk_index, start_ms, end_ms, status, units_json) "
                        + "VALUES(?, ?, ?, ?, ?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE start_ms = VALUES(start_ms), end_ms = VALUES(end_ms), "
                        + "status = VALUES(status), units_json = VALUES(units_json), updated_at = NOW(3)",
                jobId, stage, chunkIndex, startMs, endMs, status, unitsJson);
    }

    /** Structural data shared by the worker, task view and trace. */
    public record WindowStage(
            TranscriptionWindow window,
            String status,
            boolean reused,
            @Nullable String callId,
            @Nullable String attemptId,
            @Nullable String ledgerState,
            @Nullable String failureCode,
            long atMs,
            long durationMs,
            @Nullable String blockedBy,
            @Nullable Integer httpAttempts,
            @Nullable Double audioSecondsSent,
            @Nullable Long providerDurationMs,
            @Nullable String providerRequestId) {
        public WindowStage(TranscriptionWindow window, String status, boolean reused,
                @Nullable String callId, @Nullable String attemptId, @Nullable String ledgerState,
                @Nullable String failureCode, long atMs, long durationMs) {
            this(window, status, reused, callId, attemptId, ledgerState, failureCode, atMs, durationMs,
                    null, null, null, null, null);
        }

        public WindowStage(TranscriptionWindow window, String status, boolean reused,
                @Nullable String callId, @Nullable String attemptId, @Nullable String ledgerState,
                @Nullable String failureCode, long atMs, long durationMs, @Nullable String blockedBy) {
            this(window, status, reused, callId, attemptId, ledgerState, failureCode, atMs, durationMs,
                    blockedBy, null, null, null, null);
        }

        public static WindowStage pending(TranscriptionWindow window) {
            return new WindowStage(window, "PENDING", false, null, null, null, null, 0, 0,
                    null, null, null, null, null);
        }

        public boolean failed() {
            return "FAILED".equals(status) || "UNKNOWN".equals(status);
        }

        public static String safeCode(@Nullable String code) {
            return code != null && code.matches("[A-Z][A-Z0-9_]{0,39}") ? code : "VIDEO_ASR_FAILED";
        }

        private static String identifier(JsonNode node) {
            String id = node.textValue();
            return id != null && id.matches("[A-Za-z0-9_-]{1,64}") ? id : null;
        }

        private static String requestIdentifier(JsonNode node) {
            String id = node.textValue();
            return id != null && id.matches("[A-Za-z0-9._:-]{1,128}") ? id : null;
        }

        private static Integer nonNegativeInt(JsonNode node) {
            return node.isIntegralNumber() && node.canConvertToInt() && node.asInt() >= 0
                    ? node.asInt() : null;
        }

        private static Double nonNegativeDouble(JsonNode node) {
            return node.isNumber() && Double.isFinite(node.asDouble()) && node.asDouble() >= 0.0
                    ? node.asDouble() : null;
        }

        private static Long nonNegativeLong(JsonNode node) {
            return node.isIntegralNumber() && node.canConvertToLong() && node.asLong() >= 0L
                    ? node.asLong() : null;
        }

        private static WindowStage from(TranscriptionWindow window, String status, JsonNode meta, boolean reused) {
            String code = meta.hasNonNull("failure_code") ? safeCode(meta.path("failure_code").textValue()) : null;
            return new WindowStage(window, status, reused, identifier(meta.path("call_id")),
                    identifier(meta.path("attempt_id")), identifier(meta.path("ledger_state")), code,
                    Math.max(0, meta.path("at_ms").asLong()), Math.max(0, meta.path("duration_ms").asLong()),
                    identifier(meta.path("blocked_by")),
                    nonNegativeInt(meta.path("http_attempts")),
                    nonNegativeDouble(meta.path("audio_seconds_sent")),
                    nonNegativeLong(meta.path("provider_duration_ms")),
                    requestIdentifier(meta.path("provider_request_id")));
        }

        private WindowStage reconcile(@Nullable Map<String, Object> call, boolean blocked, @Nullable String blocker) {
            String state = call == null ? ledgerState : (String) call.get("state");
            String code = failureCode;
            String outcome = status;
            String resolvedBlocker = blockedBy;
            if ("UNKNOWN".equals(state) || "UNKNOWN_CHARGED".equals(state)) {
                // A deterministic rejection can coexist with an unsettled reservation.
                if (!"FAILED".equals(status)) outcome = "UNKNOWN";
                if (code == null && call != null) code = safeCode((String) call.get("failure_code"));
            } else if (blocked && ("PENDING".equals(status) || "RUNNING".equals(status))) {
                outcome = "NOT_EXECUTED";
                if (resolvedBlocker == null) resolvedBlocker = blocker;
            }
            return new WindowStage(window, outcome, reused, callId, attemptId, state, code, atMs, durationMs,
                    resolvedBlocker, httpAttempts, audioSecondsSent, providerDurationMs, providerRequestId);
        }

        private Map<String, Object> view() {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("window_index", window.index());
            row.put("start_ms", window.startMs());
            row.put("end_ms", window.endMs());
            row.put("status", status);
            row.put("reused", reused);
            row.put("retryable", failed());
            row.put("at_ms", atMs);
            row.put("duration_ms", durationMs);
            if (callId != null) row.put("call_id", callId);
            if (attemptId != null) row.put("attempt_id", attemptId);
            if (ledgerState != null) row.put("ledger_state", ledgerState);
            if (failureCode != null) row.put("failure_code", failureCode);
            if (blockedBy != null) row.put("blocked_by", blockedBy);
            if (httpAttempts != null) row.put("http_attempts", httpAttempts);
            if (audioSecondsSent != null) row.put("audio_seconds_sent", audioSecondsSent);
            if (providerDurationMs != null) row.put("provider_duration_ms", providerDurationMs);
            if (providerRequestId != null) row.put("provider_request_id", providerRequestId);
            return row;
        }
    }

    public record NarrationSnapshot(List<WindowStage> stages, boolean published, Map<String, Object> summary) {
        public void addTo(Map<String, Object> view, String jobId) {
            view.put("trace_attempt_id", jobId);
            view.put("captions_published", published);
            view.put("window_stages", stages.stream().map(WindowStage::view).toList());
            view.put("call_ledger_summary", summary);
        }
    }

    public static NarrationSnapshot snapshot(List<WindowStage> stages, String jobStatus, List<Map<String, Object>> calls) {
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        int committed = 0;
        int unknown = 0;
        int charged = 0;
        int reported = 0;
        boolean estimated = false;
        for (var call : calls) {
            byId.put((String) call.get("call_id"), call);
            if ("COMMITTED".equals(call.get("state"))) committed++;
            if ("UNKNOWN".equals(call.get("state"))) unknown++;
            if ("UNKNOWN_CHARGED".equals(call.get("state"))) charged++;
            if ("REPORTED".equals(call.get("usage_status"))) reported++;
            if ("ESTIMATED".equals(call.get("usage_status"))) estimated = true;
        }
        String usage = "UNREPORTED";
        if (reported > 0 && reported == calls.size()) {
            usage = "REPORTED";
        } else if (reported > 0 || estimated) {
            usage = "PARTIAL";
        }
        boolean blocked = "FAILED".equals(jobStatus) || "CANCELLED".equals(jobStatus);
        String firstBlocker = null;
        List<WindowStage> merged = new ArrayList<>(stages.size());
        int reused = 0;
        int totalHttpAttempts = 0;
        boolean hasHttpAttempts = false;
        double totalAudioSeconds = 0.0;
        boolean hasAudioSeconds = false;
        long totalProviderDurationMs = 0L;
        boolean hasProviderDuration = false;
        for (var stage : stages) {
            var current = stage.reconcile(byId.get(stage.callId()), blocked, firstBlocker);
            if (current.reused()) reused++;
            if (current.httpAttempts() != null) {
                hasHttpAttempts = true;
                totalHttpAttempts += current.httpAttempts();
            }
            if (current.audioSecondsSent() != null) {
                hasAudioSeconds = true;
                totalAudioSeconds += current.audioSecondsSent();
            }
            if (current.providerDurationMs() != null) {
                hasProviderDuration = true;
                totalProviderDurationMs += current.providerDurationMs();
            }
            merged.add(current);
            if (current.failed() && firstBlocker == null) {
                firstBlocker = "span-" + (current.window().index() + 1);
            }
            blocked |= current.failed();
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total_calls", calls.size());
        summary.put("committed_calls", committed);
        summary.put("unknown_calls", unknown);
        summary.put("unknown_charged_calls", charged);
        summary.put("reused_windows", reused);
        summary.put("usage_status", usage);
        if (hasHttpAttempts) summary.put("http_attempts", totalHttpAttempts);
        if (hasAudioSeconds) summary.put("audio_seconds_sent", Math.round(totalAudioSeconds * 1000.0) / 1000.0);
        if (hasProviderDuration) summary.put("provider_duration_ms", totalProviderDurationMs);
        return new NarrationSnapshot(merged, "SUCCEEDED".equals(jobStatus), summary);
    }

    public static List<TranscriptionWindow> windows(@Nullable Long duration, boolean segmented) {
        if (duration == null || duration <= 0 || duration > SegmentedNarrationPlanner.COURSE_MAX_DURATION_MS) {
            return List.of();
        }
        if (!segmented) return List.of(new TranscriptionWindow(0, 0, duration, 0));
        return new SegmentedNarrationPlanner().plan(SegmentedNarrationPlanner.Track.PUBLIC_COURSE, duration).windows();
    }

    public static NarrationSnapshot readNarration(ObjectMapper mapper, @Nullable PipelineCheckpointStore store,
            String jobId, String status, @Nullable JsonNode result, List<TranscriptionWindow> windows,
            long epoch, List<Map<String, Object>> calls) {
        boolean active = "QUEUED".equals(status) || "RUNNING".equals(status);
        List<WindowStage> stages = new ArrayList<>();
        if (!active && result != null && result.path("window_stages").isArray()) {
            for (JsonNode item : result.path("window_stages")) {
                int index = item.path("window_index").asInt(-1);
                long start = item.path("start_ms").asLong(-1);
                long end = item.path("end_ms").asLong(-1);
                String state = item.path("status").asText();
                if (index != stages.size() || start < 0 || end <= start
                        || !(VALID_STATUSES.contains(state) || "NOT_EXECUTED".equals(state))) continue;
                var window = new TranscriptionWindow(index, start, end, 0);
                stages.add(WindowStage.from(window, state, item, item.path("reused").asBoolean()));
            }
        } else if (!"SUCCEEDED".equals(status)) {
            // Polling must not fetch saved utterances from the database.
            var rows = store == null ? Map.<Integer, ChunkCheckpoint>of() : store.load(jobId, "VIDEO_ASR", "", WINDOW_METADATA);
            for (var window : windows) {
                var checkpoint = rows.get(window.index());
                if (checkpoint == null || checkpoint.startMs() != window.startMs() || checkpoint.endMs() != window.endMs()) {
                    stages.add(WindowStage.pending(window));
                    continue;
                }
                try {
                    JsonNode meta = checkpoint.unitsJson() == null ? mapper.createObjectNode() : mapper.readTree(checkpoint.unitsJson());
                    boolean reused = "COMPLETED".equals(checkpoint.status())
                            && (meta.path("epoch").asLong(epoch) < epoch || meta.hasNonNull("reused_from_job_id"));
                    stages.add(WindowStage.from(window, checkpoint.status(), meta, reused));
                } catch (JsonProcessingException invalid) {
                    throw new IllegalStateException("invalid checkpoint metadata", invalid);
                }
            }
        }
        return snapshot(stages, status, calls);
    }

    /** Progress polling needs only a covering index read, never the saved transcript payload. */
    public int completedCount(String jobId, String stage) {
        return db.queryForObject("SELECT COUNT(*) FROM pf_pipeline_checkpoint "
                + "WHERE job_id=? AND stage=? AND status='COMPLETED'", Integer.class, jobId, stage);
    }

    /**
     * Finds the most recent failed narration job within the 24-hour checkpoint retention window
     * that matches the exact input identity and still holds at least one completed window checkpoint.
     */
    @Nullable
    public String findLatestReusableFailedJobId(
            long ownerId, String mediaId, long mediaVersion, String requestDigest, String excludeJobId) {
        var ids = db.queryForList("SELECT j.id FROM pf_job j "
                + "WHERE j.owner_id=? AND j.operation='VIDEO_ASR' AND j.subject_kind='PUBLIC_VIDEO' "
                + "AND j.media_id=? AND j.media_version=? AND j.request_digest=? "
                + "AND j.status='FAILED' AND j.id<>? "
                + "AND j.updated_at >= DATE_SUB(NOW(3), INTERVAL 24 HOUR) "
                + "AND EXISTS (SELECT 1 FROM pf_pipeline_checkpoint c "
                + "WHERE c.job_id=j.id AND c.stage='VIDEO_ASR' AND c.status='COMPLETED') "
                + "ORDER BY j.updated_at DESC, j.id DESC LIMIT 1",
                String.class, ownerId, mediaId, mediaVersion, requestDigest, excludeJobId);
        return ids.isEmpty() ? null : ids.getFirst();
    }

    /**
     * Handles expired, cancelled and legacy jobs whose worker never reached its terminal transaction.
     * SUCCEEDED and CANCELLED checkpoints are pruned immediately; FAILED jobs retain COMPLETED
     * window checkpoints for 24 hours so a fresh retry submission can reuse verified windows.
     */
    public void pruneTerminatedNarrations() {
        var immediateIds = db.queryForList("SELECT DISTINCT c.job_id FROM pf_pipeline_checkpoint c "
                + "JOIN pf_job j ON j.id=c.job_id WHERE c.stage='VIDEO_ASR' "
                + "AND j.operation='VIDEO_ASR' AND j.subject_kind='PUBLIC_VIDEO' "
                + "AND (j.status IN ('SUCCEEDED','CANCELLED') "
                + "OR (j.status='FAILED' AND j.updated_at < DATE_SUB(NOW(3), INTERVAL 24 HOUR))) LIMIT 64",
                String.class);
        if (!immediateIds.isEmpty()) {
            String slots = String.join(",", java.util.Collections.nCopies(immediateIds.size(), "?"));
            db.update("DELETE FROM pf_pipeline_checkpoint WHERE stage='VIDEO_ASR' AND job_id IN (" + slots + ")",
                    immediateIds.toArray());
        }
        var failedIncompleteIds = db.queryForList("SELECT DISTINCT c.job_id FROM pf_pipeline_checkpoint c "
                + "JOIN pf_job j ON j.id=c.job_id WHERE c.stage='VIDEO_ASR' AND c.status<>'COMPLETED' "
                + "AND j.operation='VIDEO_ASR' AND j.subject_kind='PUBLIC_VIDEO' "
                + "AND j.status='FAILED' LIMIT 64", String.class);
        if (!failedIncompleteIds.isEmpty()) {
            String slots = String.join(",", java.util.Collections.nCopies(failedIncompleteIds.size(), "?"));
            db.update("DELETE FROM pf_pipeline_checkpoint WHERE stage='VIDEO_ASR' AND status<>'COMPLETED' "
                    + "AND job_id IN (" + slots + ")", failedIncompleteIds.toArray());
        }
    }

    public int clearIncomplete(String jobId, String stage) {
        return db.update("DELETE FROM pf_pipeline_checkpoint WHERE job_id = ? AND stage = ? AND status <> 'COMPLETED'",
                jobId, stage);
    }

    public int clear(String jobId, String stage) {
        return db.update("DELETE FROM pf_pipeline_checkpoint WHERE job_id = ? AND stage = ?", jobId, stage);
    }
}
