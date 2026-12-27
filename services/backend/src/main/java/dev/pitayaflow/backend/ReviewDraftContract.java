package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * PF-CONSISTENCY-01 A: the review draft's field limits are written down exactly once.
 *
 * <p>The worker (packages/contracts/s2-review-protocol.mjs) and this service both read
 * {@code review_draft.field_limits} out of packages/contracts/s2-review-protocol.json. Two private
 * copies used to disagree: the JS gate required a non-empty {@code advice} and had no upper bound,
 * this service allowed an empty one and capped it at 500 characters. An empty advice therefore
 * passed the server and failed the worker, a 600-character advice did the opposite, and that is how
 * 2 of 8 real runs ended in {@code invalid_draft_structure}.
 *
 * <p>There are no fallback numbers here on purpose: a missing key fails at construction instead of
 * quietly restoring a second copy of the rule.
 */
@Component
final class ReviewDraftContract {
    private final JsonNode limits;
    private final JsonNode practiceShape,practiceKinds,feedbackShape;
    private final OutlineRoles outlineRoles;
    private final RefRoleText refRoleText;

    /** PF-MR2-06 A-1: the transcript roles each outline position accepts (outline-roles.json). */
    record OutlineRoles(Set<String> question,Set<String> answer) {}

    ReviewDraftContract(ObjectMapper mapper, @Value("${pf.agent.contracts-dir:packages/contracts}") String directory) {
        JsonNode parsed;
        try {
            parsed = mapper.readTree(Files.readString(Path.of(directory, "s2-review-protocol.json"), StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new IllegalStateException("review draft contract unavailable in "+directory,error);
        }
        JsonNode draft=parsed.path("review_draft").path("field_limits");
        if(!draft.isObject()||draft.isEmpty())throw new IllegalStateException("review_draft.field_limits missing from s2-review-protocol.json");
        this.limits=draft;
        this.practiceShape=parsed.path("review_draft").path("practice_card_required");
        this.practiceKinds=parsed.path("review_draft").path("practice_kinds");
        if(!practiceShape.isObject()||practiceShape.isEmpty()||!practiceKinds.isObject()||practiceKinds.isEmpty()) {
            throw new IllegalStateException("practice card shape/kinds missing from s2-review-protocol.json");
        }
        this.feedbackShape=parsed.path("review_draft").path("practice_feedback_required");
        if(!feedbackShape.isObject()||feedbackShape.isEmpty())throw new IllegalStateException("practice feedback shape missing from s2-review-protocol.json");
        this.outlineRoles=readOutlineRoles(mapper,directory);
        // PF-MR2-07: how the report marks 待确认 segments (pending-role-text.json), same directory.
        this.refRoleText=RefRoleText.load(mapper,directory);
    }

    /** Fails at construction, like the field limits: a missing or empty rule must not fall back to a copy. */
    private static OutlineRoles readOutlineRoles(ObjectMapper mapper,String directory) {
        JsonNode parsed;
        try {
            parsed=mapper.readTree(Files.readString(Path.of(directory,"outline-roles.json"),StandardCharsets.UTF_8));
        } catch(IOException error) {
            throw new IllegalStateException("outline roles unavailable in "+directory,error);
        }
        return new OutlineRoles(roleSet(parsed,"question"),roleSet(parsed,"answer"));
    }

    private static Set<String> roleSet(JsonNode parsed,String position) {
        JsonNode values=parsed.path(position);
        if(!values.isArray()||values.isEmpty())throw new IllegalStateException("outline-roles.json "+position+" missing or empty");
        Set<String> roles=new LinkedHashSet<>();
        for(JsonNode value:values) {
            if(!value.isTextual()||value.asText().isBlank())throw new IllegalStateException("outline-roles.json "+position+" has a non-role entry");
            roles.add(value.asText());
        }
        return Set.copyOf(roles);
    }

    OutlineRoles outlineRoles() {return outlineRoles;}

    RefRoleText refRoleText() {return refRoleText;}

    /** A string that may be empty: "this question has no advice to give" is a product state. */
    boolean text(JsonNode value,String field) {
        return value.isTextual()&&value.asText().length()<=maxChars(field);
    }

    /** A string that must carry something and stay inside the cap. */
    boolean requiredText(JsonNode value,String field) {
        return text(value,field)&&!value.asText().isBlank();
    }

    /** An array of non-blank short strings, capped on both length and item count. */
    boolean shortList(JsonNode value,String field) {
        if(!value.isArray()||value.size()>maxItems(field))return false;
        for(JsonNode item:value) {
            if(!item.isTextual()||item.asText().isBlank()||item.asText().length()>itemMaxChars(field))return false;
        }
        return true;
    }

    boolean coveredPoints(JsonNode value) {
        if(!value.isArray()||value.size()>maxItems("covered_points"))return false;
        for(JsonNode item:value) {
            if(item.isTextual()) {
                if(item.asText().isBlank()||item.asText().length()>itemMaxChars("covered_points"))return false;
                continue;
            }
            if(!item.isObject()||item.size()!=3||!requiredText(item.path("summary"),"covered_point_summary")
                    ||!requiredText(item.path("segment_id"),"covered_point_summary")
                    ||!requiredText(item.path("quote"),"covered_point_quote"))return false;
        }
        return true;
    }

    boolean qualityDiagnosis(JsonNode value) {
        if(!value.isObject()||value.size()!=5)return false;
        if(!requiredText(value.path("question_intent"),"quality_question_intent"))return false;
        if(!Set.of("ON_TOPIC","PARTIALLY_OFF_TOPIC","OFF_TOPIC","UNCERTAIN").contains(value.path("relevance_flag").asText()))return false;
        if(!shortList(value.path("technical_risks"),"quality_technical_risks")||!shortList(value.path("star_gaps"),"quality_star_gaps"))return false;
        return Set.of("SOLID","NEEDS_DEPTH","HIGH_RISK","INSUFFICIENT_EVIDENCE").contains(value.path("diagnostic_tier").asText());
    }

    /** New drafts use the shared shape; published old JSON is only read, never revalidated here. */
    boolean practiceCard(JsonNode card) {
        if(!card.isObject()||card.size()!=practiceShape.size())return false;
        for(var fields=practiceShape.fields();fields.hasNext();) {
            var field=fields.next();String key=field.getKey();
            // Target element types/ranges are semantic: an invalid pointer downgrades only this card.
            boolean valid="array".equals(field.getValue().asText())
                    ?("practice_targets".equals(key)
                        ?card.path(key).isArray()&&card.path(key).size()<=maxItems("practice_targets")
                        :shortList(card.path(key),"practice_"+key))
                    :requiredText(card.path(key),"practice_"+key);
            if(!valid)return false;
        }
        return practiceKinds.has(card.path("practice_kind").asText());
    }

    /**
     * PF-MR2-05 B (D21): the shape of one question's practice feedback, read from the same block the
     * worker reads. Gap indices are only required to be a bounded array here: whether they fit this
     * question's gaps and the saved draft is a per-question rule (PracticeCardRules.feedbackOutcome),
     * so a wrong index degrades one question instead of the report.
     */
    boolean practiceFeedback(JsonNode feedback) {
        if(!feedback.isObject()||feedback.size()!=feedbackShape.size())return false;
        for(var fields=feedbackShape.fields();fields.hasNext();) {
            var field=fields.next();String key=field.getKey(),kind=field.getValue().asText();JsonNode value=feedback.path(key);
            boolean valid=switch(kind) {
                case "integer" -> value.isIntegralNumber()&&value.canConvertToLong()&&value.asLong()>=0&&value.asLong()<=9_007_199_254_740_991L;
                case "text" -> text(value,"practice_feedback_"+key);
                case "array" -> limits.path("practice_feedback_"+key).has("item_max_chars")
                        ?shortList(value,"practice_feedback_"+key)
                        :value.isArray()&&value.size()<=maxItems("practice_feedback_"+key);
                default -> false;
            };
            if(!valid)return false;
        }
        return true;
    }

    int maxChars(String field) {return limit(field,"max_chars");}
    int maxItems(String field) {return limit(field,"max_items");}
    int itemMaxChars(String field) {return limit(field,"item_max_chars");}
    private int limit(String field,String name) {
        JsonNode value=limits.path(field).path(name);
        if(!value.isIntegralNumber())throw new IllegalStateException("field_limits."+field+"."+name+" missing from s2-review-protocol.json");
        return value.asInt();
    }
}
