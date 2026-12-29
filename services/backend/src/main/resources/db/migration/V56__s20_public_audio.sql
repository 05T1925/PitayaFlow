-- Public drafts still require their own upload and explicit publication rights.
-- Pre-S20 sources were admitted as MP4; this does not inspect or expose pf_media.
ALTER TABLE pf_public_video
    ADD COLUMN media_kind VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'MP4',
    ADD CONSTRAINT ck_pf_public_video_media_kind CHECK (
        media_kind = 'MP4' OR (
            media_kind = 'MP3'
            AND COALESCE(has_audio, 0) = 1 AND COALESCE(audio_stream_count, 0) = 1
            AND COALESCE(audio_codec, '') = 'mp3'
            AND COALESCE(audio_sample_rate, 0) > 0 AND COALESCE(audio_channels, 0) > 0
            AND COALESCE(video_width, 0) = 0 AND COALESCE(video_height, 0) = 0
        )
    );
