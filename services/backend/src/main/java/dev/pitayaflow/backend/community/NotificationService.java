package dev.pitayaflow.backend.community;

import dev.pitayaflow.backend.ApiError;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/** Owner-scoped notification inbox for creator replies, followers, and async task completions. */
@Service
public final class NotificationService {
    private final JdbcTemplate db;

    @Autowired
    public NotificationService(JdbcTemplate db) {
        this.db = db;
    }

    public String notifyUser(long userId, String kind, String title, @Nullable String body, @Nullable String targetUrl) {
        if (userId <= 0 || kind == null || kind.isBlank() || title == null || title.isBlank()) {
            return "";
        }
        String id = UUID.randomUUID().toString();
        String safeTitle = clip(title.strip(), 160);
        String safeBody = body == null ? null : clip(body.strip(), 400);
        String safeUrl = targetUrl == null ? null : clip(targetUrl.strip(), 255);
        db.update(
                "INSERT INTO pf_notification(id, user_id, kind, title, body, target_url) VALUES(?, ?, ?, ?, ?, ?)",
                id, userId, clip(kind.trim(), 32), safeTitle, safeBody, safeUrl);
        return id;
    }

    public Map<String, Object> listForUser(long userId, boolean unreadOnly, int rawLimit) {
        int limit = Math.clamp(rawLimit <= 0 ? 30 : rawLimit, 1, 100);
        String sql = unreadOnly
                ? "SELECT id, kind, title, body, target_url, read_at, created_at FROM pf_notification "
                        + "WHERE user_id = ? AND read_at IS NULL ORDER BY created_at DESC LIMIT ?"
                : "SELECT id, kind, title, body, target_url, read_at, created_at FROM pf_notification "
                        + "WHERE user_id = ? ORDER BY created_at DESC LIMIT ?";
        List<Map<String, Object>> items = db.queryForList(sql, userId, limit);
        Integer unread = db.queryForObject(
                "SELECT COUNT(*) FROM pf_notification WHERE user_id = ? AND read_at IS NULL",
                Integer.class, userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unread_count", unread == null ? 0 : unread);
        out.put("items", items);
        return out;
    }

    public Map<String, Object> markRead(long userId, String notificationId) {
        if (notificationId == null || notificationId.isBlank() || notificationId.length() > 36) {
            throw ApiError.missing();
        }
        int updated = db.update(
                "UPDATE pf_notification SET read_at = NOW(3) WHERE id = ? AND user_id = ? AND read_at IS NULL",
                notificationId.trim(), userId);
        if (updated != 1) {
            Integer exists = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_notification WHERE id = ? AND user_id = ?",
                    Integer.class, notificationId.trim(), userId);
            if (exists == null || exists != 1) {
                throw ApiError.missing();
            }
        }
        return Map.of("id", notificationId.trim(), "status", "READ");
    }

    public Map<String, Object> markAllRead(long userId) {
        int updated = db.update(
                "UPDATE pf_notification SET read_at = NOW(3) WHERE user_id = ? AND read_at IS NULL",
                userId);
        return Map.of("marked_read", updated);
    }

    private static String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }
}
