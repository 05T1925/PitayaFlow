package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * PF-CONSISTENCY-01 C: a rejected draft must say which field broke the gate, and nothing else.
 *
 * <p>The fixture in {@code src/test/resources/consistency/invalid-draft-frame.json} is the frame the
 * worker sends for a draft that is missing one {@code advice}: its {@code invalid_fields} was
 * produced by the real JS gate ({@code draftFieldProblems}) over
 * {@code packages/contracts/s2-review-cases.json}, not written by hand. The Java side therefore
 * consumes the actual worker output, and the assertion below is a cross-language one.
 */
class ReviewDraftDiagnosticsTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();

    private static JsonNode frame() throws Exception {
        try(InputStream stream=ReviewDraftDiagnosticsTest.class.getResourceAsStream("/consistency/invalid-draft-frame.json")) {
            assertNotNull(stream,"fixture missing");
            return MAPPER.readTree(stream);
        }
    }

    @Test void missingFieldIsNamedWithoutAnyText() throws Exception {
        JsonNode validation=frame().path("validation");
        assertEquals("invalid_draft_structure",validation.path("reason").asText());
        assertFalse(validation.path("usable").asBoolean());
        assertEquals("q1:advice (1)",QuestionReviewService.invalidFieldSummary(validation.path("invalid_fields")));
        System.out.println("PF_DRAFT_DIAGNOSTIC review_draft_invalid reason="+validation.path("reason").asText()
                +" fields="+QuestionReviewService.invalidFieldSummary(validation.path("invalid_fields"))
                +" field_count="+validation.path("invalid_fields").size());
        // The name travels into pf_job's diagnostic through the message that reviewFailureCode reads.
        assertEquals("REVIEW_DRAFT_REJECTED",QuestionReviewService.reviewFailureCode(
                "review outcome rejected: draft invalid_draft_structure fields="+QuestionReviewService.invalidFieldSummary(validation.path("invalid_fields"))));
    }

    @Test void textNextToTheFieldNameIsNeverCopied() {
        var fields=MAPPER.createArrayNode();
        // A worker (or anything pretending to be one) that adds draft text must not get it logged.
        fields.add(MAPPER.createObjectNode().put("question",2).put("field","gaps").put("expected","array")
                .put("text","原回答原文：我负责交易链路，去年失败率千分之三"));
        String summary=QuestionReviewService.invalidFieldSummary(fields);
        assertEquals("q2:gaps (1)",summary);
        assertFalse(summary.contains("原回答"),summary);
        assertFalse(summary.contains("千分之三"),summary);
    }

    @Test void anUnnamedFieldCannotSmuggleLongText() {
        var fields=MAPPER.createArrayNode();
        fields.add(MAPPER.createObjectNode().put("field","我负责交易链路稳定性，去年支付失败率千分之三"));
        assertEquals("unnamed (1)",QuestionReviewService.invalidFieldSummary(fields));
        fields.removeAll();
        fields.add(MAPPER.createObjectNode().put("field","material_background[]"));
        assertEquals("material_background[] (1)",QuestionReviewService.invalidFieldSummary(fields));
    }

    @Test void noFieldsMeansNoExtraDiagnostic() {
        assertEquals("",QuestionReviewService.invalidFieldSummary(MAPPER.createArrayNode()));
        assertEquals("",QuestionReviewService.invalidFieldSummary(MAPPER.missingNode()));
        assertEquals("",QuestionReviewService.invalidFieldSummary(null));
    }
}
