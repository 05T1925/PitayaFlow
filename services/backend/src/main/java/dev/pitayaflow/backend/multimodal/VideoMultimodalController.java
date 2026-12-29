package dev.pitayaflow.backend.multimodal;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** REST entry points for time-aligned context and four-mode structured reports. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping({"/api/v1/videos", "/api/v1/public/videos"})
public final class VideoMultimodalController {
    public record ModeReportRequest(@JsonAlias({"raw_mode", "rawMode"}) String mode, String goal) {}
    public record RevisionRequest(String feedback) {}
    public record AnalysisRequest(String goal, String mode) {}

    private final TemporalVideoContextService contextService;
    private final VideoModeReportService reportService;
    private final VideoAgentLoopService agentLoop;

    @Autowired
    public VideoMultimodalController(
            TemporalVideoContextService contextService, VideoModeReportService reportService,
            VideoAgentLoopService agentLoop) {
        this.contextService = contextService;
        this.reportService = reportService;
        this.agentLoop = agentLoop;
    }

    public VideoMultimodalController(TemporalVideoContextService contextService, VideoModeReportService reportService) {
        this(contextService, reportService, null);
    }

    @GetMapping("/{videoId}/context")
    public TemporalVideoContext context(@PathVariable String videoId, HttpServletRequest request) {
        return contextService.assembleContext(videoId, viewerId(request));
    }

    @PostMapping("/{videoId}/mode-reports")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> generate(
            @PathVariable String videoId, @RequestBody ModeReportRequest input, HttpServletRequest request) {
        if (input == null) throw ApiError.bad("request body is required");
        Long requester = viewerId(request);
        if (requester == null) throw ApiError.unauthorized();
        return reportService.generateReport(videoId, requester, input.mode(), input.goal());
    }

    @GetMapping("/{videoId}/mode-reports")
    public List<Map<String, Object>> list(@PathVariable String videoId, HttpServletRequest request) {
        return reportService.listReports(videoId, viewerId(request));
    }

    @GetMapping("/{videoId}/mode-reports/{reportId}")
    public Map<String, Object> detail(@PathVariable String videoId, @PathVariable String reportId,
            HttpServletRequest request) {
        return reportService.detail(videoId, viewerId(request), reportId);
    }

    @PostMapping("/{videoId}/mode-reports/{reportId}/revise")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> revise(@PathVariable String videoId, @PathVariable String reportId,
            @RequestBody RevisionRequest input, HttpServletRequest request) {
        Long requester = viewerId(request);
        if (requester == null) throw ApiError.unauthorized();
        if (input == null) throw ApiError.bad("request body is required");
        return reportService.revise(videoId, requester, reportId, input.feedback());
    }

    @PostMapping("/{videoId}/analysis")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> analyze(
            @PathVariable String videoId, @RequestBody AnalysisRequest input, HttpServletRequest request) {
        if (input == null || agentLoop == null) {
            throw ApiError.bad("request body is required");
        }
        Long viewerId = viewerId(request);
        if (viewerId == null) {
            throw ApiError.unauthorized();
        }
        return agentLoop.analyze(videoId, viewerId, input.goal(), input.mode());
    }

    @GetMapping("/{videoId}/analysis/runs")
    public List<Map<String, Object>> analysisRuns(
            @PathVariable String videoId,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize,
            HttpServletRequest request) {
        if (agentLoop == null) {
            throw ApiError.serviceUnavailable("video analysis is unavailable");
        }
        Long viewerId = viewerId(request);
        if (viewerId == null) {
            throw ApiError.unauthorized();
        }
        return agentLoop.listRuns(videoId, viewerId, page, pageSize);
    }

    private static Long viewerId(HttpServletRequest request) {
        Object value = request.getAttribute("pf_user_id");
        return value instanceof Number number ? number.longValue() : null;
    }
}
