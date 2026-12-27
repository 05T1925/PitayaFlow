package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * PF-LV-13: the VIDEO_QA execution limits, signed into the policy snapshot at admission
 * ({@code packages/contracts/policy-snapshot.json} {@code videoQaExecution}) and re-checked by the Java
 * gate on the bridge envelope. A sibling of {@link ReviewExecutionPolicy}; the review policy is not changed.
 *
 * <p>Model rounds and the deadline are enforced by the request guard, tool calls by pf-tools and the
 * tool endpoint, the query budget by the tool endpoint. {@code output_limit_bytes} is the byte ceiling
 * the bridge measures; {@code max_output_tokens} is also checked when the provider reports usage.
 */
record VideoQaExecutionPolicy(int maxModelRequests,int maxToolCalls,int maxQueryCalls,int outputLimitBytes,int maxOutputTokens,long deadlineMillis) {
    static final String VERSION="video-qa-execution-1";

    static VideoQaExecutionPolicy read(JsonNode node) {
        if(!VERSION.equals(node.path("version").asText())||!"agent/request".equals(node.path("request_scope").asText())) {
            throw new IllegalStateException("EXECUTION_POLICY_INVALID");
        }
        if(!bounded(node,"max_model_requests",1,16)||!bounded(node,"max_tool_calls",1,16)||!bounded(node,"max_query_calls",0,8)||
                !bounded(node,"output_limit_bytes",1,1024*1024)||!bounded(node,"max_output_tokens",1,64_000)||!bounded(node,"deadline_ms",1_000,1_200_000)) {
            throw new IllegalStateException("EXECUTION_POLICY_INVALID");
        }
        return new VideoQaExecutionPolicy(node.path("max_model_requests").asInt(),node.path("max_tool_calls").asInt(),node.path("max_query_calls").asInt(),
                node.path("output_limit_bytes").asInt(),node.path("max_output_tokens").asInt(),node.path("deadline_ms").asLong());
    }
    private static boolean bounded(JsonNode node,String key,long min,long max) {
        JsonNode value=node.path(key);
        return value.isIntegralNumber()&&value.canConvertToLong()&&value.asLong()>=min&&value.asLong()<=max;
    }
    Map<String,Object> wire() {
        Map<String,Object> wire=new LinkedHashMap<>();
        wire.put("version",VERSION);wire.put("request_scope","agent/request");wire.put("max_model_requests",maxModelRequests);
        wire.put("max_tool_calls",maxToolCalls);wire.put("max_query_calls",maxQueryCalls);wire.put("output_limit_bytes",outputLimitBytes);
        wire.put("max_output_tokens",maxOutputTokens);wire.put("deadline_ms",deadlineMillis);
        return wire;
    }

    /** Independent Java gate on the bridge envelope; a contradictory success frame is still refused. */
    void requireDelivery(JsonNode outcome,String policyHash) {
        JsonNode usable=outcome.path("delivery_usable"),reason=outcome.path("delivery_reason"),execution=outcome.path("execution");
        if(!usable.isBoolean()||!reason.isTextual()||reason.asText().isBlank()||!execution.isObject()) {
            throw new IllegalStateException("EXECUTION_ENVELOPE_INVALID");
        }
        if(!usable.asBoolean()) {
            String code=switch(reason.asText()) {
                case "output_limit" -> "OUTPUT_LIMIT";
                case "model_call_limit" -> "MODEL_CALL_LIMIT";
                case "tool_call_limit" -> "TOOL_CALL_LIMIT";
                case "deadline" -> "EXECUTION_DEADLINE";
                case "cancelled" -> "EXECUTION_CANCELLED";
                case "cleanup_failed" -> "EXECUTION_CLEANUP_FAILED";
                case "execution_audit_missing" -> "EXECUTION_AUDIT_MISSING";
                case "draft_rejected" -> "EVIDENCE_NOT_READ".equals(outcome.path("validation").path("reason").asText())
                        ?"EVIDENCE_NOT_READ":"INVALID_DRAFT_STRUCTURE";
                default -> "EXECUTION_REJECTED";
            };
            throw new IllegalStateException(code);
        }
        if(!"accepted".equals(reason.asText())||!policyHash.equals(execution.path("policy_hash").asText())||
                !outcome.path("validation").path("usable").isBoolean()||!outcome.path("validation").path("usable").asBoolean()||
                !outcome.path("cleanup").path("tree_stop_confirmed").asBoolean()||!outcome.path("cleanup").path("home_removed").asBoolean()||
                outcome.path("cleanup").hasNonNull("close_error")) {throw new IllegalStateException("EXECUTION_ENVELOPE_INVALID");}
        if(!count(execution,"requests_admitted",1,maxModelRequests)||!count(execution,"requests_denied",0,0)||
                !count(execution,"tool_calls",1,maxToolCalls)||!count(execution,"output_bytes",0,outputLimitBytes)) {
            throw new IllegalStateException("EXECUTION_ENVELOPE_INVALID");
        }
        JsonNode output=outcome.path("usage").path("output");
        if(output.isIntegralNumber()&&output.asLong()>maxOutputTokens)throw new IllegalStateException("OUTPUT_LIMIT");
    }
    private static boolean count(JsonNode value,String field,long min,long max) {
        JsonNode number=value.path(field);
        return number.isIntegralNumber()&&number.canConvertToLong()&&number.asLong()>=min&&number.asLong()<=max;
    }
}
