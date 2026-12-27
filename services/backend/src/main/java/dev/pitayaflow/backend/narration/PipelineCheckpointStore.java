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

    public int clear(String jobId, String stage) {
        return db.update("DELETE FROM pf_pipeline_checkpoint WHERE job_id = ? AND stage = ?", jobId, stage);
    }
}
