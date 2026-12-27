package dev.pitayaflow.backend.resilience;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.UtcTimestamps;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Account-isolated snapshot of active and recently completed background tasks across
 * interview transcription/review, video narration/QA, and durable URL imports.
 */
@Service
public final class ActiveTasksService {
    private static final int MAX_TASKS = 30;
    private final JdbcTemplate db;

    public ActiveTasksService(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> snapshot(long ownerId) {
        List<Map<String, Object>> jobs = db.queryForList(
                "SELECT id, subject_kind, media_id, media_version, operation, status, cancel_requested, "
                        + "detached, detached_at, failure_code, created_at, updated_at "
                        + "FROM pf_job WHERE owner_id=? AND ("
                        + "status IN ('QUEUED','RUNNING') OR updated_at >= DATE_SUB(NOW(3), INTERVAL 5 MINUTE)) "
                        + "ORDER BY CASE WHEN status IN ('QUEUED','RUNNING') THEN 0 ELSE 1 END, updated_at DESC LIMIT ?",
                ownerId, MAX_TASKS);

        List<Map<String, Object>> imports = db.queryForList(
                "SELECT id, source_url, title, status, media_id, detached, detached_at, failure_code, created_at, updated_at "
                        + "FROM pf_link_import WHERE owner_id=? AND ("
                        + "status IN ('QUEUED','RUNNING') OR updated_at >= DATE_SUB(NOW(3), INTERVAL 5 MINUTE)) "
                        + "ORDER BY CASE WHEN status IN ('QUEUED','RUNNING') THEN 0 ELSE 1 END, updated_at DESC LIMIT 10",
                ownerId);

        List<Map<String, Object>> items = new ArrayList<>(jobs.size() + imports.size());
        int activeCount = 0;
        for (Map<String, Object> row : jobs) {
            String status = String.valueOf(row.get("status"));
            if (isActiveStatus(status)) activeCount++;
            items.add(toJobView(row, truthy(row.get("detached"))));
        }
        for (Map<String, Object> row : imports) {
            String status = String.valueOf(row.get("status"));
            if (isActiveStatus(status)) activeCount++;
            items.add(toImportView(row, truthy(row.get("detached"))));
        }

        items.sort((left, right) -> {
            int leftRank = isActiveStatus(String.valueOf(left.get("status"))) ? 0 : 1;
            int rightRank = isActiveStatus(String.valueOf(right.get("status"))) ? 0 : 1;
            if (leftRank != rightRank) {
                return Integer.compare(leftRank, rightRank);
            }
            return String.valueOf(right.get("updated_at")).compareTo(String.valueOf(left.get("updated_at")));
        });

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("active_count", activeCount);
        result.put("recommended_poll_ms", activeCount > 0 ? 15_000 : 30_000);
        result.put("max_concurrent_sse", 3);
        result.put("tasks", items);
        return result;
    }

    /**
     * Idempotently hand off a foreground active task into the owner's background task roster
     * (aligned with DSH JobRegistry.detach semantics). Missing or foreign-owned tasks return 404.
     */
    public Map<String, Object> detach(long ownerId, String taskId) {
        if (taskId == null || taskId.isBlank() || taskId.length() > 64) {
            throw ApiError.missing();
        }
        String cleanId = taskId.trim();

        List<Map<String, Object>> jobs = db.queryForList(
                "SELECT id, subject_kind, media_id, media_version, operation, status, cancel_requested, "
                        + "detached, detached_at, failure_code, created_at, updated_at "
                        + "FROM pf_job WHERE id=? AND owner_id=?",
                cleanId, ownerId);
        if (!jobs.isEmpty()) {
            Map<String, Object> row = jobs.getFirst();
            boolean alreadyDetached = truthy(row.get("detached"));
            String status = String.valueOf(row.get("status"));
            if (alreadyDetached) {
                return toJobView(row, true);
            }
            if (!isActiveStatus(status)) {
                throw ApiError.conflict("task is no longer active");
            }
            db.update(
                    "UPDATE pf_job SET detached=TRUE, detached_at=COALESCE(detached_at, NOW(3)), updated_at=NOW(3) "
                            + "WHERE id=? AND owner_id=?",
                    cleanId, ownerId);
            return toJobView(row, true);
        }

        List<Map<String, Object>> imports = db.queryForList(
                "SELECT id, source_url, title, status, media_id, detached, detached_at, failure_code, created_at, updated_at "
                        + "FROM pf_link_import WHERE id=? AND owner_id=?",
                cleanId, ownerId);
        if (!imports.isEmpty()) {
            Map<String, Object> row = imports.getFirst();
            boolean alreadyDetached = truthy(row.get("detached"));
            String status = String.valueOf(row.get("status"));
            if (alreadyDetached) {
                return toImportView(row, true);
            }
            if (!isActiveStatus(status)) {
                throw ApiError.conflict("task is no longer active");
            }
            db.update(
                    "UPDATE pf_link_import SET detached=TRUE, detached_at=COALESCE(detached_at, NOW(3)), updated_at=NOW(3) "
                            + "WHERE id=? AND owner_id=?",
                    cleanId, ownerId);
            return toImportView(row, true);
        }

        throw ApiError.missing();
    }

    private static Map<String, Object> toJobView(Map<String, Object> row, boolean detached) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("task_id", row.get("id"));
        item.put("kind", "JOB");
        item.put("subject_kind", row.get("subject_kind"));
        item.put("target_id", row.get("media_id"));
        item.put("version", row.get("media_version"));
        item.put("operation", row.get("operation"));
        item.put("status", String.valueOf(row.get("status")));
        item.put("cancel_requested", row.get("cancel_requested"));
        item.put("detached", detached);
        if (row.get("detached_at") != null) item.put("detached_at", UtcTimestamps.format(row.get("detached_at")));
        if (row.get("failure_code") != null) item.put("failure_code", row.get("failure_code"));
        if (row.get("created_at") != null) item.put("created_at", UtcTimestamps.format(row.get("created_at")));
        if (row.get("updated_at") != null) item.put("updated_at", UtcTimestamps.format(row.get("updated_at")));
        return item;
    }

    private static Map<String, Object> toImportView(Map<String, Object> row, boolean detached) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("task_id", row.get("id"));
        item.put("kind", "LINK_IMPORT");
        item.put("subject_kind", "MEDIA");
        item.put("target_id", row.get("media_id"));
        item.put("operation", "LINK_IMPORT");
        item.put("source_url", row.get("source_url"));
        item.put("title", row.get("title"));
        item.put("status", String.valueOf(row.get("status")));
        item.put("detached", detached);
        if (row.get("detached_at") != null) item.put("detached_at", UtcTimestamps.format(row.get("detached_at")));
        if (row.get("failure_code") != null) item.put("failure_code", row.get("failure_code"));
        if (row.get("created_at") != null) item.put("created_at", UtcTimestamps.format(row.get("created_at")));
        if (row.get("updated_at") != null) item.put("updated_at", UtcTimestamps.format(row.get("updated_at")));
        return item;
    }

    private static boolean truthy(Object value) {
        return Boolean.TRUE.equals(value) || (value instanceof Number num && num.intValue() != 0);
    }

    private static boolean isActiveStatus(String status) {
        return "QUEUED".equals(status) || "RUNNING".equals(status);
    }
}
