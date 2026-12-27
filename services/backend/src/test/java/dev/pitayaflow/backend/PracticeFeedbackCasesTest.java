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
import org.junit.jupiter.api.function.Executable;

/**
 * PF-MR2-05 B (D21): the comparison of a saved text practice draft.
 *
 * <p>Two shared files, each read by Java here and by JS elsewhere:
 * {@code s2-review-cases.json#practice_feedback_cases} (the server rules; JS side is
 * {@code check-s2-review.mjs}) and {@code practice-feedback-render-cases.json} (the lines the page and
 * the export show; JS side is {@code apps/web/src/lib/practice-feedback.test.js}).
 */
class PracticeFeedbackCasesTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final QuestionReviewService.Observed OBSERVED=new QuestionReviewService.Observed("pf-scripted","pf-scripted",4);

    private static QuestionReviewService service() {
        return new QuestionReviewService(null,null,MAPPER,null,null,null,null,"fixed-dsh","success","review",true,0,300,
                new PolicySnapshots(null,MAPPER,"../../packages/contracts"),new ReviewDraftContract(MAPPER,"../../packages/contracts"));
    }

    @Test void sharedFeedbackCasesDegradeOnlyTheirQuestion() throws Exception {
        JsonNode fixture=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/s2-review-cases.json")));
        JsonNode block=fixture.path("practice_feedback_cases");
        List<Map<String,Object>> segments=new ArrayList<>();Set<String> served=new LinkedHashSet<>();
        for(JsonNode node:fixture.path("source").path("segments")) {
            Map<String,Object> segment=new LinkedHashMap<>();segment.put("id",node.path("id").asText());
            segment.put("start_ms",node.path("start_ms").asLong());segment.put("end_ms",node.path("end_ms").asLong());
            segment.put("text",node.path("text").asText());segment.put("role",node.path("role").asText());
            segments.add(segment);served.add(node.path("id").asText());
        }
        List<PracticeService.Answer> answers=new ArrayList<>();
        for(JsonNode item:block.path("answers")) {
            answers.add(new PracticeService.Answer(item.path("question_id").asText(),item.path("revision").asLong(),
                    item.path("sha256").asText(),item.path("text").asText()));
        }
        var input=new QuestionReviewService.Input("job","source-a",3,"sha",0,1,"outline","media",1,1,
                new MaterialService.Selection(0,List.of()),answers,QuestionReviewService.RULE,QuestionReviewService.MODEL,QuestionReviewService.TOOL);
        var service=service();
        List<Executable> checks=new ArrayList<>();
        for(JsonNode item:block.path("cases")) {checks.add(()->{
            String name=item.path("name").asText();
            ObjectNode draft=block.path("draft").deepCopy();
            ObjectNode question=(ObjectNode)draft.path("questions").get(item.path("question").asInt(0));
            if(item.has("set_feedback"))question.set("practice_feedback",item.path("set_feedback").deepCopy());
            if(item.has("patch"))((ObjectNode)question.path("practice_feedback")).setAll((ObjectNode)item.path("patch").deepCopy());
            if(item.path("remove_feedback").asBoolean())question.remove("practice_feedback");
            if(item.has("gaps"))question.set("gaps",item.path("gaps").deepCopy());
            if(item.has("card_targets"))((ObjectNode)question.path("practice_card")).set("practice_targets",item.path("card_targets").deepCopy());
            if(item.has("answer_refs"))question.set("answer_refs",item.path("answer_refs").deepCopy());
            if(item.has("covered_points"))question.set("covered_points",item.path("covered_points").deepCopy());
            JsonNode groups=item.has("groups")?item.path("groups"):block.path("groups");
            var context=new QuestionReviewService.DraftContext(segments,groups,served,OBSERVED);
            if(!item.path("publish_valid").asBoolean()) {
                var error=assertThrows(IllegalStateException.class,()->service.validateDraft(input,draft,context),name);
                assertTrue(error.getMessage().contains(item.path("reason").asText()),name+": "+error.getMessage());
                System.out.println("PF_FEEDBACK_CASE "+name+" rejected");
                return;
            }
            JsonNode report=service.validateDraft(input,draft,context);
            assertEquals(8,report.path("report_schema").asInt(),name+".report_schema");
            for(int index=0;index<report.path("questions").size();index++) {
                JsonNode out=report.path("questions").get(index),expected=item.path("expect").get(index);
                assertEquals(expected.path("keep").asBoolean(),out.has("practice_feedback"),name+".keep["+index+"]");
                if(out.has("practice_feedback"))assertEquals(draft.path("questions").get(index).path("practice_feedback"),out.path("practice_feedback"),name+": kept verbatim");
                if(item.has("statuses"))assertEquals(item.path("statuses").get(index).asText(),out.path("status").asText(),name+".status["+index+"]");
                List<String> reasons=new ArrayList<>();
                for(JsonNode note:report.path("degradations")) {
                    if(out.path("id").asText().equals(note.path("question_id").asText()))note.path("reasons").forEach(code->reasons.add(code.asText()));
                }
                List<String> want=new ArrayList<>();expected.path("reasons").forEach(code->want.add(code.asText()));
                assertEquals(want,reasons,name+".reasons["+index+"]");
                // Feedback is a model comparison: it never becomes transcript evidence or changes the answer refs.
                for(JsonNode ref:out.path("spoken_quote"))assertEquals("spoken_quote",ref.path("source_kind").asText(),name);
            }
            System.out.println("PF_FEEDBACK_CASE "+name+" published kept="+report.path("questions").get(0).has("practice_feedback")
                    +"/"+report.path("questions").get(1).has("practice_feedback"));
        });}
        assertAll("practice_feedback_cases",checks);
    }

    /** The page and the export render the same lines from the same report_json. */
    @Test void sharedRenderCasesMatchTheExportLines() throws Exception {
        JsonNode fixture=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/practice-feedback-render-cases.json")));
        List<Executable> checks=new ArrayList<>();
        for(JsonNode item:fixture.path("cases")) {checks.add(()->{
            List<String> want=new ArrayList<>();item.path("lines").forEach(line->want.add(line.asText()));
            assertEquals(want,PracticeCardRules.feedbackLines(item.path("report"),item.path("question_id").asText()),item.path("name").asText());
        });}
        assertAll("practice-feedback-render-cases",checks);
    }

    /** The Java labels are the shared contract's labels, so the export and the page say the same reason. */
    @Test void feedbackReasonLabelsAreTheSharedOnes() throws Exception {
        JsonNode labels=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/review-degradation-reasons.json"))).path("reasons");
        for(var entry:PracticeCardRules.FEEDBACK_REASONS.entrySet()) {
            assertEquals(labels.path(entry.getKey()).asText(),entry.getValue(),entry.getKey());
        }
        for(String code:PracticeCardRules.FEEDBACK_REASONS.keySet()) {
            assertFalse(PracticeCardRules.isPracticeReason(code),code+" degrades the feedback, not the practice card");
        }
    }

    /** One bound draft with feedback prints the three comparison lines exactly once each. */
    @Test void exportPrintsTheThreeLinesExactlyOnce() throws Exception {
        JsonNode fixture=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/practice-feedback-render-cases.json")));
        ObjectNode report=fixture.path("cases").get(0).path("report").deepCopy();
        ObjectNode question=(ObjectNode)report.path("questions").get(0);
        question.set("question_refs",MAPPER.createArrayNode());question.set("answer_refs",MAPPER.createArrayNode());
        question.set("covered_points",MAPPER.createArrayNode());question.put("advice","");question.put("reason","");
        report.set("unassigned_refs",MAPPER.createArrayNode());
        String text=QuestionReviewService.exportBody("media","task",report,false,null);
        for(String prefix:List.of("补上了：","还缺：","没有依据的说法：")) {
            assertEquals(1,text.split(java.util.regex.Pattern.quote(prefix),-1).length-1,prefix+" must appear exactly once");
        }
        assertTrue(text.contains("用户文字练习稿 q-1 修订 2（非录音原话）："),text);
        assertTrue(text.indexOf("用户文字练习稿 q-1")<text.indexOf("补上了："),"feedback follows its draft line");
        // An old report with the same draft says it was not recorded, and never guesses.
        report.put("report_schema",6);
        String legacy=QuestionReviewService.exportBody("media","task",report,false,null);
        assertTrue(legacy.contains("练习稿反馈：未记录（旧版本报告）"),legacy);
        assertFalse(legacy.contains("补上了："),legacy);
    }
}
