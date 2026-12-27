-- Batch 3: Creator comment-watch triage configuration, inbox items with 10s cross-refresh
-- batch undo metadata, and audience feedback reports (strictly creator-owned).

CREATE TABLE pf_comment_watch_config (
    author_id BIGINT NOT NULL,
    video_id CHAR(36) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    auto_clear_chatter BOOLEAN NOT NULL DEFAULT FALSE,
    praise_reply_pool_json TEXT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (author_id, video_id)
);

CREATE TABLE pf_comment_watch_item (
    id CHAR(36) NOT NULL PRIMARY KEY,
    video_id CHAR(36) NOT NULL,
    author_id BIGINT NOT NULL,
    comment_id CHAR(36) NOT NULL,
    lane VARCHAR(24) NOT NULL,
    primary_reason VARCHAR(64) NOT NULL,
    secondary_reason VARCHAR(64) NULL,
    guard_flags_json TEXT NULL,
    draft_reply VARCHAR(1000) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    batch_key VARCHAR(64) NULL,
    undo_expires_at DATETIME(3) NULL,
    published_comment_id CHAR(36) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_pf_comment_watch_comment (comment_id),
    INDEX idx_pf_comment_watch_author_video (author_id, video_id, status, created_at),
    INDEX idx_pf_comment_watch_batch (author_id, batch_key)
);

CREATE TABLE pf_creator_feedback_report (
    id CHAR(36) NOT NULL PRIMARY KEY,
    video_id CHAR(36) NOT NULL,
    author_id BIGINT NOT NULL,
    source_version BIGINT NOT NULL,
    total_danmu INT NOT NULL DEFAULT 0,
    total_comments INT NOT NULL DEFAULT 0,
    question_clusters_json MEDIUMTEXT NOT NULL,
    summary_markdown MEDIUMTEXT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    INDEX idx_pf_creator_feedback_author_video (author_id, video_id, created_at)
);
