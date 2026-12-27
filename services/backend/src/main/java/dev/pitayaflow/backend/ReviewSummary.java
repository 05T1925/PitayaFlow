package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PF-REPORT-01 B: the summary the report opens with, as text.
 *
 * <p>The four counters that used to be printed here counted different things and contradicted each
 * other on one screen ("已覆盖 5 / 有作答 0" while every card showed a covered point and a quote). A
 * distribution of the five states cannot contradict itself: the numbers are the questions. Covered
 * and gapped questions are counted on their own line, because they answer a different question.
 *
 * <p>The read endpoint attaches this one calculation to every report, including old stored reports.
 * All indices in the summary are zero-based positions in {@code questions}; the page adds one only
 * when displaying a question number. The shared cases are hand-written expectations.
 */
final class ReviewSummary {
    /** Same order as {@code AnswerStatus.VALUES}, which is the order the page prints. */
    static final List<String> STATUS_ORDER = List.of("no_answer", "uncertain", "declined", "too_brief", "answered");
    static final Map<String, String> STATUS_SHORT = Map.of(
            "no_answer", "未作答", "uncertain", "待确认", "declined", "未接触", "too_brief", "过短", "answered", "有作答");
    private static final int TOP_TARGETS = 3;

    private ReviewSummary() {}

    /** @param questions the report's {@code questions} array */
    static Map<String, Object> of(JsonNode questions) {
        List<JsonNode> items = new ArrayList<>();
        if (questions != null && questions.isArray()) questions.forEach(items::add);
        Map<String, Integer> counts = counts(items);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", items.size());
        summary.put("counts", counts);
        summary.put("distribution", distribution(items, counts));
        summary.put("coverage", coverage(items));
        summary.put("practice_coverage", practiceCoverage(items));
        summary.put("revised_answer_coverage", revisedAnswerCoverage(items));
        Groups groups = classify(items);
        summary.put("conclusion", conclusion(items, counts, groups));
        summary.put("verification", groups.verification());
        summary.put("preparation", groups.preparation());
        summary.put("preparation_top", groups.preparation().stream().limit(TOP_TARGETS).toList());
        return summary;
    }

    /** The three lines the exported file carries, in the order the page reads them. */
    static String block(JsonNode summary) {
        JsonNode coverage = summary.path("coverage");
        return summary.path("distribution").asText() + "\n" + summary.path("conclusion").asText() + "\n"
                + "已覆盖 " + coverage.path("covered").asInt() + " 题 · 存在缺口 " + coverage.path("gapped").asInt() + " 题\n"
                + summary.path("practice_coverage").path("text").asText("历史报告未记录练习建议覆盖率") + "\n"
                + summary.path("revised_answer_coverage").path("text").asText("历史报告未记录文字新版回答覆盖率");
    }

    private static Map<String, Integer> counts(List<JsonNode> items) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        STATUS_ORDER.forEach(status -> counts.put(status, 0));
        for (JsonNode item : items) {
            String status = item.path("status").asText("");
            counts.merge(counts.containsKey(status) ? status : "uncertain", 1, Integer::sum);
        }
        return counts;
    }

    private static String distribution(List<JsonNode> items, Map<String, Integer> counts) {
        if (items.isEmpty()) return "还没有可评价的题目";
        List<String> parts = new ArrayList<>();
        for (String status : STATUS_ORDER) {
            if (counts.get(status) > 0) parts.add(STATUS_SHORT.get(status) + " " + counts.get(status));
        }
        return items.size() + " 题：" + String.join(" · ", parts);
    }

    private static Map<String, Object> coverage(List<JsonNode> items) {
        int covered = 0, gapped = 0;
        for (JsonNode item : items) {
            if (item.path("covered_points").size() > 0) covered++;
            if (item.path("gaps").size() > 0) gapped++;
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("covered", covered);
        value.put("gapped", gapped);
        return value;
    }

    private static Map<String, Object> practiceCoverage(List<JsonNode> items) {
        int available=0;
        for(JsonNode item:items) {if(hasPracticeSuggestion(item))available++;}
        String text=available==0?"有练习建议 0／"+items.size()+" 题；本次生成未包含练习建议":
                "有练习建议 "+available+"／"+items.size()+" 题";
        Map<String,Object> value=new LinkedHashMap<>();
        value.put("available",available);value.put("total",items.size());value.put("text",text);
        return value;
    }

    private static Map<String, Object> revisedAnswerCoverage(List<JsonNode> items) {
        int withText=0;
        for(JsonNode item:items) {
            if(!item.path("revised_answer").asText("").isBlank())withText++;
        }
        String text=items.isEmpty()?"本次生成未包含文字新版回答":
                "文字新版回答 "+withText+"/"+items.size()+" 题";
        Map<String,Object> value=new LinkedHashMap<>();
        value.put("with_text",withText);value.put("total",items.size());value.put("text",text);
        return value;
    }

    private static boolean hasPracticeSuggestion(JsonNode question) {
        JsonNode available=question.path("practice_suggestion").path("available");
        if(available.isBoolean())return available.asBoolean();
        JsonNode card=question.path("practice_card");
        return card.path("practice_kind").isTextual()&&card.path("not_repeat_of").isTextual();
    }

    private static String conclusion(List<JsonNode> items, Map<String, Integer> counts, Groups groups) {
        int total = items.size();
        if (total == 0) return "这份报告没有可评价的题目；先确认题目边界是否覆盖了录音，再重新生成。";
        if (groups.preparation().isEmpty()) return "全部题目需先核对原文、角色与题目边界；暂无可推荐的文字准备题。";
        List<String> parts = new ArrayList<>();
        for (String status : STATUS_ORDER) {
            if (counts.get(status) > 0) parts.add(counts.get(status) + " 题" + STATUS_SHORT.get(status));
        }
        String lead = total + " 题里 " + String.join("、", parts) + "；";
        if (counts.get("answered") == total) lead = "全部题目都有作答，不代表全部答对；可按缺口与准备建议写文字准备稿；";
        if (counts.get("no_answer") == total) lead = "全部题目在录音里都没有作答；先核对题目边界与发言角色，确认确无作答后可写文字准备稿；";
        String check = groups.verification().isEmpty() ? "" : "先核对 " + groups.verification().size() + " 题的原文、角色与题目边界；";
        List<Integer> preparation = groups.preparation();
        List<String> targets = new ArrayList<>();
        for (int index : preparation.subList(0, Math.min(TOP_TARGETS, preparation.size()))) targets.add("Q" + (index + 1));
        String more = preparation.size() > TOP_TARGETS ? "（共 " + preparation.size() + " 题可准备）" : "";
        String declined = counts.get("declined") > 0 ? "未接触题请如实说明经历并准备相关知识，不编造经历。" : "";
        return lead + check + "文字准备优先 " + String.join("、", targets) + more + "。" + declined;
    }

    private record Groups(List<Integer> verification, List<Integer> preparation) {}

    /** Display compatibility only; no stored status changes. Gap counts are not quality scores. */
    private static Groups classify(List<JsonNode> items) {
        List<Integer> verification = new ArrayList<>(), preparation = new ArrayList<>();
        for (int index = 0; index < items.size(); index++) {
            String status = items.get(index).path("status").asText("");
            if (!STATUS_ORDER.contains(status) || "uncertain".equals(status)) verification.add(index);
            else preparation.add(index);
        }
        preparation.sort((left, right) -> {
            JsonNode a = items.get(left), b = items.get(right);
            int byAnswered = Boolean.compare("answered".equals(a.path("status").asText()), "answered".equals(b.path("status").asText()));
            if (byAnswered != 0) return byAnswered;
            int byGaps = Integer.compare(b.path("gaps").size(), a.path("gaps").size());
            if (byGaps != 0) return byGaps;
            int byCovered = Integer.compare(a.path("covered_points").size(), b.path("covered_points").size());
            if (byCovered != 0) return byCovered;
            return Integer.compare(left, right);
        });
        return new Groups(verification, preparation);
    }
}
