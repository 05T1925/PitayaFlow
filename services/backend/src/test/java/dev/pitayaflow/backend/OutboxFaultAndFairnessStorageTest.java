package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** PF-UPG-04 E5. Synthetic rows exercise the real MySQL locks and delivery fences. */
@EnabledIfEnvironmentVariable(named = "PF_S5_INTEGRATION", matches = "1")
class OutboxFaultAndFairnessStorageTest {
    private static JdbcTemplate db;
    private static TransactionTemplate tx;
    private final List<Long> owners = new ArrayList<>();
    private final List<String> jobs = new ArrayList<>();

    @BeforeAll
    static void setup() {
        var source = new DriverManagerDataSource(System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    @AfterEach
    void cleanup() {
        for (Long owner : owners) {
            db.update("DELETE FROM pf_attempt_metrics WHERE owner_id=?", owner);
            db.update("DELETE FROM pf_attempt_trace WHERE owner_id=?", owner);
            db.update("DELETE FROM pf_agent_call_ledger WHERE owner_id=?", owner);
            db.update("DELETE FROM pf_budget_ledger WHERE owner_id=?", owner);
        }
        // The outbox intentionally outlives jobs. Unsent fault fixtures must not consume a later
        // suite's first eight delivery slots when the same integration database is reused.
        for (String job : jobs) {
            db.update("DELETE FROM pf_outbox WHERE job_id=?", job);
            db.update("DELETE FROM pf_job WHERE id=?", job);
        }
        for (Long owner : owners) db.update("DELETE FROM pf_media WHERE owner_id=?", owner);
        for (Long owner : owners) db.update("DELETE FROM pf_user WHERE id=?", owner);
        jobs.clear();
        owners.clear();
    }

    @Test
    void poisonOutboxBacksOffAndDoesNotBlockHealthyOwner() {
        long ownerA = owner(), ownerB = owner();
        String poison = job(ownerA, 9), healthy = job(ownerB, 0);
        RocketMQTemplate mq = mock(RocketMQTemplate.class);
        when(mq.syncSend("pf-s1-probe", poison, 3000)).thenThrow(new RuntimeException("synthetic broker fault"));
        OutboxPublisher publisher = new OutboxPublisher(db, mq);
        publisher.deliver();

        assertEquals(10, db.queryForObject("SELECT attempts FROM pf_outbox WHERE job_id=?", Integer.class, poison));
        assertTrue(db.queryForObject("SELECT dead_lettered_at IS NOT NULL FROM pf_outbox WHERE job_id=?", Boolean.class, poison));
        assertEquals("FAILED", db.queryForObject("SELECT status FROM pf_job WHERE id=?", String.class, poison));
        assertEquals("OUTBOX_DEAD_LETTERED", db.queryForObject("SELECT failure_code FROM pf_job WHERE id=?", String.class, poison));
        JobService recovered = new JobService(db, null, null, null, null, new ObjectMapper(), null, null, null, null, null, null);
        assertTrue(!recovered.recoverable().contains(poison));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM pf_outbox WHERE job_id=? AND delivered_at IS NOT NULL", Integer.class, healthy));
    }

    @Test
    void staleDeliverySequenceCannotAckAfterAnotherNodeClaims() {
        long owner = owner();
        String job = job(owner, 0);
        long id = db.queryForObject("SELECT id FROM pf_outbox WHERE job_id=?", Long.class, job);
        assertEquals(1, db.update("UPDATE pf_outbox SET delivery_seq=delivery_seq+1 WHERE id=? AND delivery_seq=0", id));
        assertEquals(0, db.update("UPDATE pf_outbox SET delivered_at=NOW(3) WHERE id=? AND delivery_seq=0", id));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_outbox WHERE id=? AND delivered_at IS NOT NULL", Integer.class, id));
    }

    @Test
    void deadDispatchIsChargedOnceAndHealthyLeaseSurvivesReconciliation() {
        long owner = owner();
        DurableCallLedgerService ledger = new DurableCallLedgerService(db, tx);
        ledger.ensureBudget(owner, "INTERVIEW_REVIEW", 20);
        String deadAttempt = UUID.randomUUID().toString();
        String healthyAttempt = UUID.randomUUID().toString();
        String dead = ledger.prepareCall(owner, "INTERVIEW_REVIEW", null, deadAttempt, 1, 4, "a".repeat(64), "fixture", "fixture");
        String healthy = ledger.prepareCall(owner, "INTERVIEW_REVIEW", null, healthyAttempt, 1, 3, "b".repeat(64), "fixture", "fixture");
        ledger.markDispatching(dead, deadAttempt, 1, Duration.ofSeconds(60));
        ledger.markDispatching(healthy, healthyAttempt, 1, Duration.ofSeconds(60));
        db.update("UPDATE pf_agent_call_ledger SET lease_until=NOW(3)-INTERVAL 1 SECOND WHERE call_id=?", dead);
        assertEquals(1, ledger.reconcileExpiredDispatches());
        assertEquals("UNKNOWN", db.queryForObject("SELECT state FROM pf_agent_call_ledger WHERE call_id=?", String.class, dead));
        assertEquals("DISPATCHING", db.queryForObject("SELECT state FROM pf_agent_call_ledger WHERE call_id=?", String.class, healthy));
        assertTrue(ledger.settleUnknownBeforeRetry(dead, owner));
        assertEquals(4, ledger.budgetSnapshot(owner, "INTERVIEW_REVIEW").unknownChargedUnits());
        assertTrue(!ledger.settleUnknownBeforeRetry(dead, owner));
    }

    @Test
    void ownerBIsAdmittedWhenOwnerAHasAnOlderQueuedJob() {
        long ownerA = owner(), ownerB = owner();
        QueueAdmissionService admission = new QueueAdmissionService(db, tx);
        int maxPerUser = db.queryForObject("SELECT max_per_user FROM pf_queue_admission WHERE lane='AGENT'", Integer.class);
        List<String> ownerAJobs = new ArrayList<>();
        for (int i = 0; i < maxPerUser; i++) {
            ownerAJobs.add(tx.execute(status -> {
                admission.admitInCurrentTx(ownerA, "AGENT");
                return job(ownerA, 0);
            }));
        }
        ApiError ownerAOverCap = assertThrows(ApiError.class, () -> admission.checkAndAdmit(ownerA, "AGENT"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, ownerAOverCap.getStatusCode());

        String jobB = tx.execute(status -> {
            admission.admitInCurrentTx(ownerB, "AGENT");
            return job(ownerB, 0);
        });

        // Even when Owner A's older outbox entries fault, Owner B's job is still delivered in the same round.
        RocketMQTemplate mq = mock(RocketMQTemplate.class);
        for (String jobA : ownerAJobs) {
            when(mq.syncSend("pf-s1-probe", jobA, 3000)).thenThrow(new RuntimeException("ownerA transient fault"));
        }
        new OutboxPublisher(db, mq).deliver();
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM pf_outbox WHERE job_id=? AND delivered_at IS NOT NULL", Integer.class, jobB));
        assertEquals(1, db.queryForObject("SELECT attempts FROM pf_outbox WHERE job_id=?", Integer.class, ownerAJobs.getFirst()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void traceStudioHealthAndStageBreakdownAreOwnerScopedAndJobBound() throws Exception {
        long ownerA = owner(), ownerB = owner();
        // Owner A has an older unrelated job AND a newer target job for this attempt.
        String earlierJobA = job(ownerA, 0);
        db.update("UPDATE pf_job SET created_at=DATE_SUB(NOW(3),INTERVAL 10 MINUTE) WHERE id=?", earlierJobA);
        db.update("UPDATE pf_outbox SET created_at=DATE_SUB(NOW(3),INTERVAL 9 MINUTE), delivered_at=DATE_SUB(NOW(3),INTERVAL 8 MINUTE) WHERE job_id=?", earlierJobA);

        String targetJobA = job(ownerA, 0);
        db.update("UPDATE pf_job SET created_at=DATE_SUB(NOW(3),INTERVAL 30 SECOND) WHERE id=?", targetJobA);
        db.update("UPDATE pf_outbox SET created_at=DATE_SUB(NOW(3),INTERVAL 29 SECOND), delivered_at=DATE_SUB(NOW(3),INTERVAL 27 SECOND) WHERE job_id=?", targetJobA);
        job(ownerB, 1);

        DurableCallLedgerService ledger = new DurableCallLedgerService(db, tx);
        ledger.ensureBudget(ownerA, "INTERVIEW_REVIEW", 50);
        ledger.ensureBudget(ownerB, "INTERVIEW_REVIEW", 999);
        String attemptA = UUID.randomUUID().toString();
        String callA = ledger.prepareCall(ownerA, "INTERVIEW_REVIEW", targetJobA, attemptA, 1, 5, "c".repeat(64), "fixture", "fixture");
        ledger.markDispatching(callA, attemptA, 1, Duration.ofSeconds(60));
        assertTrue(ledger.stageResult(callA, attemptA, 1L, "REPORTED", 10L, 20L, 30L, "fixture", 100, 300));
        assertTrue(ledger.commitCall(callA, attemptA, 1L, 5L));
        db.update("UPDATE pf_agent_call_ledger SET created_at=DATE_SUB(NOW(3),INTERVAL 25 SECOND) WHERE call_id=?", callA);
        db.update("INSERT INTO pf_attempt_metrics(attempt_id,owner_id,scenario,ttft_ms,total_ms,input_tokens,output_tokens,cached_tokens,usage_status,context_breakdown_json) VALUES(?,?,'INTERVIEW_REVIEW',100,300,10,20,0,'REPORTED','{}')",
                attemptA, ownerA);

        TraceStudioService studio = new TraceStudioService(db, new ObjectMapper(), null);
        Map<String, Object> healthA = studio.health(ownerA);
        List<Map<String, Object>> budgetsA = (List<Map<String, Object>>) healthA.get("budgets");
        assertEquals(1, budgetsA.size());
        assertEquals(50L, budgetsA.getFirst().get("budget_units"));
        assertEquals(5L, budgetsA.getFirst().get("used_units"));
        Map<String, Object> outboxA = (Map<String, Object>) healthA.get("outbox");
        assertEquals(0L, outboxA.get("retrying_count"));

        Map<String, Object> detailA = studio.getDetail(ownerA, attemptA);
        Map<String, Object> stages = (Map<String, Object>) detailA.get("stage_breakdown");
        assertNotNull(stages.get("accept"));
        assertNotNull(stages.get("dispatch"));
        assertNotNull(stages.get("claim"));
        // targetJobA has ~1000ms accept, ~2000ms dispatch, ~2000ms claim (NOT earlierJobA's 60000ms!)
        assertTrue(((Number) stages.get("accept")).longValue() < 5_000L, "stageBreakdown must bind to targetJobA, not earlierJobA");
        assertTrue(((Number) stages.get("dispatch")).longValue() < 5_000L);
        assertNull(stages.get("publish"), "unrecorded stage must remain null");
        assertThrows(ApiError.class, () -> studio.getDetail(ownerB, attemptA));
    }

    private long owner() {
        String username = "e5_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,'synthetic','USER')", username);
        long id = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, username);
        owners.add(id);
        return id;
    }

    private String job(long owner, int attempts) {
        String media = UUID.randomUUID().toString();
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status) VALUES(?,?,?,'e5.wav',?,8,'WAV','ACTIVE')",
                media, owner, "e5/" + media, "0".repeat(64));
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at) VALUES(?,?,?,1,'AGENT',?,?,'QUEUED',DATE_ADD(NOW(3),INTERVAL 5 MINUTE))",
                id, owner, media, id, "1".repeat(64));
        db.update("INSERT INTO pf_outbox(job_id,attempts,next_send_at) VALUES(?,?,DATE_SUB(NOW(3),INTERVAL 1 SECOND))", id, attempts);
        jobs.add(id);
        return id;
    }
}
