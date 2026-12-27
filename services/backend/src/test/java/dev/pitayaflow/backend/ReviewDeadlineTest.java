package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * PF-MR2-01: queueing spends the deadline; an attempt never regains a full window.
 *
 * <p>The snapshot records two numbers that look alike: {@code reviewExecution.deadline_ms} is the
 * window granted at admission, and {@code effectiveDeadline} is the instant that window ends. Only
 * the second one shrinks while a job waits, so it is the only one an attempt may spend. Using the
 * first one at execution time would reset the clock every time a job was claimed — the deadline
 * would then be "300 s from whenever we started", which is not a deadline.
 *
 * <p>Offline: this pins the arithmetic and the choice of input. The database-level behaviour
 * (publication after the deadline, with a live claim and a valid draft) is asserted in
 * {@code S102StorageTest} because it needs the real transactional read.
 */
class ReviewDeadlineTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant ACCEPTED = Instant.parse("2026-11-13T02:00:00Z");

    /** The policy as persisted at admission: a 300 s window, counted from acceptedAt. */
    private static ReviewExecutionPolicy admissionPolicy() {
        var node = MAPPER.createObjectNode();
        node.put("version", "review-execution-1");
        node.put("request_scope", "agent/request");
        node.put("max_model_requests", 8);
        node.put("max_tool_calls", 12);
        node.put("output_limit_bytes", 2_000_000);
        node.put("deadline_ms", 300_000);
        return ReviewExecutionPolicy.read(node);
    }

    @Test void grantAfterTwoHundredSecondsOfQueueingCoversRemainingBudget() {
        Instant deadline=ACCEPTED.plusSeconds(1200);
        long remaining=QuestionReviewService.attemptDeadlineMillis(deadline,Duration.ofSeconds(1000),ACCEPTED.plusSeconds(200));
        assertEquals(1_000_000,remaining);
        assertEquals(1_000_000_000,QuestionReviewService.grantLifetimeMicros(remaining));
        assertThrows(IllegalStateException.class,()->QuestionReviewService.grantLifetimeMicros(29_999));
    }

    @Test void grantPrecheckDistinguishesUnknownExpiredAndReturned() {
        ApiError unknown=assertThrows(ApiError.class,()->QuestionReviewService.requireActiveGrant(List.of()));
        assertEquals(404,unknown.getStatusCode().value());assertEquals("ATTEMPT_UNKNOWN",unknown.getReason());
        ApiError expired=assertThrows(ApiError.class,()->QuestionReviewService.requireActiveGrant(
                List.of(Map.of("state","ACTIVE","expired_micros",2_500_000L))));
        assertEquals(410,expired.getStatusCode().value());assertTrue(expired.getReason().contains("GRANT_EXPIRED 已过期 2 秒"));
        ApiError returned=assertThrows(ApiError.class,()->QuestionReviewService.requireActiveGrant(
                List.of(Map.of("state","READY","expired_micros",-1L))));
        assertEquals(409,returned.getStatusCode().value());assertEquals("ATTEMPT_ALREADY_RETURNED",returned.getReason());
        QuestionReviewService.requireActiveGrant(List.of(Map.of("state","ACTIVE","expired_micros",-1L)));
    }

    @Test void aJobThatWaited290OfIts300SecondsGetsTenSeconds() {
        Instant deadline = ACCEPTED.plusSeconds(300);
        Instant claimed = ACCEPTED.plusSeconds(290);
        long budget = QuestionReviewService.attemptDeadlineMillis(deadline, Duration.ofSeconds(60), claimed);
        assertEquals(10_000, budget, "the attempt must spend what is left, not the full window");
        // The policy value is the same 300 s the job was admitted with; it is a cap, not a budget.
        assertEquals(300_000, admissionPolicy().deadlineMillis());
        assertTrue(budget < admissionPolicy().deadlineMillis(), "a queued attempt cannot regain the admission window");
    }

    @Test void theClaimLeaseIsASecondIndependentCap() {
        Instant deadline = ACCEPTED.plusSeconds(300);
        Instant claimed = ACCEPTED.plusSeconds(290);
        assertEquals(5_000, QuestionReviewService.attemptDeadlineMillis(deadline, Duration.ofSeconds(5), claimed),
                "a shorter lease wins even when the deadline would allow more");
        assertEquals(10_000, QuestionReviewService.attemptDeadlineMillis(deadline, Duration.ofSeconds(90), claimed),
                "a longer lease never extends past the admission deadline");
    }

    @Test void atOrAfterTheDeadlineThereIsNoBudget() {
        Instant deadline = ACCEPTED.plusSeconds(300);
        assertEquals(0, PolicySnapshots.remainingMillis(deadline, deadline), "the deadline itself is already spent");
        assertEquals(0, QuestionReviewService.attemptDeadlineMillis(deadline, Duration.ofSeconds(60), deadline));
        assertEquals(0, QuestionReviewService.attemptDeadlineMillis(deadline, Duration.ofSeconds(60), deadline.plusSeconds(1)),
                "a late attempt gets zero, never a negative or a fresh window");
        assertTrue(PolicySnapshots.remainingMillis(deadline, deadline.plusSeconds(1)) < 0);
    }

    @Test void theBudgetIsNeverThePolicyWindowEvenWithALongLease() {
        Instant deadline = ACCEPTED.plusSeconds(300);
        long budget = QuestionReviewService.attemptDeadlineMillis(deadline, Duration.ofHours(1), ACCEPTED);
        assertEquals(300_000, budget, "at admission the remaining equals the window, which is the only time they agree");
        long later = QuestionReviewService.attemptDeadlineMillis(deadline, Duration.ofHours(1), ACCEPTED.plusSeconds(120));
        assertEquals(180_000, later, "two minutes later the same job can only spend three minutes");
    }
}
