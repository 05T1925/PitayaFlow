package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.pitayaflow.backend.interview.InterviewGapCourseLinkService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** PF-UPG-01 true-storage coverage for V36 and the interview-gap learning flywheel. */
@EnabledIfEnvironmentVariable(named = "PF_S5_INTEGRATION", matches = "1")
class LearningFlywheelStorageTest {
    static JdbcTemplate db;
    static TransactionTemplate transaction;
    static LearningCardService cards;
    static InterviewGapCourseLinkService links;
    static long author;
    static long viewer;
    static String mediaId;
    static String videoId;
    static String draftVideoId;
    static long segmentId;
    static String cardId;
    static final String prefix = "flywheel_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    @BeforeAll
    static void setup() {
        var source = new DriverManagerDataSource(
                System.getenv().getOrDefault("PF_DB_URL", "jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),
                "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", prefix + "a", "synthetic-test-only");
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", prefix + "b", "synthetic-test-only");
        author = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, prefix + "a");
        viewer = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, prefix + "b");
        mediaId = UUID.randomUUID().toString();
        videoId = UUID.randomUUID().toString();
        db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status) VALUES(?,?,?,?,?,1,'WAV','ACTIVE')",
                mediaId, viewer, "flywheel/" + mediaId, "synthetic-interview.wav", "a".repeat(64));
        db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) VALUES(?,?,?,?,?,?,?,1,'PUBLISHED',NOW(3))",
                videoId, author, "flywheel/video/" + videoId, "Redis 脑裂与复制", "b".repeat(64), 1, 120_000);
        db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content) VALUES(?,1,1000,10000,'NARRATION',?)",
                videoId, "主从异步复制脑裂与 min-replicas 止损参数");
        segmentId = db.queryForObject("SELECT id FROM pf_video_segment WHERE video_id=?", Long.class, videoId);
        db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content) VALUES(?,1,11000,12000,'INTERACTION','观众评论 脑裂')", videoId);
        draftVideoId = UUID.randomUUID().toString();
        db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) VALUES(?,?,?,?,?,?,?,1,'DRAFT',NOW(3))",
                draftVideoId, author, "flywheel/draft/" + draftVideoId, "脑裂草稿", "c".repeat(64), 1, 120_000);
        cards = new LearningCardService(db, org.mockito.Mockito.mock(PublicVideoService.class), transaction);
        links = new InterviewGapCourseLinkService(db);
    }

    @AfterAll
    static void cleanup() {
        if (db == null) return;
        if (cardId != null) db.update("DELETE FROM pf_learning_card WHERE id=?", cardId);
        if (videoId != null) {
            db.update("DELETE FROM pf_video_segment WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
        }
        if (draftVideoId != null) db.update("DELETE FROM pf_public_video WHERE id=?", draftVideoId);
        if (mediaId != null) db.update("DELETE FROM pf_media WHERE id=?", mediaId);
        if (author > 0) db.update("DELETE FROM pf_user WHERE id=?", author);
        if (viewer > 0) db.update("DELETE FROM pf_user WHERE id=?", viewer);
    }

    @Test
    void linksAndCardsStayOwnerScopedAndVersionBound() {
        Map<String, Object> result = links.findForOwnedMedia(viewer, mediaId, "q-2", "主从复制", List.of("脑裂止损"), 5);
        assertEquals("LEXICAL_DETERMINISTIC", result.get("retrieval_mode"));
        List<?> items = (List<?>) result.get("items");
        assertEquals(1, items.size());
        Map<?, ?> item = (Map<?, ?>) items.getFirst();
        assertEquals(videoId, item.get("video_id"));
        assertEquals("NARRATION", item.get("source_type"));
        assertThrows(ApiError.class, () -> links.findForOwnedMedia(author, mediaId, "q-2", "脑裂", List.of(), 5));

        Map<String, Object> created = cards.create(viewer, videoId, 1, segmentId, "主从脑裂如何止损", "补上 quorum 写入边界",
                "INTERVIEW_GAP", mediaId, "q-2", "缺少 min-replicas 与 fencing token");
        cardId = (String) created.get("card_id");
        Map<String, Object> detail = cards.detail(viewer, cardId);
        assertEquals(mediaId, detail.get("interview_media_id"));
        assertEquals("q-2", detail.get("interview_question_id"));
        assertEquals(true, detail.get("is_due"));
        assertThrows(ApiError.class, () -> cards.create(author, videoId, 1, segmentId, "q", "note", "INTERVIEW_GAP", mediaId, "q-2", "gap"));

        Map<String, Object> reviewed = cards.recordReview(viewer, cardId, "GOOD");
        assertTrue(((Number) reviewed.get("mastery_level")).intValue() >= 1);
        assertFalse(cards.list(viewer, true).stream().anyMatch(row -> cardId.equals(row.get("card_id"))));

        db.update("UPDATE pf_public_video SET status='WITHDRAWN' WHERE id=?", videoId);
        assertEquals("SOURCE_STALE", cards.detail(viewer, cardId).get("source_status"));
        assertEquals(mediaId, cards.detail(viewer, cardId).get("interview_media_id"));
    }
}
