package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.watch.CommentWatchDraftGateway;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
            watch.executeBatch(creator, video, "APPROVE", List.of(itemId), "Author reply?", null,
                    Map.of(itemId, (String) ((Map<?, ?>) items.getFirst()).get("review_revision")));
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

    @Test
    void rootPagesAndDeepRepliesRetainDeletedParentWithoutExposingAuthor() {
        var db = database();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        var community = new CommunityService(db, tx);
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            long creator = newUser(db);
            long viewer = newUser(db);
            String video = createVideo(db, creator);
            db.update("""
                    INSERT INTO pf_video_comment(id, video_id, source_version, author_id, root_id, body, created_at)
                    WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<501)
                    SELECT CONCAT(?,LPAD(n,3,'0')), ?, 1, ?, CONCAT(?,LPAD(n,3,'0')), 'Synthetic root?', NOW(3)
                    FROM seq
                    """, video.substring(0, 32), video, viewer, video.substring(0, 32));
            String root = video.substring(0, 32) + "501";
            String other = video.substring(0, 32) + "001";
            db.update("""
                    INSERT INTO pf_video_comment(id, video_id, source_version, author_id, root_id,
                         parent_id, reply_to_user_id, body, created_at)
                    WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<25)
                    SELECT UUID(), ?, 1, ?, ?, ?, ?, 'Synthetic reply', NOW(3) FROM seq
                    """, video, creator, root, root, viewer);
            community.deleteComment(viewer, root);
            for (String sort : List.of("hot", "latest")) {
                var ids = new HashSet<>();
                String cursor = null;
                do {
                    Map<String, Object> page = community.listComments(video, creator, sort, cursor, 100);
                    assertEquals(525, page.get("total_active"));
                    for (Object raw : (List<?>) page.get("items")) {
                        Map<?, ?> item = (Map<?, ?>) raw;
                        assertTrue(ids.add(item.get("comment_id")));
                        if (!root.equals(item.get("comment_id"))) continue;
                        assertEquals("DELETED", item.get("status"));
                        assertEquals(null, item.get("author_name"));
                        assertEquals(null, item.get("author_id"));
                        assertEquals(25, item.get("reply_count"));
                        List<?> preview = (List<?>) item.get("replies");
                        assertEquals(2, preview.size());
                        var replies = new HashSet<>();
                        for (Object reply : preview) replies.add(((Map<?, ?>) reply).get("comment_id"));
                        String first = (String) item.get("next_reply_cursor");
                        assertThrows(ApiError.class, () -> community.listReplies(video, other, null, first, 10));
                        String token = first;
                        while (token != null) {
                            var result = community.listReplies(video, root, creator, token, 10);
                            for (Object value : (List<?>) result.get("items")) {
                                var reply = (Map<?, ?>) value;
                                assertTrue(replies.add(reply.get("comment_id")));
                                assertEquals(null, reply.get("reply_to_username"));
                                assertEquals(true, reply.get("can_edit"));
                            }
                            token = (String) result.get("next_cursor");
                        }
                        assertEquals(25, replies.size());
                    }
                    cursor = (String) page.get("next_cursor");
                } while (cursor != null);
                assertEquals(501, ids.size());
            }
        });
    }

    @Test
    void watchPaginationAndOverBudgetFeedbackPreserveRootContext() {
        var db = database();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        var watch = new CommentWatchService(db, tx, new ObjectMapper(), new CommentWatchFastPath(new CommentWatchGuard()));
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            long creator = newUser(db);
            long viewer = newUser(db);
            String video = createVideo(db, creator);
            db.update("""
                    INSERT INTO pf_video_comment(id, video_id, source_version, author_id, root_id, body, like_count)
                    WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<205)
                    SELECT CONCAT(?,LPAD(n,3,'0')), ?, 1, ?, CONCAT(?,LPAD(n,3,'0')),
                           CONCAT('Root question ',n,'?',REPEAT('a',160)), n FROM seq
                    """, video.substring(0, 32), video, viewer, video.substring(0, 32));
            db.update("""
                    INSERT INTO pf_comment_watch_item(id, video_id, author_id, comment_id, lane, primary_reason)
                    SELECT UUID(), video_id, ?, id, 'NEEDS_REPLY','AUDIENCE_QUESTION'
                    FROM pf_video_comment WHERE video_id=?
                    """, creator, video);
            var first = watch.listItems(creator, video, null, null);
            assertEquals(200, first.get("count"));
            assertEquals(true, ((Map<?, ?>) ((List<?>) first.get("items")).getFirst()).get("needs_review"));
            String cursor = (String) first.get("next_cursor");
            String anchor = (String) ((Map<?, ?>) ((List<?>) first.get("items")).getLast()).get("item_id");
            var ignored = watch.executeBatch(creator, video, "IGNORE", List.of(anchor), null, null, null);
            var next = watch.listItems(creator, video, null, null, cursor);
            assertEquals(5, next.get("count"));
            assertEquals(null, next.get("next_cursor"));
            assertTrue(((List<?>) next.get("items")).stream().allMatch(i -> "PENDING".equals(((Map<?, ?>) i).get("status"))));
            var restored = watch.undoBatch(creator, (String) ignored.get("batch_key"));
            assertEquals(1, restored.get("restored_count"));
            var legacy = db.queryForMap("SELECT source_version,comment_revision,status FROM pf_comment_watch_item WHERE id=?", anchor);
            assertEquals(1L, legacy.get("source_version"));
            assertEquals(0L, legacy.get("comment_revision"));
            assertEquals("PENDING", legacy.get("status"));
            db.update("UPDATE pf_comment_watch_item SET priority_score=15 WHERE id=?", anchor);
            assertEquals(next, watch.listItems(creator, video, null, null, cursor));
            assertThrows(ApiError.class, () -> watch.listItems(creator, video, null, "PENDING", cursor));
            assertThrows(ApiError.class, () -> watch.listItems(creator, video, null, null, "1:::1:101:" + anchor));
            assertThrows(ApiError.class, () -> watch.listItems(creator, video, null, null, "1:::1:50:" + UUID.randomUUID()));
            db.update("""
                    INSERT INTO pf_video_comment(id, video_id, source_version, author_id, root_id, parent_id, body, like_count)
                    SELECT UUID(), video_id, 1, author_id, id, id, CONCAT('Reply ',like_count,'?'), 9999
                    FROM pf_video_comment WHERE video_id=? AND like_count IN (1,205)
                    """, video);
            var report = watch.generateFeedbackReport(creator, video);
            assertEquals("REPRESENTATIVE_CLUSTERED", report.get("selection_mode"));
            assertEquals(207, report.get("raw_comment_count"));
            assertTrue(String.valueOf(report.get("summary_markdown")).contains("Reply 205?"));
            assertFalse(String.valueOf(report.get("summary_markdown")).contains("Reply 1?"));
            var refreshed = watch.latestFeedbackReport(creator, video);
            assertEquals(report.get("selection_counts"), refreshed.get("selection_counts"));
            assertEquals(report.get("excluded_reasons"), refreshed.get("excluded_reasons"));
            assertEquals(report.get("total_comments"), refreshed.get("total_comments"));
        });
    }

    @Test
    void likesIncludeAConcurrentCommitAfterTheRepeatableReadSnapshot() {
        var db = database();
        var manager = new DataSourceTransactionManager(db.getDataSource());
        var reader = new TransactionTemplate(manager);
        reader.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var writer = new TransactionTemplate(manager);
        writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var community = new CommunityService(db, new TransactionTemplate(manager));
        long creator = newUser(db);
        long viewer = newUser(db);
        String video = createVideo(db, creator);
        try {
            String id = (String) community.postComment(viewer, video, 1, "Two likes?", null, null).get("comment_id");
            String count = "SELECT like_count FROM pf_video_comment WHERE id=?";
            reader.executeWithoutResult(status -> {
                assertEquals(0L, db.queryForObject(count, Long.class, id));
                writer.executeWithoutResult(other -> assertEquals(1L, community.setCommentLike(creator, id, true).get("like_count")));
                assertEquals(0L, db.queryForObject(count, Long.class, id));
                assertEquals(2L, community.setCommentLike(viewer, id, true).get("like_count"));
                assertEquals(2L, community.setCommentLike(viewer, id, true).get("like_count"));
            });
            assertEquals(2L, db.queryForObject(count, Long.class, id));
            assertEquals(1L, community.setCommentLike(creator, id, false).get("like_count"));
            assertEquals(1L, community.setCommentLike(creator, id, false).get("like_count"));
            assertEquals(0L, community.setCommentLike(viewer, id, false).get("like_count"));
        } finally {
            db.update("DELETE FROM pf_video_comment_like WHERE owner_id IN (?,?)", creator, viewer);
            cleanup(db, video, creator, viewer);
        }
    }

    @Test
    void unchangedOverridesRetainModelProvenanceAlongsideAnEditedReply() {
        var db = database();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        var watch = new CommentWatchService(db, tx, new ObjectMapper(), new CommentWatchFastPath(new CommentWatchGuard()));
        var community = new CommunityService(db, tx, watch);
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            long creator = newUser(db);
            long viewer = newUser(db);
            String video = createVideo(db, creator);
            community.postComment(viewer, video, 1, "First question?", null, null);
            community.postComment(viewer, video, 1, "Second question?", null, null);
            var ids = db.queryForList("SELECT id FROM pf_comment_watch_item WHERE video_id=?", String.class, video);
            assertEquals(2, ids.size());
            db.update("UPDATE pf_comment_watch_item SET draft_source='MODEL_GENERATED', draft_reply='original',"
                    + "model_slot='synthetic' WHERE video_id=?", video);
            var unchanged = ids.getFirst();
            var edited = ids.getLast();
            watch.executeBatch(creator, video, "APPROVE", ids, "original", Map.of(unchanged, "original", edited, "authored"),
                    Map.of(unchanged, "1:1:1", edited, "1:1:1"));
            String sql = "SELECT draft_source, model_slot, draft_reply FROM pf_comment_watch_item WHERE id=?";
            assertEquals(Map.of("draft_source", "MODEL_GENERATED", "model_slot", "synthetic", "draft_reply", "original"),
                    db.queryForMap(sql, unchanged));
            var changed = db.queryForMap(sql, edited);
            assertEquals("MANUAL_EDITED", changed.get("draft_source"));
            assertEquals(null, changed.get("model_slot"));
            assertEquals("authored", changed.get("draft_reply"));
        });
    }

    @Test
    void workerAndManualDraftCannotLandAfterAnEditDuringTheExternalCall() {
        var db = database();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        var gateway = mock(CommentWatchDraftGateway.class);
        when(gateway.isModelConfigured()).thenReturn(true);
        var watch = new CommentWatchService(db, tx, new ObjectMapper(), new CommentWatchFastPath(new CommentWatchGuard()), gateway);
        var community = new CommunityService(db, tx, watch);
        long creator = newUser(db);
        long viewer = newUser(db);
        String video = createVideo(db, creator);
        try {
            String comment = (String) community.postComment(viewer, video, 1, "Why now?", null, null).get("comment_id");
            String item = db.queryForObject("SELECT id FROM pf_comment_watch_item WHERE comment_id=?", String.class, comment);
            when(gateway.draftForNeedsReply(anyLong(), any(), any(), any(), any(), any())).thenAnswer(call -> {
                community.editComment(viewer, comment, "Updated question?");
                return new CommentWatchDraftGateway.DraftResult("late response",
                        CommentWatchDraftGateway.SOURCE_MODEL_GENERATED, "test", null);
            });
            watch.processRetryQueue();
            assertEquals(2L, db.queryForObject("SELECT body_revision FROM pf_video_comment WHERE id=?", Long.class, comment));
            assertEquals(HttpStatus.CONFLICT, assertThrows(ApiError.class,
                    () -> watch.regenerateDraft(creator, video, item)).getStatusCode());
            assertEquals(3L, db.queryForObject("SELECT body_revision FROM pf_video_comment WHERE id=?", Long.class, comment));
            var draft = db.queryForMap("SELECT draft_reply,draft_revision FROM pf_comment_watch_item WHERE id=?", item);
            assertEquals(1L, draft.get("draft_revision"));
            assertFalse("late response".equals(draft.get("draft_reply")));
            assertThrows(ApiError.class, () -> watch.executeBatch(creator, video, "APPROVE", List.of(item),
                    "Expired", null, Map.of(item, "1:1:1")));
        } finally {
            db.update("DELETE FROM pf_comment_watch_retry WHERE video_id=?", video);
            cleanup(db, video, creator, viewer);
        }
    }

    @Test
    void approvalRejectsEditedDeletedForeignAndOldSourceAndSerializesDuplicateApprovals() throws Exception {
        var db = database();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        var watch = new CommentWatchService(db, tx, new ObjectMapper(), new CommentWatchFastPath(new CommentWatchGuard()));
        var community = new CommunityService(db, tx, watch);
        long creator = newUser(db);
        long viewer = newUser(db);
        String video = createVideo(db, creator);
        try {
            String first = (String) community.postComment(viewer, video, 1, "First question?", null, null).get("comment_id");
            String second = (String) community.postComment(viewer, video, 1, "Second question?", null, null).get("comment_id");
            String a = db.queryForObject("SELECT id FROM pf_comment_watch_item WHERE comment_id=?", String.class, first);
            String b = db.queryForObject("SELECT id FROM pf_comment_watch_item WHERE comment_id=?", String.class, second);
            var revisions = Map.of(a, "1:1:1", b, "1:1:1");
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ApiError.class, () -> watch.executeBatch(
                    viewer, video, "APPROVE", List.of(a), "Foreign", null, revisions)).getStatusCode());
            community.editComment(viewer, first, "Changed question?");
            assertThrows(ApiError.class, () -> watch.executeBatch(creator, video, "APPROVE", List.of(b, a),
                    "Old draft", null, revisions));
            assertThrows(ApiError.class, () -> watch.executeBatch(creator, video, "APPROVE", List.of(a),
                    "Forged", null, Map.of(a, "1:2:1")));
            assertEquals(0, countAuthorReplies(db, video, creator));
            var items = (List<?>) watch.listItems(creator, video, null, null).get("items");
            var changed = items.stream().map(raw -> (Map<?, ?>) raw)
                    .filter(item -> first.equals(item.get("comment_id"))).findFirst().orElseThrow();
            assertEquals(true, changed.get("needs_review"));
            assertEquals(null, changed.get("draft_reply"));
            var refreshed = watch.regenerateDraft(creator, video, a);
            assertEquals("1:2:2", refreshed.get("review_revision"));
            assertThrows(ApiError.class, () -> watch.executeBatch(creator, video, "APPROVE", List.of(a),
                    "Old page", null, revisions));
            community.deleteComment(viewer, second);
            assertThrows(ApiError.class, () -> watch.executeBatch(creator, video, "APPROVE", List.of(a, b),
                    "Deleted", null, Map.of(a, "1:2:2", b, "1:1:1")));
            assertEquals(0, countAuthorReplies(db, video, creator));
            var start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                java.util.concurrent.Callable<Integer> approve = () -> {
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    try {
                        watch.executeBatch(creator, video, "APPROVE", List.of(a), "Current reply", null, Map.of(a, "1:2:2"));
                        return 1;
                    } catch (ApiError conflict) {
                        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
                        return 0;
                    }
                };
                var one = pool.submit(approve);
                var two = pool.submit(approve);
                start.countDown();
                assertEquals(1, one.get(15, TimeUnit.SECONDS) + two.get(15, TimeUnit.SECONDS));
            }
            assertEquals(1, countAuthorReplies(db, video, creator));
            String third = (String) community.postComment(viewer, video, 1, "Third question?", null, null).get("comment_id");
            String c = db.queryForObject("SELECT id FROM pf_comment_watch_item WHERE comment_id=?", String.class, third);
            db.update("UPDATE pf_public_video SET source_version=2 WHERE id=?", video);
            assertThrows(ApiError.class, () -> watch.executeBatch(creator, video, "APPROVE", List.of(c),
                    "Old source", null, Map.of(c, "1:1:1")));
            assertEquals(1, countAuthorReplies(db, video, creator));
        } finally {
            cleanup(db, video, creator, viewer);
        }
    }

    @Test
    void reportsKeepTheirOwnFrozenCountsAnchorsAndQuotesUnderConcurrentGeneration() throws Exception {
        var db = database();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        var watch = new CommentWatchService(db, tx, new ObjectMapper(), new CommentWatchFastPath(new CommentWatchGuard()));
        var community = new CommunityService(db, tx);
        long creator = newUser(db);
        long viewer = newUser(db);
        String video = createVideo(db, creator);
        try {
            community.postComment(viewer, video, 1, "Why <synthetic>?", null, null);
            community.postComment(creator, video, 1, "Author note", null, null);
            danmu(db, video, creator, 1, "Private author text?");
            danmu(db, video, viewer, 1, "Viewer question?");
            var start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                java.util.concurrent.Callable<Map<String, Object>> generate = () -> {
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    return watch.generateFeedbackReport(creator, video);
                };
                var first = pool.submit(generate);
                var second = pool.submit(generate);
                start.countDown();
                var one = first.get(15, TimeUnit.SECONDS);
                var two = second.get(15, TimeUnit.SECONDS);
                assertFalse(one.get("snapshot_id").equals(two.get("snapshot_id")));
                var latest = watch.latestFeedbackReport(creator, video);
                for (var report : List.of(one, two)) {
                    assertEquals(1, report.get("total_danmu"));
                    assertEquals(1, report.get("total_comments"));
                    assertEquals(2, report.get("raw_danmu_count"));
                    assertEquals(2, report.get("raw_comment_count"));
                    if (latest.get("report_id").equals(report.get("report_id"))) {
                        for (String key : List.of("snapshot_id", "selection_counts", "excluded_reasons", "coverage",
                                "total_danmu", "total_comments", "created_at")) {
                            assertEquals(report.get(key), latest.get(key), key);
                        }
                    }
                    String html = watch.feedbackReportHtml(creator, video, (String) report.get("report_id"));
                    assertTrue(html.contains((String) report.get("snapshot_id")));
                    assertTrue(html.contains("楼内回复 0"));
                    assertTrue(html.contains("Why &lt;synthetic&gt;?"));
                    assertFalse(html.contains("Author note"));
                    assertTrue(html.contains("弹幕 2 / 1 / 1"));
                }
            }
        } finally {
            cleanup(db, video, creator, viewer);
        }
    }

    private static int countAuthorReplies(JdbcTemplate db, String video, long creator) {
        return db.queryForObject("SELECT COUNT(*) FROM pf_video_comment WHERE video_id=? AND author_id=?",
                Integer.class, video, creator);
    }

    private static JdbcTemplate database() {
        var source = new DriverManagerDataSource(
                System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        return new JdbcTemplate(source);
    }

    private static String createVideo(JdbcTemplate db, long creator) {
        String id = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,
                        duration_ms,source_version,status,rights_confirmed_at)
                VALUES(?,?,?,'Synthetic video',REPEAT('c',64),1000,60000,1,'PUBLISHED',NOW(3))
                """, id, creator, "synthetic/" + id);
        return id;
    }

    private static void cleanup(JdbcTemplate db, String video, long creator, long viewer) {
        db.update("DELETE FROM pf_creator_feedback_report WHERE video_id=?", video);
        db.update("DELETE FROM pf_comment_watch_item WHERE video_id=?", video);
        db.update("DELETE FROM pf_video_danmu WHERE video_id=?", video);
        db.update("DELETE FROM pf_video_comment WHERE video_id=?", video);
        db.update("DELETE FROM pf_public_video WHERE id=?", video);
        db.update("DELETE FROM pf_user WHERE id IN (?,?)", creator, viewer);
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
