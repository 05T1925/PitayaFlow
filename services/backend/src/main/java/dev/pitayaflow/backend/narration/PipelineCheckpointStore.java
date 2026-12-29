package dev.pitayaflow.backend.narration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT chunk_index, start_ms, end_ms, status, units_json "
                        + "FROM pf_pipeline_checkpoint "
                        + "WHERE job_id = ? AND stage = ? AND status = 'COMPLETED' "
                        + "ORDER BY chunk_index ASC",
                jobId, stage);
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
        db.update(
                "INSERT INTO pf_pipeline_checkpoint(job_id, stage, chunk_index, start_ms, end_ms, status, units_json) "
                        + "VALUES(?, ?, ?, ?, ?, 'COMPLETED', ?) "
                        + "ON DUPLICATE KEY UPDATE start_ms = VALUES(start_ms), end_ms = VALUES(end_ms), "
                        + "status = 'COMPLETED', units_json = VALUES(units_json), updated_at = NOW(3)",
                jobId, stage, chunkIndex, startMs, endMs, unitsJson);
    }

    /** Progress polling needs only a covering index read, never the saved transcript payload. */
    public int completedCount(String jobId, String stage) {
        return db.queryForObject("SELECT COUNT(*) FROM pf_pipeline_checkpoint "
                + "WHERE job_id=? AND stage=? AND status='COMPLETED'", Integer.class, jobId, stage);
    }

    /**
     * Handles expired, cancelled and legacy jobs whose worker never reached its terminal transaction.
     * A terminal job id can never be reclaimed. Read it before touching any checkpoint under a lock,
     * so this pass never takes a checkpoint lock while waiting for an active worker's job row.
     */
    public void pruneTerminatedNarrations() {
        var ids = db.queryForList("SELECT DISTINCT c.job_id FROM pf_pipeline_checkpoint c "
                + "JOIN pf_job j ON j.id=c.job_id WHERE c.stage='VIDEO_ASR' "
                + "AND j.operation='VIDEO_ASR' AND j.subject_kind='PUBLIC_VIDEO' "
                + "AND j.status IN ('SUCCEEDED','CANCELLED','FAILED') LIMIT 64", String.class);
        if (ids.isEmpty()) return;
        String slots = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        db.update("DELETE FROM pf_pipeline_checkpoint WHERE stage='VIDEO_ASR' AND job_id IN (" + slots + ")", ids.toArray());
    }

    public int clear(String jobId, String stage) {
        return db.update("DELETE FROM pf_pipeline_checkpoint WHERE job_id = ? AND stage = ?", jobId, stage);
    }
}
