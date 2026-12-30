package dev.pitayaflow.backend.interview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Verifies S29 (PF-054) interview-gap study-and-repractice loop:
 * <ul>
 *   <li>Zero confusion across all 20 x 2 = 40 drafts in {@code evals/interview/repractice-20.json}.</li>
 *   <li>No-answer questions never substitute {@code question_refs} as {@code original.answer_text}.</li>
 *   <li>{@code source_stale} vs {@code practice_editable} semantics and {@code SOURCE_STALE} card redaction.</li>
 *   <li>Ownership enforcement and zero-scoring contract on {@code repractice-context} and {@code repractice-check}.</li>
 *   <li>Fixed {@code pf_learning_card} columns in {@code InterviewAnalyticsService.studyPlan}.</li>
 * </ul>
 */
final class InterviewGapRepracticeServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void twentyQuestionBenchmarkAchievesZeroConfusionAcrossAllFortyDrafts() throws Exception {
        Path datasetPath = resolveDatasetPath();
        JsonNode root = MAPPER.readTree(Files.readString(datasetPath, StandardCharsets.UTF_8));
        JsonNode cases = root.path("cases");
        assertEquals(20, cases.size(), "repractice-20.json must contain exactly 20 cases");

        InterviewGapRepracticeService service = new InterviewGapRepracticeService();
        int keywordOnlyDetected = 0;
        int conditionGroundedPassed = 0;
        List<String> failures = new ArrayList<>();

        for (JsonNode item : cases) {
            String caseId = item.path("case_id").asText();
            String originalAnswer = item.path("original_answer").asText("");
            List<String> gaps = readStringList(item.path("gaps"));
            List<InterviewGapRepracticeService.CourseCardEvidence> cards = new ArrayList<>();
            for (JsonNode q : item.path("course_card_quotes")) {
                cards.add(new InterviewGapRepracticeService.CourseCardEvidence(
                        q.path("card_id").asText(),
                        q.path("quote").asText(),
                        q.path("note").asText(""),
                        q.path("availability").asText(InterviewGapRepracticeService.AVAILABILITY_AVAILABLE),
                        q.path("video_title").asText(""),
                        q.path("origin").asText("ASR")));
            }

            Map<String, Object> kwResult = service.evaluateRepractice(
                    originalAnswer, item.path("keyword_only_draft").asText(), gaps, cards);
            assertEquals(Boolean.FALSE, kwResult.get("scoring_enabled"));
            assertEquals(InterviewGapRepracticeService.MODE_DETERMINISTIC_REPRACTICE_CHECK, kwResult.get("mode"));
            assertFalse(kwResult.containsKey("score"));
            assertFalse(kwResult.containsKey("grade"));
            assertFalse(kwResult.containsKey("rating"));

            Map<String, Object> kwSummary = (Map<String, Object>) kwResult.get("summary");
            int kwAdded = ((Number) kwSummary.get("total_added_sentences")).intValue();
            int kwGrounded = ((Number) kwSummary.get("condition_grounded_count")).intValue();
            int kwUnsupported = ((Number) kwSummary.get("keyword_only_count")).intValue();
            List<Map<String, Object>> kwChecks = (List<Map<String, Object>>) kwResult.get("sentence_checks");
            boolean kwExplained = kwChecks.stream().anyMatch(chk ->
                    InterviewGapRepracticeService.VERDICT_KEYWORD_ONLY_UNSUPPORTED.equals(chk.get("verdict"))
                            && chk.get("missing_conditions") instanceof List<?> list && !list.isEmpty());
            if (kwAdded >= 1 && kwUnsupported >= 1 && kwGrounded == 0 && kwExplained) {
                keywordOnlyDetected++;
            } else {
                failures.add(caseId + " keyword_only_draft misclassified: " + kwChecks);
            }

            Map<String, Object> cgResult = service.evaluateRepractice(
                    originalAnswer, item.path("condition_grounded_draft").asText(), gaps, cards);
            assertEquals(Boolean.FALSE, cgResult.get("scoring_enabled"));
            Map<String, Object> cgSummary = (Map<String, Object>) cgResult.get("summary");
            int cgAdded = ((Number) cgSummary.get("total_added_sentences")).intValue();
            int cgGrounded = ((Number) cgSummary.get("condition_grounded_count")).intValue();
            int cgUnsupported = ((Number) cgSummary.get("keyword_only_count")).intValue();
            int cgUngrounded = ((Number) cgSummary.get("ungrounded_count")).intValue();
            List<Map<String, Object>> cgChecks = (List<Map<String, Object>>) cgResult.get("sentence_checks");
            boolean cgCited = cgChecks.stream().allMatch(chk ->
                    InterviewGapRepracticeService.VERDICT_CONDITION_GROUNDED.equals(chk.get("verdict"))
                            && chk.get("supported_by_card_ids") instanceof List<?> list && !list.isEmpty());
            if (cgAdded >= 1 && cgGrounded == cgAdded && cgUnsupported == 0 && cgUngrounded == 0 && cgCited) {
                conditionGroundedPassed++;
            } else {
                failures.add(caseId + " condition_grounded_draft misclassified: " + cgChecks);
            }
        }

        assertTrue(failures.isEmpty(), "Expected 0 confusion across 40 drafts:\n" + String.join("\n", failures));
        assertEquals(20, keywordOnlyDetected);
        assertEquals(20, conditionGroundedPassed);
    }

    @Test
    @SuppressWarnings("unchecked")
    void noAnswerQuestionNeverSubstitutesInterviewerQuestionRefsAsOriginalAnswer() throws Exception {
        JsonNode noAnswerNode = MAPPER.readTree("""
                {
                  "id": "q-no-ans",
                  "status": "no_answer",
                  "question_refs": [
                    {"segment_id": "s1", "start_ms": 1000, "end_ms": 4000, "role": "INTERVIEWER", "text": "请解释 G1 Humongous 大对象的触发阈值"}
                  ],
                  "answer_refs": [],
                  "gaps": ["未说明超过 Region 50% 成为 Humongous 大对象"],
                  "advice": "建议补习 G1 GC 机制",
                  "revised_answer": "AI 草稿绝不能冒充原回答"
                }
                """);

        Map<String, Object> extracted = InterviewGapRepracticeService.extractOriginalQuestion(noAnswerNode);
        assertEquals("请解释 G1 Humongous 大对象的触发阈值", extracted.get("question_text"));
        assertEquals("no_answer", extracted.get("status"));
        assertEquals("", extracted.get("answer_text"), "no_answer must yield empty answer_text, never question_refs");
        assertTrue(((List<?>) extracted.get("answer_refs")).isEmpty());
        assertEquals(List.of("未说明超过 Region 50% 成为 Humongous 大对象"), extracted.get("gaps"));

        JsonNode answeredNode = MAPPER.readTree("""
                {
                  "id": "q-ans",
                  "status": "too_brief",
                  "question_refs": [
                    {"segment_id": "s1", "start_ms": 1000, "end_ms": 4000, "role": "INTERVIEWER", "text": "WatchDog 什么时候生效？"}
                  ],
                  "answer_refs": [
                    {"segment_id": "s2", "start_ms": 5000, "end_ms": 8000, "role": "ME", "text": "我们用了 Redisson 分布式锁。"},
                    {"segment_id": "s3", "start_ms": 8500, "end_ms": 11000, "role": "ME", "text": "具体续期条件记不清了。"}
                  ],
                  "gaps": ["未说明不传 leaseTime 才触发 WatchDog"]
                }
                """);
        Map<String, Object> answered = InterviewGapRepracticeService.extractOriginalQuestion(answeredNode);
        assertEquals("我们用了 Redisson 分布式锁。 具体续期条件记不清了。", answered.get("answer_text"));
        assertFalse(String.valueOf(answered.get("answer_text")).contains("WatchDog 什么时候生效"));
        assertEquals(2, ((List<?>) answered.get("answer_refs")).size());
    }

    @Test
    void sourceStaleTracksOnlyTranscriptOutlineAndMaterialsNotPracticeEdits() {
        assertFalse(InterviewGapRepracticeService.computeSourceStale("src-1", 2L, 3L, "src-1", 2L, 3L, true));
        assertTrue(InterviewGapRepracticeService.computeSourceStale("src-1", 3L, 3L, "src-1", 2L, 3L, true));
        assertTrue(InterviewGapRepracticeService.computeSourceStale("src-1", 2L, 4L, "src-1", 2L, 3L, true));
        assertTrue(InterviewGapRepracticeService.computeSourceStale("src-1", 2L, 3L, "src-1", 2L, 3L, false));
        assertTrue(InterviewGapRepracticeService.computeSourceStale("src-2", 2L, 3L, "src-1", 2L, 3L, true));
        assertTrue(InterviewGapRepracticeService.computeSourceStale(null, 2L, 3L, "src-1", 2L, 3L, true));
    }

    @Test
    void contextAndCheckEndpointsEnforceOwnershipRedactStaleCardsAndRunReadOnly() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        String reportJson = """
                {
                  "questions": [
                    {
                      "id": "q-1",
                      "status": "too_brief",
                      "question_refs": [
                        {"segment_id": "s1", "start_ms": 0, "end_ms": 3000, "role": "INTERVIEWER", "text": "Redisson WatchDog 何时自动续期？"}
                      ],
                      "answer_refs": [
                        {"segment_id": "s2", "start_ms": 3500, "end_ms": 7000, "role": "ME", "text": "我们用了 Redisson 分布式锁。"}
                      ],
                      "gaps": ["未说明仅在未显式指定 leaseTime（默认 -1）时每 10s 自动续期"]
                    }
                  ]
                }
                """;

        when(db.queryForList(contains("FROM pf_media m"), eq("m-1"), eq(7L))).thenReturn(List.of(Map.of(
                "id", "m-1", "source_id", "src-1", "current_source_revision", 2L, "current_outline_revision", 1L)));
        when(db.queryForList(contains("FROM pf_media m"), eq("m-1"), eq(99L))).thenReturn(List.of());
        when(db.queryForObject(contains("FROM pf_media WHERE id = ? AND owner_id = ?"), eq(Integer.class), eq("m-1"), eq(7L)))
                .thenReturn(1);
        when(db.queryForObject(contains("FROM pf_media WHERE id = ? AND owner_id = ?"), eq(Integer.class), eq("m-1"), eq(99L)))
                .thenReturn(0);

        Map<String, Object> reviewRow = new LinkedHashMap<>();
        reviewRow.put("task_id", "job-1");
        reviewRow.put("report_json", reportJson);
        reviewRow.put("result_json", reportJson);
        reviewRow.put("source_id", "src-1");
        reviewRow.put("source_revision", 2L);
        reviewRow.put("outline_revision", 1L);
        reviewRow.put("selection_revision", 0L);
        reviewRow.put("materials_json", "[]");
        when(db.queryForList(contains("FROM pf_review_result rr"), eq("m-1"), eq(7L))).thenReturn(List.of(reviewRow));
        when(db.queryForList(contains("FROM pf_review_selection"), eq("m-1"), eq(7L))).thenReturn(List.of());

        Map<String, Object> liveCard = new LinkedHashMap<>();
        liveCard.put("id", "card-live");
        liveCard.put("video_id", "vid-1");
        liveCard.put("source_version", 1L);
        liveCard.put("segment_id", 101L);
        liveCard.put("start_ms", 1000L);
        liveCard.put("end_ms", 9000L);
        liveCard.put("question", "WatchDog 续期前提");
        liveCard.put("note", "不传 leaseTime 默认 -1 才每 10s 续期");
        liveCard.put("source_kind", "INTERVIEW_GAP");
        liveCard.put("interview_gap_text", "WatchDog 前提");
        liveCard.put("video_title", "分布式锁深水区");
        liveCard.put("video_status", "PUBLISHED");
        liveCard.put("current_video_version", 1L);
        liveCard.put("live_segment_id", 101L);
        liveCard.put("segment_text", "Redisson 的 WatchDog 仅在未显式指定 leaseTime（默认 -1）时才会每 10s 自动续期，避免业务未完导致锁提前释放。");
        liveCard.put("segment_source_type", "NARRATION");
        liveCard.put("segment_origin", "ASR");
        liveCard.put("seg_start_ms", 1000L);
        liveCard.put("seg_end_ms", 9000L);

        Map<String, Object> staleCard = new LinkedHashMap<>();
        staleCard.put("id", "card-stale");
        staleCard.put("video_id", "vid-withdrawn");
        staleCard.put("source_version", 1L);
        staleCard.put("segment_id", 202L);
        staleCard.put("start_ms", 2000L);
        staleCard.put("end_ms", 8000L);
        staleCard.put("question", "旧课程笔记");
        staleCard.put("note", "我自己的私有笔记仍在");
        staleCard.put("source_kind", "INTERVIEW_GAP");
        staleCard.put("interview_gap_text", "旧缺口");
        staleCard.put("video_title", "已撤回草稿标题绝不可泄露");
        staleCard.put("video_status", "WITHDRAWN");
        staleCard.put("current_video_version", 1L);
        staleCard.put("live_segment_id", 202L);
        staleCard.put("segment_text", "已撤回旧原文绝不可返回");
        staleCard.put("segment_source_type", "NARRATION");
        staleCard.put("segment_origin", "ASR");
        staleCard.put("seg_start_ms", 2000L);
        staleCard.put("seg_end_ms", 8000L);

        when(db.queryForList(contains("FROM pf_learning_card c"), eq(7L), eq("m-1"), eq("q-1")))
                .thenReturn(List.of(liveCard, staleCard));

        Map<String, Object> revRow = new LinkedHashMap<>();
        revRow.put("revision", 2L);
        revRow.put("text_content", "上一版练习稿");
        revRow.put("created_at", Timestamp.from(Instant.parse("2026-12-30T08:00:00Z")));
        when(db.queryForList(contains("FROM pf_practice_answer_revision r"), eq("m-1"), eq("q-1"), eq(7L), eq(10)))
                .thenReturn(List.of(revRow));

        PracticeDiffService diffService = new PracticeDiffService(db);
        InterviewGapRepracticeService repractice = new InterviewGapRepracticeService(db, MAPPER, diffService);
        InterviewEnhancementController controller = new InterviewEnhancementController(
                new MaterialExcerptService(db, MAPPER),
                diffService,
                new InterviewGapCourseLinkService(db),
                (owner, media) -> Map.of(),
                repractice);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();

        // Route 1: GET repractice-context
        mvc.perform(get("/api/v1/media/m-1/review/questions/q-1/repractice-context").requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.media_id").value("m-1"))
                .andExpect(jsonPath("$.question_id").value("q-1"))
                .andExpect(jsonPath("$.source_stale").value(false))
                .andExpect(jsonPath("$.practice_editable").value(true))
                .andExpect(jsonPath("$.original.answer_text").value("我们用了 Redisson 分布式锁。"))
                .andExpect(jsonPath("$.course_cards[0].availability").value("AVAILABLE"))
                .andExpect(jsonPath("$.course_cards[0].quote").isString())
                .andExpect(jsonPath("$.course_cards[0].origin").value("ASR"))
                .andExpect(jsonPath("$.course_cards[1].availability").value("SOURCE_STALE"))
                .andExpect(jsonPath("$.course_cards[1].quote").doesNotExist())
                .andExpect(jsonPath("$.course_cards[1].video_title").doesNotExist())
                .andExpect(jsonPath("$.practice_revisions[0].revision").value(2))
                .andExpect(jsonPath("$.practice_revisions[0].created_at").value("2026-12-30T08:00:00Z"));

        // Route 2: POST repractice-check auto-loads original/gaps/AVAILABLE cards when omitted
        String body = MAPPER.writeValueAsString(Map.of(
                "revised_answer",
                "我们用了 Redisson 分布式锁。"
                        + "前提是不显式传入 leaseTime（保持默认 -1），此时 WatchDog 才会每 10s 自动续期避免业务未完导致锁提前释放。"
                        + "另外我们前端换了亮色主题。"));
        mvc.perform(post("/api/v1/media/m-1/review/questions/q-1/repractice-check")
                        .requestAttr("pf_user_id", 7L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scoring_enabled").value(false))
                .andExpect(jsonPath("$.mode").value("DETERMINISTIC_REPRACTICE_CHECK"))
                .andExpect(jsonPath("$.summary.total_added_sentences").value(2))
                .andExpect(jsonPath("$.summary.condition_grounded_count").value(1))
                .andExpect(jsonPath("$.summary.ungrounded_count").value(1))
                .andExpect(jsonPath("$.sentence_checks[0].verdict").value("CONDITION_GROUNDED"))
                .andExpect(jsonPath("$.sentence_checks[0].supported_by_card_ids[0]").value("card-live"))
                .andExpect(jsonPath("$.sentence_checks[1].verdict").value("UNGROUNDED_NEW_CLAIM"));

        // Foreign user receives 404 on both endpoints
        assertThrows(ApiError.class, () -> repractice.contextForOwnedMedia(99L, "m-1", "q-1"));
        assertThrows(ApiError.class, () -> repractice.checkForOwnedMedia(99L, "m-1", "q-1", "新练习稿", null, null, null));

        // Privacy invariant: strictly read-only, zero DB writes
        verify(db, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void studyPlanQueriesRealLearningCardColumnsWithoutMissingStatusOrTitle() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(contains("FROM pf_job j"), eq(12L))).thenReturn(List.of());
        when(db.queryForObject(contains("FROM pf_learning_card WHERE owner_id = ?"), eq(Long.class), eq(12L)))
                .thenReturn(3L);
        Map<String, Object> cardRow = new LinkedHashMap<>();
        cardRow.put("id", "c-1");
        cardRow.put("video_id", "v-1");
        cardRow.put("question", "WatchDog 续期条件");
        cardRow.put("note", "不传 leaseTime 默认 -1");
        cardRow.put("source_kind", "INTERVIEW_GAP");
        cardRow.put("next_review_at", null);
        cardRow.put("mastery_level", 0);
        when(db.queryForList(contains("SELECT id, video_id, question, note, source_kind"), eq(12L)))
                .thenReturn(List.of(cardRow));

        InterviewAnalyticsService analytics = new InterviewAnalyticsService(db, MAPPER);
        Map<String, Object> plan = analytics.studyPlan(12L);
        assertEquals(3L, plan.get("due_cards_count"));
        List<Map<String, Object>> preview = (List<Map<String, Object>>) plan.get("due_cards_preview");
        assertEquals(1, preview.size());
        assertEquals("INTERVIEW_GAP", preview.getFirst().get("source_kind"));
        assertNull(preview.getFirst().get("next_review_at"));
        verify(db, never()).queryForObject(contains("status = 'ACTIVE'"), eq(Long.class), eq(12L));
    }

    private static Path resolveDatasetPath() {
        for (Path candidate : List.of(
                Path.of("../../evals/interview/repractice-20.json"),
                Path.of("evals/interview/repractice-20.json"))) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IllegalStateException("Cannot locate evals/interview/repractice-20.json");
    }

    private static List<String> readStringList(JsonNode array) {
        List<String> out = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode n : array) {
                String text = n.asText("").strip();
                if (!text.isEmpty()) {
                    out.add(text);
                }
            }
        }
        return out;
    }
}
