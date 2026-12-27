-- S11: Materialized engagement counts on pf_video_stats (eliminates 2 GROUP BY queries on hot feed/search/space),
-- persisted visual keyframe thumbnail object keys, comment likes & UP pin, comment listing sort index,
-- and user reaction listing index.

ALTER TABLE pf_video_stats
    ADD COLUMN like_count BIGINT NOT NULL DEFAULT 0 AFTER danmu_count,
    ADD COLUMN favorite_count BIGINT NOT NULL DEFAULT 0 AFTER like_count,
    ADD COLUMN comment_count BIGINT NOT NULL DEFAULT 0 AFTER favorite_count;

UPDATE pf_video_stats s
SET like_count = (
        SELECT COUNT(*) FROM pf_video_reaction r WHERE r.video_id = s.video_id AND r.kind = 'LIKE'
    ),
    favorite_count = (
        SELECT COUNT(*) FROM pf_video_reaction r WHERE r.video_id = s.video_id AND r.kind = 'FAVORITE'
    ),
    comment_count = (
        SELECT COUNT(*)
        FROM pf_video_comment c
        JOIN pf_public_video v ON v.id = c.video_id
        WHERE c.video_id = s.video_id AND c.source_version = v.source_version AND c.status = 'ACTIVE'
    );

ALTER TABLE pf_video_segment
    ADD COLUMN thumbnail_object_key VARCHAR(255) NULL AFTER text_sha256,
    ADD INDEX idx_pf_video_segment_visual_unit (video_id, source_version, source_type, unit_key),
    ADD INDEX idx_pf_video_segment_thumb_key (thumbnail_object_key);

ALTER TABLE pf_video_comment
    ADD COLUMN is_pinned TINYINT(1) NOT NULL DEFAULT 0 AFTER like_count,
    ADD INDEX idx_pf_video_comment_ver_created (video_id, source_version, created_at, id);

CREATE TABLE IF NOT EXISTS pf_video_comment_like (
    comment_id CHAR(36) NOT NULL,
    owner_id BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (comment_id, owner_id),
    KEY idx_pf_comment_like_owner (owner_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE pf_video_reaction
    ADD INDEX idx_pf_video_reaction_owner_kind_created (owner_id, kind, created_at);
