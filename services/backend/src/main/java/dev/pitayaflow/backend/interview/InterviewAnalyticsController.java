package dev.pitayaflow.backend.interview;

import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1")
public final class InterviewAnalyticsController {
    private final InterviewAnalyticsService analytics;

    public InterviewAnalyticsController(InterviewAnalyticsService analytics) {
        this.analytics = analytics;
    }

    @GetMapping("/media/{mediaId}/speech-flow")
    public Map<String, Object> speechFlow(@PathVariable String mediaId, HttpServletRequest request) {
        return analytics.speechFlow(requireUser(request), mediaId);
    }

    @GetMapping("/analytics/weakness-radar")
    public Map<String, Object> weaknessRadar(HttpServletRequest request) {
        return analytics.weaknessRadar(requireUser(request));
    }

    @GetMapping("/analytics/study-plan")
    public Map<String, Object> studyPlan(HttpServletRequest request) {
        return analytics.studyPlan(requireUser(request));
    }

    private static long requireUser(HttpServletRequest request) {
        Object id = request.getAttribute("pf_user_id");
        if (id instanceof Number num && num.longValue() > 0) {
            return num.longValue();
        }
        throw ApiError.unauthorized();
    }
}
