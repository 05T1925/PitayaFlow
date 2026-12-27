package dev.pitayaflow.backend;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Admin-only HTTP adapter for inspecting and replaying dead-lettered transactional outbox rows. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/admin/outbox")
final class OutboxAdminController {
    private final OutboxAdminService outboxAdmin;

    OutboxAdminController(OutboxAdminService outboxAdmin) {
        this.outboxAdmin = outboxAdmin;
    }

    @GetMapping("/dead-letters")
    Map<String, Object> listDeadLetters(
            @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest request) {
        return outboxAdmin.listDeadLetters(requireUser(request), limit);
    }

    @PostMapping("/{outboxId}/replay")
    Map<String, Object> replayDeadLetter(
            @PathVariable long outboxId,
            HttpServletRequest request) {
        return outboxAdmin.replayDeadLetter(requireUser(request), outboxId);
    }

    private static long requireUser(HttpServletRequest request) {
        Object id = request.getAttribute("pf_user_id");
        if (id instanceof Number num && num.longValue() > 0) {
            return num.longValue();
        }
        throw ApiError.unauthorized();
    }
}
