-- S15: version-bound multimodal reports, immutable feedback snapshots, danmu ingest micro-batches,
-- and durable cross-attempt tool failure circuit state.

CREATE TABLE IF NOT EXISTS pf_video_mode_report (
    id CHAR(36) NOT NULL PRIMARY KEY,
    video_id CHAR(36) NOT NULL,
    owner_id BIGINT NOT NULL,
    source_version BIGINT NOT NULL,
    evidence_version BIGINT NOT NULL,
    mode VARCHAR(16) NOT NULL,
    schema_version VARCHAR(32) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'READY',
    title VARCHAR(240) NOT NULL,
    summary TEXT NOT NULL,
    sections_json MEDIUMTEXT NOT NULL,
    evidence_bindings_json MEDIUMTEXT NOT NULL,
    coverage_json MEDIUMTEXT NOT NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT fk_mode_report_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id) ON DELETE CASCADE,
    CONSTRAINT fk_mode_report_owner FOREIGN KEY (owner_id) REFERENCES pf_user(id) ON DELETE CASCADE,
    CONSTRAINT chk_mode_report_mode CHECK (mode IN ('GENERAL', 'STUDY', 'AUDIT', 'CREATOR')),
    CONSTRAINT chk_mode_report_status CHECK (status IN ('READY', 'STALE', 'INVALID')),
    KEY idx_mode_report_video_version_mode_created (video_id, source_version, mode, created_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pf_feedback_snapshot (
    snapshot_id CHAR(36) NOT NULL PRIMARY KEY,
    video_id CHAR(36) NOT NULL,
    source_version BIGINT NOT NULL,
    feedback_revision BIGINT NOT NULL,
    danmu_revision BIGINT NOT NULL DEFAULT 0,
    snapshot_hash VARCHAR(64) NOT NULL,
    raw_danmu_count INT NOT NULL DEFAULT 0,
    raw_comment_count INT NOT NULL DEFAULT 0,
    excluded_count INT NOT NULL DEFAULT 0,
    deduplicated_count INT NOT NULL DEFAULT 0,
    clusters_json MEDIUMTEXT NOT NULL,
    video_anchors_json MEDIUMTEXT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'READY',
    captured_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CONSTRAINT fk_feedback_snapshot_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id) ON DELETE CASCADE,
    KEY idx_feedback_snapshot_video_version_revision (video_id, source_version, feedback_revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pf_danmu_ingest (
    ingest_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    video_id CHAR(36) NOT NULL,
    sender_id BIGINT NOT NULL,
    client_event_id CHAR(36) NOT NULL,
    source_version BIGINT NOT NULL,
    payload_digest VARCHAR(64) NOT NULL,
    playback_ms BIGINT NOT NULL,
    text_content VARCHAR(160) NOT NULL,
    color VARCHAR(16) NOT NULL DEFAULT '#FFFFFF',
    mode VARCHAR(16) NOT NULL DEFAULT 'scroll',
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    assigned_danmu_id BIGINT NULL,
    attempts INT NOT NULL DEFAULT 0,
    lease_until TIMESTAMP(3) NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    applied_at TIMESTAMP(3) NULL,
    CONSTRAINT fk_danmu_ingest_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id) ON DELETE CASCADE,
    CONSTRAINT fk_danmu_ingest_sender FOREIGN KEY (sender_id) REFERENCES pf_user(id) ON DELETE CASCADE,
    UNIQUE KEY uk_danmu_ingest_idemp (video_id, sender_id, client_event_id),
    KEY idx_danmu_ingest_poll (status, lease_until, ingest_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pf_tool_failure_state (
    task_id VARCHAR(64) NOT NULL,
    tool_name VARCHAR(64) NOT NULL,
    owner_id BIGINT NOT NULL,
    consecutive_failures INT NOT NULL DEFAULT 0,
    circuit_threshold INT NOT NULL DEFAULT 3,
    last_error_code VARCHAR(64) NULL,
    last_failure_at TIMESTAMP(3) NULL,
    state_version BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (task_id, tool_name),
    KEY idx_tool_failure_owner (owner_id, last_failure_at),
    CONSTRAINT fk_tool_failure_owner FOREIGN KEY (owner_id) REFERENCES pf_user(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
