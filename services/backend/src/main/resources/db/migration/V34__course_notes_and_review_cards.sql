-- S5 Course Notes & Spaced Learning Cards:
-- 1. Deterministic chapter-planned course notes with per-chapter local revision (pf_course_note / pf_course_note_chapter)
-- 2. Spaced-review mastery fields on viewer-private learning cards (backward-compatible defaults)

CREATE TABLE pf_course_note (
    id CHAR(36) NOT NULL PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    video_id CHAR(36) NOT NULL,
    source_version BIGINT NOT NULL,
    content_sha256 CHAR(64) NOT NULL,
    plan_rule VARCHAR(32) NOT NULL,
    plan_digest CHAR(64) NOT NULL,
    generation_mode VARCHAR(32) NOT NULL DEFAULT 'EXTRACTIVE_LOCAL',
    status VARCHAR(16) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_pf_course_note_plan (owner_id, video_id, source_version, plan_digest),
    INDEX idx_pf_course_note_owner_video (owner_id, video_id, updated_at),
    INDEX idx_pf_course_note_video (video_id, source_version)
);

CREATE TABLE pf_course_note_chapter (
    notes_id CHAR(36) NOT NULL,
    chapter_no INT NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    unit_count INT NOT NULL,
    units_digest CHAR(64) NOT NULL,
    current_rev INT NOT NULL DEFAULT 1,
    revision_count INT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL,
    title VARCHAR(80) NOT NULL,
    instruction_text VARCHAR(240) NULL,
    result_json MEDIUMTEXT NOT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (notes_id, chapter_no),
    CONSTRAINT fk_pf_course_note_chapter FOREIGN KEY (notes_id) REFERENCES pf_course_note(id) ON DELETE CASCADE
);

ALTER TABLE pf_learning_card
    ADD COLUMN mastery_level TINYINT NOT NULL DEFAULT 0,
    ADD COLUMN review_count INT NOT NULL DEFAULT 0,
    ADD COLUMN next_review_at DATETIME(3) NULL,
    ADD COLUMN source_kind VARCHAR(24) NOT NULL DEFAULT 'VIDEO_SEGMENT';
