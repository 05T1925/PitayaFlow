-- Immutable execution policy per job (PF-ECHO-02 work B).
-- Separate table chosen over a pf_job column: the snapshot is 1:1, write-once and read only on
-- claim, so it should not widen the hot pf_job row; ON DELETE CASCADE keeps cleanup trivial and
-- the JSON type rejects malformed payloads at the storage boundary.
CREATE TABLE IF NOT EXISTS pf_job_policy (
  job_id CHAR(36) NOT NULL PRIMARY KEY,
  snapshot_json JSON NOT NULL,
  content_hash CHAR(64) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_job_policy_job FOREIGN KEY (job_id) REFERENCES pf_job(id) ON DELETE CASCADE
);
