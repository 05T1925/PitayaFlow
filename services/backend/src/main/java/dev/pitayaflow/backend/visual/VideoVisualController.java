package dev.pitayaflow.backend.visual;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Exposes owner-triggered visual keyframe extraction (dHash + optional OCR), public keyframe listing, and ETag-cached JPEG thumbnails. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1")
public final class VideoVisualController {
    private final VideoVisualPipelineService visualPipeline;
    @Nullable
    private final PitayaMetrics metrics;

    @Autowired
    public VideoVisualController(
            VideoVisualPipelineService visualPipeline,
            @Nullable PitayaMetrics metrics) {
        this.visualPipeline = visualPipeline;
        this.metrics = metrics;
    }

    public VideoVisualController(VideoVisualPipelineService visualPipeline) {
        this(visualPipeline, null);
    }

    @PostMapping("/videos/{videoId}/visual-index")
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

    @GetMapping({"/videos/{videoId}/keyframes", "/public/videos/{videoId}/keyframes"})
    public Map<String, Object> listKeyframes(
            @PathVariable String videoId,
            @RequestParam(required = false) @Nullable Long sourceVersion) {
        return visualPipeline.listKeyframes(videoId, sourceVersion);
    }

    @GetMapping({"/videos/{videoId}/keyframes/{unitId}/image", "/public/videos/{videoId}/keyframes/{unitId}/image"})
    public ResponseEntity<byte[]> keyframeImage(
            @PathVariable String videoId,
            @PathVariable String unitId,
            @RequestParam(required = false) @Nullable Long sourceVersion,
            @RequestHeader(value = "If-None-Match", required = false) @Nullable String ifNoneMatch) {
        if (ifNoneMatch != null && !ifNoneMatch.isBlank()) {
            Optional<String> etagOpt = visualPipeline.resolvePublishedKeyframeEtag(videoId, unitId, sourceVersion);
            if (etagOpt.isPresent() && matchesIfNoneMatch(ifNoneMatch, etagOpt.get())) {
                if (metrics != null) {
                    metrics.recordKeyframeEtag(true);
                }
                return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                        .eTag(etagOpt.get())
                        .header(HttpHeaders.CACHE_CONTROL, "private, max-age=300, must-revalidate")
                        .build();
            }
        }
        VideoVisualPipelineService.KeyframeThumbnail thumb =
                visualPipeline.loadPublishedKeyframeThumbnail(videoId, unitId, sourceVersion);
        if (metrics != null) {
            metrics.recordKeyframeEtag(false);
        }
        return ResponseEntity.ok()
                .eTag(thumb.etag())
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=300, must-revalidate")
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                .contentType(MediaType.IMAGE_JPEG)
                .contentLength(thumb.jpegBytes().length)
                .body(thumb.jpegBytes());
    }

    /** RFC 9110 weak/multi-value If-None-Match comparison. */
    public static boolean matchesIfNoneMatch(@Nullable String header, String strongEtag) {
        if (header == null || header.isBlank() || strongEtag == null || strongEtag.isBlank()) {
            return false;
        }
        String trimmed = header.trim();
        if ("*".equals(trimmed)) {
            return true;
        }
        for (String part : trimmed.split(",")) {
            String candidate = part.trim();
            if (candidate.startsWith("W/")) {
                candidate = candidate.substring(2).trim();
            }
            if (strongEtag.equals(candidate)) {
                return true;
            }
        }
        return false;
    }
}
