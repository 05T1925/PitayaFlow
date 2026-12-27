package dev.pitayaflow.backend.upload;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/uploads/sessions")
public final class ChunkUploadController {
    public record InitRequest(
            String filename,
            @JsonAlias("content_type") String contentType,
            @JsonAlias("total_size") Long totalSize,
            @JsonAlias("chunk_size") Integer chunkSize,
            @JsonAlias("manifest_sha256") String manifestSha256) {}

    public record CompleteRequest(
            @JsonAlias({"fence_token", "expectedFenceToken", "expected_fence_token"}) Long fenceToken) {}

    private final ChunkUploadService uploads;

    public ChunkUploadController(ChunkUploadService uploads) {
        this.uploads = uploads;
    }

    private static long owner(HttpServletRequest req) {
        return (long) req.getAttribute("pf_user_id");
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> init(@RequestBody InitRequest input, HttpServletRequest req) {
        if (input == null || input.totalSize() == null) {
            throw ApiError.bad("total_size is required");
        }
        return uploads.initSession(owner(req), input.filename(), input.contentType(), input.totalSize(), input.chunkSize(), input.manifestSha256());
    }

    @GetMapping("/{uploadId}")
    public Map<String, Object> get(@PathVariable String uploadId, HttpServletRequest req) {
        return uploads.getSession(owner(req), uploadId);
    }

    @PutMapping("/{uploadId}/chunks/{index}")
    public Map<String, Object> uploadChunk(
            @PathVariable String uploadId,
            @PathVariable int index,
            HttpServletRequest req) throws IOException {
        long owner = owner(req);
        int expected = uploads.expectedChunkSize(owner, uploadId, index);
        long declared = req.getContentLengthLong();
        if (declared >= 0 && declared != expected) throw ApiError.bad("UPLOAD_CHUNK_INVALID");
        // Do not let an unbounded HTTP message converter materialize a chunked body.
        byte[] payload = req.getInputStream().readNBytes(expected + 1);
        if (payload.length != expected) throw ApiError.bad("UPLOAD_CHUNK_INVALID");
        return uploads.uploadChunk(owner, uploadId, index, payload);
    }

    @PostMapping("/{uploadId}/complete")
    public Map<String, Object> complete(
            @PathVariable String uploadId,
            @RequestBody CompleteRequest input,
            HttpServletRequest req) {
        if (input == null || input.fenceToken() == null) {
            throw ApiError.bad("fence_token is required");
        }
        return uploads.completeSession(owner(req), uploadId, input.fenceToken());
    }

    @DeleteMapping("/{uploadId}")
    public Map<String, Object> abort(@PathVariable String uploadId, HttpServletRequest req) {
        return uploads.abortSession(owner(req), uploadId);
    }
}
