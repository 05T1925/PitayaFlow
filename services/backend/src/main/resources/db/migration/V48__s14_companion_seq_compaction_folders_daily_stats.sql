-- S14: Monotonic companion message sequence + session compaction summary + memory provenance,
-- user-level memory toggle & memory priority/expiry, custom favorite folders,
-- comment edit timestamp, danmaku moderation reports, and 7-day creator daily analytics.

ALTER TABLE pf_companion_message
    ADD COLUMN turn_seq INT NOT NULL DEFAULT 0 AFTER role,
    ADD COLUMN memory_refs_json TEXT NULL AFTER citations_json,
    ADD INDEX idx_pf_comp_msg_session_seq (session_id, turn_seq, id);

ALTER TABLE pf_companion_session
    ADD COLUMN summary_text TEXT NULL AFTER last_attempt_id,
    ADD COLUMN summary_through_seq INT NOT NULL DEFAULT 0 AFTER summary_text;

ALTER TABLE pf_memory_item
    ADD COLUMN priority VARCHAR(16) NOT NULL DEFAULT 'ON_DEMAND' AFTER status,
    ADD COLUMN expires_at DATETIME(3) NULL AFTER last_recalled_at,
    ADD INDEX idx_pf_memory_owner_priority (owner_id, status, priority, updated_at DESC);

ALTER TABLE pf_user
    ADD COLUMN memory_enabled TINYINT(1) NOT NULL DEFAULT 1 AFTER bio;

ALTER TABLE pf_video_comment
    ADD COLUMN edited_at DATETIME(3) NULL AFTER updated_at;

CREATE TABLE IF NOT EXISTS pf_favorite_folder (
    id CHAR(36) NOT NULL PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    name VARCHAR(64) NOT NULL,
    description VARCHAR(240) NULL,
    is_default TINYINT(1) NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT fk_fav_folder_owner FOREIGN KEY (owner_id) REFERENCES pf_user(id) ON DELETE CASCADE,
    UNIQUE KEY uk_pf_fav_folder_owner_name (owner_id, name),
    INDEX idx_pf_fav_folder_owner_created (owner_id, created_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pf_favorite_folder_item (
    folder_id CHAR(36) NOT NULL,
    video_id CHAR(36) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (folder_id, video_id),
    INDEX idx_pf_fav_item_video (video_id),
    INDEX idx_pf_fav_item_folder_created (folder_id, created_at DESC),
    CONSTRAINT fk_fav_item_folder FOREIGN KEY (folder_id) REFERENCES pf_favorite_folder(id) ON DELETE CASCADE,
    CONSTRAINT fk_fav_item_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pf_video_danmu_report (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    danmu_id BIGINT NOT NULL,
    video_id CHAR(36) NOT NULL,
    reporter_id BIGINT NOT NULL,
    reason VARCHAR(120) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_pf_danmu_report_dedup (danmu_id, reporter_id),
    INDEX idx_pf_danmu_report_video_status (video_id, status, created_at DESC),
    CONSTRAINT fk_danmu_report_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id) ON DELETE CASCADE,
    CONSTRAINT fk_danmu_report_user FOREIGN KEY (reporter_id) REFERENCES pf_user(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pf_video_daily_stats (
    video_id CHAR(36) NOT NULL,
    stat_date DATE NOT NULL,
    play_count BIGINT NOT NULL DEFAULT 0,
    danmu_count BIGINT NOT NULL DEFAULT 0,
    comment_count BIGINT NOT NULL DEFAULT 0,
    like_count BIGINT NOT NULL DEFAULT 0,
    favorite_count BIGINT NOT NULL DEFAULT 0,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (video_id, stat_date),
    INDEX idx_pf_daily_stats_date_video (stat_date DESC, video_id),
    CONSTRAINT fk_daily_stats_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
