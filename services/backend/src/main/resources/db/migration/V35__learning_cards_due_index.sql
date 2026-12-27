CREATE INDEX idx_pf_learning_card_owner_due ON pf_learning_card (owner_id, next_review_at, updated_at);

-- Existing v1 rows lack authenticated routing. Keep them revocable, but require a new secret.
ALTER TABLE pf_user_provider_key ADD COLUMN cipher_version TINYINT NOT NULL DEFAULT 1;
