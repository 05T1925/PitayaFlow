package dev.pitayaflow.backend.community;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated notification center API for creators and learners. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/notifications")
public final class NotificationController {
    private final NotificationService notifications;

    @Autowired
    public NotificationController(NotificationService notifications) {
        this.notifications = notifications;
    }

    @GetMapping
    public Map<String, Object> list(
            @RequestParam(name = "unread_only", required = false, defaultValue = "false") boolean unreadOnly,
            @RequestParam(name = "limit", required = false, defaultValue = "30") int limit,
            HttpServletRequest request) {
        return notifications.listForUser((long) request.getAttribute("pf_user_id"), unreadOnly, limit);
    }

    @PostMapping("/{id}/read")
    public Map<String, Object> markRead(@PathVariable String id, HttpServletRequest request) {
        return notifications.markRead((long) request.getAttribute("pf_user_id"), id);
    }

    @PostMapping("/read-all")
    public Map<String, Object> markAllRead(HttpServletRequest request) {
        return notifications.markAllRead((long) request.getAttribute("pf_user_id"));
    }
}
