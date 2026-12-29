-- Existing uploads stay private. A public draft starts with an owner attestation
-- and can never resolve to a private media id (or vice versa).
ALTER TABLE pf_upload_session
    ADD COLUMN public_title VARCHAR(120) NULL,
    ADD COLUMN public_rights_confirmed_at DATETIME(3) NULL,
    ADD COLUMN video_id CHAR(36) NULL,
    ADD CONSTRAINT ck_pf_upload_target CHECK (
        (public_title IS NULL AND public_rights_confirmed_at IS NULL AND video_id IS NULL)
        OR (public_title IS NOT NULL AND CHAR_LENGTH(TRIM(public_title)) > 0
            AND public_rights_confirmed_at IS NOT NULL AND media_id IS NULL
            AND ((status = 'COMPLETED' AND video_id IS NOT NULL)
                OR (status <> 'COMPLETED' AND video_id IS NULL)))
    );

ALTER TABLE pf_public_video ADD COLUMN audio_stream_count INT NULL;

INSERT INTO pf_channel (slug, name, description, sort_order) VALUES
    ('study-life', '学习日常', '课堂笔记、自习记录与学习方法', 70),
    ('life-notes', '生活思考', '生活随拍、个人随笔与成长记录', 80),
    ('science', '科学与影像', '科学解读、自然观察与影像创作', 90),
    ('system-design', '系统设计', '系统设计案例、技术方案与工程取舍', 100)
ON DUPLICATE KEY UPDATE slug = pf_channel.slug;
