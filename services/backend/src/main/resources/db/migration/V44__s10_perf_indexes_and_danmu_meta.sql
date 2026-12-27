-- S10-01: High-impact performance indexes eliminating full-table scans & filesorts,
-- plus Bilibili-style danmaku styling metadata (color + display mode).

-- 1. Eliminate full-table scan on comment rate-limit check (SELECT COUNT(*) WHERE author_id=? AND created_at>=...)
ALTER TABLE pf_video_comment
    ADD INDEX idx_pf_comment_author_created (author_id, created_at);

-- 2. Eliminate filesort on author feedback / recent danmaku sampling (WHERE video_id=? AND source_version=? ORDER BY created_at DESC, id DESC)
ALTER TABLE pf_video_danmu
    ADD INDEX idx_pf_danmu_video_ver_created (video_id, source_version, created_at, id),
    ADD COLUMN color VARCHAR(16) NOT NULL DEFAULT '#FFFFFF' AFTER text_content,
    ADD COLUMN mode VARCHAR(16) NOT NULL DEFAULT 'scroll' AFTER color;

-- 3. Eliminate filesort on default notification inbox (WHERE user_id=? ORDER BY created_at DESC)
ALTER TABLE pf_notification
    ADD INDEX idx_pf_notification_user_created (user_id, created_at);
