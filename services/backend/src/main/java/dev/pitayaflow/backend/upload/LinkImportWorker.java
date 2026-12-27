package dev.pitayaflow.backend.upload;

import java.util.List;
import java.util.Map;
import java.util.UUID;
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

        String mediaId;
        try {
            // Runtime configuration may have narrowed the allowlist since admission.
            String approvedUrl = imports.validateAndNormalizeUrl(normalizedUrl).normalizedUrl();
            mediaId = fetcher.fetch(ownerId, id, approvedUrl, title);
            if (mediaId == null || mediaId.isBlank()) {
                throw new IllegalStateException("import fetcher returned empty media_id");
            }
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("link_import_fetch_error import_id={} type={}", id, ex.getClass().getSimpleName());
            return fail(id, ownerToken, FAILURE_FETCH_FAILED);
        }

        int settled = db.update(
                "UPDATE pf_link_import SET status='COMPLETED', media_id=?, failure_code=NULL, "
                        + "lease_until=NULL, updated_at=NOW(3) "
                        + "WHERE id=? AND owner_token=? AND status='RUNNING' AND lease_until>NOW(3) "
                        + "AND private_study_confirmed_at IS NOT NULL",
                mediaId.trim(), id, ownerToken);
        if (settled != 1) {
            // Losing the claim does not prove the external operation had no side effects.
            log.warn("link_import_result_not_committed import_id={}", id);
            return false;
        }
        log.info("link_import_completed import_id={} media_id={}", id, mediaId.trim());
        return true;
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
