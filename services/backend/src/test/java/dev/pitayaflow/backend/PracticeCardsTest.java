package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PracticeCardsTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final Path FIXTURE=Path.of("../../packages/contracts/practice-review-cases.json");

    private QuestionReviewService service() {
        return new QuestionReviewService(null,null,MAPPER,null,null,null,null,"fixed-dsh","success","review",true,0,300,
                new PolicySnapshots(null,MAPPER,"../../packages/contracts"),new ReviewDraftContract(MAPPER,"../../packages/contracts"));
    }

    @Test void sourceLabelUsesTheQuestionStartTimeAndDoesNotGuessMissingRefs() throws Exception {
        ObjectNode question=MAPPER.createObjectNode();
        question.set("question_refs",MAPPER.valueToTree(List.of(Map.of(
                "segment_id","seg-00002","start_ms",83_456,"end_ms",96_000))));
        question.set("practice_card",MAPPER.valueToTree(Map.of("not_repeat_of","seg-00002")));
        assertEquals("01:23",PracticeCardRules.sourceLabel(question));
        ((ObjectNode)question.path("practice_card")).put("not_repeat_of","seg-missing");
        assertEquals("原题未记录",PracticeCardRules.sourceLabel(question));
    }

    @Test void internalReferencesInModelProseDegradeOnlyOneQuestionButPlainNumbersSurvive() throws Exception {
        JsonNode fixture=MAPPER.readTree(Files.readString(FIXTURE));
        var segments=MAPPER.convertValue(fixture.path("segments"),new TypeReference<List<Map<String,Object>>>(){});
        var input=new QuestionReviewService.Input("task","practice-source",1,"synthetic",1,1,"outline","media",1,1);
        var context=new QuestionReviewService.DraftContext(segments,fixture.path("groups"),
                Set.of("seg-q1","seg-a1","seg-q2","seg-a2"),new QuestionReviewService.Observed("pf-scripted","pf-scripted",1));
        for(String marker:List.of("seg-00002","source_version","1494 - 26000 ms")) {
            for(String field:List.of("advice","reference_answer","revised_answer")) {
                ObjectNode draft=fixture.path("draft").deepCopy();
                ObjectNode first=(ObjectNode)draft.path("questions").get(0);
                ObjectNode target="reference_answer".equals(field)?(ObjectNode)first.path("practice_card"):first;
                target.put(field,"核对 "+marker+" 后再准备");
                JsonNode report=service().validateDraft(input,draft,context);
                assertEquals(1,report.path("degradations").size(),field+" "+marker);
                assertEquals("q-1",report.path("degradations").get(0).path("question_id").asText());
                assertEquals("INTERNAL_REFERENCE_IN_TEXT",report.path("degradations").get(0).path("reasons").get(0).asText());
                assertFalse(report.path("questions").get(0).path("practice_suggestion").path("available").asBoolean());
                assertTrue(report.path("questions").get(1).path("practice_suggestion").path("available").asBoolean());
                String export=QuestionReviewService.exportBody("media","task",report,false,null);
                assertFalse(export.contains(marker),field+" "+marker);
            }
        }
        ObjectNode draft=fixture.path("draft").deepCopy();
        ((ObjectNode)draft.path("questions").get(0)).put("advice","1494 条记录，26000 次调用，均需核对来源");
        JsonNode report=service().validateDraft(input,draft,context);
        assertTrue(report.path("degradations").isEmpty(),"ordinary numeric facts are not internal references");
        assertEquals("1494 条记录，26000 次调用，均需核对来源",report.path("questions").get(0).path("advice").asText());
    }

    @Test void knownFieldLabelsInModelProseDegradeOnlyTheirQuestion() throws Exception {
        JsonNode fixture=MAPPER.readTree(Files.readString(FIXTURE));
        var segments=MAPPER.convertValue(fixture.path("segments"),new TypeReference<List<Map<String,Object>>>(){});
        var input=new QuestionReviewService.Input("task","practice-source",1,"synthetic",1,1,"outline","media",1,1);
        var context=new QuestionReviewService.DraftContext(segments,fixture.path("groups"),
                Set.of("seg-q1","seg-a1","seg-q2","seg-a2"),new QuestionReviewService.Observed("pf-scripted","pf-scripted",1));
        for(String marker:List.of("参考表达（待核查）：请核对","准备建议（非原话）：请核对",
                "文字新版回答（练习稿）：请核对","具体示例需替换为已核实经历")) {
            for(String field:List.of("advice","reference_answer","revised_answer")) {
                ObjectNode draft=fixture.path("draft").deepCopy();
                ObjectNode first=(ObjectNode)draft.path("questions").get(0);
                ObjectNode target="reference_answer".equals(field)?(ObjectNode)first.path("practice_card"):first;
                target.put(field,marker);
                JsonNode report=service().validateDraft(input,draft,context);
                assertEquals(1,report.path("degradations").size(),field+" "+marker);
                assertEquals("q-1",report.path("degradations").get(0).path("question_id").asText());
                assertEquals("FIELD_LABEL_IN_TEXT",report.path("degradations").get(0).path("reasons").get(0).asText());
                assertFalse(report.path("questions").get(0).path("practice_suggestion").path("available").asBoolean());
                assertTrue(report.path("questions").get(1).path("practice_suggestion").path("available").asBoolean());
                assertFalse(QuestionReviewService.exportBody("media","task",report,false,null).contains(marker));
            }
        }
        ObjectNode draft=fixture.path("draft").deepCopy();
        ((ObjectNode)draft.path("questions").get(0)).put("advice","请核对参考表达是否准确，再改写文字新版回答");
        JsonNode report=service().validateDraft(input,draft,context);
        assertTrue(report.path("degradations").isEmpty(),"ordinary prose mentioning labels is not a field-label prefix");
    }

    @Test void sharedDraftsDegradeOnlyTheUnsafePracticeCardAndKeepTheOtherQuestion() throws Exception {
        JsonNode fixture=MAPPER.readTree(Files.readString(FIXTURE));
        JsonNode labels=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/review-degradation-reasons.json"))).path("reasons");
        for(JsonNode item:fixture.path("cases")) {
            ObjectNode draft=fixture.path("draft").deepCopy();
            ObjectNode card=(ObjectNode)draft.path("questions").get(0).path("practice_card");
            card.setAll((ObjectNode)item.path("patch"));
            if(item.has("model_question_text")) {
                ((ObjectNode)draft.path("questions").get(0).path("question_refs").get(0)).put("text",item.path("model_question_text").asText());
            }
            for(JsonNode field:item.path("omit"))card.remove(field.asText());
            var segments=MAPPER.convertValue(fixture.path("segments"),new TypeReference<List<Map<String,Object>>>(){});
            if(item.has("question_text"))segments.getFirst().put("text",item.path("question_text").asText());
            String name=item.path("name").asText();
            var input=new QuestionReviewService.Input("task","practice-source",1,"synthetic",1,1,"outline","media",1,1);
            var context=new QuestionReviewService.DraftContext(segments,fixture.path("groups"),
                    Set.of("seg-q1","seg-a1","seg-q2","seg-a2"),new QuestionReviewService.Observed("pf-scripted","pf-scripted",1));
            if(!item.path("structurally_valid").asBoolean()) {
                assertThrows(IllegalStateException.class,()->service().validateDraft(input,draft,context),name);
                continue;
            }
            JsonNode report=service().validateDraft(input,draft,context);
            assertEquals("too_brief",report.path("questions").get(0).path("status").asText(),name);
            assertEquals("too_brief",report.path("questions").get(1).path("status").asText(),name);
            assertEquals(2,report.path("questions").size(),name);
            JsonNode q1=report.path("questions").get(0),q2=report.path("questions").get(1);
            assertEquals(segments.getFirst().get("text"),q1.path("question_refs").get(0).path("text").asText(),name);
            assertEquals("seg-a1",q1.path("answer_refs").get(0).path("segment_id").asText(),name);
            assertEquals(fixture.path("draft").path("questions").get(1).path("practice_card"),q2.path("practice_card"),name);
            var reasons=new ArrayList<String>();
            for(JsonNode note:report.path("degradations")) {
                assertEquals("q-1",note.path("question_id").asText(),name);
                for(JsonNode reason:note.path("reasons"))reasons.add(reason.asText());
            }
            if(item.path("reason").isNull())assertTrue(reasons.isEmpty(),name+reasons);
            else {
                assertEquals(List.of(item.path("reason").asText()),reasons,name);
                assertNotEquals(card.path("follow_up").asText(),q1.path("practice_card").path("follow_up").asText(),name);
                assertEquals(q1.path("practice_card"),q1.path("practice_suggestion").path("card"),name);
                String text=QuestionReviewService.exportBody("media","task",report,false,null);
                assertTrue(text.contains("练习降级原因："+labels.path(item.path("reason").asText()).asText()),name);
                assertFalse(text.contains(card.path("follow_up").asText()),name);
                if("punctuation_repeat".equals(name))writeEvidence(report,text);
            }
        }
    }

    @Test void allFiveKindsAndOldCardsRenderWithoutInventingMetadata() throws Exception {
        JsonNode fixture=MAPPER.readTree(Files.readString(FIXTURE));
        assertEquals(fixture.path("kinds"),MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/s2-review-protocol.json")))
                .path("review_draft").path("practice_kinds"));
        var input=new QuestionReviewService.Input("task","practice-source",1,"synthetic",1,1,"outline","media",1,1);
        var context=new QuestionReviewService.DraftContext(
                MAPPER.convertValue(fixture.path("segments"),new TypeReference<List<Map<String,Object>>>(){}),
                fixture.path("groups"),Set.of("seg-q1","seg-a1","seg-q2","seg-a2"),
                new QuestionReviewService.Observed("pf-scripted","pf-scripted",1));
        for(var fields=fixture.path("kinds").fields();fields.hasNext();) {
            var kind=fields.next();
            ObjectNode draft=fixture.path("draft").deepCopy();
            ((ObjectNode)draft.path("questions").get(0).path("practice_card")).put("practice_kind",kind.getKey());
            JsonNode report=service().validateDraft(input,draft,context);
            String text=QuestionReviewService.exportBody("media","task",report,false,null);
            assertTrue(text.contains("练习类型："+kind.getValue().asText()),kind.getKey());
            assertTrue(text.contains("原题定位：00:00"),text);
        }
        ObjectNode old=fixture.path("draft").deepCopy();
        for(JsonNode question:old.path("questions")) {
            ((ObjectNode)question.path("practice_card")).remove(List.of("practice_kind","not_repeat_of","practice_targets","follow_up_deeper"));
        }
        String text=QuestionReviewService.exportBody("media","old-task",old,false,null);
        assertTrue(text.contains("练习类型：类型未记录"),text);
        assertTrue(text.contains("原题定位：原题未记录"),text);
        assertFalse(text.contains("针对缺口："),text);
        assertFalse(text.contains("答不出就问自己这条："),text);
    }

    @Test void sharedPracticeLinksDowngradeOnlyTheFirstCard() throws Exception {
        JsonNode fixture=MAPPER.readTree(Files.readString(FIXTURE));
        JsonNode cases=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/s2-review-cases.json"))).path("practice_cases");
        var segments=MAPPER.convertValue(fixture.path("segments"),new TypeReference<List<Map<String,Object>>>(){});
        var input=new QuestionReviewService.Input("task","practice-source",1,"synthetic",1,1,"outline","media",1,1);
        var context=new QuestionReviewService.DraftContext(segments,fixture.path("groups"),
                Set.of("seg-q1","seg-a1","seg-q2","seg-a2"),new QuestionReviewService.Observed("pf-scripted","pf-scripted",1));
        for(JsonNode item:cases) {
            if(!System.getProperty("pf.practice.case","").isBlank()&&
                    !item.path("name").asText().equals(System.getProperty("pf.practice.case"))) {
                continue;
            }
            ObjectNode draft=fixture.path("draft").deepCopy();
            ObjectNode question=(ObjectNode)draft.path("questions").get(0);
            question.set("gaps",item.path("gaps"));
            ((ObjectNode)question.path("practice_card")).setAll((ObjectNode)item.path("patch"));
            JsonNode report=service().validateDraft(input,draft,context);
            JsonNode first=report.path("questions").get(0),second=report.path("questions").get(1);
            String name=item.path("name").asText(),expected=item.path("reason").asText(null);
            assertEquals(fixture.path("draft").path("questions").get(1).path("practice_card"),second.path("practice_card"),name);
            if(expected==null) {
                assertEquals(question.path("practice_card"),first.path("practice_card"),name);
                assertEquals(0,report.path("degradations").size(),name);
                String text=QuestionReviewService.exportBody("media","task",report,false,null);
                assertTrue(text.contains("针对缺口：缺口 1「"),name);
                assertTrue(text.contains("答不出就问自己这条："),name);
            } else {
                assertEquals(1,report.path("degradations").size(),name+" should downgrade one card");
                assertEquals("q-1",report.path("degradations").get(0).path("question_id").asText(),name);
                assertEquals(expected,report.path("degradations").get(0).path("reasons").get(0).asText(),name);
                assertEquals(0,first.path("practice_card").path("practice_targets").size(),name);
            }
            System.out.println("GATE_PRACTICE "+name+" java="+(expected==null?"accepted":expected));
        }
    }

    private static void writeEvidence(JsonNode report,String text) throws Exception {
        String directory=System.getProperty("pf.practice.evidence");
        if(directory==null)return;
        Path path=Path.of(directory);Files.createDirectories(path);
        Files.writeString(path.resolve("validated-report.json"),MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report)+"\n");
        Files.writeString(path.resolve("exported-report.txt"),text);
    }
}
