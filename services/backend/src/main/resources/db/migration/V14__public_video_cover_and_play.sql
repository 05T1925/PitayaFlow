-- PF-MEDIA-03: public video cover + deduplicated play counting.
-- 封面与 source_version 同源，避免"封面是旧版、视频是新版"。
ALTER TABLE pf_public_video
  ADD COLUMN cover_key VARCHAR(255) NULL,
  ADD COLUMN cover_version BIGINT NULL;

-- 一键去重播放计数：同一 (video_id, user_id) 只保留最后计数时间与累计次数。
-- window 判定由应用层用 last_play_at <= NOW(3) - INTERVAL 10 MINUTE 完成；
-- 不记录 IP、不记录请求头，不做跨用户画像。
CREATE TABLE pf_video_play (
  video_id CHAR(36) NOT NULL,
  user_id BIGINT NOT NULL,
  last_play_at TIMESTAMP(3) NOT NULL,
  play_total BIGINT NOT NULL DEFAULT 0,
  CONSTRAINT fk_video_play_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id),
  CONSTRAINT fk_video_play_user FOREIGN KEY (user_id) REFERENCES pf_user(id),
  PRIMARY KEY (video_id, user_id),
  INDEX idx_video_play_recent (video_id, last_play_at)
);
