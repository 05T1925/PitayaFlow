-- PF-TRACE-01 B: attempt-level run trace metadata.
-- Only the summary and the private object key live here. Span bodies are never stored in MySQL:
-- the JSONL object is the single copy, so a database dump cannot leak tool input or transcript text.
-- The key format is trace/<attempt_id>.jsonl inside the existing private bucket (no public bucket).
CREATE TABLE IF NOT EXISTS pf_attempt_trace (
  attempt_id CHAR(36) NOT NULL PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  job_id CHAR(36) NOT NULL,
  span_count INT NOT NULL,
  tool_count INT NOT NULL,
  model_count INT NOT NULL,
  error_count INT NOT NULL,
  total_ms BIGINT NOT NULL,
  object_key VARCHAR(255) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_attempt_trace_owner FOREIGN KEY (owner_id) REFERENCES pf_user(id),
  CONSTRAINT fk_attempt_trace_job FOREIGN KEY (job_id) REFERENCES pf_job(id) ON DELETE CASCADE,
  INDEX idx_attempt_trace_job (job_id)
);
