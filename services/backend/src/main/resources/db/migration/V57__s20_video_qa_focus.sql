-- Time is part of a thread's immutable evidence scope. NULL/NULL keeps full-video history.
ALTER TABLE pf_video_qa_thread
    ADD COLUMN focus_start_ms BIGINT NULL,
    ADD COLUMN focus_end_ms BIGINT NULL,
    ADD CONSTRAINT ck_video_qa_focus CHECK (
        (focus_start_ms IS NULL AND focus_end_ms IS NULL)
        OR (focus_start_ms IS NOT NULL AND focus_end_ms IS NOT NULL
            AND focus_start_ms >= 0 AND focus_end_ms > focus_start_ms
            AND focus_end_ms - focus_start_ms <= 300000)
    );
