package dev.pitayaflow.backend;

import dev.pitayaflow.backend.observability.PitayaMetrics;
import dev.pitayaflow.backend.resilience.ContentLeaseDeferralService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Component;

/**
 * Reliable outbox relay decoupled from HTTP request threads with CAS claim,
 * delivery sequence fencing, bounded batching, jittered failure backoff, and dead-letter protection.
 */
@Component
@ConditionalOnExpression("'api'.equals('${pf.role:api}') and ${pf.mq.enabled:true}")
final class OutboxPublisher {
    static final int MAX_ATTEMPTS = 10;

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final int BATCH_LIMIT = 8;
    private static final int CLAIM_SECONDS = 45;
    private static final int MIN_BACKOFF_SECONDS = 2;
    private static final int MAX_BACKOFF_SECONDS = 60;
    private static final int MAX_ERROR_LENGTH = 200;

    private final JdbcTemplate db;
    private final RocketMQTemplate mq;
    private final TransactionTemplate transaction;
    @Nullable
    private final ContentLeaseDeferralService contentDeferral;
    @Nullable
    private final PitayaMetrics metrics;

    @Autowired
    OutboxPublisher(
            JdbcTemplate db,
            RocketMQTemplate mq,
            @Nullable ContentLeaseDeferralService contentDeferral,
            @Nullable PitayaMetrics metrics, @Nullable TransactionTemplate transaction) {
        this.db = db;
        this.mq = mq;
        this.transaction = transaction;
        this.contentDeferral = contentDeferral;
        this.metrics = metrics;
    }

    OutboxPublisher(
            JdbcTemplate db,
            RocketMQTemplate mq,
            @Nullable ContentLeaseDeferralService contentDeferral) {
        this(db, mq, contentDeferral, null, null);
    }

    OutboxPublisher(JdbcTemplate db, RocketMQTemplate mq) {
        this(db, mq, null, null, null);
    }

    @Scheduled(fixedDelay = 500, initialDelay = 1000)
    void deliver() {
        List<Map<String, Object>> due = db.queryForList(
                "SELECT o.id, o.job_id, o.delivery_seq, o.attempts FROM pf_outbox o "
                        + "JOIN pf_job j ON j.id = o.job_id WHERE j.status = 'QUEUED' "
                        + "AND o.delivered_at IS NULL AND o.dead_lettered_at IS NULL "
                        + "AND o.next_send_at <= NOW(3) "
                        + "AND (o.claim_until IS NULL OR o.claim_until < NOW(3)) "
                        + "ORDER BY o.id LIMIT ?",
                BATCH_LIMIT);
        for (Map<String, Object> row : due) {
            long rowId = ((Number) row.get("id")).longValue();
            String jobId = String.valueOf(row.get("job_id"));
            long seq = ((Number) row.get("delivery_seq")).longValue();
            int attempts = ((Number) row.get("attempts")).intValue();
            int claimed = db.update(
                    "UPDATE pf_outbox SET delivery_seq = delivery_seq + 1, "
                            + "claim_until = DATE_ADD(NOW(3), INTERVAL ? SECOND) "
                            + "WHERE id = ? AND delivery_seq = ? AND delivered_at IS NULL AND dead_lettered_at IS NULL",
                    CLAIM_SECONDS, rowId, seq);
            if (claimed != 1) continue;
            long nextSeq = seq + 1;
            List<String> jobStatuses = db.queryForList(
                    "SELECT status FROM pf_job WHERE id = ?", String.class, jobId);
            if (jobStatuses.isEmpty() || !"QUEUED".equals(jobStatuses.getFirst())) {
                db.update(
                        "UPDATE pf_outbox SET claim_until = NULL WHERE id = ? AND delivery_seq = ? "
                                + "AND delivered_at IS NULL",
                        rowId, nextSeq);
                continue;
            }
            if (contentDeferral != null) {
                ContentLeaseDeferralService.DeferralDecision decision =
                        contentDeferral.checkAndDeferIfBusy(rowId, nextSeq, jobId);
                if (decision.deferred()) {
                    continue;
                }
            }
            try {
                mq.syncSend("pf-s1-probe", jobId, 3000);
                db.update(
                        "UPDATE pf_outbox SET delivered_at = NOW(3), claim_until = NULL, last_error = NULL "
                                + "WHERE id = ? AND delivery_seq = ? AND delivered_at IS NULL",
                        rowId, nextSeq);
                if (metrics != null) {
                    metrics.recordOutboxEvent("delivered");
                }
            } catch (Exception ex) {
                int nextAttempt = attempts + 1;
                String safeError = sanitizeError(ex);
                if (nextAttempt >= MAX_ATTEMPTS) {
                    int deadLettered = markDeadLetter(rowId, nextSeq, jobId, nextAttempt, safeError);
                    if (deadLettered == 1) {
                        if (metrics != null) {
                            metrics.recordOutboxEvent("dead_lettered");
                        }
                    }
                    log.error("outbox_relay_dead_lettered job_id={} attempts={} error={}", jobId, nextAttempt, safeError);
                    continue;
                }
                int base = Math.min(MAX_BACKOFF_SECONDS, MIN_BACKOFF_SECONDS << Math.min(nextAttempt, 5));
                int jittered = Math.max(MIN_BACKOFF_SECONDS, ThreadLocalRandom.current().nextInt(base / 2 + 1, base + 1));
                db.update(
                        "UPDATE pf_outbox SET attempts = ?, claim_until = NULL, last_error = ?, "
                                + "next_send_at = DATE_ADD(NOW(3), INTERVAL ? SECOND) "
                                + "WHERE id = ? AND delivery_seq = ? AND delivered_at IS NULL",
                        nextAttempt, safeError, jittered, rowId, nextSeq);
                if (metrics != null) {
                    metrics.recordOutboxEvent("deferred");
                }
                log.warn("outbox_relay_deferred job_id={} attempts={} retry_in_s={}", jobId, nextAttempt, jittered);
                // A poison message is isolated by its retry timestamp. Continue this batch so a
                // healthy owner behind it can be delivered in the same relay round.
                continue;
            }
        }
    }

    private int markDeadLetter(long rowId, long deliverySeq, String jobId, int attempts, String error) {
        java.util.function.Supplier<Integer> action = () -> {
            int marked = db.update(
                    "UPDATE pf_outbox SET attempts = ?, dead_lettered_at = NOW(3), claim_until = NULL, last_error = ? "
                            + "WHERE id = ? AND delivery_seq = ? AND delivered_at IS NULL",
                    attempts, error, rowId, deliverySeq);
            if (marked == 1) {
                int failed = db.update("UPDATE pf_job SET status='FAILED', failure_code='OUTBOX_DEAD_LETTERED', updated_at=NOW(3) "
                        + "WHERE id=? AND status IN ('QUEUED','RUNNING')", jobId);
                if (failed != 1) {
                    log.warn("outbox dead-letter committed while job already terminal job_id={} row_id={}", jobId, rowId);
                }
            }
            return marked;
        };
        return transaction == null ? action.get() : transaction.execute(status -> action.get());
    }

    /** Bounded hourly retention sweep so delivered outbox rows do not accumulate unboundedly. */
    @Scheduled(fixedDelay = 3_600_000, initialDelay = 300_000)
    int purgeExpiredDeliveredRows() {
        return db.update(
                "DELETE FROM pf_outbox WHERE delivered_at IS NOT NULL "
                        + "AND delivered_at < DATE_SUB(NOW(3), INTERVAL 7 DAY) "
                        + "ORDER BY id LIMIT 500");
    }

    private static String sanitizeError(Exception ex) {
        String raw = ex.getMessage();
        String summary = (raw == null || raw.isBlank())
                ? ex.getClass().getSimpleName()
                : ex.getClass().getSimpleName() + ": " + raw;
        return LogRedactor.redact(summary, MAX_ERROR_LENGTH);
    }
}
