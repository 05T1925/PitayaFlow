-- S13: Materialized heat_score generated column + high-frequency covering indexes,
-- private interview FULLTEXT ngram search, memory recall stats, user profile bio,
-- and multi-part course series (playlists) tables.

ALTER TABLE pf_video_stats
    ADD COLUMN heat_score BIGINT GENERATED ALWAYS AS (play_total + danmu_count * 3) STORED NOT NULL AFTER comment_count,
    ADD INDEX idx_pf_video_stats_heat (heat_score DESC, video_id),
    ADD INDEX idx_pf_video_stats_plays (play_total DESC, video_id),
    ADD INDEX idx_pf_video_stats_danmu (danmu_count DESC, video_id);

ALTER TABLE pf_attempt_trace
    ADD INDEX idx_pf_attempt_trace_owner_created (owner_id, created_at DESC, attempt_id DESC);

ALTER TABLE pf_companion_session
    ADD INDEX idx_pf_comp_session_owner_media (owner_id, media_id, updated_at DESC);

ALTER TABLE pf_memory_item
    ADD COLUMN recall_count BIGINT NOT NULL DEFAULT 0 AFTER status,
    ADD COLUMN last_recalled_at DATETIME(3) NULL AFTER recall_count,
    ADD INDEX idx_pf_memory_owner_status_updated (owner_id, status, updated_at DESC, id DESC);

ALTER TABLE pf_user_follow
    ADD INDEX idx_pf_user_follow_follower_created (follower_id, created_at DESC);

ALTER TABLE pf_transcript_segment
    ADD INDEX idx_pf_transcript_seg_source_rev_start (source_id, revision, start_ms, segment_id),
    ADD FULLTEXT INDEX ft_pf_transcript_segment_text (text_content) WITH PARSER ngram;

ALTER TABLE pf_user
    ADD COLUMN bio VARCHAR(280) NULL AFTER role;

CREATE TABLE IF NOT EXISTS pf_course_series (
    id CHAR(36) NOT NULL PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    title VARCHAR(120) NOT NULL,
    description VARCHAR(400) NULL,
    cover_video_id CHAR(36) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT fk_course_series_owner FOREIGN KEY (owner_id) REFERENCES pf_user(id) ON DELETE CASCADE,
    INDEX idx_pf_course_series_owner_updated (owner_id, status, updated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pf_course_series_item (
    series_id CHAR(36) NOT NULL,
    video_id CHAR(36) NOT NULL,
    part_no INT NOT NULL,
    part_title VARCHAR(120) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (series_id, video_id),
    INDEX idx_pf_series_item_video (video_id),
    INDEX idx_pf_series_item_order (series_id, part_no ASC),
    CONSTRAINT fk_series_item_series FOREIGN KEY (series_id) REFERENCES pf_course_series(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
