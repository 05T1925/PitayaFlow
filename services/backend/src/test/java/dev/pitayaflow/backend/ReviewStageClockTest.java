package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-REPORT-01 A: the number the waiting screen counts from must be the real instant.
 *
 * <p>The regression is a boundary one: MySQL returns {@code TIMESTAMP} in the session zone and the
 * driver converts that wall clock to epoch millis using its own zone. With a UTC container and an
 * {@code Asia/Shanghai} JVM the stored instant came back eight hours early and the review page said
 * "已用 28801 秒". These tests pin the two halves of the fix: the session zone, and the conversion
 * the API actually uses.
 *
 * <p>Requires a reachable MySQL ({@code PF_DB_URL}); without one every test is skipped with a
 * message rather than silently passing. Run it with the production URL and it goes green — run it
 * with a URL that dropped {@code connectionTimeZone} and it goes red with the parameter named.
 */
class ReviewStageClockTest {
    static JdbcTemplate db;
    static TransactionTemplate tx;
    static String mediaId, sourceId, jobId;
    static long owner;
    static final String PREFIX = "clock_" + UUID.randomUUID().toString().substring(0, 8);

    /** Skip with a message instead of reporting a green run that never connected. */
    private static void requireDatabase() {
        if (unavailable != null) Assumptions.abort(unavailable);
    }

    private static String url() {
        return System.getenv().getOrDefault("PF_DB_URL",
                "jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true"
                        + "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
    }

    /** Why this run cannot check the boundary; null when the database was usable. */
    static String unavailable;

    @BeforeAll static void setup() {
        String password = System.getenv("PF_DB_PASSWORD");
        if (password == null || password.isBlank()) {
            unavailable = "SKIP: no PF_DB_PASSWORD, so this machine has no MySQL to check the timestamp boundary against";
            return;
        }
        try (var connection = DriverManager.getConnection(url(), "pf_s1", password)) {
            assertNotNull(connection.getMetaData());
        } catch (Exception unreachable) {
            unavailable = "SKIP: MySQL not reachable at PF_DB_URL (" + unreachable.getMessage()
                    + "); start scripts/dev/mysql-dev.ps1 or the compose stack to run this test";
            return;
        }
        var source = new DriverManagerDataSource(url(), "pf_s1", password);
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", PREFIX, "synthetic-test-only");
        owner = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, PREFIX);
        mediaId = UUID.randomUUID().toString();
        sourceId = UUID.randomUUID().toString();
        jobId = UUID.randomUUID().toString();
        String sha = "0".repeat(64);
        db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,content_version,kind,status)"
                + " VALUES(?,?,?,?,?,?,1,'AUDIO','ACTIVE')", mediaId, owner, "clock/" + mediaId, "clock.wav", sha, 1024);
        db.update("INSERT INTO pf_transcript_source(id,owner_id,media_id,media_version,current_revision) VALUES(?,?,?,1,1)",
                sourceId, owner, mediaId);
        db.update("INSERT INTO pf_transcript_revision(source_id,revision,origin,content_sha256,speaker_revision,provider,model,parameters_json)"
                + " VALUES(?,1,'ASR',?,1,'fixture','fixture','{}')", sourceId, sha);
        db.update("INSERT INTO pf_review_outline(source_id,current_revision) VALUES(?,1)", sourceId);
        db.update("INSERT INTO pf_review_outline_revision(source_id,revision,transcript_revision,content_sha256,content_json)"
                + " VALUES(?,1,1,?,'{\"groups\":[]}')", sourceId, sha);
    }

    /**
     * Remove what this class wrote. {@code IdentityService.bootstrap} refuses to run on a non-empty
     * user table, so a leftover test account makes a fresh stack impossible to bootstrap — the
     * cleanup is part of the test, not a courtesy.
     */
    @AfterAll static void cleanup() {
        if (db == null) return;
        for (String sql : List.of(
                "DELETE FROM pf_review_input WHERE job_id=?", "DELETE FROM pf_job WHERE id=?",
                "DELETE FROM pf_review_outline_revision WHERE source_id=?", "DELETE FROM pf_review_outline WHERE source_id=?",
                "DELETE FROM pf_transcript_revision WHERE source_id=?", "DELETE FROM pf_transcript_source WHERE id=?",
                "DELETE FROM pf_media WHERE id=?", "DELETE FROM pf_user WHERE id=?")) {
            Object key = sql.contains("job_id") || sql.endsWith("pf_job WHERE id=?") ? jobId : null;
            if (key == null) key = sql.contains("source_id") || sql.endsWith("pf_transcript_source WHERE id=?") ? sourceId : null;
            if (key == null) key = sql.contains("pf_media") ? mediaId : owner;
            try { db.update(sql, key); } catch (Exception ignored) { /* best effort; a failed cleanup must not mask the test result */ }
        }
    }

    /**
     * The guard the app runs at startup. Red when a connection string forgot the parameters: the
     * session zone then follows the server (UTC in the container, the host zone for a local mysqld).
     */
    @Test void sessionZoneIsPinnedToUtc() {
        requireDatabase();
        assertEquals(DbClock.SESSION_ZONE, db.queryForObject("SELECT @@session.time_zone", String.class),
                "PF-DB-ZONE: the JDBC URL must carry " + DbClock.REQUIRED_URL_PARAMS);
        DbClock.requireUtcSession(db);
    }

    /**
     * The exact conversion and the exact column type of {@code pf_job.created_at}: a row written by
     * the server's own clock must read back as "now", not eight hours ago.
     */
    @Test void aFreshTimestampReadsBackAsNow() {
        requireDatabase();
        db.execute("DROP TABLE IF EXISTS pf_clock_probe");
        db.execute("CREATE TABLE pf_clock_probe (id INT PRIMARY KEY, created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3))");
        db.update("INSERT INTO pf_clock_probe (id) VALUES (1)");
        long before = System.currentTimeMillis();
        Long stored = DbClock.epochMillis(db.queryForObject("SELECT created_at FROM pf_clock_probe WHERE id=1", java.sql.Timestamp.class));
        long delta = Math.abs(stored - before);
        System.out.println("PF_CLOCK_PROBE delta_ms=" + (stored - before) + " session_zone="
                + db.queryForObject("SELECT @@session.time_zone", String.class));
        assertTrue(delta < 5000, "stored instant is " + delta + " ms away from the JVM clock; an hour-scale gap means the "
                + "session zone is not pinned (" + DbClock.REQUIRED_URL_PARAMS + ")");
        db.execute("DROP TABLE IF EXISTS pf_clock_probe");
    }

    /**
     * The path the UI reads: a QUEUED job's stage start is the job row's {@code created_at}, mapped
     * through {@link DbClock}. Eight hours here is the "已用 28801 秒" the journey captured.
     */
    @Test void aQueuedJobReportsAStageStartOfNow() {
        requireDatabase();
        var mapper = new ObjectMapper();
        var materials = new MaterialService(db, tx, mapper);
        var reviews = new QuestionReviewService(db, tx, mapper, new JobLease(db), null, materials,
                new PracticeService(db, tx, mapper, materials), "fixed-dsh", "success", "review", true, 0, 300,
                new PolicySnapshots(db, mapper, "../../packages/contracts"),
                new ReviewDraftContract(mapper, "../../packages/contracts"));
        String sha = "0".repeat(64);
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at)"
                + " VALUES(?,?,?,1,'REVIEW',?,?, 'QUEUED', DATE_ADD(NOW(3),INTERVAL 300 SECOND))",
                jobId, owner, mediaId, "clock_" + UUID.randomUUID(), sha);
        db.update("INSERT INTO pf_review_input(job_id,source_id,source_revision,source_sha256,speaker_revision,outline_revision,"
                + "outline_sha256,rule_version,model_version,tool_version,materials_json,practice_json)"
                + " VALUES(?,?,1,?,1,1,?,?,?,?,'[]','[]')",
                jobId, sourceId, sha, sha, QuestionReviewService.RULE, QuestionReviewService.MODEL, QuestionReviewService.TOOL);
        long before = System.currentTimeMillis();
        var view = reviews.report(owner, mediaId, jobId);
        var stageStart = ((Number) view.get("stage_started_at_ms")).longValue();
        long deltaSeconds = Math.abs(stageStart - before) / 1000;
        System.out.println("PF_STAGE_CLOCK stage=" + view.get("stage") + " delta_s=" + deltaSeconds
                + " started_at=" + Instant.ofEpochMilli(stageStart) + " now=" + Instant.ofEpochMilli(before));
        assertEquals("starting", view.get("stage"));
        assertTrue(deltaSeconds <= 5, "stage_started_at_ms is " + deltaSeconds + " s from now; the waiting screen would "
                + "count from the wrong instant (8h = the session zone is not pinned)");
    }
}
