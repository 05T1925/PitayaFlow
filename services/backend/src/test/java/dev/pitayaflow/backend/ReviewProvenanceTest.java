package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * PF-PROVENANCE-01: the report must say who ran the model and which rule derived the status.
 *
 * <p>Before this batch three places wrote "synthetic" unconditionally, so a live DeepSeek run was
 * filed as a scripted one and no report could name the rule that produced its statuses. The tests
 * below pin the two modes against each other and pin the export text to the same {@code report_json}
 * the page reads.
 */
class ReviewProvenanceTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();

    private static QuestionReviewService service(String mode) {
        return new QuestionReviewService(null,null,MAPPER,null,null,null,null,"fixed-dsh","success",mode,true,0,300,
                new PolicySnapshots(null,MAPPER,"../../packages/contracts"),
                new ReviewDraftContract(MAPPER,"../../packages/contracts"));
    }

    /** The dead branch this batch had to make reachable: a stored triple that differs from the constants. */
    @Test void aStoredProtocolThatDiffersFromTheConstantsIsVisible() {
        assertTrue(QuestionReviewService.protocolChanged(input("question-review-2","pf-scripted-s2-2","read-review-transcript-3")),
                "an old RULE must be visible");
        assertTrue(QuestionReviewService.protocolChanged(input(QuestionReviewService.RULE,"pf-scripted-s2-2","read-review-transcript-2")),
                "an old TOOL must be visible");
        assertTrue(QuestionReviewService.protocolChanged(input(QuestionReviewService.RULE,"other-model",QuestionReviewService.TOOL)),
                "an old MODEL must be visible");
        assertFalse(QuestionReviewService.protocolChanged(input(QuestionReviewService.RULE,QuestionReviewService.MODEL,QuestionReviewService.TOOL)),
                "the current triple is not a change");
    }

    /**
     * PF-PROVENANCE-01 C: staleness answers "do the inputs still match", so a protocol change alone
     * must not mark a published report as expired. The signature deliberately cannot see versions.
     */
    @Test void stalenessCannotSeeTheProtocol() {
        assertFalse(QuestionReviewService.stale(3,1,3,1,false),"same inputs, same revisions");
        assertTrue(QuestionReviewService.stale(2,1,3,1,false),"the transcript moved on");
        assertTrue(QuestionReviewService.stale(3,1,3,2,false),"the outline moved on");
        assertTrue(QuestionReviewService.stale(3,1,3,1,true),"materials or practice moved on");
    }

    /**
     * PF-PROVENANCE-01 A: the expected side effect of the bump. A job accepted under
     * question-review-2 and not yet published is refused by name instead of publishing a draft
     * written against the old contract. This is the gate working, not a regression.
     */
    @Test void aJobAcceptedUnderTheOldRuleIsRefusedAtPublish() {
        var old=input("question-review-2","pf-scripted-s2-2","read-review-transcript-2");
        var error=assertThrows(ApiError.class,()->QuestionReviewService.requireCurrentProtocol(old));
        assertEquals(409,error.getStatusCode().value());
        assertTrue(String.valueOf(error.getReason()).contains("REVIEW_PROTOCOL_STALE"));
        assertDoesNotThrow(()->QuestionReviewService.requireCurrentProtocol(input(QuestionReviewService.RULE,QuestionReviewService.MODEL,QuestionReviewService.TOOL)));
        System.out.println("PF_PROTOCOL_STALE code="+error.getReason()+" accepted_rule=question-review-2 current="+QuestionReviewService.RULE);
    }

    /** PF-PROVENANCE-01 C: the old-protocol label carries the recorded triple and says it is not current. */
    @Test void generatedByRecordsTheOldTriple() {
        var old=input("question-review-2","pf-scripted-s2-2","read-review-transcript-2");
        Map<String,Object> label=QuestionReviewService.generatedBy(old);
        assertEquals("question-review-2",label.get("rule_version"));
        assertEquals(false,label.get("current"));
        Map<String,Object> current=QuestionReviewService.generatedBy(input(QuestionReviewService.RULE,QuestionReviewService.MODEL,QuestionReviewService.TOOL));
        assertEquals(true,current.get("current"));
    }

    @Test void syntheticFlagComesFromTheModeInOnePlace() {
        assertTrue(service("review").syntheticModel());
        assertFalse(service("review-live").syntheticModel());
    }

    @Test void scriptedAndLiveReportsNameTheirOwnProvider() throws Exception {
        JsonNode scripted=publishedBy(service("review"),new QuestionReviewService.Observed("pf-scripted","pf-scripted",4));
        assertEquals(8,scripted.path("report_schema").asInt());
        assertEquals("server_rule",scripted.path("status_source").asText());
        assertTrue(scripted.path("synthetic_model").asBoolean());
        assertEquals("pf-scripted",scripted.path("provenance").path("model").path("provider_configured").asText());
        assertEquals("pf-scripted",scripted.path("provenance").path("model").path("model_configured").asText());
        assertEquals(4,scripted.path("model_calls").asInt());

        JsonNode live=publishedBy(service("review-live"),new QuestionReviewService.Observed("deepseek-official","deepseek-chat",7));
        assertFalse(live.path("synthetic_model").asBoolean());
        assertEquals("deepseek-official",live.path("provenance").path("model").path("provider_configured").asText());
        assertEquals("deepseek-chat",live.path("provenance").path("model").path("model_configured").asText());
        assertEquals("unrecorded",live.path("provenance").path("model").path("response_model").asText());
        assertEquals(7,live.path("model_calls").asInt());
        assertNotEquals(scripted.path("synthetic_model").asBoolean(),live.path("synthetic_model").asBoolean());
        for (JsonNode report : List.of(scripted,live)) {
            System.out.println("PF_PROVENANCE schema="+report.path("report_schema").asInt()
                    +" synthetic="+report.path("synthetic_model").asBoolean()
                    +" provider="+report.path("provider_observed").asText()
                    +" model="+report.path("model_observed").asText()
                    +" status_source="+report.path("status_source").asText()
                    +" export_first="+QuestionReviewService.provenanceLine(report));
        }
    }

    /**
     * PF-MR2-04 A: usage is the provider's own counters. A frame without them must leave the key
     * out (never 0), and the export must say "未记录" for both that report and every older one.
     */
    @Test void usageIsRecordedOnlyWhenTheFrameCarriedIt() throws Exception {
        JsonNode counted=publishedBy(service("review-live"),new QuestionReviewService.Observed("deepseek-official","deepseek-flash",1,
                "unrecorded",MAPPER.readTree("{\"input\":1200,\"output\":3400,\"total\":4600}")));
        JsonNode usage=counted.path("provenance").path("model").path("usage");
        assertEquals(1200,usage.path("input").asInt());
        assertEquals(3400,usage.path("output").asInt());
        assertEquals(4600,usage.path("total").asInt());
        assertTrue(QuestionReviewService.provenanceLine(counted).contains("／用量 输入 1200 · 输出 3400"));

        JsonNode missing=publishedBy(service("review-live"),new QuestionReviewService.Observed("deepseek-official","deepseek-flash",1));
        assertFalse(missing.path("provenance").path("model").has("usage"),"a frame without counters must not invent zeros");
        assertTrue(QuestionReviewService.provenanceLine(missing).contains("／用量 未记录"));

        var partial=MAPPER.createObjectNode();
        partial.put("input",1);
        JsonNode half=publishedBy(service("review-live"),new QuestionReviewService.Observed("deepseek-official","deepseek-flash",1,
                "unrecorded",partial));
        assertFalse(half.path("provenance").path("model").has("usage"),"an incomplete triple is not a measurement");
        assertTrue(QuestionReviewService.provenanceLine(half).contains("／用量 未记录"));
    }

    /**
     * PF-MR2-04 A-2: `HUMAN` says the revision arrived through the user API, not that a person read
     * every line. The export must say "经用户提交" and must never claim "人工修订".
     */
    @Test void humanOriginNeverExportsAsManualRevision() throws Exception {
        var metadata=MAPPER.createObjectNode();
        metadata.put("origin","HUMAN");metadata.put("provider","deepgram");metadata.put("model","nova-3");
        var report=MAPPER.createObjectNode();
        ReviewProvenance.attach(MAPPER,report,new QuestionReviewService.Input("job","source-a",3,"sha",0,1,"outline","media",1,1),
                new QuestionReviewService.Observed("deepseek-official","deepseek-flash",1),metadata);
        JsonNode transcript=report.path("provenance").path("transcript");
        assertEquals("HUMAN",transcript.path("origin").asText());
        assertTrue(transcript.path("human_revised").asBoolean(),"the contract field keeps its shape");
        assertTrue(transcript.path("origin_note").asText().contains("不表示有人逐条核过"),transcript.path("origin_note").asText());
        String line=QuestionReviewService.provenanceLine(report);
        assertTrue(line.contains("转写来源：用户提交的修订"),line);
        assertTrue(line.contains("经用户提交：是"),line);
        assertFalse(line.contains("人工修订"),"HUMAN must not be exported as a manual revision: "+line);
    }

    /** The export's first line and the page header read the same report fields; neither invents one. */
    @Test void exportedProvenanceLineFollowsTheReport() throws Exception {
        JsonNode scripted=publishedBy(service("review"),new QuestionReviewService.Observed("pf-scripted","pf-scripted",4));
        String first=QuestionReviewService.provenanceLine(scripted);
        assertTrue(first.contains("模型配置：脚本模型"),first);
        assertTrue(first.contains("provider pf-scripted"),first);
        assertTrue(first.contains("请求准入 4 次"),first);
        assertTrue(first.contains("／用量 未记录"),first);

        JsonNode live=publishedBy(service("review-live"),new QuestionReviewService.Observed("deepseek-official","deepseek-chat",7));
        String liveFirst=QuestionReviewService.provenanceLine(live);
        assertTrue(liveFirst.contains("模型配置：live 模型"),liveFirst);
        assertTrue(liveFirst.contains("provider deepseek-official"),liveFirst);
        assertTrue(liveFirst.contains("model deepseek-chat"),liveFirst);
        assertTrue(liveFirst.contains("响应模型：未记录（当前运行内核未暴露响应侧型号）"),liveFirst);
        assertFalse(liveFirst.contains("合成脚本模型：是"),"a live run must never be exported as synthetic");
    }

    @Test void oldReportsSayTheSourceWasNotRecordedInsteadOfGuessing() {
        var old=MAPPER.createObjectNode();
        old.put("report_schema",3);old.put("synthetic_model",true);
        assertTrue(QuestionReviewService.provenanceLine(old).contains("来源：未记录"));
        assertTrue(QuestionReviewService.statusSourceLine(old).contains("来源未记录"));

        var current=MAPPER.createObjectNode();
        current.put("report_schema",4);current.put("status_source","server_rule");
        assertEquals("状态来源：由服务端按录音转写与题目边界派生，不是模型判断",QuestionReviewService.statusSourceLine(current));
    }

    /** The constants and the pinned manifest are one fact; the script checks it too, this checks it in `mvn test`. */
    @Test void versionTripleMatchesThePinnedManifest() throws Exception {
        JsonNode manifest=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/protocol-version.json")));
        assertEquals(QuestionReviewService.RULE,manifest.path("version").asText());
        assertEquals(QuestionReviewService.RULE,manifest.path("rule_version").asText());
        assertEquals(QuestionReviewService.MODEL,manifest.path("model_version").asText());
        assertEquals(QuestionReviewService.TOOL,manifest.path("tool_version").asText());
    }

    private static QuestionReviewService.Input input(String rule,String model,String tool) {
        return new QuestionReviewService.Input("job","source-a",3,"sha",0,1,"outline","media",1,1,
                new MaterialService.Selection(0,List.of()),List.of(),rule,model,tool);
    }

    /** One question, one group, one answered segment: enough for a report without a database. */
    private static JsonNode publishedBy(QuestionReviewService service,QuestionReviewService.Observed observed) {
        List<Map<String,Object>> segments=new ArrayList<>();
        segments.add(Map.of("id","seg-q1","start_ms",0L,"end_ms",100L,"text","你做过什么？","role","INTERVIEWER"));
        segments.add(Map.of("id","seg-a1","start_ms",110L,"end_ms",400L,"text","我负责交易链路的稳定性，先把失败码分桶，再改成按步骤补偿。","role","ME"));
        Set<String> served=new LinkedHashSet<>(List.of("seg-q1","seg-a1"));
        var groups=MAPPER.createArrayNode();
        var group=MAPPER.createObjectNode();group.put("id","g-1");
        group.set("question_ids",MAPPER.valueToTree(List.of("seg-q1")));
        group.set("answer_ids",MAPPER.valueToTree(List.of("seg-a1")));
        groups.add(group);
        var draft=MAPPER.createObjectNode();
        draft.put("source_id","source-a");draft.put("source_revision",3);draft.put("outline_revision",1);
        var question=MAPPER.createObjectNode();question.put("id","q-1");
        question.set("question_refs",MAPPER.valueToTree(List.of(Map.of("segment_id","seg-q1"))));
        question.set("answer_refs",MAPPER.valueToTree(List.of(Map.of("segment_id","seg-a1"))));
        question.set("covered_points",MAPPER.createArrayNode());question.set("gaps",MAPPER.createArrayNode());
        question.put("advice","");question.put("reason","");
        var questions=MAPPER.createArrayNode();questions.add(question);
        draft.set("questions",questions);draft.set("unassigned_refs",MAPPER.createArrayNode());
        var input=new QuestionReviewService.Input("job","source-a",3,"sha",0,1,"outline","media",1,1,
                new MaterialService.Selection(0,List.of()),List.of(),QuestionReviewService.RULE,QuestionReviewService.MODEL,QuestionReviewService.TOOL);
        return service.validateDraft(input,draft,new QuestionReviewService.DraftContext(segments,groups,served,observed));
    }
}
