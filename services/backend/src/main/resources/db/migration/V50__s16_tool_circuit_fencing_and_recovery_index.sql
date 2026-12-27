-- S16: tool outcome fencing and keyset recovery scans.

ALTER TABLE pf_tool_failure_state
    ADD COLUMN session_key VARCHAR(64) NOT NULL DEFAULT '',
    ADD COLUMN attempt_id VARCHAR(64) NOT NULL DEFAULT '',
    ADD COLUMN batch_id VARCHAR(64) NOT NULL DEFAULT '',
    ADD COLUMN event_seq BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN failure_class VARCHAR(32) NOT NULL DEFAULT 'EXECUTION_FAILURE',
    ADD COLUMN param_correction_count INT NOT NULL DEFAULT 0,
    MODIFY COLUMN state_version BIGINT NOT NULL DEFAULT 1;

UPDATE pf_tool_failure_state SET state_version = 1 WHERE state_version < 1;

CREATE INDEX idx_pf_tool_failure_state_attempt
    ON pf_tool_failure_state (owner_id, session_key, attempt_id, event_seq);

CREATE INDEX idx_pf_job_recovery_cursor
    ON pf_job (status, created_at, id);
