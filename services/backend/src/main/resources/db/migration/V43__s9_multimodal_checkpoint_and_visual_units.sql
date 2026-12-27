-- S9-04: Durable per-chunk pipeline checkpoints for resumable 120-minute segmented ASR
-- and multimodal visual keyframe/OCR extraction.

CREATE TABLE pf_pipeline_checkpoint (
    job_id CHAR(36) NOT NULL,
    stage VARCHAR(32) NOT NULL,
    chunk_index INT NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'COMPLETED',
    units_json MEDIUMTEXT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (job_id, stage, chunk_index),
    INDEX idx_pf_checkpoint_job_stage (job_id, stage, status)
);
