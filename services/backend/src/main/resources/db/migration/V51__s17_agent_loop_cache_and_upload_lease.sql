-- S17: bounded video AgentLoop evidence runs, versioned read-through caches, and upload merge leases.

ALTER TABLE pf_public_video
    ADD COLUMN evidence_revision BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN comment_revision BIGINT NOT NULL DEFAULT 1;

CREATE TABLE IF NOT EXISTS pf_video_analysis_run (
    run_id CHAR(36) NOT NULL PRIMARY KEY,
    video_id CHAR(36) NOT NULL,
    requester_id BIGINT NOT NULL,
    source_version BIGINT NOT NULL,
    evidence_revision BIGINT NOT NULL DEFAULT 1,
    goal VARCHAR(400) NOT NULL DEFAULT '',
    requested_mode VARCHAR(16) NOT NULL DEFAULT 'AUTO',
    resolved_mode VARCHAR(16) NOT NULL,
    route_reason VARCHAR(240) NOT NULL DEFAULT '',
    status VARCHAR(16) NOT NULL DEFAULT 'READY',
    total_rounds INT NOT NULL DEFAULT 1,
    verified_claim_count INT NOT NULL DEFAULT 0,
    total_claim_count INT NOT NULL DEFAULT 0,
    unverified_claim_count INT NOT NULL DEFAULT 0,
    report_id CHAR(36) NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT fk_analysis_run_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id) ON DELETE CASCADE,
    CONSTRAINT fk_analysis_run_requester FOREIGN KEY (requester_id) REFERENCES pf_user(id) ON DELETE CASCADE,
    CONSTRAINT chk_analysis_run_mode CHECK (resolved_mode IN ('GENERAL', 'STUDY', 'AUDIT', 'CREATOR')),
    CONSTRAINT chk_analysis_run_status CHECK (status IN ('RUNNING', 'READY', 'PARTIAL', 'FAILED')),
    INDEX idx_analysis_run_req_video_created (requester_id, video_id, created_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pf_video_analysis_round (
    run_id CHAR(36) NOT NULL,
    round_no INT NOT NULL,
    plan_json MEDIUMTEXT NOT NULL,
    executor_output_json MEDIUMTEXT NOT NULL,
    claim_bindings_json MEDIUMTEXT NOT NULL,
    critic_verdict_json MEDIUMTEXT NOT NULL,
    missing_windows_json MEDIUMTEXT NOT NULL,
    duration_ms BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (run_id, round_no),
    CONSTRAINT fk_analysis_round_run FOREIGN KEY (run_id) REFERENCES pf_video_analysis_run(run_id) ON DELETE CASCADE,
    CONSTRAINT chk_analysis_round_no CHECK (round_no BETWEEN 0 AND 2)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE pf_video_mode_report
    ADD COLUMN requester_id BIGINT NULL AFTER owner_id,
    ADD COLUMN visibility VARCHAR(16) NOT NULL DEFAULT 'PRIVATE' AFTER requester_id,
    ADD COLUMN run_id CHAR(36) NULL AFTER visibility;

ALTER TABLE pf_video_mode_report
    ADD INDEX idx_mode_report_req_video_created (requester_id, video_id, created_at DESC);

ALTER TABLE pf_video_mode_report
    ADD CONSTRAINT fk_mode_report_requester FOREIGN KEY (requester_id) REFERENCES pf_user(id) ON DELETE CASCADE,
    ADD CONSTRAINT fk_mode_report_run FOREIGN KEY (run_id) REFERENCES pf_video_analysis_run(run_id) ON DELETE SET NULL;

ALTER TABLE pf_upload_session
    ADD COLUMN merge_lease_until DATETIME(3) NULL AFTER fence_token,
    ADD INDEX idx_pf_upload_session_merge_lease (status, merge_lease_until, upload_id);

ALTER TABLE pf_companion_session
    ADD COLUMN next_turn_seq INT NOT NULL DEFAULT 1 AFTER summary_through_seq;

UPDATE pf_companion_session s
SET next_turn_seq = COALESCE((SELECT MAX(m.turn_seq) FROM pf_companion_message m WHERE m.session_id = s.id), 0) + 1
WHERE next_turn_seq <= 1;

ALTER TABLE pf_creator_feedback_report
    ADD COLUMN snapshot_id CHAR(36) NULL AFTER source_version,
    ADD COLUMN selection_mode VARCHAR(32) NOT NULL DEFAULT 'DIRECT_READ' AFTER snapshot_id,
    ADD COLUMN coverage_json MEDIUMTEXT NULL AFTER summary_markdown;

ALTER TABLE pf_feedback_snapshot
    ADD COLUMN selection_mode VARCHAR(32) NOT NULL DEFAULT 'DIRECT_READ' AFTER status,
    ADD COLUMN selection_counts_json MEDIUMTEXT NULL AFTER selection_mode,
    ADD COLUMN coverage_json MEDIUMTEXT NULL AFTER selection_counts_json;
