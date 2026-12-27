ALTER TABLE pf_user
    ADD COLUMN display_name VARCHAR(64) NULL,
    ADD COLUMN token_epoch BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN disabled_at DATETIME(3) NULL;

CREATE TABLE pf_invite_code (
    code_sha256 CHAR(64) NOT NULL PRIMARY KEY,
    created_by BIGINT NOT NULL,
    max_uses INT NOT NULL DEFAULT 1,
    used_count INT NOT NULL DEFAULT 0,
    expires_at DATETIME(3) NULL,
    revoked_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CONSTRAINT fk_pf_invite_created_by FOREIGN KEY (created_by) REFERENCES pf_user(id),
    CONSTRAINT chk_pf_invite_uses CHECK (max_uses > 0 AND used_count >= 0 AND used_count <= max_uses)
);

ALTER TABLE pf_budget_ledger
    ADD COLUMN reset_period_days INT NOT NULL DEFAULT 0,
    ADD COLUMN period_started_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3);

CREATE INDEX idx_pf_media_cleanup_due ON pf_media_cleanup (completed_at, next_retry_at, claim_until, id);
CREATE INDEX idx_pf_artifact_write_pending ON pf_artifact_write (status, expires_at, id);
CREATE INDEX idx_pf_watch_retry_due ON pf_comment_watch_retry (resolved_at, next_retry_at, claim_until, comment_id);
CREATE INDEX idx_pf_video_comment_lookup ON pf_video_comment (video_id, source_version, status, created_at);
