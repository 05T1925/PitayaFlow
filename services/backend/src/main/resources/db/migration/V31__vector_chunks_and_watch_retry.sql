-- S5 Closure: namespace-isolated video embeddings, honest comment-watch draft provenance,
-- and durable retry compensation queue for transient comment-watch intake failures.

CREATE TABLE pf_video_embedding (
    video_id CHAR(36) NOT NULL,
    source_version BIGINT NOT NULL,
    unit_id VARCHAR(128) NOT NULL,
    model_namespace VARCHAR(128) NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    source_type VARCHAR(16) NOT NULL,
    text_content VARCHAR(600) NOT NULL,
    dimensions INT NOT NULL,
    vector_json MEDIUMTEXT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (video_id, source_version, unit_id, model_namespace),
    INDEX idx_pf_video_embedding_lookup (video_id, source_version, model_namespace)
);

ALTER TABLE pf_comment_watch_item
    ADD COLUMN draft_source VARCHAR(32) NOT NULL DEFAULT 'TEMPLATE_FALLBACK',
    ADD COLUMN model_slot VARCHAR(64) NULL;

CREATE TABLE pf_comment_watch_retry (
    comment_id CHAR(36) NOT NULL PRIMARY KEY,
    video_id CHAR(36) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    last_error VARCHAR(255) NULL,
    resolved_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    INDEX idx_pf_comment_watch_retry_due (resolved_at, attempts, next_retry_at)
);
