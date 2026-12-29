-- Older drafts have no provable input revision. A zero binding requires a fresh review.
ALTER TABLE pf_video_comment
    ADD COLUMN body_revision BIGINT NOT NULL DEFAULT 1,
    ADD INDEX idx_pf_comment_root_latest (video_id, source_version, parent_id, is_pinned DESC, created_at DESC, id DESC),
    ADD INDEX idx_pf_comment_root_replies (video_id, source_version, root_id, status, created_at, id);

ALTER TABLE pf_comment_watch_item
    ADD COLUMN comment_revision BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN source_version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN draft_revision BIGINT NOT NULL DEFAULT 1;

ALTER TABLE pf_feedback_snapshot
    ADD COLUMN excluded_reasons_json MEDIUMTEXT NULL;
