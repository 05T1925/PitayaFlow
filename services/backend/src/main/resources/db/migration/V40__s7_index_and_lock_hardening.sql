-- S7-01: Remove 4 duplicate indexes introduced in V39 and add 11 missing hot-path composite indexes.

DROP INDEX idx_pf_media_cleanup_due ON pf_media_cleanup;
DROP INDEX idx_pf_artifact_write_pending ON pf_artifact_write;
DROP INDEX idx_pf_watch_retry_due ON pf_comment_watch_retry;
DROP INDEX idx_pf_video_comment_lookup ON pf_video_comment;

CREATE INDEX idx_pf_budget_ledger_period ON pf_budget_ledger (reset_period_days, period_started_at);
CREATE INDEX idx_pf_public_video_cover_key ON pf_public_video (cover_key);
CREATE INDEX idx_pf_public_video_owner_status_created ON pf_public_video (owner_id, status, created_at, id);
CREATE INDEX idx_pf_media_owner_status_created ON pf_media (owner_id, status, created_at, id);
CREATE INDEX idx_pf_job_status_deadline ON pf_job (status, deadline_at);
CREATE INDEX idx_pf_job_status_created ON pf_job (status, created_at);
CREATE INDEX idx_pf_job_owner_op_status ON pf_job (owner_id, operation, status);
CREATE INDEX idx_pf_job_owner_media_created ON pf_job (owner_id, media_id, created_at);
CREATE INDEX idx_pf_call_ledger_state_created ON pf_agent_call_ledger (state, created_at);
CREATE INDEX idx_pf_video_comment_root_author ON pf_video_comment (video_id, source_version, root_id, author_id, status);
CREATE INDEX idx_pf_outbox_relay_due ON pf_outbox (delivered_at, dead_lettered_at, next_send_at, claim_until, id);
