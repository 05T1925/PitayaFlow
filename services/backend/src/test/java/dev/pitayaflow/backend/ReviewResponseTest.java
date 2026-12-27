package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import javax.sql.DataSource;
import javax.sql.rowset.CachedRowSet;
import javax.sql.rowset.RowSetMetaDataImpl;
import javax.sql.rowset.RowSetProvider;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** Real service, JDBC row mapping and JSON serialization; only JDBC's external boundary is synthetic. */
class ReviewResponseTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path DATES = Path.of("../../packages/contracts/review-date-cases.json");
    private final JsonNode dates;
    private String status = "SUCCEEDED";
    private Timestamp resultTime;
    private String grantState;
    private final QuestionReviewService service;

    ReviewResponseTest() throws Exception {
        dates = MAPPER.readTree(Files.readString(DATES));
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenAnswer(call -> {
            String sql = call.getArgument(0);
            PreparedStatement statement = mock(PreparedStatement.class);
            when(statement.executeQuery()).thenAnswer(unused -> rowsFor(sql));
            return statement;
        });
        MaterialService materials = mock(MaterialService.class);
        PracticeService practice = mock(PracticeService.class);
        when(materials.selection(anyLong(), anyString(), anyBoolean())).thenReturn(new MaterialService.Selection(0, List.of()));
        when(materials.matches(anyLong(), anyString(), any())).thenReturn(true);
        when(practice.snapshot(anyLong(), anyString(), anyLong(), anyLong(), anyBoolean())).thenReturn(List.of());
        when(practice.matches(anyLong(), anyString(), anyLong(), anyLong(), anyList(), anyBoolean())).thenReturn(true);
        service = new QuestionReviewService(new JdbcTemplate(source), null, MAPPER, null, null, materials,
                practice, "fixed-dsh", "success", "review", true, 0, 300,
                new PolicySnapshots(null, MAPPER, "../../packages/contracts"),
                new ReviewDraftContract(MAPPER, "../../packages/contracts"));
    }

    @Test void listAndDetailSerializeTheResultWriteInstantInUtcNotTaskOrCurrentTime() throws Exception {
        TimeZone previous = TimeZone.getDefault();
        try {
            for (String zone : List.of("UTC", "Asia/Shanghai")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                for (JsonNode item : dates.path("cases")) {
                    String stored = item.path("result_created_at").asText("");
                    if (stored.isEmpty() || "not a date".equals(stored)) continue;
                    resultTime = Timestamp.from(Instant.parse(stored));
                    JsonNode detail = json(service.report(1, "media", "task"));
                    JsonNode list = json(service.reports(1, "media")).get(0);
                    assertEquals(stored, detail.path("created_at").asText(), item.path("name").asText() + "/" + zone);
                    assertEquals(detail.get("created_at"), list.get("created_at"));
                    assertEquals(resultTime.toInstant(), Instant.parse(detail.path("created_at").asText()));
                    assertTrue(detail.path("created_at").asText().endsWith("Z"));
                    assertNotEquals(dates.path("task_created_at").asText(), detail.path("created_at").asText());
                    assertNotEquals(dates.path("download_at").asText(), detail.path("created_at").asText());
                    assertTrue(detail.has("report"));
                    assertTrue(detail.path("report").path("summary").path("conclusion").asText()
                            .contains("这份报告没有可评价的题目"));
                    assertFalse(detail.has("stage_started_at_ms"));
                }
            }
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    @Test void missingResultsAreExplicitNullAndDoNotChangeQueuedOrRunningStageClocks() throws Exception {
        resultTime = null;
        for (String nextStatus : List.of("QUEUED", "RUNNING", "FAILED")) {
            status = nextStatus;
            JsonNode detail = json(service.report(1, "media", "task"));
            JsonNode list = json(service.reports(1, "media")).get(0);
            assertTrue(detail.has("created_at"));
            assertTrue(detail.get("created_at").isNull());
            assertTrue(list.has("created_at"));
            assertTrue(list.get("created_at").isNull());
            if (!"FAILED".equals(status)) {
                assertEquals("starting", detail.path("stage").asText());
                assertEquals(Instant.parse(dates.path("task_created_at").asText()).toEpochMilli(),
                        detail.path("stage_started_at_ms").asLong());
            }
        }
        status = "RUNNING";
        for (String state : List.of("ACTIVE", "READY")) {
            grantState = state;
            JsonNode detail = json(service.report(1, "media", "task"));
            assertEquals("READY".equals(state) ? "verifying" : "working", detail.path("stage").asText());
            assertEquals(Instant.parse(dates.path("grant_created_at").asText()).toEpochMilli(),
                    detail.path("stage_started_at_ms").asLong());
            assertTrue(detail.get("created_at").isNull());
        }
    }

    private static JsonNode json(Object value) throws Exception {
        return MAPPER.readTree(MAPPER.writeValueAsString(value));
    }

    private CachedRowSet rowsFor(String sql) throws Exception {
        if (sql.contains("FROM pf_media m")) {
            return row(Map.of("source_id", "source", "current_revision", 1L, "outline_revision", 1L));
        }
        if (sql.contains("FROM pf_review_input i")) {
            Map<String, Object> input = new LinkedHashMap<>(Map.of(
                    "source_id", "source", "source_revision", 1L, "source_sha256", "hash", "speaker_revision", 1L,
                    "outline_revision", 1L, "outline_sha256", "hash", "selection_revision", 0L,
                    "materials_json", "[]", "practice_json", "[]"));
            input.putAll(Map.of("rule_version", QuestionReviewService.RULE, "model_version", QuestionReviewService.MODEL,
                    "tool_version", QuestionReviewService.TOOL, "media_id", "media", "media_version", 1L, "owner_id", 1L));
            return row(input);
        }
        if (sql.contains("FROM pf_agent_grant")) {
            return grantState == null ? emptyRow() : row(Map.of("state", grantState,
                    "created_at", Timestamp.from(Instant.parse(dates.path("grant_created_at").asText()))));
        }
        if (sql.contains("FROM pf_job j")) {
            boolean detail = sql.contains("j.result_json");
            // Check the actual projection before supplying any timestamp. A broad mock must not hide a missing join/field.
            String projection = sql.substring(0, sql.indexOf(" FROM "));
            assertTrue(sql.contains("LEFT JOIN pf_review_result"), sql);
            assertTrue(projection.contains((detail ? "rr" : "r") + ".created_at AS result_created_at"), sql);
            if (detail) assertTrue(projection.contains("j.created_at AS task_created_at"), sql);
            Map<String, Object> values = new LinkedHashMap<>();
            if (!detail) values.put("id", "task");
            values.put("status", status);
            values.put("failure_code", null);
            if (detail) {
                values.put("result_json", resultTime == null ? null : "{\"questions\":[]}");
                values.put("source_revision", 1L);
                values.put("outline_revision", 1L);
                values.put("attempt_id", resultTime == null ? null : "attempt");
                values.put("task_created_at", Timestamp.from(Instant.parse(dates.path("task_created_at").asText())));
            } else {
                values.put("source_revision", 1L);
                values.put("source_sha256", "hash");
                values.put("speaker_revision", 1L);
                values.put("outline_revision", 1L);
                values.put("outline_sha256", "hash");
                values.put("selection_revision", 0L);
                values.put("materials_json", "[]");
                values.put("practice_json", "[]");
                values.put("rule_version", QuestionReviewService.RULE);
                values.put("model_version", QuestionReviewService.MODEL);
                values.put("tool_version", QuestionReviewService.TOOL);
                values.put("media_version", 1L);
            }
            values.put("result_created_at", resultTime);
            return row(values);
        }
        throw new AssertionError("unexpected JDBC query: " + sql);
    }

    private static CachedRowSet emptyRow() throws Exception {
        CachedRowSet rows = row(Map.of("state", "unused"));
        rows.next();
        rows.deleteRow();
        rows.beforeFirst();
        return rows;
    }

    private static CachedRowSet row(Map<String, Object> values) throws Exception {
        CachedRowSet rows = RowSetProvider.newFactory().createCachedRowSet();
        RowSetMetaDataImpl metadata = new RowSetMetaDataImpl();
        metadata.setColumnCount(values.size());
        int index = 0;
        for (var entry : values.entrySet()) {
            metadata.setColumnName(++index, entry.getKey());
            metadata.setColumnLabel(index, entry.getKey());
            metadata.setColumnType(index, entry.getValue() instanceof Number ? Types.BIGINT :
                    entry.getValue() instanceof Timestamp ? Types.TIMESTAMP : Types.VARCHAR);
        }
        rows.setMetaData(metadata);
        rows.moveToInsertRow();
        index = 0;
        for (Object value : values.values()) {
            if (value == null) rows.updateNull(++index);
            else rows.updateObject(++index, value);
        }
        rows.insertRow();
        rows.moveToCurrentRow();
        rows.beforeFirst();
        return rows;
    }
}
