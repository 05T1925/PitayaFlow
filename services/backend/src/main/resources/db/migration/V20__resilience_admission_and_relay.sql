-- Cluster-level queue admission lanes, reliable outbox relay metadata,
-- pre-registered artifact writes and asynchronous media cleanup queue.

CREATE TABLE pf_queue_admission (
    lane VARCHAR(32) PRIMARY KEY,
    max_global INT NOT NULL,
    max_per_user INT NOT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
);

INSERT INTO pf_queue_admission(lane, max_global, max_per_user) VALUES
    ('REVIEW', 64, 4),
    ('TRANSCRIBE', 64, 4),
    ('VIDEO_QA', 128, 6),
    ('VIDEO_ANALYZE', 64, 4),
    ('LINK_IMPORT', 64, 6);

ALTER TABLE pf_outbox
    ADD COLUMN delivery_seq BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN next_send_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    ADD COLUMN claim_until DATETIME(3) NULL,
    ADD COLUMN attempts INT NOT NULL DEFAULT 0;

CREATE INDEX idx_pf_outbox_pending ON pf_outbox (delivered_at, next_send_at, id);

CREATE TABLE pf_artifact_write (
    id VARCHAR(36) PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    subject_kind VARCHAR(32) NOT NULL,
    subject_id VARCHAR(64) NOT NULL,
    storage_kind VARCHAR(32) NOT NULL,
    object_key VARCHAR(512) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    committed_at DATETIME(3) NULL,
    expires_at DATETIME(3) NOT NULL,
    INDEX idx_pf_artifact_owner_subject (owner_id, subject_kind, subject_id),
    INDEX idx_pf_artifact_sweep (status, expires_at)
);

CREATE TABLE pf_media_cleanup (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    subject_kind VARCHAR(32) NOT NULL,
    subject_id VARCHAR(64) NOT NULL,
    storage_kind VARCHAR(32) NOT NULL,
    object_key VARCHAR(512) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    last_error VARCHAR(255) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    completed_at DATETIME(3) NULL,
    INDEX idx_pf_cleanup_due (completed_at, next_retry_at, id)
);
