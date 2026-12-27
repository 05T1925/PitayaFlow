package dev.pitayaflow.backend.resilience;

import dev.pitayaflow.backend.ApiError;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.lang.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Cluster-level queue admission backed by a row lock on {@code pf_queue_admission}
 * and live counts against authoritative task tables so crashes never leak capacity.
 */
@Service
public final class QueueAdmissionService {
    public static final Set<String> SUPPORTED_LANES = Set.of(
            "REVIEW", "TRANSCRIBE", "VIDEO_QA", "VIDEO_ANALYZE", "LINK_IMPORT",
            "VIDEO_ASR", "PROBE", "AGENT");

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    public QueueAdmissionService(JdbcTemplate db, TransactionTemplate transaction) {
        this.db = db;
        this.transaction = transaction;
    }

    public record CapacitySnapshot(String lane, int activeGlobal, int maxGlobal, int activeUser, int maxPerUser) {}

    /**
     * Call before the first consistent read in a submission transaction. Under InnoDB REPEATABLE READ,
     * a later lane lock alone cannot refresh the snapshot used by the capacity counts. Idempotent
     * replays still bypass the capacity check. The second lock read in admitInCurrentTx is reentrant.
     */
    public void lockLane(String lane) {
        readLimitsForUpdate(lane);
    }

    /**
     * Admit within the caller's active database transaction so the {@code FOR UPDATE} lock on
     * {@code pf_queue_admission} stays held until the caller's task insertion commits.
     */
    public CapacitySnapshot admitInCurrentTx(long ownerId, String lane) {
        Limits limits = readLimitsForUpdate(lane);
        int maxGlobal = limits.global();
        int maxPerUser = limits.perUser();
        int activeGlobal = countGlobalActive(lane);
        int activeUser = countUserActive(lane, ownerId);
        if (activeUser >= maxPerUser) {
            throw ApiError.tooManyRequests("user queue capacity reached for lane " + lane);
        }
        if (activeGlobal >= maxGlobal) {
            if ("PROBE".equals(lane) || "AGENT".equals(lane)) {
                throw ApiError.tooManyRequests("global queue capacity reached for lane " + lane);
            }
            throw ApiError.serviceUnavailable("global queue capacity reached for lane " + lane);
        }
        return new CapacitySnapshot(lane, activeGlobal, maxGlobal, activeUser, maxPerUser);
    }

    /**
     * Replays an already persisted idempotent request without consulting capacity. New requests are
     * admitted under the caller's transaction and are the only requests that consume a lane slot.
     */
    @Nullable
    public CapacitySnapshot admitOrReplay(
            long ownerId, String lane, boolean existing, boolean fingerprintMatches) {
        if (existing) {
            if (!fingerprintMatches) {
                throw ApiError.conflict("idempotency key changed input");
            }
            return null;
        }
        return admitInCurrentTx(ownerId, lane);
    }

    private record Limits(int global, int perUser) {}

    private Limits readLimitsForUpdate(String lane) {
        if (lane == null || !SUPPORTED_LANES.contains(lane)) {
            throw ApiError.bad("unsupported queue lane");
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT max_global, max_per_user FROM pf_queue_admission WHERE lane=? FOR UPDATE", lane);
        if (rows.isEmpty()) {
            throw ApiError.serviceUnavailable("queue lane unavailable");
        }
        Map<String, Object> row = rows.getFirst();
        return new Limits(((Number) row.get("max_global")).intValue(), ((Number) row.get("max_per_user")).intValue());
    }

    public CapacitySnapshot checkAndAdmit(long ownerId, String lane) {
        if (lane == null || !SUPPORTED_LANES.contains(lane)) {
            throw ApiError.bad("unsupported queue lane");
        }
        return transaction.execute(status -> admitInCurrentTx(ownerId, lane));
    }

    private int countGlobalActive(String lane) {
        if ("LINK_IMPORT".equals(lane)) {
            Integer count = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_link_import WHERE status IN ('QUEUED','RUNNING')", Integer.class);
            return count == null ? 0 : count;
        }
        Integer count = db.queryForObject(
                "SELECT COUNT(*) FROM pf_job WHERE operation=? AND status IN ('QUEUED','RUNNING')",
                Integer.class, lane);
        return count == null ? 0 : count;
    }

    private int countUserActive(String lane, long ownerId) {
        if ("LINK_IMPORT".equals(lane)) {
            Integer count = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_link_import WHERE owner_id=? AND status IN ('QUEUED','RUNNING')",
                    Integer.class, ownerId);
            return count == null ? 0 : count;
        }
        Integer count = db.queryForObject(
                "SELECT COUNT(*) FROM pf_job WHERE owner_id=? AND operation=? AND status IN ('QUEUED','RUNNING')",
                Integer.class, ownerId, lane);
        return count == null ? 0 : count;
    }
}
