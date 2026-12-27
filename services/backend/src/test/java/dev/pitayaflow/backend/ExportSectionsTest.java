package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * PF-JOURNEY-01 B2/B3: the export is a named contract, and its footer must not lie.
 *
 * <p>A concatenated StringBuilder loses a paragraph silently; the old footer called every report a
 * synthetic fixture, which is false for a live run on a real recording. The tests pin both: the
 * declared sections in a fixed order (seven since PF-REPORT-01 B added the summary), and a footer
 * derived from the report's own provenance.
 */
class ExportSectionsTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();

    private static Map<String,String> sections() {
        Map<String,String> value=new LinkedHashMap<>();
        for (String name : QuestionReviewService.EXPORT_SECTIONS) value.put(name,"<"+name+">");
        return value;
    }

    @Test void sectionsAppearOnceEachInTheDeclaredOrder() {
        String text=QuestionReviewService.assembleExport(sections());
        int previous=-1;
        for (String name : QuestionReviewService.EXPORT_SECTIONS) {
            int at=text.indexOf("<"+name+">");
            assertTrue(at>previous,"section "+name+" is out of order or missing");
            assertEquals(1,text.split("<"+name+">",-1).length-1,"section "+name+" must appear once");
            previous=at;
        }
        assertTrue(text.startsWith("PitayaFlow 逐题复盘\n"),text.substring(0,Math.min(30,text.length())));
    }

    @Test void aMissingSectionFailsInsteadOfShippingAShorterFile() {
        var withoutQuestions=sections();
        withoutQuestions.remove("questions");
        var error=assertThrows(IllegalStateException.class,()->QuestionReviewService.assembleExport(withoutQuestions));
        assertTrue(error.getMessage().contains("questions"),error.getMessage());

        var blank=sections();
        blank.put("footer","  ");
        var blankError=assertThrows(IllegalStateException.class,()->QuestionReviewService.assembleExport(blank));
        assertTrue(blankError.getMessage().contains("footer"),blankError.getMessage());
    }

    @Test void anUndeclaredSectionIsRefused() {
        var extra=sections();
        extra.put("appendix","extra");
        var error=assertThrows(IllegalStateException.class,()->QuestionReviewService.assembleExport(extra));
        assertTrue(error.getMessage().contains("appendix"),error.getMessage());
    }

    @Test void oldReportsSayTheSourceWasNotRecorded() {
        var old=MAPPER.createObjectNode();
        old.put("report_schema",3);
        assertTrue(QuestionReviewService.disclosureLine(old).contains("旧版披露纠正"));
    }

    @Test void realExportNoteDoesNotJudgeQualityAndMatchesTheRealVueNote() throws Exception {
        JsonNode report=publishedBy("review",new QuestionReviewService.Observed("pf-scripted","pf-scripted",4));
        String text=QuestionReviewService.exportBody("media","task",report,false,null);
        String note="轨 A 作答状态仅描述录音中的事实作答情况，由服务端按转写与题界确定性派生；"
                + "轨 B 的 AI 质量诊断、追问教练与准备建议均标为 AI_SUGGESTION，供回听核对与练习参考，不代表客观事实或评分。";
        assertTrue(text.contains("状态说明："+note),text);
        String vue=java.nio.file.Files.readString(java.nio.file.Path.of("../../apps/web/src/ReviewPanel.vue"));
        assertTrue(vue.contains(note),"Vue and real Java export must carry the same note");
        assertFalse(text.contains("是否答到点上请看"),text);
        assertFalse(vue.contains("是否答到点上，看每题"));
    }

    /** One run of the real report builder per mode, rendered through the real section list. */
    @Test void theRenderedReportCarriesEverySectionAndNoPlaceholders() throws Exception {
        JsonNode scripted=publishedBy("review",new QuestionReviewService.Observed("pf-scripted","pf-scripted",4));
        JsonNode readSummary=MAPPER.valueToTree(ReviewSummary.of(scripted.path("questions")));
        ((ObjectNode)scripted).set("summary",readSummary);
        String text=QuestionReviewService.exportBody("media-1","task-1",scripted,false,
                Map.of("rule_version",QuestionReviewService.RULE,"model_version",QuestionReviewService.MODEL,
                        "tool_version",QuestionReviewService.TOOL,"current",true));
        String[] summaryLines=ReviewSummary.block(readSummary).split("\n",-1);
        String[] exportLines=text.split("\n",-1);
        for(int index=0;index<summaryLines.length;index++){
            String line=summaryLines[index];
            assertEquals(1,java.util.Arrays.stream(exportLines).filter(line::equals).count(),
                    "export line " + index + " must equal the same report.summary object");
        }
        // PF-REPORT-01 B: the summary section is the page's distribution and conclusion, printed by
        // the server, so the exported file says the same thing the report page says.
        for (String marker : List.of("模型配置：脚本模型","状态来源：","1 题：过短 1","1 题里 1 题过短；文字准备优先 Q1。",
                "已覆盖 0 题 · 存在缺口 0 题","有练习建议 0／1 题；本次生成未包含练习建议",
                "状态说明：","媒体：","题 1 [","模型配置或调用不证明真实录音")) {
            assertTrue(text.contains(marker),"export misses "+marker);
        }
        assertFalse(text.contains("null"),"export leaks null");
        assertFalse(text.contains("undefined"),"export leaks undefined");
        assertFalse(text.contains("NaN"),"export leaks NaN");
        String note="轨 A 作答状态仅描述录音中的事实作答情况，由服务端按转写与题界确定性派生；"
                + "轨 B 的 AI 质量诊断、追问教练与准备建议均标为 AI_SUGGESTION，供回听核对与练习参考，不代表客观事实或评分。";
        assertTrue(text.contains("状态说明："+note),text);
        assertFalse(text.contains("是否答到点上请看"),text);
        assertFalse(text.contains("是否答到点上，看每题"),text);

        JsonNode live=publishedBy("review-live",new QuestionReviewService.Observed("deepseek-official","deepseek-chat",7));
        String liveText=QuestionReviewService.exportBody("media-1","task-1",live,false,null);
        assertTrue(liveText.contains("模型配置：live 模型 · provider deepseek-official／model deepseek-chat"),liveText);
        assertFalse(liveText.contains("合成夹具"),"a live export must not claim a synthetic fixture");
        assertFalse(liveText.contains("不是真实面试"),"a live export must not claim a fabricated interview");
        assertTrue(liveText.contains("题 1 ["),"the sections after the footer change are still rendered");
    }

    @Test void questionBlocksPrintOneReferenceHideEmptyMaterialsAndLabelDegradedPractice() {
        JsonNode report=exportStructureSample();
        String text=QuestionReviewService.exportBody("media","task",report,false,null);
        int questionsStart=text.indexOf("题 1 [");
        int questionsEnd=text.indexOf("未分配／待确认原文：",questionsStart);
        String questions=text.substring(questionsStart,questionsEnd);
        String[] blocks=questions.split("(?=题 \\d+ \\[)");
        String reference="参考表达（待核查）：";
        assertAll("export question structure",
                ()->assertEquals(2,blocks.length,"fixture must render exactly two question blocks"),
                ()->assertEquals(1,blocks[0].split(java.util.regex.Pattern.quote(reference),-1).length-1,
                        "question block 1 must print one reference answer label"),
                ()->assertEquals(1,blocks[1].split(java.util.regex.Pattern.quote(reference),-1).length-1,
                        "question block 2 must print one reference answer label"),
                ()->assertFalse(blocks[0].contains("材料背景（非发言证据）"),
                        "empty material_background must not print its heading"),
                ()->assertTrue(blocks[1].contains("材料背景（非发言证据）：\nmat-1 修订 3: 合成引用片段"),
                        "a cited material must print the heading and its id, revision, and quote"),
                ()->assertFalse(blocks[1].contains("练习类型：变体"),
                        "a degraded practice suggestion must not claim a concrete practice type"),
                ()->assertTrue(blocks[1].contains("练习类型：不适用（本题练习建议已降级）")),
                ()->assertTrue(blocks[0].contains("本次生成未包含文字新版回答"),
                        "an empty revised answer keeps the existing placeholder"));
    }

    @Test void exportedReferencesShowTimecodesWithoutInternalSegmentIds() {
        var report=(com.fasterxml.jackson.databind.node.ObjectNode)exportStructureSample();
        var first=(com.fasterxml.jackson.databind.node.ObjectNode)report.path("questions").get(0);
        first.set("question_refs",MAPPER.valueToTree(List.of(Map.of(
                "segment_id","seg-00002","start_ms",83_456,"end_ms",96_000,"text","合成问题"))));
        String text=QuestionReviewService.exportBody("media","task",report,false,null);
        assertTrue(text.contains("[01:23–01:36] 合成问题"));
        assertFalse(text.contains("seg-00002"));
        assertFalse(text.contains("83456-96000 ms"));
    }

    private static JsonNode exportStructureSample() {
        var report=MAPPER.createObjectNode();
        report.put("report_schema",5);report.put("source_id","synthetic-source");report.put("source_revision",1);
        report.put("source_sha256","a".repeat(64));report.put("outline_revision",1);report.put("selection_revision",0);
        report.put("status_source","server_rule");report.set("materials",MAPPER.createArrayNode());
        var provenance=report.putObject("provenance");
        provenance.put("mode","scripted");provenance.put("provider_configured","pf-scripted");
        provenance.put("model_configured","pf-scripted");
        var questions=report.putArray("questions");
        questions.add(exportQuestion("q-empty-material","answered",false));
        questions.add(exportQuestion("q-degraded","no_answer",true));
        report.set("degradations",MAPPER.createArrayNode());report.set("unassigned_refs",MAPPER.createArrayNode());
        return report;
    }

    private static ObjectNode exportQuestion(String id,String status,boolean withMaterial) {
        var question=MAPPER.createObjectNode();question.put("id",id);question.put("status",status);
        question.set("question_refs",MAPPER.createArrayNode());question.set("answer_refs",MAPPER.createArrayNode());
        question.set("covered_points",MAPPER.createArrayNode());question.set("gaps",MAPPER.createArrayNode());
        question.put("reason","");question.put("advice","");question.put("revised_answer","");
        var materials=question.putArray("material_background");
        if(withMaterial) {
            var material=materials.addObject();material.put("material_id","mat-1");material.put("revision",3);
            material.put("sha256","b".repeat(64));material.put("quote","合成引用片段");
        }
        var card=question.putObject("practice_card");card.put("goal","合成目标");card.put("practice_kind","variant");
        card.put("reference_answer","合成参考表达");card.put("evidence_gap","合成缺口");
        question.putObject("practice_suggestion").put("available",!withMaterial);
        return question;
    }

    private static JsonNode publishedBy(String mode,QuestionReviewService.Observed observed) {
        List<Map<String,Object>> segments=new ArrayList<>();
        segments.add(Map.of("id","seg-q1","start_ms",0L,"end_ms",100L,"text","你做过什么？","role","INTERVIEWER"));
        segments.add(Map.of("id","seg-a1","start_ms",110L,"end_ms",400L,"text","我负责交易链路的稳定性，先把失败码分桶。","role","ME"));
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
        var service=new QuestionReviewService(null,null,MAPPER,null,null,null,null,"fixed-dsh","success",mode,true,0,300,
                new PolicySnapshots(null,MAPPER,"../../packages/contracts"),new ReviewDraftContract(MAPPER,"../../packages/contracts"));
        return service.validateDraft(input,draft,new QuestionReviewService.DraftContext(segments,groups,served,observed));
    }
}
