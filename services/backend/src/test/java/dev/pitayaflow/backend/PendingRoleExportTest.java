package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * PF-MR2-06: a boundary the user saved with 待确认 segments publishes as 待确认 and the export says why.
 *
 * <p>Group 1 has "me" plus a 待确认 answer, group 2's answer slot holds only a 待确认 segment, group 3
 * has no answer at all. Before this batch the outline could not hold groups 1–2, and group 2 would
 * have derived no_answer.
 */
class PendingRoleExportTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();

    @Test void pendingRoleGroupsPublishAsUncertainWithTheServerReason() throws Exception {
        List<Map<String,Object>> segments=new ArrayList<>();
        Object[][] rows={{"q1","INTERVIEWER","合成问题一？"},{"a1","ME","合成回答一，说了一个具体做法。"},{"u1","UNKNOWN","听不清是谁说的补充"},
                {"q2","INTERVIEWER","合成问题二？"},{"u2","UNKNOWN","听不清是谁说的回答"},{"q3","INTERVIEWER","合成问题三？"}};
        long at=0;
        for(Object[] row:rows) {
            Map<String,Object> segment=new LinkedHashMap<>();segment.put("id",row[0]);segment.put("start_ms",at);segment.put("end_ms",at+900);
            segment.put("text",row[2]);segment.put("role",row[1]);segments.add(segment);at+=1000;
        }
        Set<String> served=new LinkedHashSet<>();for(var segment:segments)served.add((String)segment.get("id"));
        var groups=MAPPER.createArrayNode()
                .add(group("q-1",List.of("q1"),List.of("a1","u1")))
                .add(group("q-2",List.of("q2"),List.of("u2")))
                .add(group("q-3",List.of("q3"),List.of()));
        var draft=MAPPER.createObjectNode();draft.put("source_id","source-a");draft.put("source_revision",3);draft.put("outline_revision",1);
        var questions=draft.putArray("questions");
        questions.add(question("q-1",List.of("q1"),List.of("a1","u1"),List.of("原回答提及：合成回答一")));
        questions.add(question("q-2",List.of("q2"),List.of("u2"),List.of("原回答提及：听不清是谁说的回答")));
        questions.add(question("q-3",List.of("q3"),List.of(),List.of()));
        draft.putArray("unassigned_refs");
        var service=new QuestionReviewService(null,null,MAPPER,null,null,null,null,"fixed-dsh","success","review",true,0,300,
                new PolicySnapshots(null,MAPPER,"../../packages/contracts"),new ReviewDraftContract(MAPPER,"../../packages/contracts"));
        var input=new QuestionReviewService.Input("job","source-a",3,"sha",0,1,"outline","media",1,1);
        JsonNode report=service.validateDraft(input,draft,new QuestionReviewService.DraftContext(segments,groups,served,
                new QuestionReviewService.Observed("pf-scripted","pf-scripted",2)));
        List<String> statuses=new ArrayList<>();report.path("questions").forEach(q->statuses.add(q.path("status").asText()));
        assertEquals(List.of("uncertain","uncertain","no_answer"),statuses);
        assertEquals(0,report.path("refs_dropped").asInt(),"待确认 answers are accepted positions, not role mismatches");
        assertEquals(8,report.path("report_schema").asInt());
        for(int index=0;index<2;index++) {
            assertTrue(report.path("questions").get(index).path("covered_points").isEmpty(),"coverage is withdrawn for q-"+(index+1));
        }
        Map<String,List<String>> reasons=new LinkedHashMap<>();
        for(JsonNode note:report.path("degradations")) {
            List<String> codes=new ArrayList<>();note.path("reasons").forEach(code->codes.add(code.asText()));
            reasons.put(note.path("question_id").asText(),codes);
        }
        assertEquals(List.of("unknown_role_in_group","uncertain_coverage_dropped"),reasons.get("q-1"));
        assertEquals(List.of("unknown_role_in_group","uncertain_coverage_dropped"),reasons.get("q-2"));
        assertFalse(reasons.getOrDefault("q-3",List.of()).contains("unknown_role_in_group"));
        for(List<String> codes:reasons.values())assertFalse(codes.contains("unknown_role_in_question"),"the retired code is never written");
        JsonNode summary=MAPPER.valueToTree(ReviewSummary.of(report.path("questions")));
        assertEquals(List.of(0,1),MAPPER.convertValue(summary.path("verification"),List.class),"both 待确认 groups count as 需核查");

        String label=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/review-degradation-reasons.json")))
                .path("reasons").path("unknown_role_in_group").asText();
        assertEquals(label,QuestionReviewService.PENDING_ROLE_REASON,"export and page use the contracted label");
        String text=QuestionReviewService.exportBody("media","task",report,false,null);
        assertTrue(text.contains("题 1 [待确认]"),text);
        assertTrue(text.contains("题 2 [待确认]"),"answer slot holding only 待确认 is not 未作答");
        assertTrue(text.contains("题 3 [未作答]"),text);
        assertEquals(2,text.split("待确认／无法评价原因："+label,-1).length-1,"both 待确认 questions lead with the server reason");
        assertTrue(text.contains("先核对 2 题"),"the summary counts them for verification");
        System.out.println("PF_PENDING_ROLE_EXPORT statuses="+statuses+" reasons="+reasons);
    }

    private static ObjectNode question(String id,List<String> questionIds,List<String> answerIds,List<String> points) {
        var question=MAPPER.createObjectNode();question.put("id",id);
        var qrefs=question.putArray("question_refs");for(String value:questionIds)qrefs.add(MAPPER.createObjectNode().put("segment_id",value));
        var arefs=question.putArray("answer_refs");for(String value:answerIds)arefs.add(MAPPER.createObjectNode().put("segment_id",value));
        question.set("covered_points",MAPPER.valueToTree(points));question.putArray("gaps");
        question.put("advice","先回听这一段确认是谁说的。");question.put("reason","合成：说话人待确认");return question;
    }

    private static ObjectNode group(String id,List<String> questionIds,List<String> answerIds) {
        var group=MAPPER.createObjectNode();group.put("id",id);
        group.set("question_ids",MAPPER.valueToTree(questionIds));group.set("answer_ids",MAPPER.valueToTree(answerIds));
        return group;
    }
}
