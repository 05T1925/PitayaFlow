package dev.pitayaflow.backend.narration;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Author-only read-only endpoint computing 120-minute long-course segmented narration window plans
 * and failed-window retry subsets without creating ASR jobs.
 */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/videos")
public final class NarrationPlanController {
    public record PlanRequest(
            @JsonAlias({"window_ms", "windowMs"}) @Nullable Long windowMs,
            @JsonAlias({"overlap_ms", "overlapMs"}) @Nullable Long overlapMs,
            @JsonAlias({"completed_indices", "completedIndices"}) @Nullable List<Integer> completedIndices) {}

    private final SegmentedNarrationPlanner planner;

    public NarrationPlanController(SegmentedNarrationPlanner planner) {
        this.planner = planner;
    }

    private static long requireAuthor(HttpServletRequest req) {
        Object value = req.getAttribute("pf_user_id");
        if (!(value instanceof Number num)) {
            throw ApiError.unauthorized();
        }
        return num.longValue();
    }

    @PostMapping("/{videoId}/narration-plan")
    public Map<String, Object> planNarration(
            @PathVariable String videoId,
            @RequestBody(required = false) @Nullable PlanRequest input,
            HttpServletRequest req) {
        long ownerId = requireAuthor(req);
        Long windowMs = input == null ? null : input.windowMs();
        Long overlapMs = input == null ? null : input.overlapMs();
        List<Integer> completed = input == null ? null : input.completedIndices();
        return planner.planForOwnedVideo(ownerId, videoId, windowMs, overlapMs, completed);
    }
}
