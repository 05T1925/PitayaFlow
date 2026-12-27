-- Durable asynchronous URL imports (private study scope only) and
-- resumable chunked upload sessions with fencing tokens.

CREATE TABLE pf_link_import (
    id VARCHAR(36) PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    source_url VARCHAR(1024) NOT NULL,
    normalized_url VARCHAR(1024) NOT NULL,
    url_sha256 CHAR(64) NOT NULL,
    title VARCHAR(255) NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'QUEUED',
    owner_token VARCHAR(64) NULL,
    lease_until DATETIME(3) NULL,
    attempts INT NOT NULL DEFAULT 0,
    media_id VARCHAR(36) NULL,
    failure_code VARCHAR(64) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    INDEX idx_pf_link_import_owner (owner_id, created_at, id),
    INDEX idx_pf_link_import_dedup (owner_id, url_sha256, status),
    INDEX idx_pf_link_import_lease (status, lease_until)
);

CREATE TABLE pf_upload_session (
    upload_id VARCHAR(36) PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    filename VARCHAR(255) NOT NULL,
    content_type VARCHAR(128) NOT NULL,
    total_size BIGINT NOT NULL,
    chunk_size INT NOT NULL,
    total_chunks INT NOT NULL,
    received_chunks_json TEXT NOT NULL,
    content_sha256 CHAR(64) NULL,
    fence_token BIGINT NOT NULL DEFAULT 1,
    status VARCHAR(24) NOT NULL DEFAULT 'OPEN',
    media_id VARCHAR(36) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    expires_at DATETIME(3) NOT NULL,
    INDEX idx_pf_upload_session_owner (owner_id, status, updated_at)
);
