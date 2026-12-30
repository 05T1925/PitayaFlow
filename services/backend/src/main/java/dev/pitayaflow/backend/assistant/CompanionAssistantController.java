package dev.pitayaflow.backend.assistant;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Exposes multi-turn companion assistant chat (JSON + SSE stream) and owner-isolated persistent session management. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/companion")
public final class CompanionAssistantController {
    private final CompanionAssistantService companion;
    private final CourseComparisonService comparisons;

    public CompanionAssistantController(CompanionAssistantService companion, CourseComparisonService comparisons) {
        this.companion = companion;
        this.comparisons = comparisons;
    }

    public record ChatBody(
            String message,
            @Nullable String video_id,
            @Nullable Long source_version,
            @Nullable String media_id,
            @JsonAlias("playback_ms") @Nullable Long played_ms,
            @Nullable List<Map<String, String>> history,
            @Nullable String session_id,
            @Nullable Boolean persist,
            @Nullable Long focus_start_ms,
            @Nullable Long focus_end_ms,
            @Nullable Long expected_turn_seq) {}

    public record CompareCoursesBody(String left_video_id, String right_video_id, String topic,
            @Nullable Long left_source_version, @Nullable Long right_source_version) {}

    @PostMapping("/compare-courses")
    public CourseComparisonService.Comparison compareCourses(@RequestBody CompareCoursesBody body,
            HttpServletRequest request) {
        long ownerId = requireUser(request);
        return comparisons.compareCourses(ownerId, body.left_video_id(), body.right_video_id(), body.topic(),
                body.left_source_version(), body.right_source_version());
    }

    public record RenameSessionBody(String title) {}

    @PostMapping("/chat")
    public Map<String, Object> chat(@RequestBody ChatBody body, HttpServletRequest request) {
        long uid = requireUser(request);
        return companion.chat(uid, toChatRequest(body));
    }

    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody ChatBody body, HttpServletRequest request) {
        long uid = requireUser(request);
        return companion.chatStream(uid, toChatRequest(body));
    }

    @GetMapping("/sessions")
    public Map<String, Object> listSessions(
            @RequestParam(required = false) @Nullable String videoId,
            @RequestParam(required = false) @Nullable String mediaId,
            HttpServletRequest request) {
        return companion.listSessions(requireUser(request), videoId, mediaId);
    }

    @GetMapping("/sessions/{sessionId}")
    public Map<String, Object> getSession(@PathVariable String sessionId, HttpServletRequest request) {
        return companion.getSession(requireUser(request), sessionId);
    }

    @PatchMapping("/sessions/{sessionId}")
    public Map<String, Object> renameSession(
            @PathVariable String sessionId,
            @RequestBody RenameSessionBody body,
            HttpServletRequest request) {
        return companion.renameSession(requireUser(request), sessionId, body == null ? "" : body.title());
    }

    @DeleteMapping("/sessions/{sessionId}")
    public Map<String, Object> deleteSession(@PathVariable String sessionId, HttpServletRequest request) {
        return companion.deleteSession(requireUser(request), sessionId);
    }

    private static CompanionAssistantService.ChatRequest toChatRequest(@Nullable ChatBody body) {
        return new CompanionAssistantService.ChatRequest(
                body == null ? null : body.message(),
                body == null ? null : body.video_id(),
                body == null ? null : body.source_version(),
                body == null ? null : body.media_id(),
                body == null ? null : body.played_ms(),
                body == null ? null : body.history(),
                body == null ? null : body.session_id(),
                body == null ? null : body.persist(),
                body == null ? null : body.focus_start_ms(),
                body == null ? null : body.focus_end_ms(),
                body == null ? null : body.expected_turn_seq());
    }

    private static long requireUser(HttpServletRequest request) {
        Object id = request.getAttribute("pf_user_id");
        if (!(id instanceof Number num) || num.longValue() <= 0) {
            throw ApiError.unauthorized();
        }
        return num.longValue();
    }
}
