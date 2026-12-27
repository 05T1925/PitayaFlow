package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * PF-STATUS-01 A: what the transcript shows, not what the model thinks.
 *
 * <p>The model used to send a status, and five runs of the same fixture produced 9/20 identical
 * answers: the judgement has no stable boundary. This class removes the judgement. Every value is
 * computed from the transcript and the outline only — never from {@code covered_points},
 * {@code gaps} or any other model output — so the same transcript always yields the same status.
 *
 * <p>Priority: {@code no_answer} &gt; {@code uncertain} &gt; {@code declined} &gt; {@code too_brief}
 * &gt; {@code answered}.
 *
 * <p>PF-MR2-06 (主审裁定 2026-11-19): {@code no_answer} means the answer slot holds neither a "me" nor a
 * 待确认 segment. A 待确认 segment anywhere in the group makes it {@code uncertain}, because a segment
 * the user could not attribute is not evidence that nothing was answered.
 */
final class AnswerStatus {
    static final String NO_ANSWER = "no_answer";
    static final String UNCERTAIN = "uncertain";
    static final String DECLINED = "declined";
    static final String TOO_BRIEF = "too_brief";
    static final String ANSWERED = "answered";
    static final List<String> VALUES = List.of(NO_ANSWER, UNCERTAIN, DECLINED, TOO_BRIEF, ANSWERED);

    /**
     * PF-STATUS-01 B: calibrated on negative-interview.json, where the admission answers are
     * 72–113 chars and the answered ones 306–434; the semantic fixture's shortest answer is 192.
     * 150 sits inside that gap, so it separates the observed bands without touching either edge.
     */
    static final int BRIEF_MAX_CHARS = 150;

    /** The 26 self-admissions observed in the calibration set (PF-NEGATIVE-01 E). */
    static final List<String> DECLINED_PHRASES = List.of(
            "没做过", "没深入", "没实战", "没接触过", "没参与", "没处理过", "没看过", "没遇到过",
            "没有做", "没有深入", "没有实战", "没有想", "没想", "没有经验", "没有参与", "没有负责",
            "没有接触", "没有处理", "没有关注", "没有统计", "不是我负责", "记不清", "记不得",
            "不太清楚", "不太会", "不了解");

    private AnswerStatus() {}

    static String label(String status) {
        return switch (status == null ? "" : status) {
            case NO_ANSWER -> "未作答";
            case UNCERTAIN -> "待确认";
            case DECLINED -> "明确表示未接触";
            case TOO_BRIEF -> "回答过短";
            case ANSWERED -> "有作答";
            // Reports published before PF-STATUS-01 keep their historical wording.
            case "reviewed" -> "待人工核对";
            case "await_confirmation" -> "待确认";
            case "insufficient_evidence", "cannot_evaluate" -> "无法评价";
            default -> "待确认";
        };
    }

    /**
     * Derive one question's status.
     *
     * <p>PF-CONSISTENCY-01 B: the outline group is the only authority for where a question starts
     * and which answer belongs to it. The old signature also took the draft's cited references and
     * fell back to them when there was no group; that fallback made the status depend on the model
     * again for outline-less sources, so it is gone. A review without an outline is refused before
     * it reaches this method, and a missing group here is a programming error, not a default.
     *
     * @param group the outline group for this question; null is not a case the product allows
     * @param segments every transcript segment of this revision, keyed by id
     * @throws IllegalStateException when no group is supplied
     */
    static String derive(JsonNode group, Map<String, Map<String, Object>> segments) {
        if (group == null || !group.isObject()) {
            throw new IllegalStateException("OUTLINE_REQUIRED review needs an outline group");
        }
        List<String> answerIds = new ArrayList<>();
        List<String> groupIds = new ArrayList<>();
        group.path("answer_ids").forEach(node -> answerIds.add(node.asText()));
        group.path("question_ids").forEach(node -> groupIds.add(node.asText()));
        groupIds.addAll(answerIds);
        List<Map<String, Object>> answers = new ArrayList<>();
        boolean pendingAnswer = false;
        for (String id : answerIds) {
            Map<String, Object> segment = segments.get(id);
            if (segment != null && "ME".equals(segment.get("role"))) answers.add(segment);
            if (segment != null && "UNKNOWN".equals(segment.get("role"))) pendingAnswer = true;
        }
        if (answers.isEmpty() && !pendingAnswer) return NO_ANSWER;
        for (String id : groupIds) {
            Map<String, Object> segment = segments.get(id);
            if (segment != null && "UNKNOWN".equals(segment.get("role"))) return UNCERTAIN;
        }
        StringBuilder builder = new StringBuilder();
        for (Map<String, Object> segment : answers) builder.append(String.valueOf(segment.get("text")));
        String answerText = builder.toString();
        int chars = answerText.replaceAll("\\s", "").length();
        boolean declined = DECLINED_PHRASES.stream().anyMatch(answerText::contains);
        if (declined && chars < BRIEF_MAX_CHARS) return DECLINED;
        if (chars < BRIEF_MAX_CHARS) return TOO_BRIEF;
        return ANSWERED;
    }
}
