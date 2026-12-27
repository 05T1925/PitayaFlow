-- S9-03: Multi-admin RBAC, MySQL 8.4 FULLTEXT ngram global search,
-- Comment Watch P1-B priority/risk tags, and creator/learner notifications.

-- 1. Lift the legacy V2 single-admin constraint so multiple administrators can be managed via RBAC.
ALTER TABLE pf_user
    DROP INDEX uk_one_admin,
    DROP COLUMN admin_slot;

-- 2. MySQL 8.4 native FULLTEXT ngram indexes for bilingual full-text search without external ES clusters.
ALTER TABLE pf_public_video
    ADD FULLTEXT INDEX ft_pf_public_video_title (title) WITH PARSER ngram;

ALTER TABLE pf_video_segment
    ADD FULLTEXT INDEX ft_pf_video_segment_text (text_content) WITH PARSER ngram;

-- 3. Comment Watch P1-B priority scoring and explicit risk-reason tagging.
ALTER TABLE pf_comment_watch_item
    ADD COLUMN priority_score INT NOT NULL DEFAULT 50 AFTER secondary_reason,
    ADD COLUMN risk_reason VARCHAR(64) NULL AFTER priority_score,
    ADD INDEX idx_pf_comment_watch_priority (author_id, video_id, status, priority_score, created_at);

-- 4. User & creator notifications (comment replies, follows, review completions).
CREATE TABLE pf_notification (
    id CHAR(36) NOT NULL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    kind VARCHAR(32) NOT NULL,
    title VARCHAR(160) NOT NULL,
    body VARCHAR(400) NULL,
    target_url VARCHAR(255) NULL,
    read_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CONSTRAINT fk_pf_notification_user FOREIGN KEY (user_id) REFERENCES pf_user(id) ON DELETE CASCADE,
    INDEX idx_pf_notification_user_unread (user_id, read_at, created_at)
);
