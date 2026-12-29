-- S21: the caption keyset path filters the current version and narration source,
-- then seeks (start_ms,id). Keep the older prefix index because general segment
-- reads do not always constrain source_type and still benefit from it.
ALTER TABLE pf_video_segment
    ADD COLUMN caption_lang VARCHAR(16) NULL,
    ADD INDEX idx_video_segment_caption_window (video_id, source_version, source_type, start_ms, id);
