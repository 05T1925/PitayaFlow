-- PF-S3-02: narrow per-video counters, so the list and the single-video view stop aggregating
-- pf_video_danmu / pf_video_play on every request.
--
-- danmu_count / danmu_revision are written in the danmu send transaction and play_total in the
-- counted-play transaction (PublicVideoService.recordPlay); every maintenance UPDATE must hit exactly
-- one row, otherwise that transaction fails. The row is created together with the video
-- (PublicVideoService.upload) and backfilled here for existing videos.
--   danmu_count    = rows in pf_video_danmu for the video (all source versions, as the old list counted)
--   danmu_revision = monotonic; +1 per accepted danmu, never moves back
--   play_total     = SUM(pf_video_play.play_total) for the video
--
-- Rollback: DROP TABLE pf_video_stats. Nothing else reads it; the previous aggregation needs no
-- data from this table. V17 is reserved for PF-S3-03.
CREATE TABLE pf_video_stats (
  video_id CHAR(36) NOT NULL PRIMARY KEY,
  danmu_count BIGINT NOT NULL DEFAULT 0,
  danmu_revision BIGINT NOT NULL DEFAULT 0,
  play_total BIGINT NOT NULL DEFAULT 0,
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_video_stats_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id) ON DELETE CASCADE
);

INSERT INTO pf_video_stats(video_id,danmu_count,danmu_revision,play_total)
SELECT v.id,
       (SELECT COUNT(*) FROM pf_video_danmu d WHERE d.video_id=v.id),
       (SELECT COUNT(*) FROM pf_video_danmu d WHERE d.video_id=v.id),
       (SELECT COALESCE(SUM(p.play_total),0) FROM pf_video_play p WHERE p.video_id=v.id)
FROM pf_public_video v;
