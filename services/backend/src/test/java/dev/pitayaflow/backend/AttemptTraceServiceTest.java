package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;

/** PF-TRACE-01 B: the storage boundary itself refuses non-structural span fields. */
class AttemptTraceServiceTest {
    @TempDir Path tempDir;

    @Test void storesOnlyValidatedCausalFieldsAndRejectsBadIdentifiersBeforeAnyWrite() throws Exception {
        var db = Mockito.mock(JdbcTemplate.class);
        var store = Mockito.mock(ObjectStore.class);
        var service = new AttemptTraceService(db, store, new ObjectMapper());
        Path file = tempDir.resolve("cause.jsonl");
        String header = "{\"kind\":\"meta\"}\n";
        String span = "{\"seq\":1,\"type\":\"tool\",\"status\":\"not_executed\",\"reason_code\":\"CIRCUIT_OPEN\","
                + "\"blocked_by\":\"call-1\",\"error_code\":\"CIRCUIT_OPEN:call-1\"}\n";
        Files.writeString(file, header + span);
        service.record("a", "job", 1, file);
        Mockito.verify(store).putBytes("trace/a.jsonl", (header + span).getBytes(StandardCharsets.UTF_8));

        Mockito.clearInvocations(db, store);
        for (String invalid : List.of(span.replace("\"call-1\"", "{\"prompt\":\"private body\"}"),
                span.replace("\"call-1\"", "\"" + "x".repeat(65) + "\""),
                span.replace("\"CIRCUIT_OPEN\"", "\"NOT_A_REASON\""),
                span.replace("CIRCUIT_OPEN:call-1", "private body"))) {
            Files.writeString(file, header + invalid);
            var error = assertThrows(IllegalStateException.class, () -> service.record("a", "job", 1, file));
            assertFalse(error.getMessage().contains("private body"));
        }
        assertThrows(IllegalStateException.class, () -> service.recordInlineSpans("a", "job", 1, "AGENT",
                List.of(Map.of("type", "tool", "status", "not_executed", "blocked_by", "private body"))));
        Mockito.verifyNoInteractions(db, store);
    }

    @Test void refusesOversizeAndOverlongTraceFilesBeforeAnyWrite() throws Exception {
        var db = Mockito.mock(JdbcTemplate.class);
        var store = Mockito.mock(ObjectStore.class);
        var service = new AttemptTraceService(db, store, new ObjectMapper());
        Path file = tempDir.resolve("large.jsonl");
        Files.write(file, new byte[AttemptTraceService.MAX_TRACE_BYTES + 1]);
        assertEquals("trace exceeds byte limit", assertThrows(IllegalStateException.class,
                () -> service.record("a", "job", 1, file)).getMessage());
        Files.writeString(file, "{\"kind\":\"meta\"}\n" + "{}\n".repeat(AttemptTraceService.MAX_TRACE_LINES));
        assertEquals("trace exceeds line limit", assertThrows(IllegalStateException.class,
                () -> service.record("a", "job", 1, file)).getMessage());
        Mockito.verifyNoInteractions(db, store);
    }

    @Test void refusesANonStructuralFieldBeforeAnyStoreOrDatabaseCall() throws Exception {
        Path file = Files.createTempFile("pf-trace-guard-", ".jsonl");
        try {
            String jsonl = "{\"kind\":\"meta\",\"attempt\":\"a\",\"schema\":1,\"spans\":1}\n" +
                    "{\"seq\":1,\"type\":\"tool\",\"name\":\"read\",\"at_ms\":0,\"status\":\"ok\",\"text\":\"SECRET-BODY\"}\n";
            Files.writeString(file, jsonl, StandardCharsets.UTF_8);
            var service = new AttemptTraceService(null, null, new ObjectMapper());
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> service.record(UUID.randomUUID().toString(), UUID.randomUUID().toString(), 1, file));
            assertTrue(error.getMessage().contains("text"), error.getMessage());
            assertFalse(error.getMessage().contains("SECRET-BODY"), "the guard must not echo the value");
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test void anEmptyFileIsANoOpEvenWithoutStorage() throws Exception {
        Path file = Files.createTempFile("pf-trace-empty-", ".jsonl");
        try {
            var service = new AttemptTraceService(null, null, new ObjectMapper());
            assertDoesNotThrow(() -> service.record(UUID.randomUUID().toString(), UUID.randomUUID().toString(), 1, file));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test void recordSyncsBasicAttemptMetricsToTraceStudio() throws Exception {
        Path file = Files.createTempFile("pf-trace-sync-", ".jsonl");
        try {
            String jsonl = "{\"kind\":\"meta\",\"attempt\":\"att-sync\",\"schema\":1,\"spans\":2}\n"
                    + "{\"seq\":1,\"type\":\"model\",\"name\":\"deepseek\",\"at_ms\":0,\"duration_ms\":210,\"status\":\"ok\"}\n"
                    + "{\"seq\":2,\"type\":\"tool\",\"name\":\"read\",\"at_ms\":220,\"duration_ms\":130,\"status\":\"ok\"}\n";
            Files.writeString(file, jsonl, StandardCharsets.UTF_8);

            JdbcTemplate db = Mockito.mock(JdbcTemplate.class);
            ObjectStore store = Mockito.mock(ObjectStore.class);
            TraceStudioService studio = Mockito.mock(TraceStudioService.class);
            Mockito.when(db.queryForList("SELECT operation FROM pf_job WHERE id=?", "job-sync"))
                    .thenReturn(List.of(Map.of("operation", "REVIEW")));

            var service = new AttemptTraceService(db, store, new ObjectMapper(), studio);
            service.record("att-sync", "job-sync", 7L, file);

            ArgumentCaptor<TraceStudioService.AttemptMetricsInput> captor =
                    ArgumentCaptor.forClass(TraceStudioService.AttemptMetricsInput.class);
            Mockito.verify(studio).recordMetrics(captor.capture());
            assertEquals("att-sync", captor.getValue().attemptId());
            assertEquals(7L, captor.getValue().ownerId());
            assertEquals("INTERVIEW_REVIEW", captor.getValue().scenario());
            assertNull(captor.getValue().ttftMs(), "model duration cannot stand in for the first token");
            assertEquals(350L, captor.getValue().totalMs());
            assertEquals("UNREPORTED", captor.getValue().usageStatus());
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test void readFormatsCreatedAtAsIso8601UtcString() throws Exception {
        JdbcTemplate db = Mockito.mock(JdbcTemplate.class);
        ObjectStore store = Mockito.mock(ObjectStore.class);
        java.sql.Timestamp rawTs = java.sql.Timestamp.from(java.time.Instant.parse("2026-12-25T09:15:30.123Z"));
        Mockito.when(db.queryForList(
                Mockito.contains("FROM pf_attempt_trace WHERE attempt_id=?"),
                Mockito.eq("att-iso")))
                .thenReturn(List.of(Map.of(
                        "owner_id", 7L,
                        "job_id", "job-iso",
                        "span_count", 1,
                        "tool_count", 0,
                        "model_count", 1,
                        "error_count", 0,
                        "total_ms", 120L,
                        "object_key", "trace/att-iso.jsonl",
                        "created_at", rawTs)));
        String jsonl = "{\"kind\":\"meta\",\"attempt\":\"att-iso\",\"schema\":1,\"spans\":1}\n"
                + "{\"seq\":1,\"type\":\"model\",\"name\":\"deepseek\",\"at_ms\":0,\"duration_ms\":120,\"status\":\"ok\"}\n";
        Mockito.when(store.get("trace/att-iso.jsonl")).thenReturn(jsonl.getBytes(StandardCharsets.UTF_8));

        var service = new AttemptTraceService(db, store, new ObjectMapper());
        Map<String, Object> result = service.read("att-iso", 7L);
        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (Map<String, Object>) result.get("meta");
        assertInstanceOf(String.class, meta.get("created_at"));
        assertEquals("2026-12-25T09:15:30.123Z", meta.get("created_at"));
    }
}
