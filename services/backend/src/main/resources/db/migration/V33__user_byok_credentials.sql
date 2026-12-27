-- S5 BYOK: per-user encrypted-at-rest provider credentials with AES-256-GCM and AAD scope binding.
-- Plaintext API keys are never persisted, logged, or returned in any HTTP response.

CREATE TABLE pf_user_provider_key (
    id CHAR(36) NOT NULL PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    slot_scope VARCHAR(32) NOT NULL,
    provider_id VARCHAR(64) NOT NULL,
    base_url VARCHAR(512) NULL,
    model_name VARCHAR(128) NULL,
    ciphertext_b64 TEXT NOT NULL,
    iv_b64 VARCHAR(64) NOT NULL,
    key_fingerprint VARCHAR(32) NOT NULL,
    key_version INT NOT NULL DEFAULT 1,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    revoked_at DATETIME(3) NULL,
    UNIQUE KEY uk_pf_user_provider_scope (owner_id, slot_scope),
    INDEX idx_pf_user_provider_owner_status (owner_id, status)
);
