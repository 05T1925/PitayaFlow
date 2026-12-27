package dev.pitayaflow.backend.resilience;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Concurrency deduplication and deferred delivery for jobs sharing the exact same
 * {@code content_sha256}.
 *
 * <p>When another worker already holds a live lease on a {@code RUNNING} job for the same content
 * hash and operation, this service pushes {@code pf_outbox.next_send_at} out by an 8–16 second
 * jittered delay without incrementing {@code attempts} or wasting worker execution slots.
 */
@Service
public final class ContentLeaseDeferralService {
    public static final int MIN_DEFERRAL_SECONDS = 8;
    public static final int MAX_DEFERRAL_SECONDS = 16;
    public static final Set<String> DEDUP_OPERATIONS = Set.of("TRANSCRIBE", "VIDEO_ASR", "VIDEO_ANALYZE", "PROBE");

    private static final Logger log = LoggerFactory.getLogger(ContentLeaseDeferralService.class);

    public record DeferralDecision(
            boolean deferred,
            @Nullable String contentSha256,
            @Nullable String blockingJobId,
            int deferSeconds) {}

    private final JdbcTemplate db;
    private final IntSupplier jitterSecondsSupplier;

    @Autowired
    public ContentLeaseDeferralService(JdbcTemplate db) {
        this(db, () -> ThreadLocalRandom.current().nextInt(MIN_DEFERRAL_SECONDS, MAX_DEFERRAL_SECONDS + 1));
    }

    public ContentLeaseDeferralService(JdbcTemplate db, IntSupplier jitterSecondsSupplier) {
        this.db = db;
        this.jitterSecondsSupplier = jitterSecondsSupplier;
    }

    /**
     * Check whether an in-flight peer with a live lease is already processing the same
     * {@code content_sha256} for the same operation; if so, defer the outbox entry without
     * consuming any delivery {@code attempts}.
     */
    public DeferralDecision checkAndDeferIfBusy(long outboxId, long deliverySeq, String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return new DeferralDecision(false, null, null, 0);
        }
        String cleanJobId = jobId.trim();
        List<Map<String, Object>> jobRows = db.queryForList(
                "SELECT j.operation, "
                        + "CASE WHEN j.subject_kind = 'PUBLIC_VIDEO' THEN v.content_sha256 ELSE m.content_sha256 END AS content_sha256 "
                        + "FROM pf_job j "
                        + "LEFT JOIN pf_media m ON j.subject_kind = 'MEDIA' AND m.id = j.media_id "
                        + "LEFT JOIN pf_public_video v ON j.subject_kind = 'PUBLIC_VIDEO' AND v.id = j.media_id "
                        + "WHERE j.id = ?",
                cleanJobId);
        if (jobRows.isEmpty()) {
            return new DeferralDecision(false, null, null, 0);
        }
        Map<String, Object> job = jobRows.getFirst();
        String operation = job.get("operation") == null ? "" : String.valueOf(job.get("operation"));
        String contentSha = job.get("content_sha256") == null ? "" : String.valueOf(job.get("content_sha256")).trim();
        if (!DEDUP_OPERATIONS.contains(operation) || contentSha.isEmpty()) {
            return new DeferralDecision(false, contentSha.isEmpty() ? null : contentSha, null, 0);
        }

        String blockingJobId = findInFlightPeer(cleanJobId, operation, contentSha);
        if (blockingJobId == null) {
            return new DeferralDecision(false, contentSha, null, 0);
        }

        int deferSeconds = boundedJitter();
        db.update(
                "UPDATE pf_outbox SET claim_until = NULL, "
                        + "next_send_at = DATE_ADD(NOW(3), INTERVAL ? SECOND) "
                        + "WHERE id = ? AND delivery_seq = ? AND delivered_at IS NULL AND dead_lettered_at IS NULL",
                deferSeconds, outboxId, deliverySeq);
        log.info("content_lease_deferred job_id={} blocking_job_id={} operation={} defer_s={}",
                cleanJobId, blockingJobId, operation, deferSeconds);
        return new DeferralDecision(true, contentSha, blockingJobId, deferSeconds);
    }

    /** Lightweight content lock check: returns the blocking RUNNING job id, or null when free. */
    @Nullable
    public String findInFlightPeer(String jobId, String operation, String contentSha256) {
        if (jobId == null || jobId.isBlank() || operation == null || !DEDUP_OPERATIONS.contains(operation)
                || contentSha256 == null || contentSha256.isBlank()) {
            return null;
        }
        List<Map<String, Object>> peers = db.queryForList(
                "SELECT j.id FROM pf_job j "
                        + "LEFT JOIN pf_media m ON j.subject_kind = 'MEDIA' AND m.id = j.media_id "
                        + "LEFT JOIN pf_public_video v ON j.subject_kind = 'PUBLIC_VIDEO' AND v.id = j.media_id "
                        + "JOIN pf_job requested ON requested.id = ? AND requested.owner_id = j.owner_id "
                        + "AND requested.subject_kind = j.subject_kind "
                        + "WHERE j.id <> requested.id AND j.operation = ? AND j.status = 'RUNNING' "
                        + "AND j.lease_until > NOW(3) AND j.cancel_requested = FALSE "
                        + "AND (CASE WHEN j.subject_kind = 'PUBLIC_VIDEO' THEN v.content_sha256 ELSE m.content_sha256 END) = ? "
                        + "LIMIT 1",
                jobId.trim(), operation, contentSha256.trim());
        if (peers.isEmpty() || peers.getFirst().get("id") == null) {
            return null;
        }
        return String.valueOf(peers.getFirst().get("id"));
    }

    /** Defer an outbox entry by job id without modifying {@code attempts}. */
    public int deferJobOutbox(String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return 0;
        }
        int deferSeconds = boundedJitter();
        db.update(
                "UPDATE pf_outbox SET claim_until = NULL, "
                        + "next_send_at = DATE_ADD(NOW(3), INTERVAL ? SECOND) "
                        + "WHERE job_id = ? AND delivered_at IS NULL AND dead_lettered_at IS NULL",
                deferSeconds, jobId.trim());
        return deferSeconds;
    }

    private int boundedJitter() {
        int raw = jitterSecondsSupplier.getAsInt();
        return Math.max(MIN_DEFERRAL_SECONDS, Math.min(MAX_DEFERRAL_SECONDS, raw));
    }
}
