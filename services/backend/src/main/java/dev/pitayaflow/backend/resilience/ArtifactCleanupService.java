package dev.pitayaflow.backend.resilience;

import dev.pitayaflow.backend.LogRedactor;
import dev.pitayaflow.backend.ObjectStore;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Pre-registers external artifact writes (object storage / vector index) before I/O
 * and schedules asynchronous compensation cleanup on media deletion or abandonment.
 */
@Service
public final class ArtifactCleanupService {
    private static final Logger log = LoggerFactory.getLogger(ArtifactCleanupService.class);
    private static final int BATCH_LIMIT = 20;
    private static final int SWEEP_BATCH_LIMIT = 100;
    private static final int CLAIM_LEASE_SECONDS = 60;
    private static final int BASE_BACKOFF_SECONDS = 10;
    private static final int MAX_BACKOFF_SECONDS = 3600;
    private static final int MAX_ERROR_LENGTH = 200;
    private static final String UPLOAD_STAGING_PREFIX = "upload-staging/";

    private final JdbcTemplate db;
    @Nullable
    private final TransactionTemplate transaction;
    @Nullable
    private final ObjectStore objectStore;

    @Autowired
    public ArtifactCleanupService(
            JdbcTemplate db,
            @Nullable TransactionTemplate transaction,
            @Nullable ObjectStore objectStore) {
        this.db = db;
        this.transaction = transaction;
        this.objectStore = objectStore;
    }

    public ArtifactCleanupService(JdbcTemplate db) {
        this(db, null, null);
    }

    public String registerPendingWrite(
            long ownerId, String subjectKind, String subjectId, String storageKind, String objectKey, int ttlSeconds) {
        String id = UUID.randomUUID().toString();
        int safeTtl = Math.max(30, ttlSeconds);
        db.update(
                "INSERT INTO pf_artifact_write(id, owner_id, subject_kind, subject_id, storage_kind, object_key, status, expires_at) "
                        + "VALUES(?,?,?,?,?,?,'PENDING', DATE_ADD(NOW(3), INTERVAL ? SECOND))",
                id, ownerId, subjectKind, subjectId, storageKind, objectKey, safeTtl);
        return id;
    }

    public void commitWrite(String writeId) {
        db.update(
                "UPDATE pf_artifact_write SET status='COMMITTED', committed_at=NOW(3) WHERE id=? AND status='PENDING'",
                writeId);
    }

    public void enqueueCleanup(String subjectKind, String subjectId, String storageKind, String objectKey) {
        db.update(
                "INSERT INTO pf_media_cleanup(subject_kind, subject_id, storage_kind, object_key) VALUES(?,?,?,?)",
                subjectKind, subjectId, storageKind, objectKey);
    }

    public int sweepExpiredPendingWrites() {
        if (transaction != null) {
            Integer result = transaction.execute(status -> doSweepExpiredPendingWrites());
            return result == null ? 0 : result;
        }
        return doSweepExpiredPendingWrites();
    }

    private int doSweepExpiredPendingWrites() {
        List<Map<String, Object>> expired = db.queryForList(
                "SELECT id, subject_kind, subject_id, storage_kind, object_key "
                        + "FROM pf_artifact_write "
                        + "WHERE status = 'PENDING' AND expires_at < NOW(3) "
                        + "ORDER BY expires_at ASC, id ASC LIMIT ? FOR UPDATE",
                SWEEP_BATCH_LIMIT);
        int enqueued = 0;
        for (Map<String, Object> row : expired) {
            String id = String.valueOf(row.get("id"));
            String subjectKind = String.valueOf(row.get("subject_kind"));
            String subjectId = String.valueOf(row.get("subject_id"));
            String storageKind = String.valueOf(row.get("storage_kind"));
            String objectKey = String.valueOf(row.get("object_key"));
            int updated = db.update(
                    "UPDATE pf_artifact_write SET status = 'EXPIRED' WHERE id = ? AND status = 'PENDING'",
                    id);
            if (updated != 1) {
                continue;
            }
            db.update(
                    "INSERT INTO pf_media_cleanup(subject_kind, subject_id, storage_kind, object_key) VALUES(?,?,?,?)",
                    subjectKind, subjectId, storageKind, objectKey);
            enqueued++;
        }
        return enqueued;
    }

    public int processDueCleanups() {
        if (objectStore == null) {
            return 0;
        }
        List<Map<String, Object>> due = db.queryForList(
                "SELECT id, subject_kind, subject_id, storage_kind, object_key, attempts "
                        + "FROM pf_media_cleanup "
                        + "WHERE completed_at IS NULL "
                        + "AND next_retry_at <= NOW(3) "
                        + "AND (claim_until IS NULL OR claim_until < NOW(3)) "
                        + "ORDER BY id ASC LIMIT ?",
                BATCH_LIMIT);
        int completed = 0;
        for (Map<String, Object> row : due) {
            long id = ((Number) row.get("id")).longValue();
            int attempts = row.get("attempts") instanceof Number n ? n.intValue() : 0;
            String subjectKind = row.get("subject_kind") == null ? "" : String.valueOf(row.get("subject_kind"));
            String subjectId = row.get("subject_id") == null ? "" : String.valueOf(row.get("subject_id"));
            String objectKey = row.get("object_key") == null ? "" : String.valueOf(row.get("object_key"));
            String claimToken = UUID.randomUUID().toString();
            int claimed = db.update(
                    "UPDATE pf_media_cleanup "
                            + "SET claim_token = ?, "
                            + "claim_until = DATE_ADD(NOW(3), INTERVAL ? SECOND), "
                            + "next_retry_at = DATE_ADD(NOW(3), INTERVAL ? SECOND) "
                            + "WHERE id = ? AND completed_at IS NULL AND attempts = ? "
                            + "AND next_retry_at <= NOW(3) "
                            + "AND (claim_until IS NULL OR claim_until < NOW(3))",
                    claimToken, CLAIM_LEASE_SECONDS, CLAIM_LEASE_SECONDS, id, attempts);
            if (claimed != 1) {
                continue;
            }
            try {
                if (!objectKey.isBlank()) {
                    int mediaReferences = countActiveMediaReferences(objectKey);
                    int publicVideoReferences = countActivePublicVideoReferences(objectKey);
                    int keyframeReferences = countActiveKeyframeReferences(objectKey);
                    int uploadChunkReferences = countActiveUploadChunkReferences(objectKey);
                    if (mediaReferences > 0 || publicVideoReferences > 0
                            || keyframeReferences > 0 || uploadChunkReferences > 0) {
                        db.update(
                                "UPDATE pf_media_cleanup SET completed_at = NOW(3), claim_token = NULL, claim_until = NULL, last_error = ? "
                                        + "WHERE id = ? AND claim_token = ? AND completed_at IS NULL",
                                "SKIPPED_ACTIVE_REFERENCE", id, claimToken);
                        log.warn("artifact_cleanup_skipped_active_reference id={} media_refs={} public_video_refs={} "
                                + "keyframe_refs={} upload_chunk_refs={}",
                                id, mediaReferences, publicVideoReferences, keyframeReferences, uploadChunkReferences);
                        completed++;
                        continue;
                    }
                    objectStore.delete(objectKey);
                }
                db.update(
                        "UPDATE pf_media_cleanup "
                                + "SET completed_at = NOW(3), claim_token = NULL, claim_until = NULL, last_error = NULL "
                                + "WHERE id = ? AND claim_token = ? AND completed_at IS NULL",
                        id, claimToken);
                if ("MEDIA".equals(subjectKind) && !subjectId.isBlank()) {
                    db.update("UPDATE pf_media SET status = 'DELETED' WHERE id = ? AND status = 'DELETING'", subjectId);
                }
                completed++;
            } catch (Exception ex) {
                int nextAttempts = attempts + 1;
                int backoffSeconds = Math.min(MAX_BACKOFF_SECONDS,
                        BASE_BACKOFF_SECONDS << Math.min(nextAttempts - 1, 8));
                String safeError = sanitizeError(ex);
                db.update(
                        "UPDATE pf_media_cleanup "
                                + "SET attempts = ?, "
                                + "next_retry_at = DATE_ADD(NOW(3), INTERVAL ? SECOND), "
                                + "claim_token = NULL, claim_until = NULL, last_error = ? "
                                + "WHERE id = ? AND claim_token = ? AND completed_at IS NULL",
                        nextAttempts, backoffSeconds, safeError, id, claimToken);
                log.warn("artifact_cleanup_retry id={} attempts={} retry_in_s={}", id, nextAttempts, backoffSeconds);
            }
        }
        return completed;
    }

    private int countActiveMediaReferences(String objectKey) {
        Integer count = db.queryForObject(
                "SELECT COUNT(*) FROM pf_media WHERE object_key = ? AND status = 'ACTIVE'",
                Integer.class, objectKey);
        return count == null ? 0 : count;
    }

    private int countActivePublicVideoReferences(String objectKey) {
        Integer count = db.queryForObject(
                "SELECT COUNT(*) FROM pf_public_video WHERE status <> 'WITHDRAWN' AND (object_key = ? OR cover_key = ?)",
                Integer.class, objectKey, objectKey);
        return count == null ? 0 : count;
    }

    private int countActiveKeyframeReferences(String objectKey) {
        if (objectKey == null || !objectKey.contains("/keyframes/")) {
            return 0;
        }
        try {
            Integer count = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_video_segment s "
                            + "JOIN pf_public_video v ON v.id = s.video_id AND v.source_version = s.source_version "
                            + "WHERE s.thumbnail_object_key = ? AND v.status <> 'WITHDRAWN'",
                    Integer.class, objectKey);
            return count == null ? 0 : count;
        } catch (Exception failure) {
            throw new IllegalStateException("active keyframe reference check failed", failure);
        }
    }

    private int countActiveUploadChunkReferences(String objectKey) {
        if (objectKey == null || !objectKey.startsWith(UPLOAD_STAGING_PREFIX)) {
            return 0;
        }
        int slash = objectKey.indexOf('/', UPLOAD_STAGING_PREFIX.length());
        if (slash <= UPLOAD_STAGING_PREFIX.length()) {
            return 0;
        }
        String uploadId = objectKey.substring(UPLOAD_STAGING_PREFIX.length(), slash);
        if (uploadId.isBlank()) {
            return 0;
        }
        Integer count = db.queryForObject(
                "SELECT COUNT(*) FROM pf_upload_chunk_binding b "
                        + "JOIN pf_upload_session s ON s.upload_id = b.upload_id "
                        + "WHERE b.upload_id = ? AND b.object_key = ? AND s.status IN ('OPEN', 'MERGING')",
                Integer.class, uploadId, objectKey);
        return count == null ? 0 : count;
    }

    private static String sanitizeError(Exception ex) {
        String raw = ex.getMessage();
        String summary = (raw == null || raw.isBlank())
                ? ex.getClass().getSimpleName()
                : ex.getClass().getSimpleName() + ": " + raw;
        return LogRedactor.redact(summary, MAX_ERROR_LENGTH);
    }
}
