-- Unification hardening: align queue admission lanes, add composite job indexes,
-- and add dead-letter metadata to pf_outbox so poison messages never block relay.

INSERT IGNORE INTO pf_queue_admission(lane, max_global, max_per_user) VALUES
    ('VIDEO_ASR', 64, 4),
    ('PROBE', 128, 8),
    ('AGENT', 64, 4);

UPDATE pf_queue_admission
SET max_per_user = 2, updated_at = NOW(3)
WHERE lane = 'VIDEO_QA';

CREATE INDEX idx_pf_job_owner_status_updated ON pf_job (owner_id, status, updated_at);
CREATE INDEX idx_pf_job_op_status ON pf_job (operation, status);

ALTER TABLE pf_outbox
    ADD COLUMN dead_lettered_at TIMESTAMP(3) NULL,
    ADD COLUMN last_error VARCHAR(255) NULL;
