package dev.pitayaflow.backend.resilience;

import dev.pitayaflow.backend.ApiError;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** MySQL owns both the reservation and its disposition. A failed fence/state check never grants dispatch. */
@Service
public final class DurableCallLedgerService {
    public record Budget(long budgetUnits, long reservedUnits, long usedUnits, long unknownChargedUnits, long rowVersion) {}
    public record Call(String callId, String scope, String state, long reservedUnits, long settledUnits,
                       String usageStatus, Long inputTokens, Long outputTokens, Long totalTokens) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    public DurableCallLedgerService(JdbcTemplate db, TransactionTemplate tx) {
        this.db = db;
        this.tx = tx;
    }

    public Budget ensureBudget(long ownerId, String scope, long budgetUnits) {
        db.update("""
                INSERT INTO pf_budget_ledger(owner_id,scope,budget_units) VALUES(?,?,?)
                ON DUPLICATE KEY UPDATE budget_units=budget_units
                """, ownerId, scope, budgetUnits);
        return budgetSnapshot(ownerId, scope);
    }

    public Budget budgetSnapshot(long ownerId, String scope) {
        return db.queryForObject("""
                SELECT budget_units,reserved_units,used_units,unknown_charged_units,row_version
                FROM pf_budget_ledger WHERE owner_id=? AND scope=?
                """, (rs, n) -> new Budget(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)),
                ownerId, scope);
    }

    public List<Call> ledgerSummary(long ownerId) {
        return db.query("""
                SELECT call_id,scope,state,reserved_units,settled_units,usage_status,input_tokens,output_tokens,total_tokens
                FROM pf_agent_call_ledger WHERE owner_id=? ORDER BY created_at,call_id
                """, (rs, n) -> new Call(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                rs.getLong(5), rs.getString(6), rs.getObject(7, Long.class), rs.getObject(8, Long.class),
                rs.getObject(9, Long.class)), ownerId);
    }

    public String prepareCall(long ownerId, String scope, String jobId, String attemptId, long workFence,
                              long reserveUnits, String requestSha256, String providerId, String modelName) {
        if (reserveUnits <= 0 || !requestSha256.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("invalid reservation or request digest");
        }
        return tx.execute(status -> {
            resetExpiredPeriodBudgetFor(ownerId, scope);
            int changed = db.update("""
                    UPDATE pf_budget_ledger SET reserved_units=reserved_units+?,row_version=row_version+1
                    WHERE owner_id=? AND scope=? AND ? <= budget_units - used_units - reserved_units
                    """, reserveUnits, ownerId, scope, reserveUnits);
            if (changed != 1) throw ApiError.tooManyRequests("AI_BUDGET_EXHAUSTED");
            String id = UUID.randomUUID().toString();
            db.update("""
                    INSERT INTO pf_agent_call_ledger(call_id,owner_id,scope,job_id,attempt_id,work_fence,state,
                        reserved_units,request_sha256,provider_id,model_name) VALUES(?,?,?,?,?,?,'PREPARED',?,?,?,?)
                    """, id, ownerId, scope, jobId, attemptId, workFence, reserveUnits, requestSha256, providerId, modelName);
            return id;
        });
    }

    private static long leaseMicros(Duration duration) {
        if (duration.toMillis() < 1) throw new IllegalArgumentException("lease below database precision");
        return Math.multiplyExact(duration.toMillis(), 1000L);
    }

    public boolean markDispatching(String callId, String attemptId, long workFence, Duration leaseDuration) {
        return db.update("""
                UPDATE pf_agent_call_ledger SET state='DISPATCHING',lease_until=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL ? MICROSECOND)
                WHERE call_id=? AND attempt_id=? AND work_fence=? AND state='PREPARED'
                """, leaseMicros(leaseDuration), callId, attemptId, workFence) == 1;
    }

    public boolean renewLease(String callId, String attemptId, long workFence, Duration leaseDuration) {
        return db.update("""
                UPDATE pf_agent_call_ledger SET lease_until=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL ? MICROSECOND)
                WHERE call_id=? AND attempt_id=? AND work_fence=? AND state='DISPATCHING' AND lease_until>=UTC_TIMESTAMP(3)
                """, leaseMicros(leaseDuration), callId, attemptId, workFence) == 1;
    }

    /** The caller holds the job row. A live external dispatch blocks a second attempt. */
    public void recoverBeforeRetry(String jobId, long ownerId, String scope) {
        db.update("""
                UPDATE pf_agent_call_ledger SET state='UNKNOWN',failure_code='LEASE_EXPIRED'
                WHERE job_id=? AND owner_id=? AND scope=? AND state='DISPATCHING' AND lease_until<UTC_TIMESTAMP(3)
                """, jobId, ownerId, scope);
        var rows = db.queryForList("""
                SELECT call_id,attempt_id,work_fence,state,reserved_units FROM pf_agent_call_ledger
                WHERE job_id=? AND owner_id=? AND scope=? AND state IN ('DISPATCHING','UNKNOWN','RESULT_STAGED') FOR UPDATE
                """, jobId, ownerId, scope);
        for (var row : rows) {
            String id = (String) row.get("call_id");
            switch ((String) row.get("state")) {
                case "UNKNOWN" -> settleUnknownBeforeRetry(id, ownerId);
                case "RESULT_STAGED" -> commitCall(id, (String) row.get("attempt_id"),
                        ((Number) row.get("work_fence")).longValue(),
                        ((Number) row.get("reserved_units")).longValue());
                default -> throw new IllegalStateException("previous call still live");
            }
        }
    }

    public int reconcileExpiredDispatches() {
        return db.update("""
                UPDATE pf_agent_call_ledger SET state='UNKNOWN',failure_code='LEASE_EXPIRED'
                WHERE state='DISPATCHING' AND lease_until < UTC_TIMESTAMP(3)
                """);
    }

    /** Releases stale PREPARED rows, settles orphaned RESULT_STAGED receipts, and charges unknown dispatches conservatively. */
    public int reconcileStalePreparedAndExpiredDispatches() {
        return tx.execute(status -> {
            int changed = 0;
            var prepared = db.queryForList("""
                    SELECT call_id,owner_id,scope,reserved_units FROM pf_agent_call_ledger
                    WHERE state='PREPARED' AND created_at < DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 5 MINUTE)
                    ORDER BY created_at LIMIT 100 FOR UPDATE SKIP LOCKED
                    """);
            for (var row : prepared) {
                int updated = db.update("UPDATE pf_agent_call_ledger SET state='RELEASED',failure_code='PREPARED_STALE' WHERE call_id=? AND state='PREPARED'",
                        row.get("call_id"));
                if (updated == 1) {
                    db.update("UPDATE pf_budget_ledger SET reserved_units=reserved_units-?,row_version=row_version+1 WHERE owner_id=? AND scope=?",
                            row.get("reserved_units"), row.get("owner_id"), row.get("scope"));
                    changed++;
                }
            }
            var staged = db.queryForList("""
                    SELECT call_id,attempt_id,work_fence,reserved_units,usage_status,total_tokens FROM pf_agent_call_ledger
                    WHERE state='RESULT_STAGED' AND updated_at < DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 5 MINUTE)
                    AND (job_id IS NULL OR created_at < DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 15 MINUTE))
                    ORDER BY updated_at LIMIT 100 FOR UPDATE SKIP LOCKED
                    """);
            for (var row : staged) {
                long reserved = ((Number) row.get("reserved_units")).longValue();
                String usageStatus = row.get("usage_status") == null ? null : String.valueOf(row.get("usage_status"));
                Number totalTokens = (Number) row.get("total_tokens");
                long settleUnits = (("REPORTED".equals(usageStatus) || "ESTIMATED".equals(usageStatus))
                        && totalTokens != null && totalTokens.longValue() >= 0)
                        ? totalTokens.longValue() : reserved;
                if (commitCall(String.valueOf(row.get("call_id")), String.valueOf(row.get("attempt_id")),
                        ((Number) row.get("work_fence")).longValue(), settleUnits)) {
                    changed++;
                }
            }
            changed += db.update("UPDATE pf_agent_call_ledger SET state='UNKNOWN',failure_code='LEASE_EXPIRED' "
                    + "WHERE state='DISPATCHING' AND lease_until<UTC_TIMESTAMP(3)");
            // Settle stale UNKNOWN rows for synchronous/non-job scopes (>5 min) AND orphaned job rows
            // (>15 min, e.g. failed REVIEW/AGENT jobs that will never re-enter recoverBeforeRetry) so
            // reserved_units can never leak permanently in pf_budget_ledger.
            var staleUnknown = db.queryForList("""
                    SELECT call_id,owner_id,scope,reserved_units FROM pf_agent_call_ledger
                    WHERE state='UNKNOWN' AND (
                        (job_id IS NULL AND created_at < DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 5 MINUTE))
                        OR (job_id IS NOT NULL AND updated_at < DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 15 MINUTE))
                    )
                    ORDER BY created_at LIMIT 100 FOR UPDATE SKIP LOCKED
                    """);
            for (var row : staleUnknown) {
                long reserved = ((Number) row.get("reserved_units")).longValue();
                int settledBudget = db.update("""
                        UPDATE pf_budget_ledger SET reserved_units=reserved_units-?,used_units=used_units+?,
                            unknown_charged_units=unknown_charged_units+?,row_version=row_version+1
                        WHERE owner_id=? AND scope=? AND reserved_units>=?
                        """, reserved, reserved, reserved, row.get("owner_id"), row.get("scope"), reserved);
                if (settledBudget == 1) {
                    db.update("UPDATE pf_agent_call_ledger SET state='UNKNOWN_CHARGED',settled_units=? WHERE call_id=? AND state='UNKNOWN'",
                            reserved, row.get("call_id"));
                    changed++;
                }
            }
            resetExpiredPeriodBudgets();
            return changed;
        });
    }

    /** Targeted single-row periodic budget roll used inside prepareCall() to avoid global table locks. */
    private void resetExpiredPeriodBudgetFor(long ownerId, String scope) {
        db.update("UPDATE pf_budget_ledger SET used_units=0,unknown_charged_units=0,period_started_at=UTC_TIMESTAMP(3),row_version=row_version+1 "
                + "WHERE owner_id=? AND scope=? AND reset_period_days>0 AND period_started_at <= DATE_SUB(UTC_TIMESTAMP(3),INTERVAL reset_period_days DAY)",
                ownerId, scope);
    }

    /** Records an external outcome that cannot be trusted. The reservation remains charged by reconciliation. */
    public boolean markUnknown(String callId, String attemptId, long workFence, String failureCode) {
        return db.update("UPDATE pf_agent_call_ledger SET state='UNKNOWN',failure_code=? "
                + "WHERE call_id=? AND attempt_id=? AND work_fence=? AND state='DISPATCHING'", failureCode, callId, attemptId, workFence) == 1;
    }

    /** Rolls periodic budgets at the database clock while preserving in-flight reservations. */
    public int resetExpiredPeriodBudgets() {
        return db.update("UPDATE pf_budget_ledger SET used_units=0,unknown_charged_units=0,period_started_at=UTC_TIMESTAMP(3),row_version=row_version+1 "
                + "WHERE reset_period_days>0 AND period_started_at <= DATE_SUB(UTC_TIMESTAMP(3),INTERVAL reset_period_days DAY)");
    }

    public boolean stageResult(String callId, String attemptId, long workFence, String usageStatus,
                               Long inputTokens, Long outputTokens, Long totalTokens, String responseModel,
                               Integer ttftMs, Integer durationMs) {
        return tx.execute(status -> {
            int changed = db.update("""
                    UPDATE pf_agent_call_ledger SET state='RESULT_STAGED',ttft_ms=?,duration_ms=?
                    WHERE call_id=? AND attempt_id=? AND work_fence=? AND state='DISPATCHING' AND lease_until>=UTC_TIMESTAMP(3)
                    """, ttftMs, durationMs, callId, attemptId, workFence);
            if (changed == 0) return false;
            recordUsageSlot(callId, 1, usageStatus, inputTokens, outputTokens, totalTokens, responseModel);
            return true;
        });
    }

    /** Stage a receipt and settle its reservation in one idempotent transaction. */
    public boolean stageAndCommitCall(String callId, String attemptId, long workFence, String usageStatus,
                                      Long inputTokens, Long outputTokens, Long totalTokens, String responseModel,
                                      Integer ttftMs, Integer durationMs, long actualUnits) {
        if (actualUnits < 0) throw new IllegalArgumentException("negative charge");
        return tx.execute(status -> {
            var rows = db.queryForList("SELECT owner_id,scope,reserved_units,state FROM pf_agent_call_ledger "
                    + "WHERE call_id=? AND attempt_id=? AND work_fence=? FOR UPDATE", callId, attemptId, workFence);
            if (rows.isEmpty()) return false;
            String state = String.valueOf(rows.getFirst().get("state"));
            if ("COMMITTED".equals(state)) return true;
            if (!"DISPATCHING".equals(state) && !"RESULT_STAGED".equals(state)) return false;
            if ("DISPATCHING".equals(state)) {
                db.update("UPDATE pf_agent_call_ledger SET state='RESULT_STAGED',ttft_ms=?,duration_ms=? "
                        + "WHERE call_id=? AND state='DISPATCHING'", ttftMs, durationMs, callId);
                try {
                    db.update("INSERT INTO pf_agent_usage_slot(call_id,slot_seq,usage_status,input_tokens,output_tokens,total_tokens,response_model) "
                            + "VALUES(?,?,?,?,?,?,?)", callId, 1, usageStatus, inputTokens, outputTokens, totalTokens, responseModel);
                } catch (DuplicateKeyException duplicate) {
                    // Replayed receipt is already durable.
                }
                db.update("UPDATE pf_agent_call_ledger SET usage_status=?,input_tokens=COALESCE(?,input_tokens),"
                        + "output_tokens=COALESCE(?,output_tokens),total_tokens=COALESCE(?,total_tokens) WHERE call_id=?",
                        usageStatus, inputTokens, outputTokens, totalTokens, callId);
            }
            long reserved = ((Number) rows.getFirst().get("reserved_units")).longValue();
            int changed = db.update("UPDATE pf_budget_ledger SET reserved_units=reserved_units-?,used_units=used_units+?,row_version=row_version+1 "
                    + "WHERE owner_id=? AND scope=? AND reserved_units>=?", reserved, actualUnits,
                    rows.getFirst().get("owner_id"), rows.getFirst().get("scope"), reserved);
            if (changed != 1) throw ApiError.tooManyRequests("AI_BUDGET_EXHAUSTED");
            db.update("UPDATE pf_agent_call_ledger SET state='COMMITTED',settled_units=?,failure_code=NULL WHERE call_id=? AND state='RESULT_STAGED'",
                    actualUnits, callId);
            return true;
        });
    }

    public boolean stageAndCommitCall(String callId, String attemptId, long workFence, long actualUnits) {
        return stageAndCommitCall(callId, attemptId, workFence, "UNKNOWN", null, null, null, null, null, null, actualUnits);
    }

    public boolean recordUsageSlot(String callId, int slotSeq, String usageStatus, Long inputTokens,
                                   Long outputTokens, Long totalTokens, String responseModel) {
        return tx.execute(status -> {
            // Serialize independent slots on their parent and increment only after a successful insert.
            db.queryForObject("SELECT call_id FROM pf_agent_call_ledger WHERE call_id=? FOR UPDATE", String.class, callId);
            try {
                db.update("""
                        INSERT INTO pf_agent_usage_slot(call_id,slot_seq,usage_status,input_tokens,output_tokens,total_tokens,response_model)
                        VALUES(?,?,?,?,?,?,?)
                        """, callId, slotSeq, usageStatus, inputTokens, outputTokens, totalTokens, responseModel);
            } catch (DuplicateKeyException duplicate) {
                return false;
            }
            db.update("""
                    UPDATE pf_agent_call_ledger SET
                      usage_status=CASE WHEN 'REPORTED' IN (usage_status,?) THEN 'REPORTED'
                                        WHEN 'ESTIMATED' IN (usage_status,?) THEN 'ESTIMATED' ELSE 'UNKNOWN' END,
                      input_tokens=COALESCE(input_tokens+?,input_tokens,?),
                      output_tokens=COALESCE(output_tokens+?,output_tokens,?),
                      total_tokens=COALESCE(total_tokens+?,total_tokens,?)
                    WHERE call_id=?
                    """, usageStatus, usageStatus, inputTokens, inputTokens, outputTokens, outputTokens, totalTokens, totalTokens, callId);
            return true;
        });
    }

    public boolean commitCall(String callId, String attemptId, long workFence, long actualUnits) {
        if (actualUnits < 0) throw new IllegalArgumentException("negative charge");
        return settle(callId, attemptId, workFence, null, "RESULT_STAGED", "COMMITTED", actualUnits, null);
    }

    public boolean releasePreparedOrFailedBeforeDispatch(String callId, String attemptId, long workFence, String failureCode) {
        return settle(callId, attemptId, workFence, null, "PREPARED", "RELEASED", 0, failureCode);
    }

    public boolean settleUnknownBeforeRetry(String callId, long ownerId) {
        return settle(callId, null, 0, ownerId, "UNKNOWN", "UNKNOWN_CHARGED", 0, null);
    }

    private boolean settle(String callId, String attemptId, long fence, Long ownerId, String from, String to,
                           long actualUnits, String failureCode) {
        return tx.execute(status -> {
            var rows = db.queryForList("""
                    SELECT owner_id,scope,reserved_units FROM pf_agent_call_ledger WHERE call_id=? AND state=?
                    AND (owner_id=? OR (attempt_id=? AND work_fence=?)) FOR UPDATE
                    """, callId, from, ownerId, attemptId, fence);
            if (rows.isEmpty()) return false;
            var row = rows.getFirst();
            long reserved = ((Number) row.get("reserved_units")).longValue();
            long unknown = from.equals("UNKNOWN") ? reserved : 0;
            long charge = actualUnits + unknown;
            int changed = db.update("""
                    UPDATE pf_budget_ledger SET reserved_units=reserved_units-?,used_units=used_units+?,
                        unknown_charged_units=unknown_charged_units+?,row_version=row_version+1
                    WHERE owner_id=? AND scope=? AND ? <= budget_units - used_units - reserved_units
                    """, reserved, charge, unknown, row.get("owner_id"), row.get("scope"), charge - reserved);
            if (changed != 1) throw ApiError.tooManyRequests("AI_BUDGET_EXHAUSTED");
            db.update("""
                    UPDATE pf_agent_call_ledger SET state=?,settled_units=?,failure_code=COALESCE(?,failure_code)
                    WHERE call_id=?
                    """, to, charge, failureCode, callId);
            return true;
        });
    }
}
