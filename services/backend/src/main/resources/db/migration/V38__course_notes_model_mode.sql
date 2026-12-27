-- PF-UPG-03B: controlled course-note model generation metadata.
ALTER TABLE pf_course_note
    ADD COLUMN fallback_reason VARCHAR(64) NULL;

ALTER TABLE pf_course_note_chapter
    ADD COLUMN generation_mode VARCHAR(32) NOT NULL DEFAULT 'EXTRACTIVE_LOCAL',
    ADD COLUMN fallback_reason VARCHAR(64) NULL,
    ADD CONSTRAINT chk_pf_course_note_chapter_generation_mode
        CHECK (generation_mode IN ('EXTRACTIVE_LOCAL', 'MODEL_GENERATED'));
