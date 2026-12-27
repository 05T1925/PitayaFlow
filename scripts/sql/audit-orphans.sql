-- Read-only orphan audit across core PitayaFlow domain tables.
-- Safe to run against a read replica or maintenance snapshot.

SELECT 'pf_job_orphan_media' AS audit_item, COUNT(*) AS orphan_count
FROM pf_job j
LEFT JOIN pf_media m ON m.id = j.media_id
WHERE j.subject_kind = 'MEDIA' AND m.id IS NULL
UNION ALL
SELECT 'pf_job_orphan_public_video', COUNT(*)
FROM pf_job j
LEFT JOIN pf_public_video v ON v.id = j.media_id
WHERE j.subject_kind = 'PUBLIC_VIDEO' AND v.id IS NULL
UNION ALL
SELECT 'pf_outbox_orphan_job', COUNT(*)
FROM pf_outbox o
LEFT JOIN pf_job j ON j.id = o.job_id
WHERE j.id IS NULL
UNION ALL
SELECT 'pf_transcript_source_orphan_media', COUNT(*)
FROM pf_transcript_source ts
LEFT JOIN pf_media m ON m.id = ts.media_id
WHERE m.id IS NULL
UNION ALL
SELECT 'pf_review_result_orphan_job', COUNT(*)
FROM pf_review_result rr
LEFT JOIN pf_job j ON j.id = rr.job_id
WHERE j.id IS NULL
UNION ALL
SELECT 'pf_video_qa_turn_orphan_thread', COUNT(*)
FROM pf_video_qa_turn t
LEFT JOIN pf_video_qa_thread th ON th.id = t.thread_id
WHERE th.id IS NULL
UNION ALL
SELECT 'pf_artifact_write_expired_pending', COUNT(*)
FROM pf_artifact_write aw
WHERE aw.status = 'PENDING' AND aw.expires_at < NOW(3)
UNION ALL
SELECT 'pf_video_channel_orphan_video', COUNT(*)
FROM pf_video_channel vc
LEFT JOIN pf_public_video v ON v.id = vc.video_id
WHERE v.id IS NULL
UNION ALL
SELECT 'pf_video_reaction_orphan_video', COUNT(*)
FROM pf_video_reaction vr
LEFT JOIN pf_public_video v ON v.id = vr.video_id
WHERE v.id IS NULL
UNION ALL
SELECT 'pf_video_comment_orphan_video', COUNT(*)
FROM pf_video_comment cm
LEFT JOIN pf_public_video v ON v.id = cm.video_id
WHERE v.id IS NULL
UNION ALL
SELECT 'pf_comment_watch_item_orphan_comment', COUNT(*)
FROM pf_comment_watch_item cwi
LEFT JOIN pf_video_comment cm ON cm.id = cwi.comment_id
WHERE cm.id IS NULL
UNION ALL
SELECT 'pf_attempt_metrics_orphan_user', COUNT(*)
FROM pf_attempt_metrics am
LEFT JOIN pf_user u ON u.id = am.owner_id
WHERE u.id IS NULL
UNION ALL
SELECT 'pf_watch_history_orphan_video', COUNT(*)
FROM pf_watch_history wh
LEFT JOIN pf_public_video v ON v.id = wh.video_id
WHERE v.id IS NULL;
