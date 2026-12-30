package dev.pitayaflow.backend.watch;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Creator-only REST endpoints for comment watch triage, batch undo, and audience feedback reports. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/creator/watch")
public final class CommentWatchController {
    public record WatchConfigRequest(
            @Nullable Boolean enabled,
            @JsonAlias({"auto_clear_chatter", "autoClearChatter"}) @Nullable Boolean autoClearChatter,
            @JsonAlias({"praise_reply_pool", "praiseReplyPool"}) @Nullable List<String> praiseReplyPool) {}

    public record BatchActionRequest(
            String action,
            @JsonAlias({"item_ids", "itemIds"}) List<String> itemIds,
            @JsonAlias({"reply_override", "replyOverride"}) @Nullable String replyOverride,
            @JsonAlias({"reply_overrides", "replyOverrides"}) @Nullable Map<String, String> replyOverrides,
            @JsonAlias({"review_revisions", "reviewRevisions"}) @Nullable Map<String, String> reviewRevisions) {}

    public record FocusFeedbackBody(
            @JsonAlias({"focus_query", "focusQuery"}) @Nullable String focus_query,
            @JsonAlias({"snapshot_id", "snapshotId"}) @Nullable String snapshot_id,
            @JsonAlias({"max_items", "maxItems"}) @Nullable Integer max_items) {}

    private final CommentWatchService watch;
    @Nullable
    private final FeedbackFocusService feedbackFocus;

    public CommentWatchController(CommentWatchService watch) {
        this(watch, null);
    }

    @Autowired
    public CommentWatchController(CommentWatchService watch, FeedbackFocusService feedbackFocus) {
        this.watch = watch;
        this.feedbackFocus = feedbackFocus;
    }

    private static long requireCreator(HttpServletRequest req) {
        Object value = req.getAttribute("pf_user_id");
        if (!(value instanceof Number num)) {
            throw ApiError.unauthorized();
        }
        return num.longValue();
    }

    @GetMapping("/portal")
    public Map<String, Object> portal(HttpServletRequest req) {
        return watch.portal(requireCreator(req));
    }

    @PutMapping("/videos/{videoId}/config")
    public Map<String, Object> updateConfig(
            @PathVariable String videoId,
            @RequestBody WatchConfigRequest input,
            HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return watch.updateConfig(
                requireCreator(req),
                videoId,
                input.enabled(),
                input.autoClearChatter(),
                input.praiseReplyPool());
    }

    @GetMapping("/videos/{videoId}/items")
    public Map<String, Object> listItems(
            @PathVariable String videoId,
            @RequestParam(required = false) String lane,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String cursor,
            HttpServletRequest req) {
        return watch.listItems(requireCreator(req), videoId, lane, status, cursor);
    }

    @PostMapping("/videos/{videoId}/items/{itemId}/regenerate-draft")
    public Map<String, Object> regenerateDraft(
            @PathVariable String videoId,
            @PathVariable String itemId,
            HttpServletRequest req) {
        return watch.regenerateDraft(requireCreator(req), videoId, itemId);
    }

    @PostMapping("/videos/{videoId}/batch")
    public Map<String, Object> batchAction(
            @PathVariable String videoId,
            @RequestBody BatchActionRequest input,
            HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return watch.executeBatch(
                requireCreator(req),
                videoId,
                input.action(),
                input.itemIds(),
                input.replyOverride(),
                input.replyOverrides(), input.reviewRevisions());
    }

    @PostMapping("/batches/{batchKey}/undo")
    public Map<String, Object> undoBatch(
            @PathVariable String batchKey,
            HttpServletRequest req) {
        return watch.undoBatch(requireCreator(req), batchKey);
    }

    @PostMapping("/videos/{videoId}/feedback-report")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> generateFeedbackReport(
            @PathVariable String videoId,
            HttpServletRequest req, HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        return watch.generateFeedbackReport(requireCreator(req), videoId);
    }

    @GetMapping("/videos/{videoId}/feedback-report")
    public Map<String, Object> latestFeedbackReport(
            @PathVariable String videoId,
            HttpServletRequest req, HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        return watch.latestFeedbackReport(requireCreator(req), videoId);
    }

    @PostMapping("/videos/{videoId}/feedback-focus")
    public Map<String, Object> focusFeedback(
            @PathVariable String videoId,
            @RequestBody FocusFeedbackBody input,
            HttpServletRequest req,
            HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        if (input == null) {
            throw ApiError.bad("WATCH_INPUT_INVALID");
        }
        if (feedbackFocus == null) {
            throw ApiError.serviceUnavailable("SERVICE_UNAVAILABLE");
        }
        return feedbackFocus.focusFeedback(
                requireCreator(req),
                videoId,
                input.focus_query(),
                input.snapshot_id(),
                input.max_items());
    }
}

/** Download endpoint kept on the video resource path for creator tooling integrations. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
final class VideoFeedbackExportController {
    private final CommentWatchService watch;

    VideoFeedbackExportController(CommentWatchService watch) {
        this.watch = watch;
    }

    @GetMapping("/api/v1/videos/{videoId}/watch/feedback-report/export.html")
    ResponseEntity<String> export(@PathVariable String videoId, @RequestParam(required = false) String reportId,
            HttpServletRequest request) {
        Object value = request.getAttribute("pf_user_id");
        if (!(value instanceof Number creator)) throw ApiError.unauthorized();
        String html = watch.feedbackReportHtml(creator.longValue(), videoId, reportId);
        String safeId = videoId == null ? "video" : videoId.replaceAll("[^a-zA-Z0-9_-]", "");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("Content-Security-Policy",
                        "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"feedback-" + safeId + ".html\"")
                .contentType(new MediaType("text", "html", java.nio.charset.StandardCharsets.UTF_8))
                .body(html);
    }
}
