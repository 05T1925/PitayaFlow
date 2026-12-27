package dev.pitayaflow.backend.visual;

import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Exposes owner-triggered visual keyframe extraction (dHash + optional OCR) and public keyframe listing. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/videos")
public final class VideoVisualController {
    private final VideoVisualPipelineService visualPipeline;

    @Autowired
    public VideoVisualController(VideoVisualPipelineService visualPipeline) {
        this.visualPipeline = visualPipeline;
    }

    @PostMapping("/{videoId}/visual-index")
    public Map<String, Object> extractVisualIndex(
            @PathVariable String videoId,
            @RequestParam(required = false) Long sourceVersion,
            @RequestParam(defaultValue = "48") int maxFrames,
            HttpServletRequest request) throws Exception {
        Object id = request.getAttribute("pf_user_id");
        if (!(id instanceof Number num) || num.longValue() <= 0) {
            throw ApiError.unauthorized();
        }
        return visualPipeline.extractAndIndexVideo(num.longValue(), videoId, sourceVersion, maxFrames);
    }

    @GetMapping("/{videoId}/keyframes")
    public Map<String, Object> listKeyframes(
            @PathVariable String videoId,
            @RequestParam(required = false) @Nullable Long sourceVersion) {
        return visualPipeline.listKeyframes(videoId, sourceVersion);
    }
}
