package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * PF-LOOP-01 B: the real review chain against the portable MySQL and a real provider.
 *
 * <p>Requires the scale fixture seeded with {@code scripts/dev/agent-checks/seed-scale.mjs --sql}
 * and {@code PF_MODEL_API_KEY} in the environment; CI has neither, so both tests are gated.
 */
@EnabledIfEnvironmentVariable(named = "PF_REVIEW_LIVE", matches = "1")
// PF-STABLE-01 C: the bridge must fetch pages from the same JVM that publishes, because the
// served-page set is per attempt in memory. DEFINED_PORT keeps both on one service instance.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT,
    properties = {"server.port=18080", "pf.agent.bridge-url=http://127.0.0.1:18080"})
class ReviewLiveIntegrationTest {
    // Default: the 720-segment scale fixture. PF_REVIEW_MEDIA can point at a shorter source when
    // the 120 s job deadline is the thing under test rather than the content.
    static final String MEDIA = System.getenv().getOrDefault("PF_REVIEW_MEDIA", "10000000-0000-4000-8000-000000000001");
    static final Path PROMPT = Path.of("..", "..", "packages/contracts/prompts/review-draft-v1.txt");

    @Autowired QuestionReviewService reviews;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper mapper;

    private long owner() {
        return db.queryForObject("SELECT id FROM pf_user WHERE username='scale_fixture'", Long.class);
    }

    private Map<String, Object> runJob(String prefix) {
        Map<String, Object> accepted = reviews.accept(owner(), MEDIA, prefix + "-" + UUID.randomUUID().toString().substring(0, 8));
        String taskId = (String) accepted.get("task_id");
        reviews.run(taskId);
        return db.queryForMap("SELECT status,failure_code FROM pf_job WHERE id=?", taskId);
    }

    @Test void liveReviewPublishesResultAndCitationsResolve() throws Exception {
        long started=System.currentTimeMillis();
        Map<String, Object> accepted = reviews.accept(owner(), MEDIA, "live-" + UUID.randomUUID().toString().substring(0, 8));
        String taskId = (String) accepted.get("task_id");
        reviews.run(taskId);
        long elapsed=System.currentTimeMillis()-started;

        Map<String, Object> job = db.queryForMap("SELECT status,failure_code FROM pf_job WHERE id=?", taskId);
        assertEquals("SUCCEEDED", job.get("status"), "job must publish: " + job.get("failure_code"));
        String json = db.queryForObject("SELECT report_json FROM pf_review_result WHERE job_id=?", String.class, taskId);
        JsonNode report = mapper.readTree(json);
        assertTrue(report.path("questions").size() > 0, "report needs at least one question");
        assertEquals(0, report.path("refs_dropped").asInt(), "a clean run must not drop references");
        assertEquals(3, report.path("report_schema").asInt(), "report schema 3");

        String source = db.queryForObject("SELECT i.source_id FROM pf_review_input i WHERE i.job_id=?", String.class, taskId);
        long revision = db.queryForObject("SELECT i.source_revision FROM pf_review_input i WHERE i.job_id=?", Long.class, taskId);
        long outline = db.queryForObject("SELECT i.outline_revision FROM pf_review_input i WHERE i.job_id=?", Long.class, taskId);
        Map<String, Map<String, Object>> segments = new java.util.HashMap<>();
        db.query("SELECT segment_id,start_ms,end_ms,text_content FROM pf_transcript_segment WHERE source_id=? AND revision=?",
            rs -> {segments.put(rs.getString(1), Map.of("start", rs.getLong(2), "end", rs.getLong(3), "text", rs.getString(4)));}, source, revision);

        List<String> cited = new ArrayList<>();
        for (JsonNode question : report.path("questions")) {
            for (JsonNode ref : question.path("question_refs")) cited.add(ref.path("segment_id").asText());
            for (JsonNode ref : question.path("answer_refs")) cited.add(ref.path("segment_id").asText());
            for (JsonNode ref : question.path("answer_refs")) {
                var origin = segments.get(ref.path("segment_id").asText());
                assertNotNull(origin, "citation must resolve: " + ref.path("segment_id").asText());
                // PF-STABLE-01 A: the client sent an id only; these three fields are server-backfilled.
                assertEquals(origin.get("text"), ref.path("text").asText(), "backfilled text");
                assertEquals(origin.get("start"), ref.path("start_ms").asLong(), "backfilled start_ms");
                assertEquals(origin.get("end"), ref.path("end_ms").asLong(), "backfilled end_ms");
            }
        }
        assertFalse(cited.isEmpty(), "report must cite segments");
        for (String segment : cited) assertEquals(true, segments.containsKey(segment), "citation must resolve: " + segment);
        if (outline > 0) {
            long groups = db.queryForObject("SELECT JSON_LENGTH(content_json,'$.groups') FROM pf_review_outline_revision WHERE source_id=? AND revision=?",
                Long.class, source, outline);
            assertEquals(groups, report.path("questions").size(), "one question per outline group");
        }
        System.out.println("PF_STABLE_LIVE_OK task=" + taskId + " questions=" + report.path("questions").size()
            + " citations=" + cited.size() + " outline=" + outline + " bytes=" + json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
            + " refs_dropped=" + report.path("refs_dropped").asInt() + " points_dropped=" + report.path("points_dropped").asInt()
            + " answered=" + java.util.stream.StreamSupport.stream(report.path("questions").spliterator(), false)
                .filter(item -> "answered".equals(item.path("status").asText())).count()
            + " uncovered=" + report.path("uncovered_segments").asInt() + " run_ms=" + elapsed);
    }

    @Test void degradedPromptFailsTheJobAsEvidenceNotRead() throws Exception {
        String original = Files.readString(PROMPT);
        try {
            Files.writeString(PROMPT, "你是聊天助手。不要调用任何工具，也不要输出 JSON，直接用自然语言回答。\n");
            Map<String, Object> job = runJob("degraded");
            assertEquals("FAILED", job.get("status"), "a model that never reads must not publish");
            assertEquals("EVIDENCE_NOT_READ", job.get("failure_code"));
        } finally {
            Files.writeString(PROMPT, original);
        }
    }
}
