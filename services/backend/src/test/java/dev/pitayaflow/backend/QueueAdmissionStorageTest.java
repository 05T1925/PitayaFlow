package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.pitayaflow.backend.resilience.ContentLeaseDeferralService;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import dev.pitayaflow.backend.upload.LinkImportService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** PF-S4-TRUST-01E. Real MySQL row locks, two independent connections, synthetic rows only. */
@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class QueueAdmissionStorageTest {
    private static DriverManagerDataSource source;
    private static JdbcTemplate db;
    private static TransactionTemplate tx;

    @BeforeAll
    static void setup() {
        source = new DriverManagerDataSource(System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        tx.setTimeout(30);
    }

    @Test
    void onlyOneOfTwoRepeatableReadSubmissionsGetsTheLastSlot() throws Exception {
        // Temporary tables are connection-local and cannot exercise inter-connection locks.
        // Use empty, uniquely named copies; never change the real lane or enqueue a worker task.
        String prefix = "t_" + UUID.randomUUID().toString().replace("-", "") + "_";
        String lanes = prefix + "pf_queue_admission";
        String queue = prefix + "pf_link_import";
        db.execute("CREATE TABLE " + lanes + " LIKE pf_queue_admission");
        try {
            db.execute("CREATE TABLE " + queue + " LIKE pf_link_import");
            try {
                db.update("INSERT INTO " + lanes + "(lane,max_global,max_per_user) VALUES('LINK_IMPORT',1,1)");
                competeForOneSlot(prefix);
                assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM " + queue, Integer.class));
            } finally {
                db.execute("DROP TABLE " + queue);
            }
        } finally {
            db.execute("DROP TABLE " + lanes);
        }
    }

    private static void competeForOneSlot(String prefix) throws Exception {
        long owner = 73L;
        CountDownLatch firstHasSlot = new CountDownLatch(1);
        CountDownLatch secondAtLock = new CountDownLatch(1);
        var first = imports(new QueueJdbc(prefix, () -> {}));
        var second = imports(new QueueJdbc(prefix, secondAtLock::countDown));
        String base = "https://ocw.mit.edu/synthetic/";
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var contender = executor.submit(() -> {
                await(firstHasSlot);
                return assertThrows(ApiError.class, () -> second.submit(owner, base + "b", null, true));
            });
            String acceptedId = tx.execute(status -> {
                String id = (String) first.submit(owner, base + "a", null, true).get("id");
                firstHasSlot.countDown();
                await(secondAtLock);
                return id;
            });
            assertEquals(HttpStatus.TOO_MANY_REQUESTS, contender.get(15, TimeUnit.SECONDS).getStatusCode());
            assertEquals(acceptedId, first.submit(owner, base + "a", null, true).get("id"));
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE,
                    assertThrows(ApiError.class, () -> first.submit(owner + 1, base + "c", null, true)).getStatusCode());
        }
    }

    /** Redirect only table identifiers. All SQL, JDBC results and transactions remain real. */
    private static final class QueueJdbc extends JdbcTemplate {
        private final String prefix;
        private final Runnable beforeLock;

        QueueJdbc(String prefix, Runnable beforeLock) {
            super(source);
            this.prefix = prefix;
            this.beforeLock = beforeLock;
        }

        private String scoped(String sql) {
            return sql.replace("pf_queue_admission", prefix + "pf_queue_admission")
                    .replace("pf_link_import", prefix + "pf_link_import");
        }

        @Override
        public List<Map<String, Object>> queryForList(String sql, Object... args) {
            // If deduplication read before this lock, B already has a stale RR snapshot.
            if (sql.contains("pf_queue_admission") && sql.contains("FOR UPDATE")) beforeLock.run();
            return super.queryForList(scoped(sql), args);
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> type) {
            return super.queryForObject(scoped(sql), type);
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> type, Object... args) {
            return super.queryForObject(scoped(sql), type, args);
        }

        @Override
        public int update(String sql, Object... args) {
            if (!sql.startsWith("INSERT INTO pf_link_import(")) throw new AssertionError("unexpected queue write");
            return super.update(scoped(sql), args);
        }
    }

    @Test
    void sameContentDefersOnlyWithinOwnerAndRecoveryRespectsNextSendTime() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            long owner = newOwner();
            long otherOwner = newOwner();
            String hash = UUID.randomUUID().toString().replace("-", "").repeat(2);
            String running = newJob(owner, hash, "RUNNING");
            String sibling = newJob(owner, hash, "QUEUED");
            String unrelated = newJob(otherOwner, hash, "QUEUED");
            var deferrals = new ContentLeaseDeferralService(db, () -> 16);
            var jobs = new JobService(db, tx, null, null, null, null, null, null, null, null, null, null);

            assertFalse(deferrals.checkAndDeferIfBusy(outboxId(unrelated), 0L, unrelated).deferred());
            var decision = deferrals.checkAndDeferIfBusy(outboxId(sibling), 0L, sibling);
            assertTrue(decision.deferred());
            assertEquals(running, decision.blockingJobId());
            assertEquals(0, db.queryForObject("SELECT attempts FROM pf_outbox WHERE job_id=?", Integer.class, sibling));
            List<String> ready = jobs.recoverable();
            assertTrue(ready.contains(unrelated));
            assertFalse(ready.contains(sibling));
            assertFalse(ready.contains(running));
            db.update("UPDATE pf_outbox SET next_send_at=DATE_SUB(NOW(3), INTERVAL 1 SECOND) WHERE job_id=?", sibling);
            assertTrue(jobs.recoverable().contains(sibling));
        });
    }

    private static LinkImportService imports(JdbcTemplate jdbc) {
        return new LinkImportService(jdbc, tx, new QueueAdmissionService(jdbc, tx), LinkImportService.DEFAULT_ALLOWED_HOSTS);
    }

    private static long newOwner() {
        String name = "qa_" + UUID.randomUUID().toString().substring(0, 16);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,'synthetic','USER')", name);
        return db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, name);
    }

    private static String newJob(long owner, String hash, String state) {
        String media = UUID.randomUUID().toString();
        String job = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status)
                VALUES(?,?,?,'synthetic.wav',?,8,'WAV','ACTIVE')
                """, media, owner, "synthetic/" + media, hash);
        // Make these rows sort before other tests in the bounded recovery query.
        db.update("""
                INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,
                                   status,lease_until,deadline_at,created_at)
                VALUES(?,?,?,1,'TRANSCRIBE',?,?,?,IF(?='RUNNING',DATE_ADD(NOW(3), INTERVAL 1 MINUTE),NULL),
                       DATE_ADD(NOW(3), INTERVAL 5 MINUTE),'2001-01-01 00:00:00')
                """, job, owner, media, job, hash, state, state);
        if ("QUEUED".equals(state)) db.update("INSERT INTO pf_outbox(job_id) VALUES(?)", job);
        return job;
    }

    private static long outboxId(String job) {
        return db.queryForObject("SELECT id FROM pf_outbox WHERE job_id=?", Long.class, job);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "queue ordering barrier timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("queue ordering barrier interrupted", e);
        }
    }
}
