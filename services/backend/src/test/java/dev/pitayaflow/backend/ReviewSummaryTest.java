package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * PF-REPORT-01 B: the exported summary must say exactly what the page says.
 *
 * <p>{@link ReviewSummary} is the single calculation. The shared cases are hand-written expectations.
 */
class ReviewSummaryTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path CASES = Path.of("..", "..", "packages", "contracts", "review-summary-cases.json");

    private static ArrayNode questions(JsonNode spec) {
        ArrayNode array = MAPPER.createArrayNode();
        for (JsonNode item : spec) {
            ObjectNode question = array.addObject();
            if (item.has("status")) question.set("status", item.get("status"));
            ArrayNode gaps = question.putArray("gaps");
            for (int index = 0; index < item.path("gaps").asInt(); index++) gaps.add("g" + index);
            ArrayNode covered = question.putArray("covered_points");
            for (int index = 0; index < item.path("covered_points").asInt(); index++) covered.add("c" + index);
        }
        return array;
    }

    @Test void everyHandwrittenCaseMatchesTheSingleSummaryCalculation() throws Exception {
        JsonNode cases = MAPPER.readTree(Files.readString(CASES)).path("cases");
        assertTrue(cases.size() >= 11, "the shared fixture lost r3 cases");
        for (JsonNode item : cases) {
            String name = item.path("name").asText();
            Map<String, Object> summary = ReviewSummary.of(questions(item.path("questions")));
            assertEquals(item.path("expected").path("distribution").asText(), summary.get("distribution"), name + ".distribution");
            assertEquals(item.path("expected").path("conclusion").asText(), summary.get("conclusion"), name + ".conclusion");
            assertEquals(zeroBased(item.path("expected").path("verification")), MAPPER.valueToTree(summary.get("verification")), name + ".verification");
            assertEquals(zeroBased(item.path("expected").path("preparation_top")), MAPPER.valueToTree(summary.get("preparation_top")), name + ".preparation_top");
            assertEquals(item.path("questions").size(), ((java.util.List<?>)summary.get("preparation")).size()
                    + ((java.util.List<?>)summary.get("verification")).size(), name + ".all_indices");
            @SuppressWarnings("unchecked") Map<String, Object> coverage = (Map<String, Object>) summary.get("coverage");
            assertEquals(item.path("expected").path("coverage").asText(),
                    "已覆盖 " + coverage.get("covered") + " 题 · 存在缺口 " + coverage.get("gapped") + " 题", name + ".coverage");
        }
    }

    @Test void theBlockLinesAreInTheOrderThePageReadsThem() throws Exception {
        JsonNode cases = MAPPER.readTree(Files.readString(CASES)).path("cases");
        String expected = "5 题：过短 5\n5 题里 5 题过短；文字准备优先 Q3、Q4、Q2（共 5 题可准备）。\n"
                + "已覆盖 4 题 · 存在缺口 3 题\n有练习建议 0／5 题；本次生成未包含练习建议\n文字新版回答 0/5 题";
        JsonNode summary = MAPPER.valueToTree(ReviewSummary.of(questions(cases.get(0).path("questions"))));
        assertEquals(List.of(2,3,1,0,4),ReviewSummary.of(questions(cases.get(0).path("questions"))).get("preparation"));
        String block = ReviewSummary.block(summary);
        assertEquals(expected, block);
        assertEquals(summary.path("distribution").asText(), block.split("\n")[0]);
        assertEquals(summary.path("conclusion").asText(), block.split("\n")[1]);
        assertEquals("已覆盖 " + summary.path("coverage").path("covered").asInt() + " 题 · 存在缺口 "
                + summary.path("coverage").path("gapped").asInt() + " 题", block.split("\n")[2]);
        assertEquals("有练习建议 0／5 题；本次生成未包含练习建议",block.split("\n")[3]);
        assertEquals("文字新版回答 0/5 题",block.split("\n")[4]);
        assertEquals(5, block.split("\n").length);
    }

    @Test void practiceCoverageCountsOnlyAvailableSuggestionsAndReadsLegacyCards() {
        ArrayNode questions=MAPPER.createArrayNode();
        questions.addObject().putObject("practice_suggestion").put("available",true);
        questions.addObject().putObject("practice_suggestion").put("available",false);
        ObjectNode legacy=questions.addObject().putObject("practice_card");
        legacy.put("practice_kind","evidence");legacy.put("not_repeat_of","seg-q3");
        JsonNode coverage=MAPPER.valueToTree(ReviewSummary.of(questions).get("practice_coverage"));
        assertEquals(2,coverage.path("available").asInt());
        assertEquals(3,coverage.path("total").asInt());
        assertEquals("有练习建议 2／3 题",coverage.path("text").asText());
    }

    @Test void revisedAnswerCoverageCountsNonblankTextAndDisclosesEmptyReports() {
        ArrayNode questions=MAPPER.createArrayNode();
        questions.addObject().put("revised_answer","准备稿");
        questions.addObject().put("revised_answer","  ");
        questions.addObject();
        JsonNode coverage=MAPPER.valueToTree(ReviewSummary.of(questions).get("revised_answer_coverage"));
        assertEquals(1,coverage.path("with_text").asInt());
        assertEquals(3,coverage.path("total").asInt());
        assertEquals("文字新版回答 1/3 题",coverage.path("text").asText());
        JsonNode empty=MAPPER.valueToTree(ReviewSummary.of(MAPPER.createArrayNode()).get("revised_answer_coverage"));
        assertEquals("本次生成未包含文字新版回答",empty.path("text").asText());
    }

    private static ArrayNode zeroBased(JsonNode oneBased) {
        ArrayNode array=MAPPER.createArrayNode();
        oneBased.forEach(value->array.add(value.asInt()-1));
        return array;
    }

    @Test void anEmptyReportDoesNotSayZeroOfZero() {
        Map<String, Object> summary = ReviewSummary.of(MAPPER.createArrayNode());
        assertEquals("还没有可评价的题目", summary.get("distribution"));
        assertTrue(String.valueOf(summary.get("conclusion")).startsWith("这份报告没有可评价的题目"), String.valueOf(summary.get("conclusion")));
        assertTrue(!String.valueOf(summary.get("conclusion")).contains("0 题"), String.valueOf(summary.get("conclusion")));
    }
}
