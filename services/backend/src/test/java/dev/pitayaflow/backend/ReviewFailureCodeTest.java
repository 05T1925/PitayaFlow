package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** PF-PROMPT-01 B: bridge reasons must reach the user as specific codes, not REVIEW_FAILED. */
class ReviewFailureCodeTest {
    @Test void evidenceNotReadIsItsOwnCode() {
        assertEquals("TOOL_EVIDENCE_TOO_LARGE",QuestionReviewService.reviewFailureCode("review outcome rejected: TOOL_EVIDENCE_TOO_LARGE"));
        assertEquals("EVIDENCE_NOT_READ",QuestionReviewService.reviewFailureCode("review outcome rejected: EVIDENCE_NOT_READ"));
    }

    @Test void missingCredentialKeepsItsCode() {
        assertEquals("PROVIDER_CREDENTIAL_MISSING",QuestionReviewService.reviewFailureCode("provider credential missing"));
        assertEquals("PROVIDER_CREDENTIAL_MISSING",QuestionReviewService.reviewFailureCode("PROVIDER_CREDENTIAL_MISSING"));
    }

    @Test void draftRejectionIsRecognised() {
        assertEquals("REVIEW_DRAFT_REJECTED",QuestionReviewService.reviewFailureCode("review outcome rejected: draft invalid_draft_structure"));
    }

    @Test void sourceStalenessIsRecognised() {
        assertEquals("REVIEW_SOURCE_STALE",QuestionReviewService.reviewFailureCode("transcript source hash changed"));
    }

    @Test void lostServedSetIsItsOwnCode() {
        assertEquals("SERVED_SET_LOST",QuestionReviewService.reviewFailureCode("review outcome rejected: SERVED_SET_LOST"));
    }

    @Test void structuralDraftFailuresKeepNamedCodes() {
        assertEquals("EMPTY_QUESTIONS",QuestionReviewService.reviewFailureCode("review outcome rejected: EMPTY_QUESTIONS"));
        assertEquals("QUESTION_COUNT_MISMATCH",QuestionReviewService.reviewFailureCode("QUESTION_COUNT_MISMATCH 49!=20"));
    }

    /** PF-CONSISTENCY-01 B: a review without a boundary is a named refusal, not "review failed". */
    @Test void missingOutlineIsItsOwnCode() {
        assertEquals("OUTLINE_REQUIRED",QuestionReviewService.reviewFailureCode("OUTLINE_REQUIRED review draft needs an outline"));
        assertEquals("OUTLINE_REQUIRED",QuestionReviewService.reviewFailureCode("OUTLINE_REQUIRED 请先确认题目边界再生成复盘"));
    }

    /**
     * PF-CONSISTENCY-01 C: the field names ride in the log line and in the message, and one of them
     * is `source_fields`. The classifier works on substrings, so this pins the fact that a field
     * name cannot move a draft rejection into REVIEW_SOURCE_STALE (or into any other code).
     */
    @Test void fieldNamesInTheMessageDoNotChangeTheCode() {
        assertEquals("REVIEW_DRAFT_REJECTED",QuestionReviewService.reviewFailureCode(
                "review outcome rejected: draft invalid_draft_structure fields=q1:source_fields (1)"));
        assertEquals("REVIEW_DRAFT_REJECTED",QuestionReviewService.reviewFailureCode(
                "review outcome rejected: draft invalid_draft_structure fields=q1:advice,q2:gaps (2)"));
    }

    @Test void unknownAndNullFallBackToReviewFailed() {
        assertEquals("REVIEW_FAILED",QuestionReviewService.reviewFailureCode("bridge crashed"));
        assertEquals("REVIEW_FAILED",QuestionReviewService.reviewFailureCode(null));
    }
}
