package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/** Package-private read-only report metadata and failure-code support. */
final class ReviewReportViewSupport {
    private static final Logger log = LoggerFactory.getLogger(ReviewReportViewSupport.class);
    private final JdbcTemplate db;
    private final ObjectMapper mapper;

    ReviewReportViewSupport(JdbcTemplate db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    JsonNode transcriptMetadata(QuestionReviewService.Input input) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT origin,provider,model,parameters_json FROM pf_transcript_revision WHERE source_id=? AND revision=?",
                input.sourceId(), input.revision());
        ObjectNode metadata = mapper.createObjectNode();
        if (rows.size() != 1) return metadata;
        Map<String, Object> row = rows.getFirst();
        for (String key : List.of("origin", "provider", "model")) {
            if (row.get(key) instanceof String text) metadata.put(key, text);
        }
        if ("MACHINE".equals(metadata.path("origin").asText())
                && metadata.path("provider").asText().endsWith("-fixture")) metadata.put("origin", "FIXTURE");
        try {
            JsonNode parameters = mapper.readTree(String.valueOf(row.get("parameters_json")));
            if (parameters.path("adapter_version").isTextual()) {
                metadata.put("adapter", parameters.path("adapter_version").asText());
            }
        } catch (Exception failure) {
            log.warn("review_transcript_metadata_unreadable task_id={} revision={}", input.jobId(), input.revision());
        }
        return metadata;
    }

    static String reviewFailureCode(String message) {
        if (message == null) return "REVIEW_FAILED";
        String text = message.toUpperCase(java.util.Locale.ROOT);
        for (String code : List.of("GRANT_EXPIRED", "ATTEMPT_UNKNOWN", "ATTEMPT_ALREADY_RETURNED")) {
            if (text.contains(code)) return code;
        }
        for (String code : List.of("OUTPUT_LIMIT", "MODEL_CALL_LIMIT", "TOOL_CALL_LIMIT", "TOOL_EVIDENCE_TOO_LARGE",
                "EXECUTION_DEADLINE", "EXECUTION_CANCELLED", "EXECUTION_CLEANUP_FAILED", "EXECUTION_AUDIT_MISSING",
                "EXECUTION_POLICY_INVALID", "EXECUTION_ENVELOPE_INVALID", "EXECUTION_REJECTED", PolicySnapshots.INVALID)) {
            if (text.contains(code)) return code;
        }
        if (text.contains("PROVIDER_CREDENTIAL_MISSING") || text.contains("PROVIDER CREDENTIAL MISSING")) return "PROVIDER_CREDENTIAL_MISSING";
        if (text.contains("EVIDENCE_NOT_READ")) return "EVIDENCE_NOT_READ";
        if (text.contains("SERVED_SET_LOST")) return "SERVED_SET_LOST";
        if (text.contains("EMPTY_QUESTIONS")) return "EMPTY_QUESTIONS";
        if (text.contains("QUESTION_OUTLINE_MISMATCH")) return "QUESTION_OUTLINE_MISMATCH";
        if (text.contains("QUESTION_COUNT_MISMATCH")) return "QUESTION_COUNT_MISMATCH";
        if (text.contains("OUTLINE_REQUIRED")) return "OUTLINE_REQUIRED";
        if (text.contains("DRAFT")) return "REVIEW_DRAFT_REJECTED";
        if (text.contains("SOURCE")) return "REVIEW_SOURCE_STALE";
        return "REVIEW_FAILED";
    }
}
