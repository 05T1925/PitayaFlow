package dev.pitayaflow.backend.upload;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Lease-based consumer for durable {@code pf_link_import} tasks.
 *
 * <p>Runs on {@code pf.role=worker} (or when invoked explicitly via {@link #processNextDue()}).
 * When no external {@link ImportFetcher} is configured, claimed rows fail explicitly with
 * {@code IMPORT_WORKER_UNCONFIGURED} instead of remaining stuck in {@code QUEUED} forever.
 */
@Component
@ConditionalOnProperty(name = "pf.role", havingValue = "worker")
public final class LinkImportWorker {
    public static final String FAILURE_UNCONFIGURED = "IMPORT_WORKER_UNCONFIGURED";
    public static final String FAILURE_FETCH_FAILED = "IMPORT_FETCH_FAILED";
    private static final Logger log = LoggerFactory.getLogger(LinkImportWorker.class);
    private static final int LEASE_SECONDS = 120;
    private static final long RENEW_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(LEASE_SECONDS / 3);

    private final JdbcTemplate db;
    @Nullable
    private final ImportFetcher fetcher;
    private final LinkImportService imports;

    @Autowired
    public LinkImportWorker(JdbcTemplate db, @Nullable ImportFetcher fetcher, LinkImportService imports) {
        this.db = db;
        this.fetcher = fetcher;
        this.imports = imports;
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 10_000)
    void poll() {
        processNextDue();
    }

    /**
     * Claim one due {@code QUEUED} (or lease-expired {@code RUNNING}) link import row and settle it.
     *
     * @return true only when this worker settled a claim, false when not due, cancelled or superseded.
     */
    public boolean processNextDue() {
        List<Map<String, Object>> candidates = db.queryForList(
                "SELECT id, owner_id, normalized_url, title, attempts, private_study_confirmed_at FROM pf_link_import "
                        + "WHERE status = 'QUEUED' OR (status = 'RUNNING' AND (lease_until IS NULL OR lease_until < NOW(3))) "
                        + "ORDER BY created_at ASC, id ASC LIMIT 1");
        if (candidates.isEmpty()) {
            return false;
        }
        Map<String, Object> row = candidates.getFirst();
        String id = String.valueOf(row.get("id"));
        long ownerId = ((Number) row.get("owner_id")).longValue();
        String normalizedUrl = String.valueOf(row.get("normalized_url"));
        String title = row.get("title") == null ? null : String.valueOf(row.get("title"));
        String ownerToken = UUID.randomUUID().toString();

        int claimed = db.update(
                "UPDATE pf_link_import SET status='RUNNING', owner_token=?, "
                        + "lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND), attempts=attempts+1, updated_at=NOW(3) "
                        + "WHERE id=? AND (status='QUEUED' OR (status='RUNNING' AND (lease_until IS NULL OR lease_until < NOW(3))))",
                ownerToken, LEASE_SECONDS, id);
        if (claimed != 1) {
            return false;
        }

        if (row.get("private_study_confirmed_at") == null) {
            return fail(id, ownerToken, "IMPORT_CONFIRMATION_REQUIRED");
        }
        if (fetcher == null) {
            return fail(id, ownerToken, FAILURE_UNCONFIGURED);
        }

        Claim claim = new Claim(id, ownerToken);
        String mediaId;
        try {
            // Runtime configuration may have narrowed the allowlist since admission.
            String approvedUrl = imports.validateAndNormalizeUrl(normalizedUrl).normalizedUrl();
            var context = new ImportFetcher.FetchContext(claim::cancelled, claim::renewLease, claim::commitMedia);
            // A blocked response read or object PUT can span an entire lease without a byte checkpoint.
            try (var heartbeats = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory())) {
                var heartbeat = heartbeats.scheduleWithFixedDelay(claim::heartbeat,
                        LEASE_SECONDS / 3, LEASE_SECONDS / 3, TimeUnit.SECONDS);
                try {
                    mediaId = fetcher.fetch(ownerId, id, approvedUrl, title, context);
                } finally {
                    heartbeat.cancel(false);
                }
            }
            if (mediaId == null || mediaId.isBlank()) {
                throw new IllegalStateException("import fetcher returned empty media_id");
            }
        } catch (CancellationException cancelled) {
            log.info("link_import_cancelled_or_superseded import_id={}", id);
            return false;
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("link_import_fetch_error import_id={} type={}", id, ex.getClass().getSimpleName());
            return fail(id, ownerToken, FAILURE_FETCH_FAILED);
        }

        if (!claim.committed && !imports.complete(id, ownerToken, mediaId.trim())) {
            // Losing the claim does not prove the external operation had no side effects.
            log.warn("link_import_result_not_committed import_id={}", id);
            return false;
        }
        log.info("link_import_completed import_id={} media_id={}", id, mediaId.trim());
        return true;
    }

    private final class Claim {
        private final String id;
        private final String token;
        private long nextRenewal = System.nanoTime();
        private volatile boolean committed;
        private volatile boolean lost;

        Claim(String id, String token) {
            this.id = id;
            this.token = token;
        }

        boolean cancelled() {
            return lost || db.queryForList("SELECT id FROM pf_link_import WHERE id=? AND owner_token=? "
                    + "AND status='RUNNING' AND lease_until>NOW(3)", id, token).isEmpty();
        }

        void heartbeat() {
            if (committed || lost) return;
            try {
                renewLease();
            } catch (RuntimeException failure) {
                lost = true;
                log.warn("link_import_heartbeat_stopped import_id={} type={}", id, failure.getClass().getSimpleName());
            }
        }

        synchronized void renewLease() {
            if (lost) throw new CancellationException("import claim lost");
            long now = System.nanoTime();
            if (now - nextRenewal < 0) return;
            int renewed = db.update("UPDATE pf_link_import SET lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND) "
                    + "WHERE id=? AND owner_token=? AND status='RUNNING' AND lease_until>NOW(3)",
                    LEASE_SECONDS, id, token);
            if (renewed != 1) throw new CancellationException("import claim lost");
            nextRenewal = now + RENEW_INTERVAL_NANOS;
        }

        void commitMedia(String mediaId, Runnable insertMedia) {
            imports.completeWithMedia(id, token, mediaId, insertMedia);
            committed = true;
        }
    }

    private boolean fail(String id, String ownerToken, String code) {
        int updated = db.update(
                "UPDATE pf_link_import SET status='FAILED', failure_code=?, lease_until=NULL, updated_at=NOW(3) "
                        + "WHERE id=? AND owner_token=? AND status='RUNNING' AND lease_until>NOW(3)",
                code, id, ownerToken);
        if (updated != 1) return false;
        log.warn("link_import_failed import_id={} failure_code={}", id, code);
        return true;
    }
}
