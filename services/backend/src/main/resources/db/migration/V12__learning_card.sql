-- PF-S5-01: viewer-private handwritten learning cards bound to a versioned,
-- currently-published public-video source segment. No video bytes, no long
-- source text, no interview data is copied here. The source reference may go
-- SOURCE_STALE (withdrawn/replaced) but the viewer's own notes always remain.
CREATE TABLE pf_learning_card (
  id CHAR(36) NOT NULL PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  video_id CHAR(36) NOT NULL,
  source_version BIGINT NOT NULL,
  segment_id BIGINT NOT NULL,
  start_ms BIGINT NOT NULL,
  end_ms BIGINT NOT NULL,
  question TEXT,
  note TEXT NOT NULL,
  current_revision BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_learning_card_owner FOREIGN KEY (owner_id) REFERENCES pf_user(id),
  INDEX idx_learning_card_owner (owner_id, updated_at)
);
