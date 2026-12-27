-- Host-managed version-guarded personal memory with change audit,
-- and sanitized attempt-level trace metrics for Trace Studio diagnostics.

CREATE TABLE pf_memory_item (
    id VARCHAR(36) PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    category VARCHAR(24) NOT NULL,
    fact_key VARCHAR(128) NOT NULL,
    content TEXT NOT NULL,
    source_kind VARCHAR(32) NOT NULL,
    source_ref VARCHAR(255) NULL,
    version BIGINT NOT NULL DEFAULT 1,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_pf_memory_owner_fact (owner_id, fact_key),
    INDEX idx_pf_memory_owner_status_category (owner_id, status, category)
);

CREATE TABLE pf_memory_audit (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    memory_id VARCHAR(36) NOT NULL,
    owner_id BIGINT NOT NULL,
    action VARCHAR(24) NOT NULL,
    previous_version BIGINT NULL,
    new_version BIGINT NOT NULL,
    previous_status VARCHAR(16) NULL,
    new_status VARCHAR(16) NOT NULL,
    actor VARCHAR(32) NOT NULL DEFAULT 'USER',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    INDEX idx_pf_memory_audit_item (memory_id, created_at),
    INDEX idx_pf_memory_audit_owner (owner_id, created_at)
);

CREATE TABLE pf_attempt_metrics (
    attempt_id CHAR(36) NOT NULL PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    scenario VARCHAR(64) NOT NULL,
    ttft_ms BIGINT NULL,
    total_ms BIGINT NOT NULL DEFAULT 0,
    input_tokens INT NOT NULL DEFAULT 0,
    output_tokens INT NOT NULL DEFAULT 0,
    cached_tokens INT NOT NULL DEFAULT 0,
    prefix_hit_ratio DECIMAL(5,4) NOT NULL DEFAULT 0.0000,
    usage_status VARCHAR(16) NOT NULL DEFAULT 'UNREPORTED',
    context_breakdown_json TEXT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    INDEX idx_pf_attempt_metrics_owner (owner_id, created_at, attempt_id)
);
