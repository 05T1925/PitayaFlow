package dev.pitayaflow.backend.interview;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Authenticated interview review enhancement endpoints:
 * <ul>
 *   <li>{@code POST /api/v1/media/{mediaId}/review/material-excerpts}: versioned per-question
 *       material excerpt paging bounded strictly in UTF-8 bytes.</li>
 *   <li>{@code POST /api/v1/media/{mediaId}/review/practice-diff}: deterministic, zero-scoring
 *       comparison between original spoken answer, revised practice draft, and question gaps.</li>
 * </ul>
 */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/media/{mediaId}/review")
public final class InterviewEnhancementController {
    public record MaterialExcerptsRequest(
            @JsonAlias({"question_text", "questionText"}) String questionText,
            @JsonAlias({"material_id", "materialId"}) @Nullable String materialId,
            @JsonAlias({"max_utf8_bytes", "maxUtf8Bytes"}) @Nullable Integer maxUtf8Bytes) {}

    public record PracticeDiffRequest(
            @JsonAlias({"question_id", "questionId"}) @Nullable String questionId,
            @JsonAlias({"original_answer", "originalAnswer"}) @Nullable String originalAnswer,
            @JsonAlias({"revised_answer", "revisedAnswer"}) String revisedAnswer,
            @Nullable List<String> gaps) {}

    public record GapCourseLinksRequest(
            @JsonAlias({"question_id", "questionId"}) @Nullable String questionId,
            @JsonAlias({"question_text", "questionText"}) @Nullable String questionText,
            @Nullable List<String> gaps,
            @JsonAlias({"max_results", "maxResults"}) @Nullable Integer maxResults) {}

    public record RepracticeCheckBody(
            @JsonAlias({"revised_answer", "revisedAnswer"}) String revised_answer,
            @JsonAlias({"original_answer", "originalAnswer"}) @Nullable String original_answer,
            @Nullable List<String> gaps,
            @JsonAlias({"card_ids", "cardIds"}) @Nullable List<String> card_ids) {}

    private final MaterialExcerptService excerptService;
    private final PracticeDiffService diffService;
    private final InterviewGapCourseLinkService gapCourseLinks;
    private final ReviewIncrementalReuseService.Planner planner;
    private final InterviewGapRepracticeService gapRepractice;

    @Autowired
    public InterviewEnhancementController(
            MaterialExcerptService excerptService,
            PracticeDiffService diffService,
            InterviewGapCourseLinkService gapCourseLinks,
            ReviewIncrementalReuseService.Planner planner,
            InterviewGapRepracticeService gapRepractice) {
        this.excerptService = excerptService;
        this.diffService = diffService;
        this.gapCourseLinks = gapCourseLinks;
        this.planner = planner;
        this.gapRepractice = gapRepractice;
    }

    /** Source-compatible constructor for existing incremental-reuse controller tests. */
    public InterviewEnhancementController(
            MaterialExcerptService excerptService,
            PracticeDiffService diffService,
            InterviewGapCourseLinkService gapCourseLinks,
            ReviewIncrementalReuseService.Planner planner) {
        this(excerptService, diffService, gapCourseLinks, planner,
                new InterviewGapRepracticeService(diffService == null ? new PracticeDiffService() : diffService));
    }

    public InterviewEnhancementController(MaterialExcerptService excerpts, PracticeDiffService diff,
                                          InterviewGapCourseLinkService links) {
        this(excerpts, diff, links, (owner, media) -> { throw ApiError.missing(); });
    }

    @PostMapping("/incremental-plan")
    public Map<String,Object> incrementalPlan(@PathVariable String mediaId, HttpServletRequest req) {
        return planner.incrementalPlan(requireOwner(req), mediaId);
    }

    /** Source-compatible constructor for existing standalone controller tests. */
    public InterviewEnhancementController(MaterialExcerptService excerptService, PracticeDiffService diffService) {
        this(excerptService, diffService, new InterviewGapCourseLinkService(null));
    }

    private static long requireOwner(HttpServletRequest req) {
        Object value = req.getAttribute("pf_user_id");
        if (!(value instanceof Number num)) {
            throw ApiError.unauthorized();
        }
        return num.longValue();
    }

    @PostMapping("/material-excerpts")
    public Map<String, Object> materialExcerpts(
            @PathVariable String mediaId,
            @RequestBody MaterialExcerptsRequest input,
            HttpServletRequest req) {
        long ownerId = requireOwner(req);
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return excerptService.previewForOwnedMedia(
                ownerId, mediaId, input.questionText(), input.materialId(), input.maxUtf8Bytes());
    }

    @PostMapping("/practice-diff")
    public Map<String, Object> practiceDiff(
            @PathVariable String mediaId,
            @RequestBody PracticeDiffRequest input,
            HttpServletRequest req) {
        long ownerId = requireOwner(req);
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return diffService.compareForOwnedMedia(
                ownerId,
                mediaId,
                input.questionId(),
                input.originalAnswer(),
                input.revisedAnswer(),
                input.gaps());
    }

    @PostMapping("/gap-course-links")
    public Map<String, Object> gapCourseLinks(
            @PathVariable String mediaId,
            @RequestBody GapCourseLinksRequest input,
            HttpServletRequest req) {
        long ownerId = requireOwner(req);
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return gapCourseLinks.findForOwnedMedia(ownerId, mediaId, input.questionId(), input.questionText(),
                input.gaps(), input.maxResults());
    }

    @GetMapping("/questions/{questionId}/repractice-context")
    public Map<String, Object> repracticeContext(
            @PathVariable String mediaId,
            @PathVariable String questionId,
            HttpServletRequest req) {
        return gapRepractice.contextForOwnedMedia(requireOwner(req), mediaId, questionId);
    }

    @PostMapping("/questions/{questionId}/repractice-check")
    public Map<String, Object> repracticeCheck(
            @PathVariable String mediaId,
            @PathVariable String questionId,
            @RequestBody RepracticeCheckBody input,
            HttpServletRequest req) {
        long ownerId = requireOwner(req);
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return gapRepractice.checkForOwnedMedia(
                ownerId,
                mediaId,
                questionId,
                input.revised_answer(),
                input.original_answer(),
                input.gaps(),
                input.card_ids());
    }
}
