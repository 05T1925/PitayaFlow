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
 * PF-MR2-07: the export marks 待确认 segments exactly as packages/contracts/ref-role-render-cases.json
 * says. apps/web/src/RefRoleRender.test.js mounts the page with the same reports.
 */
class RefRoleCasesTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final Path CASES=Path.of("../../packages/contracts/ref-role-render-cases.json");

    @Test void exportMarksPendingSegmentsLikeTheSharedCases() throws Exception {
        JsonNode fixture=MAPPER.readTree(Files.readString(CASES));
        JsonNode defaults=fixture.path("question_defaults");
        List<org.junit.jupiter.api.function.Executable> checks=new ArrayList<>();
        for(JsonNode item:fixture.path("cases")) {checks.add(()->{
            String name=item.path("name").asText();
            ObjectNode report=item.path("report").deepCopy();
            for(JsonNode question:report.path("questions")) {
                defaults.fieldNames().forEachRemaining(key->{
                    if(!question.has(key))((ObjectNode)question).set(key,defaults.path(key).deepCopy());
                });
            }
            JsonNode expect=item.path("expect");
            List<String> lines=List.of(QuestionReviewService.exportBody("media",name,report,false,null).split("\n",-1));
            // the question block, from its header through the last answer reference
            List<String> block=strings(expect.path("export_lines"));
            int start=lines.indexOf(block.getFirst());
            assertTrue(start>=0,name+": header "+block.getFirst()+" missing");
            assertEquals(block,lines.subList(start,Math.min(lines.size(),start+block.size())),name+": question block");
            // the unassigned block, right after its title
            List<String> unassigned=strings(expect.path("export_unassigned_lines"));
            int title=lines.indexOf("未分配／待确认原文：");
            assertEquals(unassigned,lines.subList(title+1,title+1+unassigned.size()),name+": unassigned block");
            assertFalse(lines.get(title+1+unassigned.size()).startsWith("["),name+": no extra unassigned line");
            // the legacy notice: once above the reference lists, or nowhere
            JsonNode legacy=expect.path("legacy_notice");
            assertEquals(legacy.isNull()?0:1,lines.stream().filter(line->line.equals(legacy.asText("本题含说话人待确认的句段；旧版本报告未逐段标出"))).count(),name+": legacy notice");
            // the advice notice: the line in front of the practice card, or nowhere
            JsonNode advice=expect.path("advice_notice");
            int card=-1;
            for(int index=0;index<lines.size();index++) {
                if(lines.get(index).startsWith("练习目标："))card=index;
            }
            assertTrue(card>0,name+": practice card");
            if(advice.isNull()) {
                assertTrue(lines.stream().noneMatch(line->line.startsWith("本题含说话人待确认的句段：")),name+": no advice notice");
            } else {
                assertEquals(advice.asText(),lines.get(card-1),name+": advice notice in front of the practice card");
                assertEquals(1,lines.stream().filter(line->line.equals(advice.asText())).count(),name+": advice notice once");
            }
            long marked=0;
            for(String key:List.of("question_markers","answer_markers","unassigned_markers")) {
                for(JsonNode marker:expect.path(key)) {
                    if(!marker.isNull())marked++;
                }
            }
            assertEquals(marked,lines.stream().filter(line->line.endsWith("（说话人待确认）")).count(),name+": marked lines");
            System.out.println("PF_REF_ROLE_CASE "+name+" ok marked="+marked);
        });}
        assertAll("ref_role_cases",checks);
    }

    /** The role on a published reference is the transcript's role, for all three reference lists. */
    @Test void publishedReferencesCarryTheTranscriptRole() throws Exception {
        List<Map<String,Object>> segments=new ArrayList<>();
        Object[][] rows={{"q1","INTERVIEWER","合成问题一？"},{"a1","ME","合成回答一。"},{"u1","UNKNOWN","听不清是谁说的补充"},
                {"u0","UNKNOWN","听不清是谁在问"},{"a2","ME","合成回答二。"},{"x1","ME","未归组的我"},{"x2","UNKNOWN","未归组且听不清"}};
        long at=0;
        for(Object[] row:rows) {
            Map<String,Object> segment=new LinkedHashMap<>();segment.put("id",row[0]);segment.put("start_ms",at);segment.put("end_ms",at+900);
            segment.put("text",row[2]);segment.put("role",row[1]);segments.add(segment);at+=1000;
        }
        Set<String> served=new LinkedHashSet<>();for(var segment:segments)served.add((String)segment.get("id"));
        var groups=MAPPER.createArrayNode().add(group("q-1",List.of("q1"),List.of("a1","u1"))).add(group("q-2",List.of("u0"),List.of("a2")));
        var draft=MAPPER.createObjectNode();draft.put("source_id","source-a");draft.put("source_revision",3);draft.put("outline_revision",1);
        var questions=draft.putArray("questions");
        questions.add(question("q-1",List.of("q1"),List.of("a1","u1")));
        questions.add(question("q-2",List.of("u0"),List.of("a2")));
        var unassigned=draft.putArray("unassigned_refs");
        unassigned.addObject().put("segment_id","x1");unassigned.addObject().put("segment_id","x2");
        var service=new QuestionReviewService(null,null,MAPPER,null,null,null,null,"fixed-dsh","success","review",true,0,300,
                new PolicySnapshots(null,MAPPER,"../../packages/contracts"),new ReviewDraftContract(MAPPER,"../../packages/contracts"));
        var input=new QuestionReviewService.Input("job","source-a",3,"sha",0,1,"outline","media",1,1);
        JsonNode report=service.validateDraft(input,draft,new QuestionReviewService.DraftContext(segments,groups,served,
                new QuestionReviewService.Observed("pf-scripted","pf-scripted",2)));
        Map<String,String> roles=new LinkedHashMap<>();
        for(JsonNode question:report.path("questions")) {
            for(String list:List.of("question_refs","answer_refs"))question.path(list).forEach(ref->roles.put(ref.path("segment_id").asText(),ref.path("role").asText("<missing>")));
        }
        report.path("unassigned_refs").forEach(ref->roles.put(ref.path("segment_id").asText(),ref.path("role").asText("<missing>")));
        assertEquals(Map.of("q1","INTERVIEWER","a1","ME","u1","UNKNOWN","u0","UNKNOWN","a2","ME","x1","ME","x2","UNKNOWN"),roles);
        String export=QuestionReviewService.exportBody("media","task",report,false,null);
        for(String text:List.of("听不清是谁说的补充（说话人待确认）","听不清是谁在问（说话人待确认）","未归组且听不清（说话人待确认）")) {
            assertTrue(export.contains(text),text);
        }
        assertFalse(export.contains("合成回答一。（说话人待确认）"));
        System.out.println("PF_REF_ROLE_PUBLISHED roles="+roles);
    }

    private static List<String> strings(JsonNode values) {
        List<String> out=new ArrayList<>();values.forEach(value->out.add(value.asText()));return out;
    }
    private static ObjectNode group(String id,List<String> questions,List<String> answers) {
        ObjectNode group=MAPPER.createObjectNode();group.put("id",id);
        questions.forEach(group.putArray("question_ids")::add);answers.forEach(group.putArray("answer_ids")::add);return group;
    }
    private static ObjectNode question(String id,List<String> questionIds,List<String> answerIds) {
        ObjectNode question=MAPPER.createObjectNode();question.put("id",id);
        var questionRefs=question.putArray("question_refs");questionIds.forEach(ref->questionRefs.addObject().put("segment_id",ref));
        var answerRefs=question.putArray("answer_refs");answerIds.forEach(ref->answerRefs.addObject().put("segment_id",ref));
        question.putArray("covered_points");question.putArray("gaps").add("合成缺口");
        question.put("advice","合成建议");question.put("reason","合成原因");question.putArray("material_background");
        ObjectNode card=question.putObject("practice_card");
        card.put("goal","表达清楚");card.put("evidence_gap","缺量化");card.put("next_step","练一遍");card.putArray("to_verify").add("事实");
        card.put("follow_up","怎么验证");card.put("reference_answer","参考表达");card.put("practice_kind","evidence");
        card.put("not_repeat_of",questionIds.getFirst());card.putArray("practice_targets").add(0);
        card.put("follow_up_deeper","若第一条追问无法回答，先核查哪项证据？");
        question.put("revised_answer","");
        return question;
    }
}
