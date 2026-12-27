-- PF-LV-10: author-triggered narration transcription for public-video drafts.
--
-- pf_job.subject_kind: what pf_job.media_id / media_version point at.
--   'MEDIA'        (default, every row before V18): media_id = pf_media.id, media_version = pf_media.content_version.
--   'PUBLIC_VIDEO' (operation 'VIDEO_ASR' only):     media_id = pf_public_video.id, media_version = pf_public_video.source_version.
-- The column names are kept and their meaning is overloaded by subject_kind; media_id has no foreign key
-- (V1 only has fk_job_owner), so storing a video id violates nothing. uk_job_idempotency is unchanged:
-- VIDEO_ASR is its own operation and cannot collide with an interview job. JobLease and JobService.view
-- pick the subject table by subject_kind with explicit statements (never by concatenating SQL).
--
-- pf_video_segment gains its provenance: origin ('SYNTHETIC' handwritten | 'ASR' transcribed),
-- time_precision ('AUTHORED' | 'UTTERANCE'), unit_key (stable per origin and version, e.g. 'asr:seg-00001'
-- or 'asr:seg-00001#2' for a split sentence group), the producing job_id and the text's sha256. Rows written
-- before V18 take the defaults SYNTHETIC / AUTHORED with NULL unit_key; NULLs never collide in the unique key.
--
-- pf_video_unit is the coverage list: one row per (video, version, modality, unit) saying whether that
-- source range was transcribed (SUCCEEDED), had no speech (NO_SPEECH) or failed (FAILED + failure_code).
-- LV-10 writes exactly one unit per version: modality 'NARRATION', unit_key 'audio-0', [0, duration).
--
-- Rollback (no data outside these columns depends on them):
--   DROP TABLE pf_video_unit;
--   DELETE FROM pf_video_segment WHERE origin='ASR';   -- transcribed units have no pre-V18 meaning
--   ALTER TABLE pf_video_segment DROP INDEX uk_video_segment_unit, DROP COLUMN text_sha256, DROP COLUMN job_id,
--     DROP COLUMN unit_key, DROP COLUMN time_precision, DROP COLUMN origin;
--   UPDATE pf_job SET status='CANCELLED',failure_code='CANCELLED' WHERE subject_kind='PUBLIC_VIDEO' AND status IN ('QUEUED','RUNNING');
--   DELETE FROM pf_outbox WHERE job_id IN (SELECT id FROM pf_job WHERE subject_kind='PUBLIC_VIDEO');
--   DELETE FROM pf_job WHERE subject_kind='PUBLIC_VIDEO';   -- pf_job_policy rows cascade
--   ALTER TABLE pf_job DROP COLUMN subject_kind;
--   and restore the pre-V18 JobLease / JobService / VideoLearningService code. A published version that
--   only had ASR units keeps playing but has no source segment until the author adds one by hand.
ALTER TABLE pf_job
  ADD COLUMN subject_kind VARCHAR(16) NOT NULL DEFAULT 'MEDIA';

ALTER TABLE pf_video_segment
  ADD COLUMN origin VARCHAR(16) NOT NULL DEFAULT 'SYNTHETIC',
  ADD COLUMN time_precision VARCHAR(16) NOT NULL DEFAULT 'AUTHORED',
  ADD COLUMN unit_key VARCHAR(64) NULL,
  ADD COLUMN job_id CHAR(36) NULL,
  ADD COLUMN text_sha256 CHAR(64) NULL,
  ADD UNIQUE KEY uk_video_segment_unit (video_id, source_version, origin, unit_key);

CREATE TABLE pf_video_unit (
  video_id CHAR(36) NOT NULL,
  source_version BIGINT NOT NULL,
  modality VARCHAR(16) NOT NULL,
  unit_key VARCHAR(64) NOT NULL,
  start_ms BIGINT NOT NULL,
  end_ms BIGINT NOT NULL,
  status VARCHAR(16) NOT NULL,
  failure_code VARCHAR(40) NULL,
  job_id CHAR(36) NULL,
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (video_id, source_version, modality, unit_key),
  CONSTRAINT fk_video_unit_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id)
);
