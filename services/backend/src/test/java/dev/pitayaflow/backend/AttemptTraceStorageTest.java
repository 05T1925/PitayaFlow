package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * PF-TRACE-01 B: real MySQL + MinIO round-trip.
 *
 * <p>The JSONL used here is produced by the real {@code trace.mjs} sanitizer from events that
 * deliberately carry text. The test therefore proves the whole path (sanitizer → object →
 * metadata → read API data) never stores a body field, not just that Java can copy a fixture.
 */
@EnabledIfEnvironmentVariable(named = "PF_TRACE_INTEGRATION", matches = "1")
class AttemptTraceStorageTest {
    static JdbcTemplate db;
    static ObjectStore store;
    static AttemptTraceService traces;
    static ObjectMapper mapper;
    static long owner, other;
    static String mediaId, jobId, attemptId;
    static Path tempDir;

    @BeforeAll static void setup() throws Exception {
        var source = new DriverManagerDataSource(
                System.getenv().getOrDefault("PF_DB_URL", "jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),
                "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        mapper = new ObjectMapper();
        store = new ObjectStore(
                System.getenv().getOrDefault("PF_MINIO_ENDPOINT", "http://127.0.0.1:19001"),
                System.getenv().get("PF_MINIO_ACCESS_KEY"), System.getenv().get("PF_MINIO_SECRET_KEY"),
                System.getenv().getOrDefault("PF_MINIO_BUCKET", "pf-s1-private"));
        traces = new AttemptTraceService(db, store, mapper);
        tempDir = Files.createTempDirectory("pf-trace-it-");
        String prefix = "trace_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", prefix + "a", "synthetic-test-only");
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", prefix + "b", "synthetic-test-only");
        owner = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, prefix + "a");
        other = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, prefix + "b");
        mediaId = UUID.randomUUID().toString();
        db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,content_version,kind,status) VALUES(?,?,?,?,?,?,1,'WAV','ACTIVE')",
                mediaId, owner, "trace-it-" + mediaId, "synthetic.wav", "0".repeat(64), 1024);
        jobId = UUID.randomUUID().toString();
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at) VALUES(?,?,?,1,'AGENT',?,?,'SUCCEEDED',DATE_ADD(NOW(3),INTERVAL 10 MINUTE))",
                jobId, owner, mediaId, "trace-it-" + UUID.randomUUID(), "0".repeat(64));
        attemptId = UUID.randomUUID().toString();
    }

    @AfterAll static void cleanup() throws Exception {
        if (db != null) {
            if (attemptId != null) db.update("DELETE FROM pf_attempt_trace WHERE attempt_id=?", attemptId);
            db.update("DELETE FROM pf_attempt_trace WHERE job_id=?", jobId);
            if (jobId != null) db.update("DELETE FROM pf_job WHERE id=?", jobId);
            if (mediaId != null) db.update("DELETE FROM pf_media WHERE id=?", mediaId);
            if (owner > 0) db.update("DELETE FROM pf_user WHERE id=?", owner);
            if (other > 0) db.update("DELETE FROM pf_user WHERE id=?", other);
        }
        if (store != null && attemptId != null) try { store.remove("trace/" + attemptId + ".jsonl"); } catch (Exception ignored) { /* object may not exist */ }
        if (tempDir != null) try (var paths = Files.walk(tempDir)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    /** Runs the production sanitizer so the stored bytes are exactly what a real run writes. */
    private Path sanitizedTrace(String attempt) throws Exception {
        Path repo = Path.of("..", "..").toAbsolutePath().normalize();
        Path module = repo.resolve("services/agent-runtime/trace.mjs");
        assertTrue(Files.isRegularFile(module), "trace.mjs must exist at " + module);
        Path script = tempDir.resolve("write-trace-" + attempt + ".mjs");
        Path out = tempDir.resolve("trace-" + attempt + ".jsonl");
        String source = """
                import {toSpans, writeTrace} from '%s'
                const [file, attempt] = process.argv.slice(2)
                const events = [
                  {type: 'request/header', at: 1000, data: {model: 'pf-scripted', responseText: 'SECRET-MODEL-BODY'}},
                  {type: 'tool/call', at: 1010, data: {id: 'c1', name: 'read_review_transcript', input: {text: 'SECRET-TOOL-INPUT'}}},
                  {type: 'tool/result', at: 1120, data: {id: 'c1', error: {code: 'TOOL_FAILURE'}, message: {isError: true, content: [{type: 'text', text: 'SECRET-TOOL-RESULT'}]}}},
                  {type: 'tool/result', at: 1125, data: {id: 'c2', name: 'read_review_transcript', status: 'NOT_EXECUTED', reason: 'CIRCUIT_OPEN', blocked_by: 'c1'}},
                  {type: 'turn/end', at: 1150, data: {reason: {type: 'stop'}, text: 'SECRET-FINAL-TEXT'}},
                ]
                writeTrace(file, toSpans(events, {attemptId: attempt, startedAt: 1000}), {attemptId: attempt})
                """.formatted(module.toUri().toString());
        Files.writeString(script, source, StandardCharsets.UTF_8);
        Process process = new ProcessBuilder("node", script.toString(), out.toString(), attempt)
                .directory(repo.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS), "trace.mjs timed out");
        assertEquals(0, process.exitValue(), output);
        assertTrue(Files.size(out) > 0, "sanitizer wrote an empty trace");
        return out;
    }

    @Test void storesAndReadsBackStructuralSpansOnly() throws Exception {
        Path file = sanitizedTrace(attemptId);
        traces.record(attemptId, jobId, owner, file);
        var view = traces.read(attemptId, owner);
        var meta = (java.util.Map<?, ?>) view.get("meta");
        assertEquals(4, meta.get("span_count"));
        assertEquals(2, meta.get("tool_count"));
        assertEquals(1, meta.get("not_executed_tool_calls"));
        assertEquals(1, meta.get("model_count"));
        assertEquals(1, meta.get("error_count"));
        assertEquals(150L, meta.get("total_ms"));
        @SuppressWarnings("unchecked") var spans = (List<JsonNode>) view.get("spans");
        assertEquals(4, spans.size());
        Set<String> allowed = Set.of("seq", "type", "name", "at_ms", "duration_ms", "status", "error_code", "bytes",
                "reason_code", "blocked_by");
        List<String> types = new ArrayList<>();
        for (JsonNode span : spans) {
            span.fieldNames().forEachRemaining(name -> assertTrue(allowed.contains(name), "unexpected span field: " + name));
            types.add(span.path("type").asText());
            assertEquals(false, span.has("text"), "span must never carry text");
            assertEquals(false, span.has("content"), "span must never carry content");
        }
        assertEquals(List.of("model", "tool", "tool", "turn"), types);
        assertEquals(110, spans.get(1).path("duration_ms").asLong());
        assertEquals("CIRCUIT_OPEN:c1", spans.get(2).path("error_code").asText());
        assertEquals("CIRCUIT_OPEN", spans.get(2).path("reason_code").asText());
        assertEquals("span-2", spans.get(2).path("blocked_by").asText());
        var studio = new TraceStudioService(db, mapper, traces);
        JsonNode detail = mapper.valueToTree(studio.getDetail(owner, attemptId));
        assertEquals("span-2", detail.at("/dag/nodes/2/blocked_by").asText());
        assertEquals("BLOCKED_BY", detail.at("/dag/edges/2/relation").asText());

        String raw = new String(store.get("trace/" + attemptId + ".jsonl"), StandardCharsets.UTF_8);
        assertFalse(raw.contains("SECRET-MODEL-BODY"), "model response body leaked into the object");
        assertFalse(raw.contains("SECRET-TOOL-INPUT"), "tool input leaked into the object");
        assertFalse(raw.contains("SECRET-TOOL-RESULT"), "tool result text leaked into the object");
        assertFalse(raw.contains("SECRET-FINAL-TEXT"), "final text leaked into the object");
        assertFalse(raw.contains("\"text\""), "stored JSONL must not contain a text field");
        assertFalse(raw.contains("\"content\""), "stored JSONL must not contain a content field");
    }

    @Test void rejectsAnotherOwnerAndReportsMissingWithoutAnEmptyArray() throws Exception {
        Path file = sanitizedTrace(attemptId);
        traces.record(attemptId, jobId, owner, file);
        ApiError foreign = assertThrows(ApiError.class, () -> traces.read(attemptId, other));
        assertEquals(HttpStatus.NOT_FOUND, foreign.getStatusCode());
        ApiError missing = assertThrows(ApiError.class, () -> traces.read(UUID.randomUUID().toString(), owner));
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
        assertTrue(missing.getReason() != null && missing.getReason().contains("未记录追踪"), missing.getReason());
    }

    @Test void analyticsUsesTheFullUtcWindowAcrossBothSourcesWithoutDuplicatesOrOtherOwners() throws Exception {
        var studio = new TraceStudioService(db, mapper, traces);
        LocalDate recentDay = LocalDate.now(ZoneOffset.UTC).minusDays(1);
        var ids = new ArrayList<String>();
        try {
            for (int i = 1; i <= 32; i++) {
                String id = UUID.randomUUID().toString();
                ids.add(id);
                db.update("INSERT INTO pf_attempt_metrics(attempt_id,owner_id,scenario,total_ms,created_at) VALUES(?,?,'AGENT',?,?)",
                        id, other, 10 * i, recentDay.atStartOfDay());
            }
            var lowerBound = recentDay.minusDays(28).atStartOfDay();
            var upperBound = recentDay.plusDays(2).atStartOfDay();
            String fallback = UUID.randomUUID().toString();
            ids.add(fallback);
            db.update("""
                    INSERT INTO pf_attempt_trace(attempt_id,owner_id,job_id,span_count,tool_count,model_count,error_count,total_ms,object_key,created_at)
                    VALUES(?,?,?,0,0,0,0,42,'trace/synthetic.jsonl',?),(?,?,?,0,0,0,0,40,'trace/synthetic.jsonl',?)
                    """, fallback, other, jobId, lowerBound, ids.getFirst(), other, jobId, recentDay.atStartOfDay());
            for (var boundary : List.of(lowerBound.minusNanos(1_000_000), upperBound, recentDay.atStartOfDay())) {
                String id = UUID.randomUUID().toString();
                ids.add(id);
                long rowOwner = boundary.equals(recentDay.atStartOfDay()) ? owner : other;
                db.update("INSERT INTO pf_attempt_metrics(attempt_id,owner_id,scenario,total_ms,created_at) VALUES(?,?,'AGENT',999,?)",
                        id, rowOwner, boundary);
            }

            JsonNode result = mapper.valueToTree(studio.analytics(other));
            assertEquals(33, result.path("sample_count").asInt());
            assertEquals(33, result.path("succeeded_count").asInt());
            assertEquals(1.0, result.path("success_rate").asDouble());
            assertEquals(1, result.at("/points/0/run_count").asInt());
            assertEquals(42, result.at("/points/0/p95_ms").asInt());
            assertEquals(32, result.at("/points/28/run_count").asInt());
            assertEquals(160, result.at("/points/28/p50_ms").asInt());
            assertEquals(310, result.at("/points/28/p95_ms").asInt());
            assertEquals(0, result.at("/points/29/run_count").asInt());
        } finally {
            for (String id : ids) {
                db.update("DELETE FROM pf_attempt_trace WHERE attempt_id=?", id);
                db.update("DELETE FROM pf_attempt_metrics WHERE attempt_id=?", id);
            }
        }
    }

    @Test void anEmptyTraceFileDoesNotCreateARecord() throws Exception {
        String attempt = UUID.randomUUID().toString();
        Path empty = Files.createTempFile(tempDir, "empty-", ".jsonl");
        traces.record(attempt, jobId, owner, empty);
        ApiError missing = assertThrows(ApiError.class, () -> traces.read(attempt, owner));
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
    }
}
