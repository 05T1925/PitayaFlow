package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "PF_S5_INTEGRATION", matches = "1")
class DurableLedgerStorageTest {
    static JdbcTemplate db;
    static TransactionTemplate tx;

    @BeforeAll
    static void setup() {
        var source = new DriverManagerDataSource(System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    final DurableCallLedgerService ledger = new DurableCallLedgerService(db, tx);
    final long owner = UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
    final String scope = "INTERVIEW_REVIEW";
    final Duration lease = Duration.ofSeconds(60);

    @AfterEach
    void cleanup() {
        db.update("DELETE FROM pf_agent_call_ledger WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_budget_ledger WHERE owner_id=?", owner);
    }

    String prepare(String attempt, long units) {
        return ledger.prepareCall(owner, scope, null, attempt, 1, units, "a".repeat(64), "synthetic", "fixture");
    }

    @Test
    void concurrentReservationsRespectBudget() throws Exception {
        ledger.ensureBudget(owner, scope, 10);
        assertEquals(10, ledger.ensureBudget(owner, scope, 100).budgetUnits());
        var start = new CyclicBarrier(20);
        var results = new ArrayList<Future<Boolean>>();
        try (var pool = Executors.newFixedThreadPool(20)) {
            for (int i = 0; i < 20; i++) {
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        prepare(UUID.randomUUID().toString(), 1);
                        return true;
                    } catch (ApiError rejected) {
                        assertEquals(429, rejected.getStatusCode().value());
                        return false;
                    }
                }));
            }
            int accepted = 0;
            for (var result : results) {
                if (result.get(30, TimeUnit.SECONDS)) accepted++;
            }
            assertEquals(10, accepted);
            assertEquals(10, results.size() - accepted);
        }
        var balance = ledger.budgetSnapshot(owner, scope);
        assertEquals(10, balance.reservedUnits());
        assertTrue(balance.usedUnits() + balance.reservedUnits() <= balance.budgetUnits());
        assertEquals(10, ledger.ledgerSummary(owner).size());
        var check = assertThrows(UncategorizedSQLException.class, () -> db.update(
                "UPDATE pf_budget_ledger SET used_units=1 WHERE owner_id=?", owner));
        assertEquals(3819, check.getSQLException().getErrorCode());
    }

    @Test
    void stagedUsageIsIdempotentAndSettlementChecksExtraCapacity() {
        ledger.ensureBudget(owner, scope, 10);
        String attempt = UUID.randomUUID().toString();
        String call = prepare(attempt, 6);
        assertThrows(DataIntegrityViolationException.class, () -> prepare(attempt, 1));
        assertTrue(ledger.markDispatching(call, attempt, 1, lease));
        assertFalse(ledger.releasePreparedOrFailedBeforeDispatch(call, attempt, 1, "LATE"));
        assertFalse(ledger.renewLease(call, attempt, 2, lease));
        assertTrue(ledger.renewLease(call, attempt, 1, lease));
        assertTrue(ledger.stageResult(call, attempt, 1, "ESTIMATED", 3L, 4L, 7L, "model", 5, 30));
        assertFalse(ledger.stageResult(call, attempt, 1, "ESTIMATED", 3L, 4L, 7L, "model", 5, 30));
        assertFalse(ledger.recordUsageSlot(call, 1, "REPORTED", 99L, 99L, 198L, "model"));
        assertEquals("ESTIMATED", ledger.ledgerSummary(owner).getFirst().usageStatus());
        assertTrue(ledger.recordUsageSlot(call, 2, "REPORTED", 1L, 2L, 3L, "model"));
        assertTrue(ledger.recordUsageSlot(call, 3, "UNKNOWN", null, null, null, null));
        assertThrows(ApiError.class, () -> ledger.commitCall(call, attempt, 1, 11));
        assertEquals(6, ledger.budgetSnapshot(owner, scope).reservedUnits());
        assertTrue(ledger.commitCall(call, attempt, 1, 8));
        assertFalse(ledger.commitCall(call, attempt, 1, 8));
        var summary = ledger.ledgerSummary(owner).getFirst();
        assertEquals("COMMITTED", summary.state());
        assertEquals(10L, summary.totalTokens());
        assertEquals("REPORTED", summary.usageStatus());
        assertEquals(3, db.queryForObject("SELECT COUNT(DISTINCT usage_status) FROM pf_agent_usage_slot WHERE call_id=?", Integer.class, call));
        String other = UUID.randomUUID().toString();
        assertTrue(ledger.releasePreparedOrFailedBeforeDispatch(prepare(other, 2), other, 1, "BEFORE_SEND"));
        var balance = ledger.budgetSnapshot(owner, scope);
        assertEquals(0, balance.reservedUnits());
        assertEquals(8, balance.usedUnits());
    }

    @Test
    void onlyDeadLeasesBecomeUnknownAndRetryChargesOnce() {
        ledger.ensureBudget(owner, scope, 10);
        String first = UUID.randomUUID().toString(), second = UUID.randomUUID().toString();
        String dead = prepare(first, 4), healthy = prepare(second, 3);
        assertTrue(ledger.markDispatching(dead, first, 1, lease));
        assertTrue(ledger.markDispatching(healthy, second, 1, lease));
        db.update("UPDATE pf_agent_call_ledger SET lease_until=NOW(3)-INTERVAL 2 SECOND WHERE call_id=?", dead);
        assertFalse(ledger.renewLease(dead, first, 1, lease));
        assertFalse(ledger.stageResult(dead, first, 1, "UNKNOWN", null, null, null, null, null, null));
        assertEquals(1, ledger.reconcileExpiredDispatches());
        assertEquals(0, ledger.reconcileExpiredDispatches());
        assertEquals("UNKNOWN", state(dead));
        assertEquals("DISPATCHING", state(healthy));
        assertEquals(7, ledger.budgetSnapshot(owner, scope).reservedUnits());
        assertFalse(ledger.settleUnknownBeforeRetry(dead, owner + 1));
        assertTrue(ledger.settleUnknownBeforeRetry(dead, owner));
        assertFalse(ledger.settleUnknownBeforeRetry(dead, owner));
        assertEquals("UNKNOWN_CHARGED", state(dead));
        var balance = ledger.budgetSnapshot(owner, scope);
        assertEquals(4, balance.usedUnits());
        assertEquals(4, balance.unknownChargedUnits());
        assertEquals(3, balance.reservedUnits());
    }

    String state(String call) {
        return db.queryForObject("SELECT state FROM pf_agent_call_ledger WHERE call_id=?", String.class, call);
    }
}
