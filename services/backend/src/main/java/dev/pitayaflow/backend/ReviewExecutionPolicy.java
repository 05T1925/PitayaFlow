package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;

/** Shared policy values are persisted at admission; attempts may shorten, never extend, the deadline. */
record ReviewExecutionPolicy(int maxModelRequests,int maxToolCalls,int outputLimitBytes,long deadlineMillis) {
    static ReviewExecutionPolicy read(JsonNode node) {
        if(!"review-execution-1".equals(node.path("version").asText())||!"agent/request".equals(node.path("request_scope").asText())) {
            throw new IllegalStateException("EXECUTION_POLICY_INVALID");
        }
        if(!bounded(node,"max_model_requests",1,64)||!bounded(node,"max_tool_calls",1,64)||
                !bounded(node,"output_limit_bytes",1,8*1024*1024)||!bounded(node,"deadline_ms",1_000,1_200_000)) {
            throw new IllegalStateException("EXECUTION_POLICY_INVALID");
        }
        return new ReviewExecutionPolicy(node.path("max_model_requests").asInt(),node.path("max_tool_calls").asInt(),
                node.path("output_limit_bytes").asInt(),node.path("deadline_ms").asLong());
    }
    private static boolean bounded(JsonNode node,String key,long min,long max) {
        JsonNode value=node.path(key);
        return value.isIntegralNumber()&&value.canConvertToLong()&&value.asLong()>=min&&value.asLong()<=max;
    }
    Map<String,Object> wire() {
        return Map.of("version","review-execution-1","request_scope","agent/request","max_model_requests",maxModelRequests,
                "max_tool_calls",maxToolCalls,"output_limit_bytes",outputLimitBytes,"deadline_ms",deadlineMillis);
    }
    /** Independent Java publication gate: even an internally contradictory success envelope is rejected. */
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
                // PF-MR2-08 C1: the worker's reason picks the code; the reading and its diagnostic are one object.
                case "draft_rejected" -> throw new ReviewDraftRejection.Rejected(ReviewDraftRejection.read(outcome));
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
    }
    private static boolean count(JsonNode value,String field,long min,long max) {
        JsonNode number=value.path(field);
        return number.isIntegralNumber()&&number.canConvertToLong()&&number.asLong()>=min&&number.asLong()<=max;
    }
}
