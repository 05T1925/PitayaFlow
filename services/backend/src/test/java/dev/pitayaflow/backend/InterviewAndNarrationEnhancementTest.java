package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.interview.InterviewEnhancementController;
import dev.pitayaflow.backend.interview.MaterialExcerptService;
import dev.pitayaflow.backend.interview.PracticeDiffService;
import dev.pitayaflow.backend.narration.NarrationPlanController;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Verifies Deliverables 4 & 5:
 * <ul>
 *   <li>SegmentedNarrationPlanner dual-track 40 min private interview vs 120 min segmented course,
 *       exact single-window retry planning, overlap timestamp deduplication merge, and author-only
 *       POST /api/v1/videos/{videoId}/narration-plan endpoint.</li>
 *   <li>MaterialExcerptService handling a 90,000-CJK-character document strictly within UTF-8 byte
 *       budget with exact charStart/charEnd offsets and explicit truncated_material_bytes disclosure.</li>
 *   <li>PracticeDiffService deterministic sentence diff, gap coverage audit with disclaimer guard,
 *       240 chars/min speaking duration estimation, strict zero-scoring invariant, and
 *       InterviewEnhancementController endpoints.</li>
 * </ul>
 */
class InterviewAndNarrationEnhancementTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void segmentedNarrationPlannerEnforcesDualTrackLimitsExactRetryAndOverlapMerge() throws Exception {
        SegmentedNarrationPlanner planner = new SegmentedNarrationPlanner();

        // 1. Private interview stays strictly 40 minutes single-pass (PF-028).
        SegmentedNarrationPlanner.NarrationPlan interview40m = planner.plan(
                SegmentedNarrationPlanner.Track.PRIVATE_INTERVIEW, 2_400_000L);
        assertFalse(interview40m.segmented());
        assertEquals(1, interview40m.windows().size());
        assertEquals(new SegmentedNarrationPlanner.TranscriptionWindow(0, 0L, 2_400_000L, 0L),
                interview40m.windows().getFirst());

        ApiError interviewTooLong = assertThrows(ApiError.class, () -> planner.plan(
                SegmentedNarrationPlanner.Track.PRIVATE_INTERVIEW, 2_460_000L));
        assertEquals(HttpStatus.CONFLICT, interviewTooLong.getStatusCode());
        assertEquals("ASR_DURATION_LIMIT", interviewTooLong.getReason());

        // 2. Public course supports up to 120 minutes (7,200,000 ms) partitioned into 6 x 20 min + 5 s overlap windows.
        SegmentedNarrationPlanner.NarrationPlan course120m = planner.plan(
                SegmentedNarrationPlanner.Track.PUBLIC_COURSE, 7_200_000L);
        assertTrue(course120m.segmented());
        assertEquals(6, course120m.windows().size());
        assertEquals(new SegmentedNarrationPlanner.TranscriptionWindow(0, 0L, 1_200_000L, 0L), course120m.windows().get(0));
        assertEquals(new SegmentedNarrationPlanner.TranscriptionWindow(1, 1_195_000L, 2_400_000L, 5_000L), course120m.windows().get(1));
        assertEquals(new SegmentedNarrationPlanner.TranscriptionWindow(5, 5_995_000L, 7_200_000L, 5_000L), course120m.windows().get(5));

        ApiError courseTooLong = assertThrows(ApiError.class, () -> planner.plan(
                SegmentedNarrationPlanner.Track.PUBLIC_COURSE, 7_200_001L));
        assertEquals(HttpStatus.CONFLICT, courseTooLong.getStatusCode());
        assertEquals("ASR_DURATION_LIMIT", courseTooLong.getReason());

        // 3. Single-window failure retry planning returns only the missing window(s).
        List<SegmentedNarrationPlanner.TranscriptionWindow> retryWindows =
                planner.planRetryWindows(course120m, List.of(0, 1, 3, 4, 5));
        assertEquals(1, retryWindows.size());
        assertEquals(2, retryWindows.getFirst().index());
        assertEquals(2_395_000L, retryWindows.getFirst().startMs());
        assertEquals(3_600_000L, retryWindows.getFirst().endMs());

        // 4. Overlap-zone sentence deduplication merge keeps the complete non-clipped sentence and monotonic timeline.
        List<SegmentedNarrationPlanner.TimedUtterance> utterances = List.of(
                new SegmentedNarrationPlanner.TimedUtterance(0, 1_180_000L, 1_192_000L, "我们先讲索引下推的原理。"),
                // Window 0 clipped right at 1_200_000 boundary
                new SegmentedNarrationPlanner.TimedUtterance(0, 1_196_000L, 1_200_000L, "接下来看最左前缀匹配"),
                // Window 1 has the full sentence across the 5-second overlap zone
                new SegmentedNarrationPlanner.TimedUtterance(1, 1_196_100L, 1_203_000L, "接下来看最左前缀匹配原则如何生效。"),
                new SegmentedNarrationPlanner.TimedUtterance(1, 1_204_000L, 1_215_000L, "联合索引可以大幅减少回表次数。"));

        List<SegmentedNarrationPlanner.MergedSegment> merged = planner.mergeWindowSegments(course120m.windows(), utterances);
        assertEquals(3, merged.size());
        assertEquals("asr:seg-00001", merged.get(0).unitKey());
        assertEquals("asr:seg-00002", merged.get(1).unitKey());
        assertEquals("接下来看最左前缀匹配原则如何生效。", merged.get(1).text());
        assertEquals(1, merged.get(1).sourceWindowIndex());
        assertEquals("asr:seg-00003", merged.get(2).unitKey());
        assertTrue(merged.get(0).endMs() <= merged.get(1).startMs());
        assertTrue(merged.get(1).endMs() <= merged.get(2).startMs());

        // 5. Author-only HTTP endpoint POST /api/v1/videos/{videoId}/narration-plan.
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(contains("FROM pf_public_video WHERE id=? AND owner_id=?"), eq("vid-long"), eq(10L)))
                .thenReturn(List.of(Map.of(
                        "id", "vid-long", "owner_id", 10L, "duration_ms", 5_400_000L,
                        "source_version", 2L, "status", "DRAFT")));
        when(db.queryForList(contains("FROM pf_public_video WHERE id=? AND owner_id=?"), eq("vid-long"), eq(99L)))
                .thenReturn(List.of());

        var mvc = MockMvcBuilders.standaloneSetup(new NarrationPlanController(new SegmentedNarrationPlanner(db)))
                .setControllerAdvice(new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES))
                .build();

        mvc.perform(post("/api/v1/videos/vid-long/narration-plan")
                        .requestAttr("pf_user_id", 10L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"completed_indices\":[0,1,2]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.track").value("PUBLIC_COURSE"))
                .andExpect(jsonPath("$.total_windows").value(5))
                .andExpect(jsonPath("$.pending_window_count").value(2))
                .andExpect(jsonPath("$.pending_windows[0].index").value(3))
                .andExpect(jsonPath("$.within_course_limit").value(true));

        // Non-owner receives 404.
        mvc.perform(post("/api/v1/videos/vid-long/narration-plan")
                        .requestAttr("pf_user_id", 99L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void materialExcerptServiceBounds90kCjkMaterialWithinUtf8BudgetWithExactOffsetsAndDisclosure() throws Exception {
        // Construct a ~90,000 CJK character document (~270 KB UTF-8 > 262 KB DSH tool cliff).
        StringBuilder doc = new StringBuilder(95_000);
        doc.append("# 个人项目与架构经历总览\n\n");
        for (int i = 0; i < 400; i++) {
            doc.append("## 背景模块 ").append(i).append("\n");
            doc.append("负责常规运营后台页面维护与日常报表导出工作，按周迭代同步需求文档与排期计划。").append("备".repeat(180)).append("\n\n");
        }
        doc.append("## 核心项目：高并发交易风控与 Redis 分布式锁\n");
        String targetParagraph = "在交易风控网关中基于 Redisson 实现分布式锁与 WatchDog 自动续期，结合 Lua 原子脚本防止误删他人的锁，并用令牌桶将峰值 QPS 稳在 12000 且 P99 延迟控制在 35ms 以内。";
        doc.append(targetParagraph).append("\n\n");
        for (int i = 0; i < 30; i++) {
            doc.append("补充测试归档记录与环境部署清单说明。").append("录".repeat(150)).append("\n\n");
        }
        String massiveMaterial = doc.toString();
        int totalUtf8Bytes = massiveMaterial.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(massiveMaterial.length() >= 90_000, "test fixture should have >= 90,000 chars");
        assertTrue(totalUtf8Bytes > MaterialExcerptService.DSH_TOOL_RESPONSE_LIMIT_BYTES,
                "raw UTF-8 bytes must exceed the 262 KB DSH cliff to prove paging protection");

        MaterialExcerptService service = new MaterialExcerptService();
        String sha = "c".repeat(64);
        MaterialExcerptService.ExcerptPageResult page = service.selectExcerptsForQuestion(
                massiveMaterial,
                3L,
                sha,
                "请介绍你在高并发场景下怎么用 Redis 分布式锁、WatchDog 续期和 Lua 原子脚本的？",
                MaterialExcerptService.DEFAULT_MAX_UTF8_BYTES);

        assertEquals(3L, page.materialVersion());
        assertEquals(sha, page.materialSha256());
        assertEquals(totalUtf8Bytes, page.totalMaterialUtf8Bytes());
        assertTrue(page.selectedUtf8Bytes() > 0);
        assertTrue(page.selectedUtf8Bytes() <= MaterialExcerptService.DEFAULT_MAX_UTF8_BYTES,
                "selected UTF-8 bytes must strictly stay within 8,192-byte budget");
        assertTrue(page.truncated());
        assertEquals(totalUtf8Bytes - page.selectedUtf8Bytes(), page.truncatedMaterialBytes());
        assertFalse(page.excerpts().isEmpty());

        // Top-ranked excerpt MUST surface the Redis/WatchDog/Lua paragraph.
        MaterialExcerptService.MaterialExcerpt top = page.excerpts().getFirst();
        assertTrue(top.excerptText().contains("Redisson"));
        assertTrue(top.excerptText().contains("WatchDog"));
        assertTrue(top.relevanceScore() > 0.0);

        // Every single excerpt MUST satisfy exact substring offset fidelity.
        for (MaterialExcerptService.MaterialExcerpt ex : page.excerpts()) {
            assertEquals(ex.excerptText(), massiveMaterial.substring(ex.charStart(), ex.charEnd()),
                    "charStart/charEnd must slice the exact original text verbatim");
            assertEquals(ex.excerptText().getBytes(StandardCharsets.UTF_8).length, ex.utf8Bytes());
        }

        // Controller endpoint preview check.
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForObject(contains("FROM pf_media WHERE id=? AND owner_id=?"), eq(Integer.class), eq("m-90k"), eq(7L)))
                .thenReturn(1);
        when(db.queryForList(contains("FROM pf_review_selection"), eq("m-90k"), eq(7L)))
                .thenReturn(List.of(Map.of(
                        "revision", 2L,
                        "materials_json", "[{\"material_id\":\"mat-1\",\"revision\":3,\"sha256\":\"" + sha + "\"}]")));
        when(db.queryForList(contains("FROM pf_material m JOIN pf_material_revision r"), eq(3L), eq("mat-1"), eq(7L)))
                .thenReturn(List.of(Map.of(
                        "name", "完整项目简历.md", "kind", "MD",
                        "extracted_text", massiveMaterial, "extracted_sha256", sha)));

        var mvc = MockMvcBuilders.standaloneSetup(new InterviewEnhancementController(
                        new MaterialExcerptService(db, MAPPER), new PracticeDiffService(db)))
                .setControllerAdvice(new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES))
                .build();

        mvc.perform(post("/api/v1/media/m-90k/review/material-excerpts")
                        .requestAttr("pf_user_id", 7L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question_text\":\"Redis 分布式锁 WatchDog 和 Lua 脚本\",\"max_utf8_bytes\":4096}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.media_id").value("m-90k"))
                .andExpect(jsonPath("$.truncated").value(true))
                .andExpect(jsonPath("$.materials[0].material_version").value(3))
                .andExpect(jsonPath("$.materials[0].excerpts[0].char_start").isNumber())
                .andExpect(jsonPath("$.materials[0].selected_utf8_bytes").value(
                        org.hamcrest.Matchers.lessThanOrEqualTo(4096)));
    }

    @Test
    void practiceDiffServiceComputesSentenceDiffGapCoverageSpeakingDurationAndEnforcesZeroScoring() throws Exception {
        PracticeDiffService diffService = new PracticeDiffService();
        String original = "我之前用过 Redis 做缓存。具体锁续期不太清楚。";
        String revised = "我之前用过 Redis 做缓存。"
                + "我们在订单扣减链路通过 Redisson WatchDog 每隔 10 秒自动续期，并用 Lua 脚本校验唯一持有者 token 防止误删锁。"
                + "至于时钟回拨和主从切换脑裂容错我没接触过。";
        List<String> gaps = List.of(
                "未说明 Redisson WatchDog 续期机制",
                "缺少 Lua 脚本防止误删他人锁的细节",
                "缺少时钟回拨与主从切换脑裂容错方案");

        PracticeDiffService.PracticeDiffResult result = diffService.compare(original, revised, gaps);

        assertEquals(PracticeDiffService.MODE_DETERMINISTIC_SERVER_DIFF, result.mode());
        assertFalse(result.scoringEnabled(), "PracticeDiffService must strictly never score answers");
        assertEquals(1, result.unchangedSentenceCount());
        assertEquals(1, result.removedSentenceCount());
        assertEquals(2, result.addedSentenceCount());

        // Gap 1 & Gap 2 positively addressed; Gap 3 only mentioned in an ignorance disclaimer -> STILL_MISSING.
        assertEquals(2, result.addressedGapCount());
        assertEquals(1, result.remainingGapCount());
        assertEquals(PracticeDiffService.GAP_ADDRESSED, result.gapCoverage().get(0).status());
        assertTrue(result.gapCoverage().get(0).addressedInRevised());
        assertFalse(result.gapCoverage().get(0).addressedInOriginal());
        assertEquals(PracticeDiffService.GAP_ADDRESSED, result.gapCoverage().get(1).status());
        assertEquals(PracticeDiffService.GAP_STILL_MISSING, result.gapCoverage().get(2).status());
        assertFalse(result.gapCoverage().get(2).addressedInRevised());

        // Speaking duration calculation at 240 chars/min: exact 240 chars -> 60s, 480 chars -> 120s.
        PracticeDiffService.PracticeDiffResult exactTiming = diffService.compare("字".repeat(240), "字".repeat(480), List.of());
        assertEquals(240, exactTiming.lengthComparison().originalCharCount());
        assertEquals(480, exactTiming.lengthComparison().revisedCharCount());
        assertEquals(240, exactTiming.lengthComparison().charDelta());
        assertEquals(60, exactTiming.lengthComparison().originalEstimatedSpeakSeconds());
        assertEquals(120, exactTiming.lengthComparison().revisedEstimatedSpeakSeconds());
        assertEquals(60, exactTiming.lengthComparison().speakSecondsDelta());
        assertEquals(240, exactTiming.lengthComparison().charsPerMinuteBasis());

        // Controller HTTP verification + strict zero-scoring response shape + ownership check.
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForObject(contains("FROM pf_media WHERE id=? AND owner_id=?"), eq(Integer.class), eq("m-1"), eq(7L)))
                .thenReturn(1);
        when(db.queryForObject(contains("FROM pf_media WHERE id=? AND owner_id=?"), eq(Integer.class), eq("m-1"), eq(99L)))
                .thenReturn(0);

        var mvc = MockMvcBuilders.standaloneSetup(new InterviewEnhancementController(
                        new MaterialExcerptService(db, MAPPER), new PracticeDiffService(db)))
                .setControllerAdvice(new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES))
                .build();

        String payload = MAPPER.writeValueAsString(Map.of(
                "question_id", "q-1",
                "original_answer", original,
                "revised_answer", revised,
                "gaps", gaps));

        MvcResult mvcRes = mvc.perform(post("/api/v1/media/m-1/review/practice-diff")
                        .requestAttr("pf_user_id", 7L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.media_id").value("m-1"))
                .andExpect(jsonPath("$.question_id").value("q-1"))
                .andExpect(jsonPath("$.scoring_enabled").value(false))
                .andExpect(jsonPath("$.summary.addressed_gap_count").value(2))
                .andExpect(jsonPath("$.summary.remaining_gap_count").value(1))
                .andExpect(jsonPath("$.length_comparison.chars_per_minute_basis").value(240))
                .andReturn();

        JsonNode json = MAPPER.readTree(mvcRes.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertFalse(json.has("score"), "response must never contain a numeric score");
        assertFalse(json.has("grade"), "response must never contain a letter grade");
        assertFalse(json.has("rating"), "response must never contain a rating");

        // Foreign user -> 404; unauthenticated -> 401.
        mvc.perform(post("/api/v1/media/m-1/review/practice-diff")
                        .requestAttr("pf_user_id", 99L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/media/m-1/review/practice-diff")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized());
    }
}
