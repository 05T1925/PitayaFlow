-- PF-LV-13: learner questions about a published video (DSH scenario video-qa).
--
-- pf_video_qa_thread   one thread per learner, video and source version; a new version makes it read-only.
-- pf_video_qa_turn     one question per turn (at most 5 per thread, enforced at admission); answer_json holds
--                      only the sentences that passed the program gates, with server-filled citations.
-- pf_video_qa_feedback one verdict per (turn, user); a repeated PUT updates the row.
--
-- Withdrawing a video deletes its threads, turns and feedback (PublicVideoService.withdraw, children
-- first: feedback, turns, threads) under the video row lock alone. It never locks the statistics row: no
-- danmu send or counted play locks a question row, and taking the statistics row would queue withdraw
-- behind every concurrent send (S3-03 R3). Admission, publication and feedback lock the video row before
-- any question row, in the same direction. Deleting a user removes their threads and feedback through the
-- cascades below. The VIDEO_QA jobs themselves live in pf_job
-- (operation VIDEO_QA, subject_kind PUBLIC_VIDEO); no existing table is altered.
--
-- Rollback (in this order):
--   DROP TABLE pf_video_qa_feedback;
--   DROP TABLE pf_video_qa_turn;
--   DROP TABLE pf_video_qa_thread;
--   -- optional, to remove the jobs as well:
--   DELETE g FROM pf_agent_grant g JOIN pf_job j ON j.id=g.job_id WHERE j.operation='VIDEO_QA';
--   DELETE o FROM pf_outbox o JOIN pf_job j ON j.id=o.job_id WHERE j.operation='VIDEO_QA';
--   DELETE FROM pf_job WHERE operation='VIDEO_QA';   -- pf_job_policy / pf_attempt_trace cascade
--   DELETE FROM flyway_schema_history WHERE version='19';

CREATE TABLE pf_video_qa_thread (
  id CHAR(36) NOT NULL PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  video_id CHAR(36) NOT NULL,
  source_version BIGINT NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_video_qa_thread_owner FOREIGN KEY (owner_id) REFERENCES pf_user(id) ON DELETE CASCADE,
  CONSTRAINT fk_video_qa_thread_video FOREIGN KEY (video_id) REFERENCES pf_public_video(id),
  INDEX idx_video_qa_thread_video (video_id),
  INDEX idx_video_qa_thread_owner (owner_id, video_id)
);

CREATE TABLE pf_video_qa_turn (
  id CHAR(36) NOT NULL PRIMARY KEY,
  thread_id CHAR(36) NOT NULL,
  turn_no INT NOT NULL,
  question VARCHAR(200) NOT NULL,
  job_id CHAR(36) NOT NULL,
  status VARCHAR(16) NOT NULL,
  answer_json MEDIUMTEXT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_video_qa_turn_thread FOREIGN KEY (thread_id) REFERENCES pf_video_qa_thread(id) ON DELETE CASCADE,
  UNIQUE KEY uk_video_qa_turn_no (thread_id, turn_no),
  UNIQUE KEY uk_video_qa_turn_job (job_id),
  CONSTRAINT ck_video_qa_turn_status CHECK (status IN ('PENDING','ANSWERED','NO_EVIDENCE','FAILED'))
);

CREATE TABLE pf_video_qa_feedback (
  turn_id CHAR(36) NOT NULL,
  user_id BIGINT NOT NULL,
  verdict VARCHAR(16) NOT NULL,
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (turn_id, user_id),
  CONSTRAINT fk_video_qa_feedback_turn FOREIGN KEY (turn_id) REFERENCES pf_video_qa_turn(id) ON DELETE CASCADE,
  CONSTRAINT fk_video_qa_feedback_user FOREIGN KEY (user_id) REFERENCES pf_user(id) ON DELETE CASCADE,
  CONSTRAINT ck_video_qa_feedback_verdict CHECK (verdict IN ('HELPFUL','WRONG_EVIDENCE','NOT_HELPFUL'))
);
