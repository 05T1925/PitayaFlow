-- Source replacement changes source_version. A comment withdrawal can invalidate
-- cached text on the *same* source, independently of the underlying recording.
ALTER TABLE pf_public_video
    ADD COLUMN feedback_revision BIGINT NOT NULL DEFAULT 1;
-- A legacy report cannot prove that every quoted comment is still visible.
ALTER TABLE pf_creator_feedback_report
    ADD COLUMN feedback_revision BIGINT NULL,
    DROP INDEX idx_feedback_source,
    ADD INDEX idx_feedback_revision (author_id, video_id, source_version, feedback_revision, created_at);
