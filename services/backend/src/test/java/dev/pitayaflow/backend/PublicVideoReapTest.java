package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-STD-02 A: an UPLOADING intent with NULL lease_until is a valid reaper candidate
 * (the candidate SQL selects lease_until IS NULL). It must not be lost to an NPE inside
 * the "is the lease still live?" check.
 */
@EnabledIfEnvironmentVariable(named = "PF_MEDIA_INTEGRATION", matches = "1")
class PublicVideoReapTest {
    static JdbcTemplate db;
    static ObjectStore store;
    static PublicVideoService videos;
    static Path tempDir;

    @BeforeAll static void setup() throws Exception {
        var source = new DriverManagerDataSource(
                System.getenv().getOrDefault("PF_DB_URL", "jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),
                "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        store = new ObjectStore(
                System.getenv().getOrDefault("PF_MINIO_ENDPOINT", "http://127.0.0.1:19001"),
                System.getenv("PF_MINIO_ACCESS_KEY"), System.getenv("PF_MINIO_SECRET_KEY"),
                System.getenv().getOrDefault("PF_MINIO_BUCKET", "pf-s1-private"));
        var probe = new Probe(new ObjectMapper(), "ffprobe", 12);
        tempDir = Files.createTempDirectory("pf-reap-test-");
        // The reaper deletes the object as part of the claim; make sure the bucket exists
        // even when this test runs against a fresh MinIO (remove would otherwise fail with
        // NoSuchBucket and leave the row in REAPING rather than REMOVED).
        Path seed = Files.createTempFile(tempDir, "seed-", ".bin");
        Files.write(seed, new byte[]{1});
        String seedKey = "public-video/reap-null-seed-" + UUID.randomUUID();
        store.put(seedKey, seed);
        store.remove(seedKey);
        Files.deleteIfExists(seed);
        videos = new PublicVideoService(db, store, probe, new ProbeTempFiles(tempDir.toString()), tx, CoverFrames.disabled());
    }

    @AfterAll static void cleanup() throws Exception {
        if (videos != null) videos.stopHeartbeats();
        if (tempDir != null) try (var paths = Files.walk(tempDir)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    @Test void nullLeaseIntentIsReapedInsteadOfThrowing() {
        String key = "public-video/reap-null-" + UUID.randomUUID();
        try {
            db.update("INSERT INTO pf_object_intent(object_key,state,claim_token,lease_until) VALUES(?,'UPLOADING',NULL,NULL)", key);
            videos.reconcileObjectIntents();
            String state = db.queryForObject("SELECT state FROM pf_object_intent WHERE object_key=?", String.class, key);
            assertEquals("REMOVED", state, "a NULL-lease intent must be claimed and fully reaped");
        } finally {
            db.update("DELETE FROM pf_object_intent WHERE object_key=?", key);
        }
    }
}
