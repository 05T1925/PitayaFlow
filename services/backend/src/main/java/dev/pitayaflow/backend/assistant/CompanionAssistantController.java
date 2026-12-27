package dev.pitayaflow.backend.assistant;

import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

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
            @Nullable List<Map<String, String>> history) {}

    @PostMapping("/chat")
    public Map<String, Object> chat(@RequestBody ChatBody body, HttpServletRequest request) {
        Object id = request.getAttribute("pf_user_id");
        if (!(id instanceof Number num) || num.longValue() <= 0) {
            throw ApiError.unauthorized();
        }
        return companion.chat(num.longValue(), new CompanionAssistantService.ChatRequest(
                body == null ? null : body.message(),
                body == null ? null : body.video_id(),
                body == null ? null : body.source_version(),
                body == null ? null : body.media_id(),
                body == null ? null : body.played_ms(),
                body == null ? null : body.history()));
    }
}
