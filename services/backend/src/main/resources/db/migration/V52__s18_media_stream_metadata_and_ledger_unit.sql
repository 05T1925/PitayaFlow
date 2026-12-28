-- S18 stream-level media metadata, ledger unit accounting, and upload first-write fencing.
ALTER TABLE pf_public_video
    ADD COLUMN video_width INT NULL,
    ADD COLUMN video_height INT NULL,
    ADD COLUMN video_fps DECIMAL(8,3) NULL,
    ADD COLUMN video_codec VARCHAR(32) NULL,
    ADD COLUMN audio_codec VARCHAR(32) NULL,
    ADD COLUMN audio_sample_rate INT NULL,
    ADD COLUMN audio_channels INT NULL,
    ADD COLUMN has_audio TINYINT(1) NULL,
    ADD COLUMN av_duration_diff_ms INT NULL;

ALTER TABLE pf_agent_call_ledger
    ADD COLUMN budget_unit_kind VARCHAR(24) NOT NULL DEFAULT 'TOKEN',
    ADD COLUMN staged_billable_units BIGINT NULL;

ALTER TABLE pf_course_note
    ADD COLUMN evidence_revision BIGINT NOT NULL DEFAULT 1;

CREATE TABLE pf_upload_chunk_binding (
    upload_id VARCHAR(64) NOT NULL,
    part_index INT NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    object_key VARCHAR(255) NOT NULL,
    size_bytes BIGINT NOT NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (upload_id, part_index)
);

ALTER TABLE pf_video_comment
    ADD INDEX idx_pf_comment_video_root_hot
        (video_id, parent_id, status, is_pinned DESC, like_count DESC, created_at DESC);

ALTER TABLE pf_video_mode_report
    DROP CHECK chk_mode_report_status;

ALTER TABLE pf_video_mode_report
    ADD CONSTRAINT chk_mode_report_status CHECK (status IN ('READY', 'PARTIAL', 'STALE', 'INVALID'));
