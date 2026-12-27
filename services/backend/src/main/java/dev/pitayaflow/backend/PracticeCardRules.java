package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** Literal practice guard, not a semantic paraphrase detector or answer-quality judge. */
final class PracticeCardRules {
    static final String REPEATS="PRACTICE_REPEATS_QUESTION";
    static final String SOURCE_MISMATCH="PRACTICE_SOURCE_MISMATCH";
    static final String TARGET_OUT_OF_RANGE="PRACTICE_TARGET_OUT_OF_RANGE";
    static final String FOLLOW_UP_NOT_DEEPER="PRACTICE_FOLLOW_UP_NOT_DEEPER";
    static final String NO_ANSWER_NO_PRACTICE="NO_ANSWER_NO_PRACTICE";
    static final String INTERNAL_REFERENCE_IN_TEXT="INTERNAL_REFERENCE_IN_TEXT";
    static final String FIELD_LABEL_IN_TEXT="FIELD_LABEL_IN_TEXT";
    // PF-MR2-05 B (D21): the comparison of a saved text practice draft. These degrade one question's
    // feedback, not its practice card, so they are not in REASONS ("练习降级原因").
    static final String FEEDBACK_WITHOUT_DRAFT="PRACTICE_FEEDBACK_WITHOUT_DRAFT";
    static final String FEEDBACK_INVALID="PRACTICE_FEEDBACK_INVALID";
    static final String FEEDBACK_MISSING="PRACTICE_FEEDBACK_MISSING";
    /** Same text as review-degradation-reasons.json; PracticeFeedbackCasesTest compares them. */
    static final Map<String,String> FEEDBACK_REASONS=Map.of(
            FEEDBACK_WITHOUT_DRAFT,"本题没有练习稿却给出了比较反馈，已丢弃",
            FEEDBACK_INVALID,"练习稿比较反馈与练习稿修订或本题缺口对不上，已丢弃",
            FEEDBACK_MISSING,"有练习稿但本次生成没有给出比较反馈");
    /** Report schema from which practice feedback is recorded; older reports say so instead of guessing. */
    static final int FEEDBACK_SCHEMA=7;
    private static final int CONTAINMENT_MIN_CODEPOINTS=12;
    // Match only known internal forms. A broad four-digit rule would erase legitimate facts such as
    // 1494 or 26000 from an interview answer, so plain numbers must remain readable.
    private static final Pattern INTERNAL_REFERENCE=Pattern.compile(
            "seg-\\d+|source_version|\\d{4,}\\s*-\\s*\\d{4,}\\s*ms",Pattern.CASE_INSENSITIVE);
    // Shared synthetic cases assert these export labels against the JSON contract and Vue.
    private static final Map<String,String> KINDS=Map.of(
            "variant","变体","counterfactual","反事实","failure","故障","evidence","证据","compression","压缩");
    private static final Map<String,String> REASONS=Map.of(
            REPEATS,"追问重复原问题，练习建议已降级",
            SOURCE_MISMATCH,"练习来源不属于本题已提供的原问题，练习建议已降级",
            TARGET_OUT_OF_RANGE,"练习目标未指向本题有效缺口，练习建议已降级",
            FOLLOW_UP_NOT_DEEPER,"第二层追问重复前一问或原问题，练习建议已降级",
            NO_ANSWER_NO_PRACTICE,"本题没有作答，无可用证据",
            INTERNAL_REFERENCE_IN_TEXT,"生成文字含内部引用标识，相关练习建议已降级",
            FIELD_LABEL_IN_TEXT,"生成文字混入字段标签或替换指令，相关练习建议已降级");

    private PracticeCardRules() {}

    /** Refs have already been backfilled and checked for role, group and attempt-served membership. */
    static Optional<String> problem(JsonNode card,JsonNode questionRefs,JsonNode gaps) {
        boolean own=false;
        for(JsonNode ref:questionRefs) {
            if(ref.path("segment_id").asText().equals(card.path("not_repeat_of").asText()))own=true;
        }
        if(!own)return Optional.of(SOURCE_MISMATCH);
        for(JsonNode target:card.path("practice_targets")) {
            if(!target.isNumber()||target.decimalValue().stripTrailingZeros().scale()>0||
                    !target.canConvertToInt()||target.intValue()<0||target.intValue()>=gaps.size()) {
                return Optional.of(TARGET_OUT_OF_RANGE);
            }
        }
        String follow=normalized(card.path("follow_up").asText());
        if(repeatsOriginal(card.path("follow_up").asText(),follow,questionRefs))return Optional.of(REPEATS);
        String deeper=normalized(card.path("follow_up_deeper").asText());
        if(deeper.equals(follow)||repeatsOriginal(card.path("follow_up_deeper").asText(),deeper,questionRefs)) {
            return Optional.of(FOLLOW_UP_NOT_DEEPER);
        }
        return Optional.empty();
    }

    private static boolean repeatsOriginal(String raw,String normalizedFollow,JsonNode questionRefs) {
        for(JsonNode ref:questionRefs) {
            String original=normalized(ref.path("text").asText());
            if(original.isEmpty()||normalizedFollow.isEmpty())continue;
            if(original.equals(normalizedFollow))return true;
            // Short questions often consist of a shared technical term; containment would over-block.
            if(containmentEligible(ref.path("text").asText(),original)
                    &&containmentEligible(raw,normalizedFollow)
                    &&(original.contains(normalizedFollow)||normalizedFollow.contains(original)))return true;
        }
        return false;
    }

    static ObjectNode placeholder(ObjectMapper mapper,JsonNode card,String reason) {
        ObjectNode safe=mapper.createObjectNode();
        safe.put("practice_kind",card.path("practice_kind").asText());
        safe.put("not_repeat_of",SOURCE_MISMATCH.equals(reason)?"":card.path("not_repeat_of").asText());
        safe.put("goal","核对原问题后准备文字稿");
        safe.put("evidence_gap",reasonLabel(reason));
        safe.put("next_step","先核对题目来源，再基于可核实内容准备");
        safe.set("to_verify",mapper.createArrayNode());
        safe.set("practice_targets",mapper.createArrayNode());
        safe.put("follow_up","练习建议已降级，请先核对原问题与来源。");
        safe.put("follow_up_deeper","练习建议已降级，请先核对本题缺口。");
        safe.put("reference_answer","暂无可用参考表达，技术事实仍待核查。");
        return safe;
    }

    static String kindLabel(JsonNode card) {return KINDS.getOrDefault(card.path("practice_kind").asText(),"类型未记录");}
    static boolean containsInternalReference(String text) {return INTERNAL_REFERENCE.matcher(text).find();}
    static boolean internalReferenceInText(JsonNode question) {
        return containsInternalReference(question.path("advice").asText(""))
                ||containsInternalReference(question.path("practice_card").path("reference_answer").asText(""))
                ||containsInternalReference(question.path("revised_answer").asText(""));
    }
    // Only the known report-field prefixes and one known replacement directive are meta text.
    // Mentions of "参考表达" inside an ordinary sentence remain valid preparation prose.
    static boolean containsFieldLabel(String text) {
        String value=text.stripLeading();
        return value.startsWith("参考表达（")||value.startsWith("准备建议（")||
                value.startsWith("文字新版回答（")||value.contains("需替换为");
    }
    static boolean fieldLabelInText(JsonNode question) {
        return containsFieldLabel(question.path("advice").asText(""))
                ||containsFieldLabel(question.path("practice_card").path("reference_answer").asText(""))
                ||containsFieldLabel(question.path("revised_answer").asText(""));
    }
    static String sourceLabel(JsonNode question) {
        String id=question.path("practice_card").path("not_repeat_of").asText();
        for(JsonNode ref:question.path("question_refs")) {
            JsonNode start=ref.path("start_ms");
            if(!id.isBlank()&&id.equals(ref.path("segment_id").asText())&&
                    start.isIntegralNumber()&&start.canConvertToLong()&&start.asLong()>=0) {
                return timecode(start.asLong());
            }
        }
        return "原题未记录";
    }
    static String timecode(long millis) {
        long seconds=millis/1_000;
        return String.format(Locale.ROOT,"%02d:%02d",seconds/60,seconds%60);
    }
    static String targetLabel(JsonNode question) {
        JsonNode targets=question.path("practice_card").path("practice_targets"),gaps=question.path("gaps");
        if(!targets.isArray()||targets.isEmpty())return "未指向具体缺口";
        var labels=new java.util.ArrayList<String>();
        for(JsonNode target:targets) {
            int index=target.asInt(-1);
            if(index>=0&&index<gaps.size())labels.add("缺口 "+(index+1)+"「"+gaps.get(index).asText()+"」");
        }
        return labels.isEmpty()?"未指向具体缺口":String.join("；",labels);
    }
    static boolean isPracticeReason(String code) {return REASONS.containsKey(code);}
    static String reasonLabel(String code) {return REASONS.getOrDefault(code,code);}

    record FeedbackOutcome(boolean keep,String reason) {}

    /**
     * PF-MR2-05 B (D21): what happens to one question's practice feedback. The structure has
     * already passed ReviewDraftContract.practiceFeedback. Mirrors practiceFeedbackOutcome in
     * packages/contracts/s2-review-protocol.mjs; both read s2-review-cases.json#practice_feedback_cases.
     *
     * @param draftRevision the bound practice draft's revision for this question, or null when there is none
     */
    static FeedbackOutcome feedbackOutcome(JsonNode feedback,JsonNode gaps,Long draftRevision,String status) {
        // A question without an answer has nothing to compare; its practice card is cleared as well.
        if(AnswerStatus.NO_ANSWER.equals(status))return new FeedbackOutcome(false,null);
        boolean present=!feedback.isMissingNode();
        if(draftRevision==null)return new FeedbackOutcome(false,present?FEEDBACK_WITHOUT_DRAFT:null);
        if(!present)return new FeedbackOutcome(false,FEEDBACK_MISSING);
        if(feedback.path("draft_revision").asLong()!=draftRevision)return new FeedbackOutcome(false,FEEDBACK_INVALID);
        int total=gaps.isArray()?gaps.size():0;
        var seen=new java.util.HashSet<Integer>();
        for(String key:java.util.List.of("addressed_gaps","remaining_gaps")) {
            for(JsonNode index:feedback.path(key)) {
                // Every gap is classified exactly once: out of range, repeated or shared indices are invalid.
                if(!index.isNumber()||index.decimalValue().stripTrailingZeros().scale()>0||!index.canConvertToInt()||
                        index.intValue()<0||index.intValue()>=total||!seen.add(index.intValue())) {
                    return new FeedbackOutcome(false,FEEDBACK_INVALID);
                }
            }
        }
        return seen.size()==total?new FeedbackOutcome(true,null):new FeedbackOutcome(false,FEEDBACK_INVALID);
    }

    /**
     * PF-MR2-05 B: the practice-feedback lines for one bound practice draft. The page renders the same
     * lines from the same report_json (apps/web/src/lib/practice-feedback.js); both read
     * packages/contracts/practice-feedback-render-cases.json. Empty when the report bound no draft
     * for this question.
     */
    static java.util.List<String> feedbackLines(JsonNode report,String questionId) {
        JsonNode answer=null;
        for(JsonNode item:report.path("practice_input")) {
            if(questionId.equals(item.path("question_id").asText()))answer=item;
        }
        if(answer==null)return java.util.List.of();
        if(report.path("report_schema").asInt(0)<FEEDBACK_SCHEMA)return java.util.List.of("练习稿反馈：未记录（旧版本报告）");
        JsonNode question=null;
        for(JsonNode item:report.path("questions")) {
            if(questionId.equals(item.path("id").asText()))question=item;
        }
        if(question==null)return java.util.List.of("练习稿反馈：未记录（报告中没有这道题）");
        JsonNode feedback=question.path("practice_feedback");
        if(feedback.isObject()) {
            var lines=new java.util.ArrayList<String>();
            lines.add("练习稿反馈（对应练习稿修订 "+feedback.path("draft_revision").asLong()+"，模型比较，待核查；不是评分）：");
            lines.add("补上了："+gapTexts(feedback.path("addressed_gaps"),question.path("gaps")));
            lines.add("还缺："+gapTexts(feedback.path("remaining_gaps"),question.path("gaps")));
            lines.add("没有依据的说法："+items(feedback.path("unsupported")));
            if(!feedback.path("note").asText("").isBlank())lines.add("说明："+feedback.path("note").asText());
            return lines;
        }
        if(AnswerStatus.NO_ANSWER.equals(question.path("status").asText()))return java.util.List.of("练习稿反馈：本题没有作答，未做比较");
        for(JsonNode note:report.path("degradations")) {
            if(!questionId.equals(note.path("question_id").asText()))continue;
            for(JsonNode code:note.path("reasons")) {
                if(FEEDBACK_REASONS.containsKey(code.asText()))return java.util.List.of("练习稿反馈：本次没有可用的比较（"+FEEDBACK_REASONS.get(code.asText())+"）");
            }
        }
        return java.util.List.of("练习稿反馈：本次没有可用的比较（原因未记录）");
    }

    private static String gapTexts(JsonNode indices,JsonNode gaps) {
        var labels=new java.util.ArrayList<String>();
        for(JsonNode index:indices) {
            int at=index.asInt(-1);
            labels.add(at>=0&&at<gaps.size()?gaps.get(at).asText():"缺口 "+(at+1)+"（未记录）");
        }
        return labels.isEmpty()?"无":String.join("；",labels);
    }

    private static String items(JsonNode values) {
        var labels=new java.util.ArrayList<String>();
        for(JsonNode value:values)labels.add(value.asText());
        return labels.isEmpty()?"无":String.join("；",labels);
    }

    private static boolean containmentEligible(String raw,String normalized) {
        if(normalized.codePointCount(0,normalized.length())<CONTAINMENT_MIN_CODEPOINTS)return false;
        // A single Latin identifier is still a term, even above the containment threshold.
        String words=Normalizer.normalize(raw,Normalizer.Form.NFKC).replaceAll("[\\p{P}\\p{S}]","").strip();
        return !words.matches("[\\p{IsLatin}\\p{N}]+");
    }

    private static String normalized(String text) {
        StringBuilder value=new StringBuilder();
        Normalizer.normalize(text,Normalizer.Form.NFKC).codePoints().filter(Character::isLetterOrDigit)
                .map(Character::toLowerCase).forEach(value::appendCodePoint);
        return value.toString();
    }
}
