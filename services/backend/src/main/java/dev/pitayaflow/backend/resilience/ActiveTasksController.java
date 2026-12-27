package dev.pitayaflow.backend.resilience;

import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/tasks")
public final class ActiveTasksController {
    private final ActiveTasksService activeTasks;

    public ActiveTasksController(ActiveTasksService activeTasks) {
        this.activeTasks = activeTasks;
    }

    private static long owner(HttpServletRequest req) {
        Object value = req.getAttribute("pf_user_id");
        if (!(value instanceof Long id)) {
            throw ApiError.unauthorized();
        }
        return id;
    }

    @GetMapping("/active")
    public Map<String, Object> active(HttpServletRequest req) {
        return activeTasks.snapshot(owner(req));
    }

    @PostMapping("/{taskId}/detach")
    public Map<String, Object> detach(@PathVariable String taskId, HttpServletRequest req) {
        return activeTasks.detach(owner(req), taskId);
    }
}
