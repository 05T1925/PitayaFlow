package dev.pitayaflow.backend;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.upload.ChunkUploadController.CompleteRequest;
import dev.pitayaflow.backend.upload.ChunkUploadService;
import dev.pitayaflow.backend.visual.VisualOcrProvider;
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

/** Public submissions use their own intent and completion routes. Neither accepts private media ids. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/uploads")
final class DraftUploadController {
    record DraftRequest(String filename, @JsonAlias("content_type") String contentType,
                        @JsonAlias("total_size") long totalSize, @JsonAlias("chunk_size") Integer chunkSize,
                        @JsonAlias("manifest_sha256") String manifestSha256, String title, boolean rightsConfirmed) {}

    private final ChunkUploadService uploads;
    private final PublicVideoService videos;
    private final PublicVideoNarration narration;
    private final VisualOcrProvider ocr;

    DraftUploadController(ChunkUploadService uploads, PublicVideoService videos, PublicVideoNarration narration,
                          VisualOcrProvider ocr) {
        this.uploads = uploads;
        this.videos = videos;
        this.narration = narration;
        this.ocr = ocr;
    }

    @GetMapping("/capabilities")
    Map<String, Object> capabilities() {
        return Map.of("direct_bytes", MediaService.MAX_UPLOAD_BYTES,
                "chunked_bytes", uploads.maxTotalSize(), "duration_ms", MediaService.MAX_DURATION_MS,
                "private_formats", MediaService.FORMATS, "public_formats", List.of("MP4"),
                "private_asr_ms", DeepgramAsr.MAX_ASR_MILLIS, "course_asr_ms", narration.maxAllowedCourseDurationMs(),
                "ocr_configured", ocr.isConfigured());
    }

    @PostMapping("/sessions/public-video")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> init(@RequestBody DraftRequest input, HttpServletRequest request) {
        return uploads.initPublicDraft((long) request.getAttribute("pf_user_id"), input.filename(), input.contentType(),
                input.totalSize(), input.chunkSize(), input.manifestSha256(), input.title(), input.rightsConfirmed());
    }

    @PostMapping("/sessions/{uploadId}/public-video")
    Map<String, Object> complete(@PathVariable String uploadId, @RequestBody CompleteRequest input,
                                 HttpServletRequest request) {
        if (input.fenceToken() == null) throw ApiError.bad("fence_token is required");
        return uploads.completeSession((long) request.getAttribute("pf_user_id"), uploadId, input.fenceToken(), videos);
    }
}
