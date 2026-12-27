-- PF-S12-01: Persistent multi-session companion assistant tables & nullable job_id on pf_attempt_trace
-- so interactive non-job runs (e.g., COMPANION_CHAT) can persist 8-field structural spans cleanly.

ALTER TABLE pf_attempt_trace
  MODIFY COLUMN job_id CHAR(36) NULL;

CREATE TABLE IF NOT EXISTS pf_companion_session (
  id CHAR(36) NOT NULL PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  title VARCHAR(120) NOT NULL,
  video_id CHAR(36) NULL,
  source_version BIGINT NULL,
  media_id CHAR(36) NULL,
  message_count INT NOT NULL DEFAULT 0,
  last_attempt_id CHAR(36) NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_comp_session_owner FOREIGN KEY (owner_id) REFERENCES pf_user(id) ON DELETE CASCADE,
  INDEX idx_pf_comp_session_owner_updated (owner_id, updated_at DESC, id DESC),
  INDEX idx_pf_comp_session_owner_ctx (owner_id, video_id, media_id, updated_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pf_companion_message (
  id CHAR(36) NOT NULL PRIMARY KEY,
  session_id CHAR(36) NOT NULL,
  owner_id BIGINT NOT NULL,
  role VARCHAR(16) NOT NULL,
  content TEXT NOT NULL,
  intent VARCHAR(32) NULL,
  generation_mode VARCHAR(32) NULL,
  retrieval_mode VARCHAR(32) NULL,
  attempt_id CHAR(36) NULL,
  citations_json MEDIUMTEXT NULL,
  tool_calls_json TEXT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_comp_msg_session FOREIGN KEY (session_id) REFERENCES pf_companion_session(id) ON DELETE CASCADE,
  CONSTRAINT fk_comp_msg_owner FOREIGN KEY (owner_id) REFERENCES pf_user(id) ON DELETE CASCADE,
  INDEX idx_pf_comp_msg_session_created (session_id, created_at ASC, id ASC),
  INDEX idx_pf_comp_msg_owner (owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
