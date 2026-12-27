package dev.pitayaflow.backend.assistant;

import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Exposes multi-turn companion assistant chat and owner-isolated persistent session management. */
@RestController
@RequestMapping("/api/v1/companion")
public final class CompanionAssistantController {
    private final CompanionAssistantService companion;

    public CompanionAssistantController(CompanionAssistantService companion) {
        this.companion = companion;
    }

    public record ChatBody(
            String message,
            @Nullable String video_id,
            @Nullable Long source_version,
            @Nullable String media_id,
            @Nullable Long played_ms,
            @Nullable List<Map<String, String>> history,
            @Nullable String session_id,
            @Nullable Boolean persist) {}

    @PostMapping("/chat")
    public Map<String, Object> chat(@RequestBody ChatBody body, HttpServletRequest request) {
        long uid = requireUser(request);
        return companion.chat(uid, new CompanionAssistantService.ChatRequest(
                body == null ? null : body.message(),
                body == null ? null : body.video_id(),
                body == null ? null : body.source_version(),
                body == null ? null : body.media_id(),
                body == null ? null : body.played_ms(),
                body == null ? null : body.history(),
                body == null ? null : body.session_id(),
                body == null ? null : body.persist()));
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

    @DeleteMapping("/sessions/{sessionId}")
    public Map<String, Object> deleteSession(@PathVariable String sessionId, HttpServletRequest request) {
        return companion.deleteSession(requireUser(request), sessionId);
    }

    private static long requireUser(HttpServletRequest request) {
        Object id = request.getAttribute("pf_user_id");
        if (!(id instanceof Number num) || num.longValue() <= 0) {
            throw ApiError.unauthorized();
        }
        return num.longValue();
    }
}
