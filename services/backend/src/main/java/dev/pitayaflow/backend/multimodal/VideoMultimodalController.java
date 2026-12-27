package dev.pitayaflow.backend.multimodal;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** REST entry points for time-aligned context and four-mode structured reports. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/videos")
public final class VideoMultimodalController {
    public record ModeReportRequest(@JsonAlias({"raw_mode", "rawMode"}) String mode, String goal) {}

    private final TemporalVideoContextService contextService;
    private final VideoModeReportService reportService;

    public VideoMultimodalController(TemporalVideoContextService contextService, VideoModeReportService reportService) {
        this.contextService = contextService;
        this.reportService = reportService;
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
        return reportService.generateReport(videoId, viewerId(request), input.mode(), input.goal());
    }

    @GetMapping("/{videoId}/mode-reports")
    public List<Map<String, Object>> list(@PathVariable String videoId, HttpServletRequest request) {
        return reportService.listReports(videoId, viewerId(request));
    }

    private static Long viewerId(HttpServletRequest request) {
        Object value = request.getAttribute("pf_user_id");
        return value instanceof Number number ? number.longValue() : null;
    }
}
