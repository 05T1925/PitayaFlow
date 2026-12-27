package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** PF-S4-TRUST-01B: isolated synthetic data, no media, model or external service. */
@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class CommunitySourceStorageTest {
    @Test
    void feedbackHistoryAndPublicProfilesFollowThePublishedSource() {
        var dataSource = new DriverManagerDataSource(
                System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(dataSource).load().migrate();
        var db = new JdbcTemplate(dataSource);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var watch = new CommentWatchService(db, transaction, new ObjectMapper(),
                new CommentWatchFastPath(new CommentWatchGuard()));
        var community = new CommunityService(db, transaction, watch);
        transaction.executeWithoutResult(status -> {
            status.setRollbackOnly();
            long creator = newUser(db);
            long viewer = newUser(db);
            String video = UUID.randomUUID().toString();
            assertEquals(HttpStatus.NOT_FOUND,
                    assertThrows(ApiError.class, () -> community.userSpace(creator, null)).getStatusCode());
            assertEquals(0L, community.userSpace(creator, creator).get("public_video_count"));
            db.update("""
                    INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,
                                                duration_ms,source_version,status,rights_confirmed_at)
                    VALUES(?,?,?,'Synthetic lecture',REPEAT('a',64),1000,60000,1,'PUBLISHED',NOW(3))
                    """, video, creator, "synthetic/" + video);
            assertEquals(1L, community.userSpace(creator, null).get("public_video_count"));
            assertEquals(HttpStatus.NOT_FOUND,
                    assertThrows(ApiError.class, () -> community.userSpace(viewer, creator)).getStatusCode());
            community.upsertWatchHistory(viewer, video, 1, 1200, null, false);
            community.upsertWatchHistory(viewer, video, 1, 2300, null, false);
            assertEquals(2300L, community.listWatchHistory(viewer).getFirst().get("position_ms"));
            db.update("""
                    INSERT INTO pf_creator_feedback_report(id,video_id,author_id,source_version,
                        question_clusters_json,summary_markdown) VALUES(UUID(),?,?,1,'[]','obsolete')
                    """, video, creator);
            assertEquals(HttpStatus.NOT_FOUND,
                    assertThrows(ApiError.class, () -> watch.latestFeedbackReport(creator, video)).getStatusCode());
            community.postComment(viewer, video, 1, "Old question?", null, null);
            danmu(db, video, creator, 1, "Author on v1?");
            danmu(db, video, viewer, 1, "Old danmu?");
            assertAudienceReport(watch.generateFeedbackReport(creator, video), "Old question?", "Old danmu?");
            db.update("UPDATE pf_public_video SET source_version=2 WHERE id=?", video);
            assertEquals(HttpStatus.NOT_FOUND,
                    assertThrows(ApiError.class, () -> watch.latestFeedbackReport(creator, video)).getStatusCode());
            assertEquals(false, community.listWatchHistory(viewer).getFirst().get("available"));
            assertEquals(0, watch.listItems(creator, video, null, null).get("count"));
            assertEquals(0L, watch.portal(creator).get("total_pending"));

            db.update("""
                    INSERT INTO pf_video_comment(id,video_id,author_id,root_id,body)
                    VALUES(UUID(),?,?,UUID(),'Unknown source?')
                    """, video, viewer);
            assertEquals(0, community.listComments(video).get("total_active"));
            var current = community.postComment(viewer, video, 2, "Current question?", null, null);
            var authorComment = community.postComment(creator, video, 2, "Author comment?", null, null);
            danmu(db, video, creator, 2, "Author danmu?");
            danmu(db, video, viewer, 2, "Current danmu?");
            assertEquals(1L, watch.portal(creator).get("total_pending"));
            var items = (List<?>) watch.listItems(creator, video, null, null).get("items");
            String itemId = (String) ((Map<?, ?>) items.getFirst()).get("item_id");
            watch.executeBatch(creator, video, "APPROVE", List.of(itemId), "Author reply?");
            assertEquals(3, community.listComments(video).get("total_active"));
            var report = watch.generateFeedbackReport(creator, video);
            assertAudienceReport(report, "Current question?", "Current danmu?");
            assertEquals(report.get("report_id"), watch.latestFeedbackReport(creator, video).get("report_id"));
            assertEquals(2L, report.get("source_version"));
            community.deleteComment(creator, (String) authorComment.get("comment_id"));
            assertEquals(report.get("report_id"), watch.latestFeedbackReport(creator, video).get("report_id"));
            community.deleteComment(viewer, (String) current.get("comment_id"));
            community.deleteComment(creator, (String) current.get("comment_id"));
            assertEquals(HttpStatus.NOT_FOUND,
                    assertThrows(ApiError.class, () -> watch.latestFeedbackReport(creator, video)).getStatusCode());
            assertEquals(0, watch.listItems(creator, video, null, null).get("count"));
            var regenerated = watch.generateFeedbackReport(creator, video);
            assertEquals(2L, regenerated.get("feedback_revision"));
            assertEquals(0, regenerated.get("total_comments"));
            assertFalse(watch.latestFeedbackReport(creator, video).toString().contains("Current question?"));
            db.update("UPDATE pf_public_video SET status='WITHDRAWN' WHERE id=?", video);
            assertEquals(HttpStatus.NOT_FOUND,
                    assertThrows(ApiError.class, () -> community.userSpace(creator, null)).getStatusCode());
            assertEquals(HttpStatus.NOT_FOUND,
                    assertThrows(ApiError.class, () -> watch.latestFeedbackReport(creator, video)).getStatusCode());
        });
    }

    @Test
    void generationInAnOlderSnapshotCannotRepublishAConcurrentlyWithdrawnComment() {
        var source = new DriverManagerDataSource(
                System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        var db = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        var reader = new TransactionTemplate(manager);
        reader.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var writer = new TransactionTemplate(manager);
        writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var watch = new CommentWatchService(db, reader, new ObjectMapper(),
                new CommentWatchFastPath(new CommentWatchGuard()));
        var community = new CommunityService(db, new TransactionTemplate(manager));
        String video = UUID.randomUUID().toString();
        long creator = newUser(db);
        long viewer = newUser(db);
        try {
            db.update("""
                    INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,
                                                duration_ms,source_version,status,rights_confirmed_at)
                    VALUES(?,?,?,'Concurrent lecture',REPEAT('b',64),1000,60000,1,'PUBLISHED',NOW(3))
                    """, video, creator, "synthetic/" + video);
            var item = community.postComment(viewer, video, 1, "Withdrawn example?", null, null);
            String commentId = (String) item.get("comment_id");
            watch.generateFeedbackReport(creator, video);
            reader.executeWithoutResult(tx -> {
                // Open a consistent snapshot, then commit a deletion on a separate connection.
                String visibility = "SELECT status FROM pf_video_comment WHERE id=?";
                assertEquals("ACTIVE", db.queryForObject(visibility, String.class, commentId));
                writer.executeWithoutResult(other -> community.deleteComment(viewer, commentId));
                assertEquals("ACTIVE", db.queryForObject(visibility, String.class, commentId));
                var next = watch.generateFeedbackReport(creator, video);
                assertEquals(2L, next.get("feedback_revision"));
                assertEquals(0, next.get("total_comments"));
                assertFalse(next.toString().contains("Withdrawn example?"));
            });
            assertFalse(watch.latestFeedbackReport(creator, video).toString().contains("Withdrawn example?"));
        } finally {
            db.update("DELETE FROM pf_creator_feedback_report WHERE video_id=?", video);
            db.update("DELETE FROM pf_video_comment WHERE video_id=?", video);
            db.update("DELETE FROM pf_public_video WHERE id=?", video);
            db.update("DELETE FROM pf_user WHERE id IN (?,?)", creator, viewer);
        }
    }

    private static void assertAudienceReport(Map<String, Object> report, String question, String danmu) {
        assertEquals(1, report.get("total_danmu"));
        assertEquals(1, report.get("total_comments"));
        String summary = String.valueOf(report.get("summary_markdown"));
        assertTrue(summary.contains(question));
        assertTrue(summary.contains(danmu));
        assertFalse(summary.contains("Author"));
        var clusters = (List<?>) report.get("question_clusters");
        assertEquals(2, clusters.size());
        for (Object cluster : clusters) {
            assertEquals(1, ((Map<?, ?>) cluster).get("participant_count"));
        }
    }

    private static long newUser(JdbcTemplate db) {
        String name = "community_" + UUID.randomUUID().toString().substring(0, 8);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,'synthetic','USER')", name);
        return db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, name);
    }

    private static void danmu(JdbcTemplate db, String video, long sender, long version, String text) {
        db.update("""
                INSERT INTO pf_video_danmu(video_id,source_version,sender_id,playback_ms,text_content)
                VALUES(?,?,?,3000,?)
                """, video, version, sender, text);
    }
}
