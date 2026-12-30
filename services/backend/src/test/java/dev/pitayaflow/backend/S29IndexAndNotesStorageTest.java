package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.notes.CourseNotesImpactService;
import dev.pitayaflow.backend.notes.CourseNotesService;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import dev.pitayaflow.backend.retrieval.LocalHybridVectorRetriever;
import dev.pitayaflow.backend.retrieval.VideoIndexRepairService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real MySQL 8.4.13 integration suite (class #48) for S29 conditional triggers:
 * 7) Video embedding index-gap diagnosis, Outbox/Worker idempotent VIDEO_INDEX repair, orphan
 *    cleanup, stale-revision abort, and withdrawn skip;
 * 8) Course-notes subtitle-change chapter impact preview & manual-revision-preserving partial
 *    recomputation with segment_id rebinding.
 */
@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class S29IndexAndNotesStorageTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static JdbcTemplate db;
    private static TransactionTemplate tx;

    private final List<Long> userIds = new ArrayList<>();
    private final List<String> videoIds = new ArrayList<>();
    private long creator;
    private long learner;
    private long outsider;

    @BeforeAll
    static void migrate() {
        String url = System.getenv("PF_DB_URL");
        assertNotNull(url);
        var source = new DriverManagerDataSource(url, "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    @BeforeEach
    void createUsers() {
        String tag = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        creator = insertUser("s29i_c_" + tag);
        learner = insertUser("s29i_l_" + tag);
        outsider = insertUser("s29i_o_" + tag);
    }

    @AfterEach
    void cleanup() {
        for (String videoId : videoIds) {
            db.update("DELETE FROM pf_course_note WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_embedding WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_outbox WHERE job_id IN (SELECT id FROM pf_job WHERE media_id=?)", videoId);
            db.update("DELETE FROM pf_job_policy WHERE job_id IN (SELECT id FROM pf_job WHERE media_id=?)", videoId);
            db.update("DELETE FROM pf_job WHERE media_id=?", videoId);
            db.update("DELETE FROM pf_video_segment WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
        }
        for (Long uid : userIds) {
            db.update("DELETE FROM pf_user WHERE id=?", uid);
        }
    }

    private long insertUser(String username) {
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,'s29-test-only','USER')", username);
        long id = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, username);
        userIds.add(id);
        return id;
    }

    private String insertVideo(long ownerId, String title, long durationMs, String status) {
        String id = UUID.randomUUID().toString();
        videoIds.add(id);
        db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,"
                        + "source_version,evidence_revision,status,rights_confirmed_at) "
                        + "VALUES(?,?,?,?,?,2048,?,1,1,?,NOW(3))",
                id, ownerId, "s29/" + id + ".mp4", title, "a".repeat(64), durationMs, status);
        return id;
    }

    @Test
    @SuppressWarnings("unchecked")
    void captionImportIndexGapDiagnosedRepairedViaOutboxAndGuardsOrphansDriftWithdraw() {
        String videoId = insertVideo(creator, "MySQL 8.4 索引与执行计划精讲", 300_000L, "DRAFT");
        VideoLearningService learning = new VideoLearningService(db, null, tx);
        String vttV1 = """
                WEBVTT

                00:00:02.000 --> 00:00:18.000
                联合索引遵循最左前缀匹配原则，范围查询会截断后续列索引使用。

                00:00:25.000 --> 00:00:45.000
                覆盖索引可以直接从二级索引返回结果，避免回表访问聚簇索引。

                00:01:00.000 --> 00:01:22.000
                复合游标分页需要保证排序方向一致，避免出现 Using filesort。

                00:01:30.000 --> 00:01:55.000
                InnoDB 间隙锁用于防止可重复读隔离级别下的幻读问题。
                """;
        learning.importCaptions(videoId, creator, 1L, "PUBLISHER_ASR", "zh-CN", "vtt", vttV1);
        // Add one non-quotable interaction segment that must never be indexed.
        db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,origin,time_precision,text_content) "
                        + "VALUES(?,1,5000,6000,'INTERACTION','DANMU','PLAYBACK_MS','观众弹幕不应入索引')",
                videoId);
        db.update("UPDATE pf_public_video SET status='PUBLISHED' WHERE id=?", videoId);

        LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(db, JSON, new AnalysisModeRouter());
        QueueAdmissionService admission = new QueueAdmissionService(db, tx);
        VideoIndexRepairService repair = new VideoIndexRepairService(db, tx, retriever, JSON, null, admission, null);
        PolicySnapshots policies = new PolicySnapshots(
                db, JSON, System.getenv().getOrDefault("PF_CONTRACTS_DIR", "../../packages/contracts"));
        JobLease leases = new JobLease(db, policies);
        JobService jobs = new JobService(db, tx, null, null, null, JSON, null, leases, null, null, null, policies,
                null, null, false, repair);

        // Outsider cannot diagnose.
        ApiError outsiderErr = assertThrows(ApiError.class, () -> repair.diagnose(outsider, false, videoId));
        assertEquals(404, outsiderErr.getStatusCode().value());

        // Diagnose detects all 4 missing quotable segments after caption import.
        Map<String, Object> before = repair.diagnose(creator, false, videoId);
        assertEquals(4, ((Number) before.get("eligible_segments")).intValue());
        assertEquals(1, ((Number) before.get("non_quotable_segments")).intValue());
        assertEquals(0, ((Number) before.get("indexed_segments")).intValue());
        assertEquals(4, ((Number) before.get("missing_segments")).intValue());
        assertEquals(true, before.get("needs_repair"));

        // Enqueue asynchronous VIDEO_INDEX job via pf_job + pf_outbox; replay deduplicates.
        Map<String, Object> firstEnqueue = repair.enqueueRepairJob(creator, false, videoId, null);
        String jobId = String.valueOf(firstEnqueue.get("job_id"));
        assertEquals("QUEUED", firstEnqueue.get("status"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM pf_outbox WHERE job_id=?", Integer.class, jobId));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM pf_job_policy WHERE job_id=?", Integer.class, jobId));

        Map<String, Object> replayEnqueue = repair.enqueueRepairJob(creator, false, videoId, null);
        assertEquals(jobId, replayEnqueue.get("job_id"));
        assertEquals(1, db.queryForObject(
                "SELECT COUNT(*) FROM pf_job WHERE media_id=? AND operation='VIDEO_INDEX'", Integer.class, videoId));

        // Execute via JobService.run (Worker path).
        jobs.run(jobId);
        assertEquals("SUCCEEDED", db.queryForObject("SELECT status FROM pf_job WHERE id=?", String.class, jobId));
        assertEquals(4, db.queryForObject(
                "SELECT COUNT(*) FROM pf_video_embedding WHERE video_id=? AND source_version=1", Integer.class, videoId));

        // Diagnose is now completely healthy; repeated repairNow does 0 writes.
        Map<String, Object> after = repair.diagnose(creator, false, videoId);
        assertEquals(4, ((Number) after.get("indexed_segments")).intValue());
        assertEquals(0, ((Number) after.get("missing_segments")).intValue());
        assertEquals(false, after.get("needs_repair"));

        Map<String, Object> noop = repair.repairNow(creator, false, videoId);
        assertEquals("NOOP", noop.get("status"));
        assertEquals(0, ((Number) noop.get("repaired_segments")).intValue());

        // Re-import captions in DRAFT (same source_version=1, new segment IDs, evidence_revision increments) -> creates orphans.
        db.update("UPDATE pf_public_video SET status='DRAFT' WHERE id=?", videoId);
        String vttV2 = """
                WEBVTT

                00:00:02.000 --> 00:00:18.000
                联合索引遵循最左前缀匹配原则，范围查询会截断后续列索引使用。

                00:00:25.000 --> 00:00:45.000
                覆盖索引可以直接从二级索引返回结果，并减少随机 IO。
                """;
        learning.importCaptions(videoId, creator, 1L, "PUBLISHER_ASR", "zh-CN", "vtt", vttV2);
        db.update("UPDATE pf_public_video SET status='PUBLISHED' WHERE id=?", videoId);

        Map<String, Object> drifted = repair.diagnose(creator, false, videoId);
        assertEquals(2, ((Number) drifted.get("eligible_segments")).intValue());
        assertEquals(2, ((Number) drifted.get("missing_segments")).intValue());
        assertEquals(4, ((Number) drifted.get("orphan_embeddings")).intValue());

        // Passing stale expectedEvidenceRevision=1 (DB is now 3) must abort with 0 writes.
        Map<String, Object> staleAbort = repair.executeRepairJob(
                UUID.randomUUID().toString(), videoId, 1L, 1L, creator, null, null);
        assertEquals("STALE_ABORTED", staleAbort.get("status"));
        assertEquals(4, db.queryForObject(
                "SELECT COUNT(*) FROM pf_video_embedding WHERE video_id=? AND source_version=1", Integer.class, videoId));

        // Fresh sync repair cleans all 4 orphans and writes exact 2 new segments.
        Map<String, Object> cleaned = repair.repairNow(creator, false, videoId);
        assertEquals("REPAIRED", cleaned.get("status"));
        assertEquals(2, ((Number) cleaned.get("repaired_segments")).intValue());
        assertEquals(4, ((Number) cleaned.get("removed_orphans")).intValue());
        assertEquals(2, db.queryForObject(
                "SELECT COUNT(*) FROM pf_video_embedding WHERE video_id=? AND source_version=1", Integer.class, videoId));

        // Withdrawn video skips repair without writing or enqueuing.
        db.update("UPDATE pf_public_video SET status='WITHDRAWN' WHERE id=?", videoId);
        Map<String, Object> withdrawn = repair.enqueueRepairJob(creator, false, videoId, null);
        assertEquals("SKIPPED_WITHDRAWN", withdrawn.get("status"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void courseNotesImpactPreviewAndPartialRecomputePreserveManualRevisionAndRebindIds() {
        // 27-minute course with clear 3-chapter layout (~8.5 min each, separated by 30s pauses).
        String videoId = insertVideo(creator, "分布式共识与存储引擎三章精讲", 1_620_000L, "DRAFT");
        VideoLearningService learning = new VideoLearningService(db, null, tx);
        String vttV1 = """
                WEBVTT

                00:00:05.000 --> 00:04:00.000
                第一章讲 Raft 领导者选举为什么需要随机选举超时来避免活锁。

                00:04:05.000 --> 00:08:30.000
                注意候选者在发起投票前必须先递增当前任期并投票给自己。

                00:09:00.000 --> 00:13:00.000
                第二章讲日志复制如何通过 prevLogIndex 与 prevLogTerm 保证一致性。

                00:13:05.000 --> 00:17:30.000
                易错点是不能直接提交之前任期在多数派复制的日志，必须附带当前任期提交。

                00:18:00.000 --> 00:22:00.000
                第三章讲快照压缩如何截断旧日志并避免慢节点追赶耗时过长。

                00:22:05.000 --> 00:26:30.000
                注意安装快照时需要原子替换状态机，防止部分应用导致数据损坏。
                """;
        learning.importCaptions(videoId, creator, 1L, "PUBLISHER_ASR", "zh-CN", "vtt", vttV1);
        db.update("UPDATE pf_public_video SET status='PUBLISHED' WHERE id=?", videoId);

        CourseNotesService notesService = new CourseNotesService(db, tx, JSON);
        CourseNotesImpactService impactService = new CourseNotesImpactService(db, tx, JSON, notesService);

        Map<String, Object> generated = notesService.generate(learner, videoId, 1L);
        String notesId = String.valueOf(generated.get("notes_id"));
        List<Map<String, Object>> initialChapters = (List<Map<String, Object>>) generated.get("chapters");
        assertEquals(3, initialChapters.size());

        // Capture chapter 3's original segment_id before re-import.
        long ch3OldSegId = firstCitationSegmentId(initialChapters.get(2));
        assertTrue(ch3OldSegId > 0);

        // Learner manually revises chapter 2.
        String customInstruction = "重点整理 Raft 日志一致性与前任期提交陷阱";
        notesService.reviseChapter(learner, notesId, 2, customInstruction);
        Map<String, Object> afterRevise = notesService.detail(learner, notesId);
        List<Map<String, Object>> revisedChapters = (List<Map<String, Object>>) afterRevise.get("chapters");
        assertEquals(1, ((Number) revisedChapters.get(1).get("revision_count")).intValue());
        assertEquals(customInstruction, revisedChapters.get(1).get("instruction"));

        // Full subtitle re-import (all AUTO_INCREMENT segment IDs change!), editing ONLY chapter 1 text.
        db.update("UPDATE pf_public_video SET status='DRAFT' WHERE id=?", videoId);
        String vttV2 = """
                WEBVTT

                00:00:05.000 --> 00:04:00.000
                第一章更新：Raft 选举采用 PreVote 预投票加随机超时，防止分区节点打乱任期。

                00:04:05.000 --> 00:08:30.000
                注意候选者在发起投票前必须先递增当前任期并投票给自己。

                00:09:00.000 --> 00:13:00.000
                第二章讲日志复制如何通过 prevLogIndex 与 prevLogTerm 保证一致性。

                00:13:05.000 --> 00:17:30.000
                易错点是不能直接提交之前任期在多数派复制的日志，必须附带当前任期提交。

                00:18:00.000 --> 00:22:00.000
                第三章讲快照压缩如何截断旧日志并避免慢节点追赶耗时过长。

                00:22:05.000 --> 00:26:30.000
                注意安装快照时需要原子替换状态机，防止部分应用导致数据损坏。
                """;
        learning.importCaptions(videoId, creator, 1L, "PUBLISHER_ASR", "zh-CN", "vtt", vttV2);
        db.update("UPDATE pf_public_video SET status='PUBLISHED' WHERE id=?", videoId);

        // Outsider cannot preview impact or recompute.
        ApiError outsiderErr = assertThrows(ApiError.class, () -> impactService.previewImpact(outsider, notesId));
        assertEquals(404, outsiderErr.getStatusCode().value());

        // Impact preview must detect ch1 TEXT_CHANGED, ch2 PRESERVE_MANUAL, ch3 REUSABLE_REBIND despite all new IDs.
        Map<String, Object> preview = impactService.previewImpact(learner, notesId);
        assertEquals(true, preview.get("has_changes"));
        List<Map<String, Object>> previewChapters = (List<Map<String, Object>>) preview.get("chapters");
        assertEquals(3, previewChapters.size());
        assertEquals(CourseNotesImpactService.IMPACT_TEXT_CHANGED, previewChapters.get(0).get("impact_status"));
        assertEquals(CourseNotesImpactService.ACTION_RECOMPUTE, previewChapters.get(0).get("default_action"));
        assertEquals(true, previewChapters.get(1).get("has_manual_revision"));
        assertEquals(CourseNotesImpactService.ACTION_PRESERVE_MANUAL, previewChapters.get(1).get("default_action"));
        assertEquals(CourseNotesImpactService.IMPACT_REUSABLE_REBIND, previewChapters.get(2).get("impact_status"));
        assertEquals(CourseNotesImpactService.ACTION_REBIND_ONLY, previewChapters.get(2).get("default_action"));

        Map<String, Object> summary = (Map<String, Object>) preview.get("summary");
        assertEquals(2, ((Number) summary.get("reusable_chapters")).intValue());
        assertEquals(1, ((Number) summary.get("recompute_chapters")).intValue());
        assertEquals(1, ((Number) summary.get("manual_revision_chapters")).intValue());

        // Execute partial recomputation preserving manual revisions.
        Map<String, Object> recomputed = impactService.recomputeAffected(learner, notesId, true, List.of(), null);
        assertEquals(false, recomputed.get("read_only"));
        Map<String, Object> recSummary = (Map<String, Object>) recomputed.get("recompute_summary");
        assertEquals(1, ((Number) recSummary.get("recomputed_chapters")).intValue());
        assertEquals(1, ((Number) recSummary.get("preserved_manual_chapters")).intValue());
        assertEquals(0, ((Number) recSummary.get("overwritten_manual_chapters")).intValue());
        assertTrue(((Number) recSummary.get("reused_chapters")).intValue() >= 1);

        List<Map<String, Object>> updatedChapters = (List<Map<String, Object>>) recomputed.get("chapters");
        assertEquals(3, updatedChapters.size());
        // Chapter 1 reflects the newly edited PreVote text.
        assertTrue(updatedChapters.get(0).toString().contains("PreVote"));
        // Chapter 2 preserves manual revision count, instruction, and explicit flag.
        assertEquals(1, ((Number) updatedChapters.get(1).get("revision_count")).intValue());
        assertEquals(customInstruction, updatedChapters.get(1).get("instruction"));
        assertEquals(true, updatedChapters.get(1).get("manual_revision_preserved"));
        // Chapter 3 was rebound to the brand-new segment_id in pf_video_segment.
        long ch3NewSegId = firstCitationSegmentId(updatedChapters.get(2));
        assertTrue(ch3NewSegId > 0);
        assertNotEquals(ch3OldSegId, ch3NewSegId);
        assertEquals(1, db.queryForObject(
                "SELECT COUNT(*) FROM pf_video_segment WHERE id=? AND video_id=?", Integer.class, ch3NewSegId, videoId));
    }

    @SuppressWarnings("unchecked")
    private static long firstCitationSegmentId(Map<String, Object> chapter) {
        for (String sec : List.of("key_points", "self_test", "mistakes")) {
            Object raw = chapter.get(sec);
            if (!(raw instanceof List<?> items)) {
                continue;
            }
            for (Object item : items) {
                if (!(item instanceof Map<?, ?> map)) {
                    continue;
                }
                Object cits = map.get("citations");
                if (!(cits instanceof List<?> citList)) {
                    continue;
                }
                for (Object cit : citList) {
                    if (cit instanceof Map<?, ?> citMap && citMap.get("segment_id") instanceof Number n) {
                        return n.longValue();
                    }
                }
            }
        }
        return -1L;
    }
}
