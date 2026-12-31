package dev.pitayaflow.backend;

import dev.pitayaflow.backend.observability.PitayaMetrics;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Service owning dead-letter outbox inspection and atomic replay transitions. */
@Service
final class OutboxAdminService {
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final IdentityService identity;
    @Nullable
    private final PitayaMetrics metrics;

    @Autowired
    OutboxAdminService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            IdentityService identity,
            @Nullable PitayaMetrics metrics) {
        this.db = db;
        this.transaction = transaction;
        this.identity = identity;
        this.metrics = metrics;
    }

    Map<String, Object> listDeadLetters(long adminId, int limit) {
        identity.requireAdmin(adminId);
        int bounded = Math.clamp(limit <= 0 ? 50 : limit, 1, 200);
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT o.id AS outbox_id, o.job_id, o.attempts, o.last_error, o.dead_lettered_at, "
                        + "o.created_at, j.operation, j.status AS job_status, j.failure_code "
                        + "FROM pf_outbox o LEFT JOIN pf_job j ON j.id = o.job_id "
                        + "WHERE o.dead_lettered_at IS NOT NULL AND o.delivered_at IS NULL "
                        + "ORDER BY o.dead_lettered_at DESC, o.id DESC LIMIT ?",
                bounded);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", rows.size());
        out.put("items", rows);
        return out;
    }

    Map<String, Object> replayDeadLetter(long adminId, long outboxId) {
        identity.requireAdmin(adminId);
        if (outboxId <= 0) {
            throw ApiError.missing();
        }
        Map<String, Object> result = Objects.requireNonNull(transaction.execute(tx -> {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT o.id, o.job_id, o.delivered_at, o.dead_lettered_at, j.subject_kind, j.media_id, "
                            + "j.media_version, j.status AS job_status, j.failure_code "
                            + "FROM pf_outbox o LEFT JOIN pf_job j ON j.id=o.job_id WHERE o.id = ? FOR UPDATE",
                    outboxId);
            if (rows.size() != 1) {
                throw ApiError.missing();
            }
            Map<String, Object> row = rows.getFirst();
            if (row.get("delivered_at") != null || row.get("dead_lettered_at") == null) {
                throw ApiError.conflict("outbox row is not dead-lettered");
            }
            String jobId = String.valueOf(row.get("job_id"));
            String subjectKind = row.get("subject_kind") == null ? "" : String.valueOf(row.get("subject_kind"));
            if ("PUBLIC_VIDEO".equals(subjectKind)) {
                var videos = db.queryForList(
                        "SELECT status, source_version FROM pf_public_video WHERE id = ? FOR SHARE", row.get("media_id"));
                if (videos.isEmpty() || !"PUBLISHED".equals(videos.getFirst().get("status"))) {
                    throw ApiError.conflict("video is not published");
                }
                if (!(row.get("media_version") instanceof Number jobVersion)
                        || !(videos.getFirst().get("source_version") instanceof Number videoVersion)
                        || jobVersion.longValue() != videoVersion.longValue()) {
                    throw ApiError.conflict("video source version changed");
                }
            }
            String jobStatus = row.get("job_status") == null ? "" : String.valueOf(row.get("job_status"));
            String failureCode = row.get("failure_code") == null ? "" : String.valueOf(row.get("failure_code"));
            if (Set.of("SUCCEEDED", "CANCELLED", "RUNNING").contains(jobStatus)
                    || !"FAILED".equals(jobStatus) || !"OUTBOX_DEAD_LETTERED".equals(failureCode)) {
                throw ApiError.conflict("outbox row is not dead-lettered");
            }
            db.update(
                    "UPDATE pf_outbox SET dead_lettered_at = NULL, attempts = 0, claim_until = NULL, "
                            + "last_error = NULL, next_send_at = NOW(3), delivery_seq = delivery_seq + 1 "
                            + "WHERE id = ?",
                    outboxId);
            int jobRequeued = db.update(
                    "UPDATE pf_job SET status = 'QUEUED', failure_code = NULL, lease_until = NULL, "
                            + "claim_token = NULL, deadline_at = DATE_ADD(NOW(3), INTERVAL 10 MINUTE), "
                            + "updated_at = NOW(3) "
                            + "WHERE id = ? AND status = 'FAILED' AND failure_code = 'OUTBOX_DEAD_LETTERED'",
                    jobId);
            if (jobRequeued != 1) {
                throw ApiError.conflict("outbox row is not dead-lettered");
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("outbox_id", outboxId);
            body.put("job_id", jobId);
            body.put("status", "REQUEUED");
            body.put("job_requeued", jobRequeued == 1);
            return body;
        }));
        if (metrics != null) {
            metrics.recordOutboxEvent("replayed");
        }
        return result;
    }
}
