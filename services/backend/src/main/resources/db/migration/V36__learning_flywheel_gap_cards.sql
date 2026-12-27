-- PF-UPG-01: private interview-gap provenance on learning cards.
-- Nullable columns keep all existing VIDEO_SEGMENT, COURSE_NOTE and VIDEO_QA cards valid.
ALTER TABLE pf_learning_card
    ADD COLUMN interview_media_id CHAR(36) NULL,
    ADD COLUMN interview_question_id VARCHAR(64) NULL,
    ADD COLUMN interview_gap_text VARCHAR(500) NULL;

CREATE INDEX idx_pf_learning_card_owner_interview
    ON pf_learning_card (owner_id, interview_media_id, interview_question_id);
