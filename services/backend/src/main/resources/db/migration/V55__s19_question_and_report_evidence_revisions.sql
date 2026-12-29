-- Historical QA threads never recorded their evidence revision. Keep them readable only.
ALTER TABLE pf_video_qa_thread
    ADD COLUMN evidence_revision BIGINT NULL;

-- Version 1 stored source_version in evidence_version. Recover only the revision captured in
-- coverage. Without that snapshot the report cannot be treated as current.
UPDATE pf_video_mode_report
SET evidence_version = CASE WHEN JSON_VALID(coverage_json)
    THEN COALESCE(JSON_VALUE(coverage_json, '$.evidence_revision' RETURNING SIGNED NULL ON ERROR), 0)
    ELSE 0 END;
UPDATE pf_video_mode_report SET status='STALE'
WHERE evidence_version < 1 AND status IN ('READY', 'PARTIAL');

ALTER TABLE pf_video_mode_report
    ADD COLUMN parent_report_id CHAR(36) NULL,
    ADD COLUMN revision_no INT NOT NULL DEFAULT 1,
    ADD COLUMN feedback VARCHAR(120) NULL,
    ADD COLUMN verification_json MEDIUMTEXT NULL,
    ADD UNIQUE KEY uk_video_mode_report_revision (parent_report_id);

-- Existing session summaries may contain old material from an unknown video revision.
ALTER TABLE pf_companion_session ADD COLUMN evidence_revision BIGINT NULL;
-- Old summaries predate redaction of memory-derived assistant replies. Rebuild on future compaction.
UPDATE pf_companion_session SET summary_text=NULL WHERE summary_text IS NOT NULL;
