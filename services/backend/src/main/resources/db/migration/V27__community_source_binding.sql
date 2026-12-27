-- Only comments on a never-replaced video can be attributed to the current source.
-- Keep all other legacy rows intact, but do not attach them to a later publication.
ALTER TABLE pf_video_comment
    ADD COLUMN source_version BIGINT NULL,
    ADD INDEX idx_comment_source (video_id, source_version, status, created_at);
UPDATE pf_video_comment c JOIN pf_public_video v ON v.id = c.video_id
    SET c.source_version = 1, c.updated_at = c.updated_at
    WHERE v.source_version = 1 AND c.source_version IS NULL;

-- Old progress may come from the former fixed-percentage shortcut. Keep it out of resume.
ALTER TABLE pf_watch_history ADD COLUMN source_version BIGINT NULL;

-- Older reports included creators and unversioned comments, even on source v1.
ALTER TABLE pf_creator_feedback_report
    ADD COLUMN audience_only BOOLEAN NOT NULL DEFAULT FALSE,
    ADD INDEX idx_feedback_source (author_id, video_id, source_version, audience_only, created_at);
