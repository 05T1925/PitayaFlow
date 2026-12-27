package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.notes.ChapterPlanner;
import dev.pitayaflow.backend.notes.CourseNotesService;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Unit tests for deterministic course-notes chapter planning (PF-LV-16 N1–N4).
 */
class CourseNotesAndCardsTest {
    @Test
    void n1PlanDigestAndBoundariesAreOrderIndependent() {
        List<ChapterPlanner.NarrationUnit> units = List.of(
                unit(1L, 0, 50_000, "第一段讲解"),
                unit(2L, 60_000, 290_000, "第二段讲解"),
                unit(3L, 300_000, 590_000, "第三段讲解（中间留白 10 秒）"),
                unit(4L, 600_000, 950_000, "第四段讲解"));
        List<ChapterPlanner.NarrationUnit> shuffled = new ArrayList<>(units);
        Collections.shuffle(shuffled, new Random(42));

        ChapterPlanner.Plan p1 = ChapterPlanner.plan("vid-1", 1L, "a".repeat(64), 1_000_000L, units);
        ChapterPlanner.Plan p2 = ChapterPlanner.plan("vid-1", 1L, "a".repeat(64), 1_000_000L, shuffled);

        assertEquals(p1.planDigest(), p2.planDigest());
        assertEquals(p1.chapters().size(), p2.chapters().size());
        for (int i = 0; i < p1.chapters().size(); i++) {
            assertEquals(p1.chapters().get(i).startMs(), p2.chapters().get(i).startMs());
            assertEquals(p1.chapters().get(i).endMs(), p2.chapters().get(i).endMs());
            assertEquals(p1.chapters().get(i).unitsDigest(), p2.chapters().get(i).unitsDigest());
        }
    }

    @Test
    void n2n3ChaptersTileDurationExactlyCutAtPauseMidpointAndMergeShortTail() {
        // Duration 1100s (~18.3m): gap of 10s between u2 (end 480s) and u3 (start 490s) -> midpoint 485s.
        // Trailing segment after 960s is 140s < minChapterMs(240s), so merged into chapter 2.
        List<ChapterPlanner.NarrationUnit> units = List.of(
                unit(1L, 1_000, 200_000, "开场概念"),
                unit(2L, 201_000, 480_000, "主体推导"),
                unit(3L, 490_000, 955_000, "例题演练"),
                unit(4L, 960_000, 1_090_000, "结尾总结"));
        ChapterPlanner.Plan plan = ChapterPlanner.plan("vid-2", 1L, "b".repeat(64), 1_100_000L, units);

        assertEquals(2, plan.chapters().size());
        assertEquals(0L, plan.chapters().get(0).startMs());
        assertEquals(485_000L, plan.chapters().get(0).endMs());
        assertEquals(485_000L, plan.chapters().get(1).startMs());
        assertEquals(1_100_000L, plan.chapters().get(1).endMs());

        // Every unit belongs to exactly one chapter and no cut falls inside a unit.
        int assigned = plan.chapters().stream().mapToInt(c -> c.units().size()).sum();
        assertEquals(units.size(), assigned);
        for (ChapterPlanner.NarrationUnit u : units) {
            for (ChapterPlanner.PlannedChapter c : plan.chapters()) {
                assertFalse(c.startMs() > u.startMs() && c.startMs() < u.endMs(), "cut must never split an utterance");
            }
        }
    }

    @Test
    void n4ZeroNarrationUnitsYieldEmptyNoEvidencePlan() {
        ChapterPlanner.Plan plan = ChapterPlanner.plan("vid-empty", 1L, "c".repeat(64), 60_000L, List.of());
        assertTrue(plan.chapters().isEmpty());
        assertFalse(plan.planDigest().isBlank());
    }

    @Test
    void naturalChineseInstructionsRankByDistinctTermsAndKeepTiesStable() {
        var result = revise("请重点整理并发死锁和超时回退");
        assertEquals(4, result.at("/key_points/0/citations/0/segment_id").asInt());
        assertTrue(result.at("/key_points/0/text").asText().startsWith("【聚焦"));
        assertEquals(2, result.at("/key_points/1/citations/0/segment_id").asInt());
        assertEquals(3, result.at("/key_points/2/citations/0/segment_id").asInt());
        assertEquals(3, revise("请说明 TCP").at("/key_points/0/citations/0/segment_id").asInt());
    }

    @Test
    void unmatchedInstructionsLeaveFirstPointAlone() {
        var result = revise("请帮我总结一下量子纠缠");
        assertEquals("本章重点整理开场概念", result.at("/key_points/0/text").asText());
        assertEquals(0, result.path("matched_unit_count").asInt(-1));
    }

    @Test
    void rejectsUnrecognizedCardKindBeforeWriting() throws Exception {
        var db = mock(JdbcTemplate.class);
        var tx = mock(TransactionTemplate.class);
        var cards = new LearningCardService(db, mock(PublicVideoService.class), tx);
        var mvc = MockMvcBuilders.standaloneSetup(new LearningCardController(cards)).build();
        mvc.perform(post("/api/v1/learning-cards").requestAttr("pf_user_id", 10L).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"videoId":"vid","sourceVersion":1,"segmentId":7,"note":"笔记","sourceKind":"DANMU"}
                        """)).andExpect(status().isBadRequest());
        verifyNoInteractions(db, tx);
    }

    @ParameterizedTest
    @CsvSource({"2,AGAIN,0,1", "0,GOOD,1,3", "1,GOOD,2,7", "2,GOOD,2,7", "0,EASY,2,7", "2,EASY,2,14"})
    void reviewProgressesFromLockedMastery(int current, String verdict, int mastery, int days) {
        var next = LearningCardService.nextReview(current, verdict);
        assertEquals(mastery, next.masteryLevel());
        assertEquals(days, next.intervalDays());
    }

    private JsonNode revise(String instruction) {
        var units = List.of(unit(1, 0, 1000, "本章重点整理开场概念"), unit(2, 1000, 2000, "并发，并发，并发"),
                unit(3, 2000, 3000, "tcp 超时"), unit(4, 3000, 4000, "并发操作导致死锁，需要超时处理"));
        var chapter = ChapterPlanner.plan("vid", 1, "a".repeat(64), 4000, units).chapters().getFirst();
        var mapper = new ObjectMapper();
        var notes = new CourseNotesService(null, null, mapper);
        Object output = ReflectionTestUtils.invokeMethod(notes, "synthesizeChapter", "课程", chapter, instruction);
        return mapper.valueToTree(output).path("payload");
    }

    private static ChapterPlanner.NarrationUnit unit(long id, long startMs, long endMs, String text) {
        return new ChapterPlanner.NarrationUnit(id, startMs, endMs, "ASR", text, ChapterPlanner.sha256(text));
    }
}
