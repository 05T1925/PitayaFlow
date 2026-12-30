package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.interview.InterviewAnalyticsService;
import dev.pitayaflow.backend.interview.InterviewGapRepracticeService;
import dev.pitayaflow.backend.interview.PracticeDiffService;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import dev.pitayaflow.backend.watch.FeedbackFocusService;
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
 * Real MySQL 8.4.13 integration suite (class #47) for S29 Batch 3 user loops:
 * 5) Creator question-focused audience feedback recall & stale watch approval rejection;
 * 6) Interview-gap public-course study & repractice three-column truth, stale guards, and privacy.
 */
@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class S29UserLoopsStorageTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static JdbcTemplate db;
    private static TransactionTemplate tx;

    private final List<Long> userIds = new ArrayList<>();
    private final List<String> videoIds = new ArrayList<>();
    private final List<String> mediaIds = new ArrayList<>();
    private long creator;
    private long viewerA;
    private long viewerB;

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
        creator = insertUser("s29c_" + tag);
        viewerA = insertUser("s29a_" + tag);
        viewerB = insertUser("s29b_" + tag);
    }

    @AfterEach
    void cleanup() {
        for (String mediaId : mediaIds) {
            db.update("DELETE FROM pf_learning_card WHERE interview_media_id=?", mediaId);
            db.update("DELETE FROM pf_practice_answer_revision WHERE media_id=?", mediaId);
            db.update("DELETE FROM pf_practice_answer WHERE media_id=?", mediaId);
            db.update("DELETE FROM pf_review_result WHERE job_id IN (SELECT id FROM pf_job WHERE media_id=?)", mediaId);
            db.update("DELETE FROM pf_review_input WHERE job_id IN (SELECT id FROM pf_job WHERE media_id=?)", mediaId);
            db.update("DELETE FROM pf_review_outline WHERE source_id IN (SELECT id FROM pf_transcript_source WHERE media_id=?)", mediaId);
            db.update("DELETE FROM pf_transcript_revision WHERE source_id IN (SELECT id FROM pf_transcript_source WHERE media_id=?)", mediaId);
            db.update("DELETE FROM pf_transcript_source WHERE media_id=?", mediaId);
            db.update("DELETE FROM pf_job WHERE media_id=?", mediaId);
            db.update("DELETE FROM pf_media WHERE id=?", mediaId);
        }
        for (String videoId : videoIds) {
            db.update("DELETE FROM pf_learning_card WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_comment_watch_item WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_comment_watch_config WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_creator_feedback_report WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_feedback_snapshot WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_comment WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_danmu WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_segment WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
        }
        for (Long uid : userIds) {
            db.update("DELETE FROM pf_learning_card WHERE owner_id=?", uid);
            db.update("DELETE FROM pf_user WHERE id=?", uid);
        }
    }

    private long insertUser(String username) {
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,'s29-test-only','USER')", username);
        long id = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, username);
        userIds.add(id);
        return id;
    }

    private String insertPublishedVideo(long ownerId, String title, long durationMs) {
        String id = UUID.randomUUID().toString();
        videoIds.add(id);
        db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,"
                        + "source_version,status,rights_confirmed_at) VALUES(?,?,?,?,?,1024,?,1,'PUBLISHED',NOW(3))",
                id, ownerId, "s29/" + id + ".mp4", title, "a".repeat(64), durationMs);
        return id;
    }

    private long insertSegment(String videoId, long startMs, long endMs, String sourceType, String origin, String text) {
        db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,origin,time_precision,text_content) "
                        + "VALUES(?,1,?,?,?,?,?,?)",
                videoId, startMs, endMs, sourceType, origin, VideoSegmentOrigin.defaultTimePrecision(origin), text);
        return db.queryForObject(
                "SELECT id FROM pf_video_segment WHERE video_id=? ORDER BY id DESC LIMIT 1",
                Long.class, videoId);
    }

    private String insertComment(String videoId, long authorId, String parentId, String rootId, int likes, String body) {
        String id = UUID.randomUUID().toString();
        String effectiveRoot = rootId == null ? id : rootId;
        db.update("INSERT INTO pf_video_comment(id,video_id,author_id,parent_id,root_id,body,like_count,status,source_version,body_revision) "
                        + "VALUES(?,?,?,?,?,?,?,'ACTIVE',1,1)",
                id, videoId, authorId, parentId, effectiveRoot, body, likes);
        return id;
    }

    @Test
    @SuppressWarnings("unchecked")
    void feedbackFocusRecallsLowLikeTechnicalThreadWithRootReplyAnchorsAndWatchMetadata() {
        String videoId = insertPublishedVideo(creator, "Spring Boot 依赖安装排查实战", 600_000L);
        long authSegId = insertSegment(videoId, 70_000L, 90_000L, "NARRATION", "PUBLISHER_ASR",
                "安装依赖失败时先核对 JDK 21 与 Maven 镜像证书配置。");
        insertSegment(videoId, 72_000L, 85_000L, "INTERACTION", "DANMU",
                "安装依赖失败 观众弹幕猜测重装系统");
        insertSegment(videoId, 75_000L, 82_000L, "VISUAL", "OCR_FAILED",
                "安装依赖失败 OCR 识别失败占位");

        // High-like noise comments that dominate normal direct-read ranking under tight budget.
        for (int i = 0; i < 6; i++) {
            insertComment(videoId, viewerA, null, null, 200 + i, "打卡支持太棒了讲得真清楚".repeat(12));
        }
        // Low-like technical root + child reply carrying a valid timestamp [01:15].
        String rootId = insertComment(videoId, viewerA, null, null, 0,
                "复现到环境配置这一节卡住了，想请教下细节。");
        String replyId = insertComment(videoId, viewerB, rootId, rootId, 0,
                "01:15 这里执行安装依赖失败报错 PKIX 证书异常，怎么排查？");
        // Unanchored ordinary technical comment without any timestamp.
        String unanchoredId = insertComment(videoId, viewerB, null, null, 1,
                "安装依赖失败提示镜像超时，没有定位时间点。");
        // Creator's own comment must never enter audience focus.
        String creatorSelfId = insertComment(videoId, creator, null, null, 999,
                "作者置顶补充：01:15 安装依赖失败请看简介。");

        db.update("INSERT INTO pf_video_danmu(video_id,source_version,sender_id,playback_ms,text_content) "
                        + "VALUES(?,1,?,76000,'这里安装依赖失败是不是证书问题？')",
                videoId, viewerB);
        db.update("INSERT INTO pf_video_danmu(video_id,source_version,sender_id,playback_ms,text_content) "
                        + "VALUES(?,1,?,76000,'作者自发安装依赖失败测试')",
                videoId, creator);

        String watchItemId = UUID.randomUUID().toString();
        db.update("INSERT INTO pf_comment_watch_item("
                        + "id,video_id,author_id,comment_id,lane,primary_reason,priority_score,"
                        + "draft_reply,draft_source,status,comment_revision,source_version,draft_revision) "
                        + "VALUES(?,?,?,?,'NEEDS_REPLY','包含安装报错排查追问',92,'请检查 JDK21 与镜像证书。',"
                        + "'TEMPLATE_FALLBACK','PENDING',1,1,1)",
                watchItemId, videoId, creator, replyId);

        FeedbackFocusService service = new FeedbackFocusService(db, 1200);
        // Non-owner must receive 404.
        ApiError nonOwner = assertThrows(ApiError.class, () ->
                service.focusFeedback(viewerA, videoId, "安装依赖失败", null, 12));
        assertEquals(404, nonOwner.getStatusCode().value());

        Map<String, Object> result = service.focusFeedback(creator, videoId, "安装依赖失败", null, 12);
        assertEquals(FeedbackFocusService.AUDIENCE_DISCLAIMER, result.get("audience_disclaimer"));

        Map<String, Object> counts = (Map<String, Object>) result.get("counts");
        assertEquals(0.0, ((Number) counts.get("duplicate_ratio")).doubleValue(), 1e-9);
        assertEquals(1, ((Number) counts.get("missing_timestamp_comments")).intValue());

        List<Map<String, Object>> threads = (List<Map<String, Object>>) result.get("focused_threads");
        assertEquals(1, threads.size());
        Map<String, Object> thread = threads.getFirst();
        assertEquals(rootId, thread.get("root_comment_id"));
        assertEquals(replyId, thread.get("matched_comment_id"));
        assertEquals(75_000L, ((Number) thread.get("time_anchor_ms")).longValue());
        assertEquals(watchItemId, thread.get("watch_item_id"));
        assertEquals("NEEDS_REPLY", thread.get("watch_lane"));

        List<Map<String, Object>> segLinks = (List<Map<String, Object>>) thread.get("segment_links");
        assertEquals(1, segLinks.size());
        assertEquals(authSegId, ((Number) segLinks.getFirst().get("segment_id")).longValue());
        assertEquals(FeedbackFocusService.MATCH_TIMELINE_ALIGNED, segLinks.getFirst().get("match_mode"));

        List<Map<String, Object>> unanchored = (List<Map<String, Object>>) result.get("unanchored_comments");
        assertEquals(1, unanchored.size());
        assertEquals(unanchoredId, unanchored.getFirst().get("matched_comment_id"));
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) unanchored.getFirst().get("segment_links");
        assertEquals(1, candidates.size());
        assertEquals(authSegId, ((Number) candidates.getFirst().get("segment_id")).longValue());
        assertEquals(FeedbackFocusService.MATCH_KEYWORD_CANDIDATE, candidates.getFirst().get("match_mode"));

        List<Map<String, Object>> danmu = (List<Map<String, Object>>) result.get("focused_danmu");
        assertEquals(1, danmu.size());
        // Ensure creator's own comment never leaked anywhere.
        assertFalse(result.toString().contains(creatorSelfId));
        assertFalse(result.toString().contains("观众弹幕猜测重装系统"));
        assertFalse(result.toString().contains("OCR 识别失败占位"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void staleWatchApprovalFailsZeroSuccessAcrossEditDeleteReplaceAndDraftChange() {
        String videoId = insertPublishedVideo(creator, "值守并发变更安全门禁验证", 180_000L);
        CommentWatchService watch = new CommentWatchService(
                db, tx, JSON, new CommentWatchFastPath(new CommentWatchGuard()));

        String[] commentIds = new String[4];
        String[] itemIds = new String[4];
        String[] staleRevTokens = new String[4];
        for (int i = 0; i < 4; i++) {
            commentIds[i] = insertComment(videoId, viewerA, null, null, 2, "请问参数 " + i + " 如何配置？");
            itemIds[i] = UUID.randomUUID().toString();
            db.update("INSERT INTO pf_comment_watch_item("
                            + "id,video_id,author_id,comment_id,lane,primary_reason,priority_score,"
                            + "draft_reply,draft_source,status,comment_revision,source_version,draft_revision) "
                            + "VALUES(?,?,?,?,'NEEDS_REPLY','参数追问',80,'默认草稿回复','TEMPLATE_FALLBACK','PENDING',1,1,1)",
                    itemIds[i], videoId, creator, commentIds[i]);
        }
        List<Map<String, Object>> listed = (List<Map<String, Object>>) watch.listItems(creator, videoId, null, "PENDING").get("items");
        for (Map<String, Object> row : listed) {
            for (int i = 0; i < 4; i++) {
                if (itemIds[i].equals(row.get("item_id"))) {
                    staleRevTokens[i] = String.valueOf(row.get("review_revision"));
                }
            }
        }
        int staleApprovedSuccess = 0;

        // 1) Comment body edited concurrently (body_revision bumped).
        db.update("UPDATE pf_video_comment SET body='修改后的全新问题', body_revision=body_revision+1 WHERE id=?", commentIds[0]);
        if (tryApprove(watch, creator, videoId, itemIds[0], staleRevTokens[0])) {
            staleApprovedSuccess++;
        }

        // 2) Comment deleted concurrently.
        db.update("UPDATE pf_video_comment SET status='DELETED' WHERE id=?", commentIds[1]);
        if (tryApprove(watch, creator, videoId, itemIds[1], staleRevTokens[1])) {
            staleApprovedSuccess++;
        }

        // 3) Draft modified concurrently (draft_revision bumped).
        db.update("UPDATE pf_comment_watch_item SET draft_reply='人工改稿后内容', draft_revision=draft_revision+1 WHERE id=?", itemIds[2]);
        if (tryApprove(watch, creator, videoId, itemIds[2], staleRevTokens[2])) {
            staleApprovedSuccess++;
        }

        // 4) Video source replaced concurrently (source_version bumped).
        db.update("UPDATE pf_public_video SET source_version=source_version+1 WHERE id=?", videoId);
        if (tryApprove(watch, creator, videoId, itemIds[3], staleRevTokens[3])) {
            staleApprovedSuccess++;
        }

        assertEquals(0, staleApprovedSuccess, "stale watch approvals must succeed zero times across all 4 mutations");
    }

    private static boolean tryApprove(
            CommentWatchService watch, long creatorId, String videoId, String itemId, String reviewRevision) {
        try {
            watch.executeBatch(creatorId, videoId, "APPROVE", List.of(itemId), null, null, Map.of(itemId, reviewRevision));
            return true;
        } catch (ApiError expectedConflict) {
            assertEquals(409, expectedConflict.getStatusCode().value());
            return false;
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void repracticeContextCheckStaleGuardsPrivacyAndStudyPlanDueCards() throws Exception {
        String privateSecretPhrase = "PRIVATE_INTERVIEW_SECRET_" + UUID.randomUUID().toString().substring(0, 8);
        String mediaId = UUID.randomUUID().toString();
        mediaIds.add(mediaId);
        db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,duration_ms,content_version,status) "
                        + "VALUES(?,?,?,?,?,2048,'WAV',90000,1,'ACTIVE')",
                mediaId, viewerA, "media/" + mediaId + ".wav", "interview.wav", "b".repeat(64));

        String sourceId = UUID.randomUUID().toString();
        db.update("INSERT INTO pf_transcript_source(id,owner_id,media_id,media_version,current_revision) VALUES(?,?,?,1,1)",
                sourceId, viewerA, mediaId);
        db.update("INSERT INTO pf_transcript_revision(source_id,revision,origin,content_sha256,speaker_revision,"
                        + "provider,model,parameters_json) VALUES(?,1,'ASR',?,1,'test','test','{}')",
                sourceId, "d".repeat(64));
        db.update("INSERT INTO pf_review_outline(source_id,current_revision) VALUES(?,1)", sourceId);

        String jobId = UUID.randomUUID().toString();
        String attemptId = UUID.randomUUID().toString();
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,"
                        + "status,deadline_at,subject_kind) "
                        + "VALUES(?,?,?,1,'REVIEW',?,?,'SUCCEEDED',DATE_ADD(NOW(3), INTERVAL 300 SECOND),'MEDIA')",
                jobId, viewerA, mediaId, "idem-" + jobId.substring(0, 12), "c".repeat(64));
        db.update("INSERT INTO pf_review_input(job_id,source_id,source_revision,source_sha256,speaker_revision,"
                        + "outline_revision,outline_sha256,selection_revision,"
                        + "materials_json,practice_json,rule_version,model_version,tool_version) "
                        + "VALUES(?,?,1,?,1,1,?,0,'[]','[]','question-review-18','scripted','tool-1')",
                jobId, sourceId, "d".repeat(64), "e".repeat(64));

        String reportJson = JSON.writeValueAsString(Map.of(
                "questions", List.of(
                        Map.of(
                                "id", "q1",
                                "status", "ANSWERED",
                                "question_refs", List.of(Map.of("segment_id", "s1", "text", "Redis 分布式锁如何避免误删？")),
                                "answer_refs", List.of(
                                        Map.of("segment_id", "s2", "text", "我在项目里用过 Redis 锁。"),
                                        Map.of("segment_id", "s3", "text", privateSecretPhrase + "但当时没展开解锁原子性。")),
                                "gaps", List.of("未说明解锁时必须通过 Lua 脚本校验唯一持有者令牌再删除，且续期前提是业务线程存活")),
                        Map.of(
                                "id", "q2",
                                "status", "UNANSWERED",
                                "question_refs", List.of(Map.of("segment_id", "s4", "text", "为什么 MySQL 间隙锁会导致死锁？")),
                                "answer_refs", List.of(),
                                "gaps", List.of("未作答")))));
        db.update("INSERT INTO pf_review_result(job_id,attempt_id,run_id,epoch,source_id,source_revision,source_sha256,"
                        + "outline_revision,outline_sha256,report_json) VALUES(?,?,?,1,?,1,?,1,?,?)",
                jobId, attemptId, UUID.randomUUID().toString(), sourceId, "d".repeat(64), "e".repeat(64), reportJson);

        // Two public courses linked as INTERVIEW_GAP learning cards for q1; one will later be withdrawn.
        String liveCourseId = insertPublishedVideo(creator, "Redis 分布式锁与原子解锁", 300_000L);
        long liveSegId = insertSegment(liveCourseId, 40_000L, 65_000L, "NARRATION", "PUBLISHER_ASR",
                "释放 Redis 分布式锁时必须使用 Lua 脚本先比对唯一持有者 token 再执行 DEL，仅在业务线程仍持有租约时才通过 WatchDog 续期，严禁直接 DEL 误删他人锁。");
        String withdrawnCourseId = insertPublishedVideo(creator, "即将撤回的旧公开课", 240_000L);
        long withdrawnSegId = insertSegment(withdrawnCourseId, 10_000L, 25_000L, "NARRATION", "PUBLISHER_ASR",
                "撤回前旧讲解文本不应在撤回后暴露。");

        String liveCardId = UUID.randomUUID().toString();
        String withdrawnCardId = UUID.randomUUID().toString();
        db.update("INSERT INTO pf_learning_card(id,owner_id,video_id,source_version,segment_id,start_ms,end_ms,"
                        + "question,note,current_revision,mastery_level,review_count,next_review_at,source_kind,"
                        + "interview_media_id,interview_question_id,interview_gap_text) "
                        + "VALUES(?,?,?,1,?,40000,65000,'Redis 原子解锁条件','解锁必须 Lua 比对 token',1,0,0,"
                        + "DATE_SUB(NOW(3), INTERVAL 1 HOUR),'INTERVIEW_GAP',?,'q1','未说明 Lua 校验 token 与 WatchDog 续期前提')",
                liveCardId, viewerA, liveCourseId, liveSegId, mediaId);
        db.update("INSERT INTO pf_learning_card(id,owner_id,video_id,source_version,segment_id,start_ms,end_ms,"
                        + "question,note,current_revision,mastery_level,review_count,next_review_at,source_kind,"
                        + "interview_media_id,interview_question_id,interview_gap_text) "
                        + "VALUES(?,?,?,1,?,10000,25000,'旧课补充','旧笔记',1,0,0,"
                        + "DATE_SUB(NOW(3), INTERVAL 1 HOUR),'INTERVIEW_GAP',?,'q1','旧缺口')",
                withdrawnCardId, viewerA, withdrawnCourseId, withdrawnSegId, mediaId);

        // Save one private practice revision so practice_answer exists.
        db.update("INSERT INTO pf_practice_answer(media_id,question_id,owner_id,current_revision,source_revision,outline_revision) "
                        + "VALUES(?,'q1',?,1,1,1)",
                mediaId, viewerA);
        db.update("INSERT INTO pf_practice_answer_revision(media_id,question_id,revision,text_sha256,text_content) "
                        + "VALUES(?,'q1',1,?,'" + privateSecretPhrase + " 初版练习稿')",
                mediaId, "f".repeat(64));

        // Withdraw second course to verify SOURCE_STALE degradation.
        db.update("UPDATE pf_public_video SET status='WITHDRAWN' WHERE id=?", withdrawnCourseId);

        InterviewGapRepracticeService repractice = new InterviewGapRepracticeService(db, JSON, new PracticeDiffService());
        // Cross-account access must return 404.
        ApiError crossUser = assertThrows(ApiError.class, () -> repractice.contextForOwnedMedia(viewerB, mediaId, "q1"));
        assertEquals(404, crossUser.getStatusCode().value());

        // Verify q1 three-column truth & full multi-segment concatenation.
        Map<String, Object> ctxQ1 = repractice.contextForOwnedMedia(viewerA, mediaId, "q1");
        assertEquals(false, ctxQ1.get("source_stale"));
        assertEquals(true, ctxQ1.get("practice_editable"));
        Map<String, Object> origQ1 = (Map<String, Object>) ctxQ1.get("original");
        assertTrue(String.valueOf(origQ1.get("answer_text")).contains("我在项目里用过 Redis 锁。"));
        assertTrue(String.valueOf(origQ1.get("answer_text")).contains(privateSecretPhrase));

        List<Map<String, Object>> cards = (List<Map<String, Object>>) ctxQ1.get("course_cards");
        assertEquals(2, cards.size());
        Map<String, Object> liveCard = cards.stream().filter(c -> liveCardId.equals(c.get("card_id"))).findFirst().orElseThrow();
        Map<String, Object> staleCard = cards.stream().filter(c -> withdrawnCardId.equals(c.get("card_id"))).findFirst().orElseThrow();
        assertEquals("AVAILABLE", liveCard.get("availability"));
        assertEquals("Redis 分布式锁与原子解锁", liveCard.get("video_title"));
        assertTrue(String.valueOf(liveCard.get("quote")).contains("Lua 脚本"));
        assertEquals("SOURCE_STALE", staleCard.get("availability"));
        assertNull(staleCard.get("quote"));
        assertNull(staleCard.get("video_title"));

        // Verify q2 (UNANSWERED) never masquerades interviewer question_refs as original answer.
        Map<String, Object> ctxQ2 = repractice.contextForOwnedMedia(viewerA, mediaId, "q2");
        Map<String, Object> origQ2 = (Map<String, Object>) ctxQ2.get("original");
        assertEquals("", origQ2.get("answer_text"));

        // Verify keyword-only draft vs condition-grounded draft distinction & zero scoring.
        Map<String, Object> kwCheck = repractice.checkForOwnedMedia(
                viewerA, mediaId, "q1",
                "我后来加上了 Lua 脚本和 WatchDog，一定能彻底解决所有分布式锁误删问题。",
                null, null, null);
        assertEquals(false, kwCheck.get("scoring_enabled"));
        Map<String, Object> kwSummary = (Map<String, Object>) kwCheck.get("summary");
        assertTrue(((Number) kwSummary.get("keyword_only_count")).intValue() >= 1);
        assertEquals(0, ((Number) kwSummary.get("condition_grounded_count")).intValue());

        Map<String, Object> groundedCheck = repractice.checkForOwnedMedia(
                viewerA, mediaId, "q1",
                "释放 Redis 分布式锁时必须使用 Lua 脚本先比对唯一持有者 token 再执行 DEL，仅在业务线程仍持有租约时才通过 WatchDog 续期，严禁直接 DEL 误删他人锁。",
                null, null, null);
        assertEquals(false, groundedCheck.get("scoring_enabled"));
        Map<String, Object> groundedSummary = (Map<String, Object>) groundedCheck.get("summary");
        assertTrue(((Number) groundedSummary.get("condition_grounded_count")).intValue() >= 1);
        assertEquals(0, ((Number) groundedSummary.get("keyword_only_count")).intValue());

        // Changing outline revision must immediately flip source_stale=true and practice_editable=false.
        db.update("UPDATE pf_review_outline SET current_revision=2 WHERE source_id=?", sourceId);
        Map<String, Object> staleCtx = repractice.contextForOwnedMedia(viewerA, mediaId, "q1");
        assertEquals(true, staleCtx.get("source_stale"));
        assertEquals(false, staleCtx.get("practice_editable"));

        // Verify fixed InterviewAnalyticsService.studyPlan reads due learning cards from real schema.
        InterviewAnalyticsService analytics = new InterviewAnalyticsService(db, JSON);
        Map<String, Object> studyPlan = analytics.studyPlan(viewerA);
        assertTrue(((Number) studyPlan.get("due_cards_count")).intValue() >= 2);

        // Verify zero leakage of private interview text into public tables or trace metadata.
        Integer publicLeaks = db.queryForObject(
                "SELECT (SELECT COUNT(*) FROM pf_public_video WHERE title LIKE ?) "
                        + "+ (SELECT COUNT(*) FROM pf_video_comment WHERE body LIKE ?) "
                        + "+ (SELECT COUNT(*) FROM pf_video_danmu WHERE text_content LIKE ?) "
                        + "+ (SELECT COUNT(*) FROM pf_video_segment WHERE text_content LIKE ?)",
                Integer.class,
                "%" + privateSecretPhrase + "%",
                "%" + privateSecretPhrase + "%",
                "%" + privateSecretPhrase + "%",
                "%" + privateSecretPhrase + "%");
        assertEquals(0, publicLeaks);

        // Deleting media makes repractice-context 404.
        db.update("UPDATE pf_media SET status='DELETED' WHERE id=?", mediaId);
        ApiError deletedErr = assertThrows(ApiError.class, () -> repractice.contextForOwnedMedia(viewerA, mediaId, "q1"));
        assertEquals(404, deletedErr.getStatusCode().value());
    }
}
