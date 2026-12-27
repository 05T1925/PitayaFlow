package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * PF-STATUS-01 A/B: the five statuses are computed from the transcript and outline only.
 *
 * <p>The inputs of {@link AnswerStatus#derive} are the outline group and the transcript segments.
 * There is no parameter for covered points or gaps, so a model output cannot move the status; the
 * repeat test pins that down for the same reason a compiler test pins a pure function.
 */
class AnswerStatusTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();

    private static Map<String,Map<String,Object>> transcript(Object[]... rows) {
        Map<String,Map<String,Object>> segments=new LinkedHashMap<>();
        for(Object[] row:rows) {
            Map<String,Object> segment=new LinkedHashMap<>();
            segment.put("id",row[0]);segment.put("role",row[1]);segment.put("text",row[2]);
            segments.put((String)row[0],segment);
        }
        return segments;
    }

    private static JsonNode group(List<String> questionIds,List<String> answerIds) {
        var node=MAPPER.createObjectNode();
        var q=MAPPER.createArrayNode();questionIds.forEach(q::add);
        var a=MAPPER.createArrayNode();answerIds.forEach(a::add);
        node.set("question_ids",q);node.set("answer_ids",a);return node;
    }

    private static String longAnswer() {
        return "我负责交易链路的稳定性。去年支付失败率是千分之三，我先把失败码按渠道和错误类型分桶，发现 62% 是下游超时、21% 是重复扣款；"
                + "然后把整单重试改成按步骤补偿，每个步骤记幂等键；最后每天跑对账任务核对差异。三个月后失败率降到万分之四，客诉下降了六成。"
                + "这套方案后来被另外两个业务线复用，我也把排查步骤写成 runbook，值班同学照着就能定位。";
    }

    @Test void emptyAnswerGroupIsNoAnswer() {
        var segments=transcript(new Object[]{"q1","INTERVIEWER","你做过什么？"});
        assertEquals("no_answer",AnswerStatus.derive(group(List.of("q1"),List.of()),segments));
        // a cited id that is not an ME segment is not an answer either. PF-MR2-06 (主审裁定): this used to
        // be an UNKNOWN segment; 待确认 in the answer slot is now uncertain (pendingRoleSegmentsFollowTheRuling),
        // so the non-answer here is an interviewer segment, which the outline can never hold as an answer.
        var withInterviewer=transcript(new Object[]{"q1","INTERVIEWER","你做过什么？"},new Object[]{"i2","INTERVIEWER","嗯……"});
        assertEquals("no_answer",AnswerStatus.derive(group(List.of("q1"),List.of("i2")),withInterviewer));
    }

    /**
     * PF-MR2-06 A-3 (主审裁定): a 待确认 segment in the answer slot is an answer we cannot attribute,
     * not a missing answer. Before this batch the group below was no_answer.
     */
    @Test void pendingRoleSegmentsFollowTheRuling() {
        var segments=transcript(new Object[]{"q1","INTERVIEWER","你做过什么？"},new Object[]{"u1","UNKNOWN","嗯……我负责过一部分"},
                new Object[]{"a1","ME",longAnswer()},new Object[]{"u2","UNKNOWN","这个问题是……"});
        assertEquals("uncertain",AnswerStatus.derive(group(List.of("q1"),List.of("u1")),segments),"answer slot holds only 待确认");
        assertEquals("uncertain",AnswerStatus.derive(group(List.of("q1"),List.of("a1","u1")),segments),"我＋待确认");
        assertEquals("uncertain",AnswerStatus.derive(group(List.of("u2"),List.of("a1")),segments),"question slot 待确认＋我回答");
        assertEquals("no_answer",AnswerStatus.derive(group(List.of("q1"),List.of()),segments),"empty answer slot");
        assertEquals("no_answer",AnswerStatus.derive(group(List.of("u2"),List.of()),segments),"待确认 question, empty answer slot");
    }

    @Test void unknownRoleBeatsEveryLengthRule() {
        var segments=transcript(new Object[]{"q1","INTERVIEWER","你做过什么？"},
                new Object[]{"a1","ME",longAnswer()},new Object[]{"u1","UNKNOWN","这个我也说不好"});
        assertEquals("uncertain",AnswerStatus.derive(group(List.of("q1","u1"),List.of("a1")),segments));
    }

    @Test void selfAdmissionIsDeclinedOnlyWhenTheAnswerIsAlsoBrief() {
        var brief=transcript(new Object[]{"q1","INTERVIEWER","你做过什么？"},new Object[]{"a1","ME","这个我没做过，都是平台组在维护。"});
        assertEquals("declined",AnswerStatus.derive(group(List.of("q1"),List.of("a1")),brief));
        // the same admission inside a long answer is a partial answer, not a refusal
        var longAnswer=transcript(new Object[]{"q1","INTERVIEWER","你做过什么？"},
                new Object[]{"a1","ME","消息队列我没做过，但我在上一家公司做过类似的分发系统。".repeat(6)});
        assertEquals("answered",AnswerStatus.derive(group(List.of("q1"),List.of("a1")),longAnswer));
    }

    @Test void shortAnswerWithoutAdmissionIsTooBrief() {
        var segments=transcript(new Object[]{"q1","INTERVIEWER","你做过什么？"},new Object[]{"a1","ME","就是正常做需求。"});
        assertEquals("too_brief",AnswerStatus.derive(group(List.of("q1"),List.of("a1")),segments));
    }

    @Test void substantiveAnswerIsAnswered() {
        var segments=transcript(new Object[]{"q1","INTERVIEWER","你做过什么？"},new Object[]{"a1","ME",longAnswer()});
        assertEquals("answered",AnswerStatus.derive(group(List.of("q1"),List.of("a1")),segments));
    }

    @Test void whitespaceDoesNotCountTowardsTheBriefThreshold() {
        var padded=transcript(new Object[]{"q1","INTERVIEWER","你做过什么？"},new Object[]{"a1","ME","  "+"短".repeat(149)+"\n\n"});
        assertEquals("too_brief",AnswerStatus.derive(group(List.of("q1"),List.of("a1")),padded));
        var enough=transcript(new Object[]{"q1","INTERVIEWER","你做过什么？"},new Object[]{"a1","ME","短".repeat(150)});
        assertEquals("answered",AnswerStatus.derive(group(List.of("q1"),List.of("a1")),enough));
    }

    @Test void theSameTranscriptAlwaysYieldsTheSameStatus() {
        var segments=transcript(new Object[]{"q1","INTERVIEWER","你做过什么？"},new Object[]{"a1","ME","这个我没接触过。"});
        var group=group(List.of("q1"),List.of("a1"));
        String first=AnswerStatus.derive(group,segments);
        for(int repeat=0;repeat<4;repeat++) assertEquals(first,AnswerStatus.derive(group,segments),"repeat "+repeat);
        assertEquals("declined",first);
    }

    /**
     * PF-CONSISTENCY-01 B: without an outline there is nothing to derive from. The old version fell
     * back to the references the model happened to cite, which put the status back in the model's
     * hands; the product now refuses such a review instead, and this asserts the refusal instead of
     * a value nobody can reproduce.
     */
    @Test void withoutAnOutlineNothingIsDerived() {
        var segments=transcript(new Object[]{"q1","INTERVIEWER","你做过什么？"},new Object[]{"a1","ME",longAnswer()});
        var error=assertThrows(IllegalStateException.class,()->AnswerStatus.derive(null,segments));
        assertTrue(error.getMessage().contains("OUTLINE_REQUIRED"),error.getMessage());
        assertEquals("OUTLINE_REQUIRED",QuestionReviewService.reviewFailureCode(error.getMessage()));
    }

    @Test void labelsAreTheFiveChineseNames() {
        assertEquals("未作答",AnswerStatus.label("no_answer"));
        assertEquals("待确认",AnswerStatus.label("uncertain"));
        assertEquals("明确表示未接触",AnswerStatus.label("declined"));
        assertEquals("回答过短",AnswerStatus.label("too_brief"));
        assertEquals("有作答",AnswerStatus.label("answered"));
    }

    @Test void everyDeclaredStatusIsReachable() {
        var segments=transcript(new Object[]{"q1","INTERVIEWER","问一"},new Object[]{"a1","ME","这个我没做过。"},
                new Object[]{"q2","INTERVIEWER","问二"},new Object[]{"a2","ME","就是正常做需求。"},
                new Object[]{"q3","INTERVIEWER","问三"},new Object[]{"a3","ME",longAnswer()},
                new Object[]{"q4","INTERVIEWER","问四"},new Object[]{"a4","ME",longAnswer()},new Object[]{"u4","UNKNOWN","嗯"});
        var seen=new java.util.TreeSet<String>();
        seen.add(AnswerStatus.derive(group(List.of("q1"),List.of("a1")),segments));
        seen.add(AnswerStatus.derive(group(List.of("q2"),List.of("a2")),segments));
        seen.add(AnswerStatus.derive(group(List.of("q3"),List.of("a3")),segments));
        seen.add(AnswerStatus.derive(group(List.of("q4","u4"),List.of("a4")),segments));
        seen.add(AnswerStatus.derive(group(List.of("q5"),List.of()),segments));
        assertEquals(new java.util.TreeSet<>(AnswerStatus.VALUES),seen);
    }
}
