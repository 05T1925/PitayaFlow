-- Wave 2: extend pf_attempt_metrics with model-slot and fitted-output-cap diagnostics,
-- and add foreground-to-background task detach tracking to pf_job and pf_link_import.

ALTER TABLE pf_attempt_metrics
    ADD COLUMN model_slot VARCHAR(64) NULL,
    ADD COLUMN reasoning_effort VARCHAR(16) NULL,
    ADD COLUMN fitted_output_cap INT NULL,
    ADD COLUMN cap_reduced BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE pf_job
    ADD COLUMN detached BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN detached_at DATETIME(3) NULL;

ALTER TABLE pf_link_import
    ADD COLUMN detached BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN detached_at DATETIME(3) NULL;
