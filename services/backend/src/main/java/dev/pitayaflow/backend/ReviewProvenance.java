package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;

/** Immutable report provenance (schema 8) separates input facts from request configuration and response observations. */
final class ReviewProvenance {
    static final String UNKNOWN="unrecorded";
    /**
     * 6 added usage (PF-MR2-04 A); 7 adds per-question practice_feedback (PF-MR2-05 B); 8 writes the
     * transcript role on every reference (PF-MR2-07 A).
     */
    static final int SCHEMA=8;
    static final String DISCLOSURE="媒体、转写与模型来源分别记录；模型配置或调用不证明真实录音、真实 ASR 或答案质量。转写与角色仍需人工核对。";
    static final String LEGACY="旧版披露纠正：旧报告未分别记录媒体、转写和模型响应来源；模型模式不能证明真实录音或真实 ASR，旧版真实性断言未经证实。";
    /** PF-MR2-04 A: `HUMAN` names how the revision was written, not how carefully someone read it. */
    static final String ORIGIN_NOTE="origin=HUMAN 表示修订经用户 API 写入，不表示有人逐条核过";
    private ReviewProvenance() {}

    static void attach(ObjectMapper mapper,ObjectNode report,QuestionReviewService.Input input,
            QuestionReviewService.Observed model,JsonNode metadata) {
        ObjectNode provenance=mapper.createObjectNode();
        provenance.putObject("media").put("origin","unknown");
        ObjectNode transcript=provenance.putObject("transcript");
        transcript.put("source_id",input.sourceId());transcript.put("revision",input.revision());
        for(String key:List.of("origin","provider","model","adapter"))transcript.put(key,value(metadata,key));
        if("HUMAN".equals(value(metadata,"origin")))transcript.put("human_revised",true);
        else if("MACHINE".equals(value(metadata,"origin"))) {transcript.put("human_revised",false);}
        else transcript.putNull("human_revised");
        transcript.put("origin_note",ORIGIN_NOTE);
        ObjectNode generation=provenance.putObject("model");
        generation.put("mode","pf-scripted".equals(model.provider())?"scripted":"live");
        generation.put("provider_configured",model.provider());generation.put("model_configured",model.model());
        generation.put("response_model",model.responseModel());generation.put("requests_admitted",model.modelCalls());
        JsonNode usage=model.usage();
        if(usage!=null&&usage.isObject()) {
            int in=usage.path("input").asInt(-1),out=usage.path("output").asInt(-1),total=usage.path("total").asInt(-1);
            // Only the provider's own non-negative counters; a missing frame key never becomes 0.
            if(in>=0&&out>=0&&total>=0)generation.putObject("usage").put("input",in).put("output",out).put("total",total);
        }
        report.set("provenance",provenance);report.put("report_schema",SCHEMA);report.put("disclosure",DISCLOSURE);
    }
    static String line(JsonNode report) {
        if(report.path("report_schema").asInt()<5||!report.path("provenance").isObject()) {
            return "媒体来源：未记录\n转写来源：未记录（旧报告）\n模型配置（旧版标识，非响应观测）：provider "
                    +value(report,"provider_observed")+"／model "+value(report,"model_observed")+"\n响应模型：未记录";
        }
        JsonNode provenance=report.path("provenance"),transcript=provenance.path("transcript"),model=provenance.path("model");
        String media="synthetic".equals(provenance.path("media").path("origin").asText())?"合成媒体":"未记录";
        String origin=switch(value(transcript,"origin")){case "HUMAN" -> "用户提交的修订";case "MACHINE" -> "机器转写";case "FIXTURE" -> "合成夹具";default -> "未记录";};
        return "媒体来源："+media+"\n转写来源："+origin+" · "+display(transcript,"source_id")+" r"+transcript.path("revision").asLong()
                +" · adapter "+display(transcript,"adapter")+"／provider "+display(transcript,"provider")+"／model "+display(transcript,"model")
                +" · 经用户提交："+(transcript.path("human_revised").isBoolean()?(transcript.path("human_revised").asBoolean()?"是":"否"):"未记录")
                +"\n模型配置："+("scripted".equals(model.path("mode").asText())?"脚本模型":"live 模型")
                +" · provider "+display(model,"provider_configured")+"／model "+display(model,"model_configured")
                +"\n响应模型："+(UNKNOWN.equals(value(model,"response_model"))
                        ?"未记录（当前运行内核未暴露响应侧型号）":value(model,"response_model"))
                +" · 请求准入 "+model.path("requests_admitted").asInt()+" 次（agent/request，含同 step 重试）"
                +"／用量 "+usage(model.path("usage"));
    }
    /** PF-MR2-04 A: an older report has no usage key; say so instead of deriving a number. */
    private static String usage(JsonNode usage) {
        if(!usage.isObject())return "未记录";
        int in=usage.path("input").asInt(-1),out=usage.path("output").asInt(-1);
        return in<0||out<0?"未记录":"输入 "+in+" · 输出 "+out;
    }
    static String disclosure(JsonNode report) {
        if(report.path("report_schema").asInt()>=5&&report.path("provenance").isObject())return DISCLOSURE;
        String stored=report.path("disclosure").asText("");
        return LEGACY+(stored.isBlank()?"":"\n旧版原始披露（未核实，仅作历史回看）："+stored);
    }
    private static String value(JsonNode value,String key) {
        String text=value.path(key).asText("");return text.isBlank()?UNKNOWN:text.replaceAll("[\\p{Cntrl}]"," ");
    }
    private static String display(JsonNode value,String key){String text=value(value,key);return UNKNOWN.equals(text)?"未记录":text;}
}
