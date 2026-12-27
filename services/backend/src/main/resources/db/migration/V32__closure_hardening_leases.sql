-- S5 Closure Hardening: atomic claim lease columns and indexes for artifact cleanup
-- and asynchronous comment-watch retry / drafting queues.

ALTER TABLE pf_media_cleanup
    ADD COLUMN claim_token VARCHAR(64) NULL,
    ADD COLUMN claim_until TIMESTAMP(3) NULL;

CREATE INDEX idx_pf_cleanup_claim
    ON pf_media_cleanup (completed_at, next_retry_at, claim_until, id);

ALTER TABLE pf_comment_watch_retry
    ADD COLUMN claim_token VARCHAR(64) NULL,
    ADD COLUMN claim_until TIMESTAMP(3) NULL;

CREATE INDEX idx_pf_watch_retry_claim
    ON pf_comment_watch_retry (resolved_at, next_retry_at, claim_until);
