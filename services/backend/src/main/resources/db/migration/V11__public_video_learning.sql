CREATE TABLE pf_public_video (
  id CHAR(36) NOT NULL PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  object_key VARCHAR(128) NOT NULL UNIQUE,
  title VARCHAR(120) NOT NULL,
  content_sha256 CHAR(64) NOT NULL,
  size_bytes BIGINT NOT NULL,
  duration_ms BIGINT NOT NULL,
  source_version BIGINT NOT NULL DEFAULT 1,
  status VARCHAR(16) NOT NULL,
  rights_confirmed_at TIMESTAMP(3) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_public_video_owner FOREIGN KEY (owner_id) REFERENCES pf_user(id),
  INDEX idx_public_video_visibility (status, created_at)
);

CREATE TABLE pf_video_segment (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  video_id CHAR(36) NOT NULL,
  source_version BIGINT NOT NULL,
  start_ms BIGINT NOT NULL,
  end_ms BIGINT NOT NULL,
  source_type VARCHAR(16) NOT NULL,
  text_content VARCHAR(600) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_video_segment_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id),
  INDEX idx_video_segment_source (video_id, source_version, start_ms)
);

CREATE TABLE pf_video_danmu (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  video_id CHAR(36) NOT NULL,
  source_version BIGINT NOT NULL,
  sender_id BIGINT NOT NULL,
  playback_ms BIGINT NOT NULL,
  text_content VARCHAR(160) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_video_danmu_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id),
  CONSTRAINT fk_video_danmu_sender FOREIGN KEY (sender_id) REFERENCES pf_user(id),
  INDEX idx_video_danmu_timeline (video_id, source_version, playback_ms, id),
  INDEX idx_video_danmu_rate (video_id, sender_id, created_at)
);

CREATE TABLE pf_video_retired_object (
  object_key VARCHAR(128) NOT NULL PRIMARY KEY,
  retired_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
);
