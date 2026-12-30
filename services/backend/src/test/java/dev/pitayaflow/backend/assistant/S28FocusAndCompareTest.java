package dev.pitayaflow.backend.assistant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.assistant.ConversationFocusResolver.FocusAction;
import dev.pitayaflow.backend.assistant.ConversationFocusResolver.FocusContext;
import dev.pitayaflow.backend.assistant.CourseComparisonService.Citation;
import dev.pitayaflow.backend.assistant.CourseComparisonService.Segment;
import dev.pitayaflow.backend.assistant.CourseComparisonService.Side;
import dev.pitayaflow.backend.assistant.CourseComparisonService.Snapshot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

class S28FocusAndCompareTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode load(String filename) throws IOException {
        Path path = Path.of("../../evals/assistant", filename);
        if (!Files.isRegularFile(path)) path = Path.of("evals/assistant", filename);
        return JSON.readTree(path.toFile());
    }

    @Test
    void threeTurnCasesResolveActionGuardsAndWindows() throws IOException {
        var cases = load("focus-followup-24.json");
        assertEquals(24, cases.size());
        Map<String, Integer> counts = new HashMap<>();
        for (JsonNode test : cases) {
            String id = test.required("id").asText();
            counts.merge(test.required("category").asText(), 1, Integer::sum);
            JsonNode turns = test.required("turns");
            assertEquals(3, turns.size(), id);
            JsonNode initial = turns.get(0);
            JsonNode prior = turns.get(1);
            JsonNode request = turns.get(2);
            long owner = initial.required("owner_id").asLong();
            long version = initial.required("source_version").asLong();
            long revision = initial.required("evidence_revision").asLong();
            String video = initial.required("video_id").asText(null);
            long expected = prior.required("turn_seq").asLong() + 1;
            var context = new FocusContext(request.path("owner_id").asLong(owner), owner, video, version, revision,
                    request.path("video_id").asText(video), request.path("source_version").asLong(version),
                    request.path("evidence_revision").asLong(revision), request.path("video_withdrawn").asBoolean(),
                    expected, request.path("turn_seq_actual").asLong(expected), prior.required("anchor_end_ms").asLong(),
                    initial.path("private_interview_origin").asBoolean());
            String message = request.required("user").asText();
            var result = prior.has("focus_start_ms")
                    ? ConversationFocusResolver.resolve(message, context, prior.required("focus_start_ms").asLong())
                    : ConversationFocusResolver.resolve(message, context);
            assertEquals(test.required("action").asText(), result.action().name(), id);
            assertEquals(test.required("expected_reason_code").asText(), result.reasonCode(), id);
            boolean eligible = test.required("can_reuse_prior_evidence").asBoolean();
            assertEquals(eligible, result.canReusePriorEvidence(), id);
            assertFalse(test.required("cross_scope_misuse").asBoolean(), id);
            assertFalse(result.canReusePriorEvidence() && result.action() != FocusAction.REPEAT_EXACT_QUOTE, id);
            var window = test.path("target_window_ms").valueStream().map(JsonNode::asLong).toList();
            assertEquals(window, result.targetWindowMs(), id);
            assertEquals(test.path("prefill_new_focus_window").asBoolean(), !window.isEmpty() && prior.has("focus_start_ms"), id);
            assertEquals(test.has("public_topic"), result.privacyIsolated(), id);
            if (result.privacyIsolated()) {
                assertEquals(test.required("public_topic").asText(), ConversationFocusResolver.selectedPublicTopic(message), id);
            }
        }
        assertEquals(Map.of("repeat", 6, "shift", 6, "switch", 6, "boundary", 6), counts);
    }

    @Test
    void pairsRetrieveOnlyCurrentOriginalsFromTheRequestedSide() throws IOException {
        JsonNode dataset = load("course-compare-36.json");
        Map<String, Snapshot> courses = new HashMap<>();
        List<Segment> pool = new ArrayList<>();
        for (JsonNode course : dataset.required("courses")) {
            String id = course.required("video_id").asText();
            courses.put(id, new Snapshot(id, course.required("title").asText(), course.required("source_version").asLong(),
                    course.required("evidence_revision").asLong(), course.required("duration_ms").asLong()));
            for (JsonNode row : course.required("segments")) {
                pool.add(new Segment(row.required("segment_id").asLong(), id, row.required("source_version").asLong(),
                        row.required("start_ms").asLong(), row.required("end_ms").asLong(), row.required("source_type").asText(),
                        row.required("origin").asText(), null, row.required("quote").asText()));
            }
        }
        assertEquals(24, courses.size());
        assertEquals(36, dataset.required("cases").size());
        int differences = 0;
        int grounded = 0;
        for (JsonNode test : dataset.required("cases")) {
            String id = test.required("id").asText();
            String topic = test.required("topic").asText();
            Side left = select(courses, pool, test, "left", topic);
            Side right = select(courses, pool, test, "right", topic);
            var result = CourseComparisonService.contrast(topic, left, right);
            String status = test.required("comparison_status").asText();
            assertEquals(status, result.comparison_status(), id);
            assertEquals("BOTH_GROUNDED".equals(status), result.comparable(), id);
            assertEquals(test.required("has_condition_difference").asBoolean(), result.has_condition_difference(), id);
            if (result.comparable()) grounded++;
            if (result.has_condition_difference()) {
                assertFalse(result.condition_contrast().left().isEmpty(), id);
                assertFalse(result.condition_contrast().right().isEmpty(), id);
                differences++;
            }
        }
        assertEquals(24, grounded);
        assertEquals(12, differences);
    }

    private static Side select(Map<String, Snapshot> courses, List<Segment> pool, JsonNode test, String side, String topic) {
        String id = test.required(side + "_video_id").asText();
        var snapshot = courses.get(id);
        var result = CourseComparisonService.select(snapshot, topic, pool.stream());
        var expected = test.required(side + "_segment_ids").valueStream().map(JsonNode::asLong).toList();
        assertEquals(expected, result.citations().stream().map(Citation::segment_id).toList(), test.required("id").asText());
        assertEquals(expected.isEmpty(), result.evidence_gap());
        assertEquals(id, result.video_id());
        for (Citation citation : result.citations()) {
            assertTrue(pool.stream().anyMatch(s -> s.id() == citation.segment_id() && s.videoId().equals(id)
                    && s.version() == snapshot.version() && s.text().equals(citation.quote())
                    && s.origin().equals(citation.origin()) && s.type().equals(citation.source_type())
                    && s.startMs() == citation.start_ms() && s.endMs() == citation.end_ms()));
        }
        return result;
    }

    @Test
    void twoEmptySidesStayIncomparableAndForbiddenOriginsCannotDisplaceTopThree() {
        Snapshot video = new Snapshot("v1", "课程", 1, 1, 1000);
        var rows = new ArrayList<Segment>();
        for (String origin : List.of("KEYFRAME", "OCR_FAILED", "OCR_EMPTY", "UNKNOWN", "DANMU", "INTERACTION")) {
            rows.add(new Segment(rows.size() + 1, "v1", 1, 1, 2, "VISUAL", origin, null, "事务"));
        }
        var left = CourseComparisonService.select(video, "事务", rows.stream());
        var right = CourseComparisonService.select(new Snapshot("v2", "课程二", 1, 1, 1000), "事务", Stream.empty());
        var gap = CourseComparisonService.contrast("事务", left, right);
        assertEquals("BOTH_EVIDENCE_GAP", gap.comparison_status());
        assertFalse(gap.comparable());
        assertFalse(gap.has_condition_difference());
        for (int i = 4; i > 0; i--) rows.add(new Segment(10 + i, "v1", 1, i, i + 1, "NARRATION", "LOCAL_ASR", null, "事务"));
        var selected = CourseComparisonService.select(video, "事务", rows.stream()).citations();
        assertEquals(List.of(11L, 12L, 13L), selected.stream().map(Citation::segment_id).toList());
        assertTrue(selected.stream().allMatch(c -> "IMPORTED_CUE".equals(c.time_precision())));
    }

    @Test
    void comparisonRejectsInvalidInputsAndRequiresAuthenticatedUser() {
        var service = new CourseComparisonService(new JdbcTemplate());
        for (String left : List.of("", "right", "RIGHT", "a b", "a".repeat(37))) {
            ApiError error = assertThrows(ApiError.class, () -> service.compareCourses(7, left, "right", "事务", null, null));
            assertEquals("BAD_REQUEST", error.getReason());
        }
        for (String topic : List.of(" ", "\u00a0", "a".repeat(121))) {
            assertEquals(400, assertThrows(ApiError.class, () -> service.compareCourses(7, "a", "b", topic, null, null))
                    .getStatusCode().value());
        }
        var controller = new CompanionAssistantController(null, service);
        var body = new CompanionAssistantController.CompareCoursesBody("a", "b", "事务", null, null);
        assertEquals(401, assertThrows(ApiError.class, () -> controller.compareCourses(body, new MockHttpServletRequest()))
                .getStatusCode().value());
    }

    @Test
    void independentComparisonRouteAndPrivacyHandoffBypassGeneralRetrieval() throws IOException {
        var service = new CompanionAssistantService(JSON, null, null, null, null, null, null, null, "", "", "", 2000L);
        try {
            for (String message : List.of("这两门课对 Redis 故障切换有什么不同说法", "对比两门课")) {
                var out = service.chat(7, new CompanionAssistantService.ChatRequest(message, null, null, null, null, List.of()));
                assertEquals("POST /api/v1/companion/compare-courses", out.get("next_action"));
                assertEquals("COMPARE_COURSES", JSON.valueToTree(out).at("/focus_resolution/action").asText());
                assertEquals(List.of(), out.get("citations"));
            }
            String popularity = "比较一下这两门课程哪个更受欢迎";
            assertEquals(FocusAction.NEW_TOPIC_OR_GENERAL, ConversationFocusResolver.classify(popularity, false));
            assertEquals("COMPARE_VIDEOS", CompanionAssistantService.classifyIntent(popularity, true, false, false));
            var handoff = service.chat(7, new CompanionAssistantService.ChatRequest(
                    "去公开课补习一下这道题的缓存一致性。合成练习编号 42", null, null, "synthetic-42", null,
                    List.of(Map.of("role", "user", "content", "合成练习历史"))));
            assertEquals("缓存一致性", handoff.get("resolved_query"));
            String payload = JSON.writeValueAsString(handoff);
            assertFalse(payload.contains("合成练习"));
            assertFalse(payload.contains("synthetic-42"));
            assertEquals("", ConversationFocusResolver.selectedPublicTopic("去公开课补习一下合成练习编号"));
        } finally {
            service.shutdown();
        }
    }
}
