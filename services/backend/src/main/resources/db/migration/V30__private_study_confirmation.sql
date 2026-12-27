-- Do not backfill consent for legacy tasks. The worker rejects those rows before fetching.
ALTER TABLE pf_link_import ADD COLUMN private_study_confirmed_at DATETIME(3) NULL;
