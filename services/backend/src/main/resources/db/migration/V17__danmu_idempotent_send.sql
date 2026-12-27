-- PF-S3-03: idempotent danmu sends, and a rate limit that no longer needs the video row lock.
--
-- client_event_id: chosen by the client per send (UUID) and required by POST /videos/{id}/danmu.
-- The unique key makes a resent request with the same id resolve to the row it already wrote. Rows
-- written before V17 keep NULL; a MySQL unique index does not compare NULLs, so they never collide.
--
-- pf_video_danmu_rate: one narrow row per (video, sender) holding the last accepted send time. The send
-- transaction locks it first, then the pf_video_stats row, then reads the video row with a shared lock
-- (VideoLearningService.sendDanmu). It deliberately has no foreign key: the foreign-key check would take
-- a shared lock on the pf_public_video row before the stats row and reverse that order. A row only
-- survives when its send committed; a refused send rolls its rate row back with it.
--
-- Rollback: DROP TABLE pf_video_danmu_rate; ALTER TABLE pf_video_danmu DROP INDEX uk_video_danmu_client_event,
-- DROP COLUMN client_event_id; and restore the V16 send path (video row FOR UPDATE, rate by COUNT over
-- idx_video_danmu_rate, which is kept for that reason). Rows written in between stay valid.
ALTER TABLE pf_video_danmu
  ADD COLUMN client_event_id CHAR(36) NULL,
  ADD UNIQUE KEY uk_video_danmu_client_event (video_id, sender_id, client_event_id);

CREATE TABLE pf_video_danmu_rate (
  video_id CHAR(36) NOT NULL,
  sender_id BIGINT NOT NULL,
  last_sent_at TIMESTAMP(3) NOT NULL,
  PRIMARY KEY (video_id, sender_id)
);
