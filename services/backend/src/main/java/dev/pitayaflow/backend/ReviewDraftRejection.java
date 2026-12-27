package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PF-MR2-08 C: the one place a draft the worker rejected ({@code delivery_reason=draft_rejected}) is read.
 *
 * <p>It decides the failure code and renders the {@code review_draft_rejected} diagnostic from the same
 * reading, so the code in {@code pf_job.failure_code} and the log line cannot disagree. The frame is
 * untrusted input: every logged value is a fixed enum, a contract field name, a non-negative integer or
 * {@code null}. Reply text, parse fragments and provider messages have no path into the output, even if
 * a sender puts them where an enum is expected.
 *
 * @param code the pure failure code; one that {@link QuestionReviewService#reviewFailureCode} returns unchanged
 * @param fields {@code q<n>:<field>} names joined by commas, empty when the worker named none
 * @param details the rest of the diagnostic, in log order
 */
record ReviewDraftRejection(String code,String fields,Map<String,Object> details) {
    /** Worker reasons that already have their own failure code (PF-STABLE-01, PF-PROMPT-01 B). */
    private static final Set<String> OWN_CODE=Set.of("EVIDENCE_NOT_READ","EMPTY_QUESTIONS","QUESTION_COUNT_MISMATCH","QUESTION_OUTLINE_MISMATCH");
    private static final Set<String> REASONS=Set.of("invalid_draft_structure","EVIDENCE_NOT_READ","EMPTY_QUESTIONS","QUESTION_COUNT_MISMATCH","QUESTION_OUTLINE_MISMATCH");
    private static final Set<String> PARSE_FORMS=Set.of("direct","fence","embedded");
    private static final Set<String> PARSE_ERRORS=Set.of("empty_reply","array_reply","invalid_json","no_object","unknown");
    /** The bridge's own enums (services/agent-runtime/review-diagnostics.mjs). */
    private static final Set<String> FINISH_REASONS=Set.of("completed","max-tokens","error","other");
    private static final Set<String> TERMINAL_ERROR_KINDS=Set.of("none","provider","timeout","other");
    private static final List<String> USAGE_COUNTS=List.of("input","output","total");

    /** Thrown by the delivery gate; the message is {@link #message()}, so existing classification keeps working. */
    static final class Rejected extends IllegalStateException {
        private static final long serialVersionUID=1L;
        private final transient ReviewDraftRejection rejection;
        Rejected(ReviewDraftRejection rejection) {super(rejection.message());this.rejection=rejection;}
        ReviewDraftRejection rejection() {return rejection;}
    }

    /** The exception message: the pure code, plus {@code fields=} when the worker named fields. */
    String message() {return fields.isEmpty()?code:code+" fields="+fields;}

    /** The single {@code review_draft_rejected} diagnostic, after the event name. */
    String logFields(String taskId,String attemptId) {
        StringBuilder line=new StringBuilder("task_id=").append(taskId).append(" attempt_id=").append(attemptId).append(" code=").append(code);
        details.forEach((key,value)->line.append(' ').append(key).append('=').append(value));
        return line.toString();
    }

    static ReviewDraftRejection read(JsonNode outcome) {
        JsonNode validation=outcome.path("validation"),execution=outcome.path("execution");
        String reason=validation.path("reason").asText("");
        String code=OWN_CODE.contains(reason)?reason:"REVIEW_DRAFT_REJECTED";
        // Unchanged rule: EVIDENCE_NOT_READ carries no field suffix; every other code adds one when names exist.
        String fields="EVIDENCE_NOT_READ".equals(reason)?"":invalidFieldNames(validation.path("invalid_fields"));
        Map<String,Object> details=new LinkedHashMap<>();
        details.put("reason",REASONS.contains(reason)?reason:"other");
        details.put("parse_form",oneOf(validation.path("parse_form"),PARSE_FORMS));
        details.put("parse_error",oneOf(validation.path("parse_error"),PARSE_ERRORS));
        details.put("reply_bytes",count(validation.path("reply_bytes")));
        details.put("missing_top_fields",topFields(validation.path("missing_top_fields")));
        details.put("question_count",count(validation.path("question_count")));
        details.put("outline_groups",count(validation.path("outline_groups")));
        details.put("model_calls",count(validation.path("model_calls")));
        details.put("tool_calls",count(validation.path("tool_calls")));
        details.put("requests_admitted",count(execution.path("requests_admitted")));
        details.put("output_bytes",count(execution.path("output_bytes")));
        details.put("finish_reason",oneOf(outcome.path("finish_reason"),FINISH_REASONS));
        details.put("terminal_error_kind",oneOf(outcome.path("terminal_error_kind"),TERMINAL_ERROR_KINDS));
        // C4: provider counters are logged when the frame has them and never filled with zeros; nothing is stored.
        JsonNode usage=outcome.path("usage");
        List<String> reported=USAGE_COUNTS.stream().filter(name->count(usage.path(name))!=null).toList();
        details.put("usage_state",reported.isEmpty()?"not_reported":reported.size()==USAGE_COUNTS.size()?"reported":"partial");
        for(String name:reported)details.put("usage_"+name,count(usage.path(name)));
        details.put("fields",fields.isEmpty()?"none":fields);
        JsonNode invalid=validation.path("invalid_fields");
        details.put("field_count",invalid.isArray()?invalid.size():0);
        return new ReviewDraftRejection(code,fields,details);
    }

    /**
     * PF-STATUS-01 names, read from the untrusted {@code invalid_fields}. C2: a contract name may end in
     * {@code []} ({@code material_background[]}); anything else that is not a short identifier is dropped.
     */
    static String invalidFieldNames(JsonNode fields) {
        if(!fields.isArray()) {return "";}
        List<String> names=new ArrayList<>();
        for(JsonNode item:fields) {
            JsonNode question=item.path("question"),field=item.path("field");
            if(!question.isIntegralNumber()||!question.canConvertToInt()||question.asInt()<1||!field.isTextual()||
                    !field.asText().matches("[A-Za-z0-9_.\\[\\]-]{1,64}")) {continue;}
            names.add("q"+question.asInt()+":"+field.asText());
        }
        return String.join(",",names);
    }

    private static String oneOf(JsonNode value,Set<String> allowed) {
        if(value.isMissingNode()||value.isNull())return null;
        return value.isTextual()&&allowed.contains(value.asText())?value.asText():"other";
    }

    private static Long count(JsonNode value) {
        return value.isIntegralNumber()&&value.canConvertToLong()&&value.asLong()>=0?value.asLong():null;
    }

    private static String topFields(JsonNode names) {
        if(!names.isArray())return null;
        if(names.isEmpty())return "none";
        List<String> safe=new ArrayList<>();
        for(JsonNode name:names)safe.add(name.isTextual()&&name.asText().matches("\\*|[a-z_]{1,32}")?name.asText():"unnamed");
        return String.join(",",safe);
    }
}
