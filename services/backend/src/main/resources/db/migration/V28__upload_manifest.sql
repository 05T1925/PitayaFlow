-- Legacy sessions remain readable and cancellable. Only sessions bound to a
-- client-side SHA-256 manifest may add parts or publish a new media object.
ALTER TABLE pf_upload_session ADD COLUMN manifest_sha256 CHAR(64) NULL;
