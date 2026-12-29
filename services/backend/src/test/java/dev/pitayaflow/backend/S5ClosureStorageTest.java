package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import dev.pitayaflow.backend.retrieval.DenseEmbeddingProvider;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import dev.pitayaflow.backend.retrieval.LocalHybridVectorRetriever;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
import dev.pitayaflow.backend.watch.CommentWatchDraftGateway;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.function.Executable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Real MySQL 8.4 storage test for PF-S5-AUDIT-01 Batch 1 (C01, C02, C03, C07 / Flyway V1-V32):
 * verifies V31/V32 tables &amp; lease columns, dual-worker concurrent CAS claims on
 * {@code pf_media_cleanup} and {@code pf_comment_watch_retry}, exact-ID pending-write sweeps,
 * withdraw/replace vector purges with zero in-memory resurrection, and entry-point visibility checks.
 */
@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class S5ClosureStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate db;
    private static TransactionTemplate tx;

    @BeforeAll
    static void setup() {
        String url = System.getenv().getOrDefault(
                "PF_DB_URL",
                "jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&"
                        + DbClock.REQUIRED_URL_PARAMS);
        dataSource = new DriverManagerDataSource(url, "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(dataSource).load().migrate();
        db = new JdbcTemplate(dataSource);
        DbClock.requireUtcSession(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Test
    void v31AndV32TablesAndLeaseColumnsPersistAndReadBackCleanly() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            long userId = createSyntheticUser();
            String videoId = UUID.randomUUID().toString();
            String commentId = UUID.randomUUID().toString();
            String itemId = UUID.randomUUID().toString();
            String claimToken = UUID.randomUUID().toString();

            db.update(
                    "INSERT INTO pf_video_embedding("
                            + "video_id, source_version, unit_id, model_namespace, start_ms, end_ms, "
                            + "source_type, text_content, dimensions, vector_json) "
                            + "VALUES(?, 1, 'u-schema', 'test-ns:d2', 0, 1000, 'NARRATION', 'schema check', 2, '[0.6,0.8]')",
                    videoId);
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM pf_video_embedding WHERE video_id=? AND model_namespace='test-ns:d2'",
                    Integer.class, videoId));

            db.update(
                    "INSERT INTO pf_comment_watch_item("
                            + "id, video_id, author_id, comment_id, lane, primary_reason, draft_reply, "
                            + "draft_source, model_slot, status) "
                            + "VALUES(?, ?, ?, ?, 'NEEDS_REPLY', 'AUDIENCE_QUESTION', 'draft', "
                            + "'MODEL_GENERATED', 'comment-watch', 'PENDING')",
                    itemId, videoId, userId, commentId);
            Map<String, Object> itemRow = db.queryForMap(
                    "SELECT draft_source, model_slot FROM pf_comment_watch_item WHERE id=?", itemId);
            assertEquals("MODEL_GENERATED", itemRow.get("draft_source"));
            assertEquals("comment-watch", itemRow.get("model_slot"));

            db.update(
                    "INSERT INTO pf_comment_watch_retry("
                            + "comment_id, video_id, attempts, next_retry_at, claim_token, claim_until) "
                            + "VALUES(?, ?, 0, NOW(3), ?, DATE_ADD(NOW(3), INTERVAL 60 SECOND))",
                    commentId, videoId, claimToken);
            Map<String, Object> retryRow = db.queryForMap(
                    "SELECT claim_token, claim_until FROM pf_comment_watch_retry WHERE comment_id=?", commentId);
            assertEquals(claimToken, retryRow.get("claim_token"));
            assertNotNull(retryRow.get("claim_until"));

            String cleanupKey = "media/s5-schema-" + UUID.randomUUID();
            db.update(
                    "INSERT INTO pf_media_cleanup("
                            + "subject_kind, subject_id, storage_kind, object_key, claim_token, claim_until) "
                            + "VALUES('MEDIA', ?, 'MINIO', ?, ?, DATE_ADD(NOW(3), INTERVAL 60 SECOND))",
                    UUID.randomUUID().toString(), cleanupKey, claimToken);
            Map<String, Object> cleanupRow = db.queryForMap(
                    "SELECT claim_token, claim_until FROM pf_media_cleanup WHERE object_key=?", cleanupKey);
            assertEquals(claimToken, cleanupRow.get("claim_token"));
            assertNotNull(cleanupRow.get("claim_until"));
        });
    }

    @Test
    void c01ConcurrentCleanupClaimDeletesObjectOnceAndSweepLocksExactExpiredRows() throws Exception {
        long owner = createSyntheticUser();
        String mediaId = UUID.randomUUID().toString();
        String targetKey = "media/s5-c01-" + mediaId;
        String expiredWriteA = UUID.randomUUID().toString();
        String expiredWriteB = UUID.randomUUID().toString();
        String liveWrite = UUID.randomUUID().toString();
        String expiredKeyA = "media/s5-sweep-a-" + expiredWriteA;
        String expiredKeyB = "media/s5-sweep-b-" + expiredWriteB;
        String liveKey = "media/s5-sweep-live-" + liveWrite;

        try {
            db.update(
                    "INSERT INTO pf_media(id, owner_id, object_key, filename, content_sha256, size_bytes, kind, status) "
                            + "VALUES(?, ?, ?, 'c01.wav', REPEAT('a', 64), 16, 'WAV', 'DELETING')",
                    mediaId, owner, targetKey);
            db.update(
                    "INSERT INTO pf_media_cleanup(subject_kind, subject_id, storage_kind, object_key, next_retry_at) "
                            + "VALUES('MEDIA', ?, 'MINIO', ?, DATE_SUB(NOW(3), INTERVAL 5 SECOND))",
                    mediaId, targetKey);

            AtomicInteger deleteCalls = new AtomicInteger();
            ObjectStore store = mock(ObjectStore.class);
            doAnswer(inv -> {
                String key = inv.getArgument(0);
                if (targetKey.equals(key)) {
                    deleteCalls.incrementAndGet();
                    Thread.sleep(150);
                }
                return null;
            }).when(store).delete(any());

            ArtifactCleanupService workerA = new ArtifactCleanupService(new JdbcTemplate(dataSource), tx, store);
            ArtifactCleanupService workerB = new ArtifactCleanupService(new JdbcTemplate(dataSource), tx, store);

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var f1 = pool.submit(() -> {
                    ready.countDown();
                    await(start);
                    return workerA.processDueCleanups();
                });
                var f2 = pool.submit(() -> {
                    ready.countDown();
                    await(start);
                    return workerB.processDueCleanups();
                });
                await(ready);
                start.countDown();
                int total = f1.get(15, TimeUnit.SECONDS) + f2.get(15, TimeUnit.SECONDS);
                assertTrue(total >= 1, "at least our target cleanup row must complete");
            }

            assertEquals(1, deleteCalls.get(), "concurrent workers must delete the target object exactly once");
            Map<String, Object> cleanupState = db.queryForMap(
                    "SELECT completed_at, claim_token, claim_until FROM pf_media_cleanup WHERE object_key=?",
                    targetKey);
            assertNotNull(cleanupState.get("completed_at"));
            assertNull(cleanupState.get("claim_token"));
            assertNull(cleanupState.get("claim_until"));
            assertEquals("DELETED", db.queryForObject(
                    "SELECT status FROM pf_media WHERE id=?", String.class, mediaId));

            // Sweep exact expired pending writes without missing or touching live writes.
            db.update(
                    "INSERT INTO pf_artifact_write(id, owner_id, subject_kind, subject_id, storage_kind, object_key, status, expires_at) "
                            + "VALUES(?, ?, 'MEDIA', ?, 'MINIO', ?, 'PENDING', DATE_SUB(NOW(3), INTERVAL 5 SECOND)),"
                            + "(?, ?, 'MEDIA', ?, 'MINIO', ?, 'PENDING', DATE_SUB(NOW(3), INTERVAL 3 SECOND)),"
                            + "(?, ?, 'MEDIA', ?, 'MINIO', ?, 'PENDING', DATE_ADD(NOW(3), INTERVAL 300 SECOND))",
                    expiredWriteA, owner, mediaId, expiredKeyA,
                    expiredWriteB, owner, mediaId, expiredKeyB,
                    liveWrite, owner, mediaId, liveKey);

            int swept = workerA.sweepExpiredPendingWrites();
            assertTrue(swept >= 2);
            assertEquals("EXPIRED", db.queryForObject(
                    "SELECT status FROM pf_artifact_write WHERE id=?", String.class, expiredWriteA));
            assertEquals("EXPIRED", db.queryForObject(
                    "SELECT status FROM pf_artifact_write WHERE id=?", String.class, expiredWriteB));
            assertEquals("PENDING", db.queryForObject(
                    "SELECT status FROM pf_artifact_write WHERE id=?", String.class, liveWrite));
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM pf_media_cleanup WHERE object_key=?", Integer.class, expiredKeyA));
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM pf_media_cleanup WHERE object_key=?", Integer.class, expiredKeyB));
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM pf_media_cleanup WHERE object_key=?", Integer.class, liveKey));
        } finally {
            db.update("DELETE FROM pf_media_cleanup WHERE object_key IN (?,?,?,?)",
                    targetKey, expiredKeyA, expiredKeyB, liveKey);
            db.update("DELETE FROM pf_artifact_write WHERE id IN (?,?,?)",
                    expiredWriteA, expiredWriteB, liveWrite);
            db.update("DELETE FROM pf_media WHERE id=?", mediaId);
            db.update("DELETE FROM pf_user WHERE id=?", owner);
        }
    }

    @Test
    void normalMediaUploadCommitsArtifactWriteInsideBusinessTransaction() throws Exception {
        long owner = createSyntheticUser();
        ObjectStore objects = mock(ObjectStore.class);
        Probe probe = mock(Probe.class);
        when(probe.inspect(any(), any(Duration.class))).thenReturn(Map.of("kind", "WAV", "duration_seconds", 1.0));
        var uploadTemp = Files.createTempDirectory("pf-s5-media-upload-");
        MediaService media = new MediaService(
                db, objects, probe, tx,
                new ProbeTempFiles(uploadTemp.toString()),
                new ArtifactCleanupService(db, tx, objects));
        String mediaId = null;
        try {
            Map<String, Object> view = media.upload(owner,
                    new MockMultipartFile("file", "atomic.wav", "audio/wav", "synthetic wav".getBytes(StandardCharsets.UTF_8)));
            mediaId = String.valueOf(view.get("media_id"));
            assertEquals("ACTIVE", db.queryForObject("SELECT status FROM pf_media WHERE id=?", String.class, mediaId));
            assertEquals("COMMITTED", db.queryForObject(
                    "SELECT status FROM pf_artifact_write WHERE subject_kind='MEDIA' AND subject_id=? ORDER BY created_at DESC LIMIT 1",
                    String.class, mediaId));
        } finally {
            media.stopHeartbeats();
            Files.deleteIfExists(uploadTemp);
            if (mediaId != null) {
                db.update("DELETE FROM pf_artifact_write WHERE subject_id=?", mediaId);
                db.update("DELETE FROM pf_media WHERE id=?", mediaId);
            }
            db.update("DELETE FROM pf_user WHERE id=?", owner);
        }
    }

    @Test
    void activeMediaAndPublishedVideoReferencesSkipPhysicalCleanup() {
        long owner = createSyntheticUser();
        String mediaId = UUID.randomUUID().toString();
        String videoId = UUID.randomUUID().toString();
        String mediaKey = "media/s5-active-" + mediaId;
        String videoKey = "public-video/s5-active-" + videoId;
        ObjectStore store = mock(ObjectStore.class);
        try {
            db.update("INSERT INTO pf_media(id, owner_id, object_key, filename, content_sha256, size_bytes, kind, status) "
                    + "VALUES(?, ?, ?, 'active.wav', REPEAT('a', 64), 16, 'WAV', 'ACTIVE')",
                    mediaId, owner, mediaKey);
            db.update("INSERT INTO pf_public_video(id, owner_id, object_key, title, content_sha256, size_bytes, duration_ms, source_version, status, rights_confirmed_at) "
                    + "VALUES(?, ?, ?, 'active video', REPEAT('b', 64), 16, 1000, 1, 'PUBLISHED', NOW(3))",
                    videoId, owner, videoKey);
            db.update("INSERT INTO pf_media_cleanup(subject_kind, subject_id, storage_kind, object_key, next_retry_at) "
                    + "VALUES('MEDIA', ?, 'MINIO', ?, DATE_SUB(NOW(3), INTERVAL 1 SECOND)), ('PUBLIC_VIDEO', ?, 'MINIO', ?, DATE_SUB(NOW(3), INTERVAL 1 SECOND))",
                    mediaId, mediaKey, videoId, videoKey);

            ArtifactCleanupService worker = new ArtifactCleanupService(new JdbcTemplate(dataSource), tx, store);
            assertEquals(2, worker.processDueCleanups());
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_media_cleanup WHERE object_key IN (?,?) AND last_error <> 'SKIPPED_ACTIVE_REFERENCE'",
                    Integer.class, mediaKey, videoKey));
            assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM pf_media_cleanup WHERE object_key IN (?,?) AND completed_at IS NOT NULL",
                    Integer.class, mediaKey, videoKey));
            org.mockito.Mockito.verifyNoInteractions(store);
        } finally {
            db.update("DELETE FROM pf_media_cleanup WHERE object_key IN (?,?)", mediaKey, videoKey);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
            db.update("DELETE FROM pf_media WHERE id=?", mediaId);
            db.update("DELETE FROM pf_user WHERE id=?", owner);
        }
    }

    @Test
    void c02ConcurrentWatchRetryWorkersCallDraftGatewayStrictlyOnce() throws Exception {
        long creator = createSyntheticUser();
        long viewer = createSyntheticUser();
        String videoId = UUID.randomUUID().toString();
        String commentId = UUID.randomUUID().toString();
        AtomicInteger gatewayCalls = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            gatewayCalls.incrementAndGet();
            try {
                Thread.sleep(150);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            String resp = MAPPER.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of(
                            "role", "assistant",
                            "content", "Redisson WatchDog 默认每 10 秒自动续期一次，防止业务未完成时锁提前释放。")))));
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();

        try {
            db.update(
                    "INSERT INTO pf_public_video("
                            + "id, owner_id, object_key, title, content_sha256, size_bytes, duration_ms, "
                            + "source_version, status, rights_confirmed_at) "
                            + "VALUES(?, ?, ?, 'Redis 锁实战', REPEAT('b', 64), 1024, 60000, 1, 'PUBLISHED', NOW(3))",
                    videoId, creator, "public-video/" + videoId + "/1");
            db.update(
                    "INSERT INTO pf_video_comment("
                            + "id, video_id, author_id, root_id, body, like_count, status, source_version) "
                            + "VALUES(?, ?, ?, ?, '请问 Redisson WatchDog 默认多久续期一次？', 0, 'ACTIVE', 1)",
                    commentId, videoId, viewer, commentId);

            CommentWatchGuard guard = new CommentWatchGuard();
            CommentWatchDraftGateway gateway = new CommentWatchDraftGateway(
                    MAPPER, guard, null, "http://127.0.0.1:" + server.getAddress().getPort(),
                    "sk-s5-storage", "deepseek-flash", 5_000,
                    new CommentWatchDraftGateway.SlotConfig("comment-watch", "auxiliary", "off", 1024));

            CommentWatchService workerA = new CommentWatchService(
                    new JdbcTemplate(dataSource), tx, MAPPER, new CommentWatchFastPath(guard),
                    Clock.systemUTC(), gateway);
            CommentWatchService workerB = new CommentWatchService(
                    new JdbcTemplate(dataSource), tx, MAPPER, new CommentWatchFastPath(guard),
                    Clock.systemUTC(), gateway);

            // Synchronous publish intake must NOT call external LLM; enqueues retry row instead.
            workerA.onCommentPublished(videoId, creator, commentId, viewer, "请问 Redisson WatchDog 默认多久续期一次？");
            assertEquals(0, gatewayCalls.get(), "publish path must remain non-blocking with 0 LLM calls");
            assertEquals("TEMPLATE_FALLBACK", db.queryForObject(
                    "SELECT draft_source FROM pf_comment_watch_item WHERE comment_id=?", String.class, commentId));
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM pf_comment_watch_retry WHERE comment_id=? AND resolved_at IS NULL",
                    Integer.class, commentId));

            // Backdate next_retry_at slightly so both workers immediately contend for the exact same row.
            db.update("UPDATE pf_comment_watch_retry SET next_retry_at = DATE_SUB(NOW(3), INTERVAL 2 SECOND) WHERE comment_id=?",
                    commentId);

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var f1 = pool.submit(() -> {
                    ready.countDown();
                    await(start);
                    return workerA.processRetryQueue();
                });
                var f2 = pool.submit(() -> {
                    ready.countDown();
                    await(start);
                    return workerB.processRetryQueue();
                });
                await(ready);
                start.countDown();
                int resolved = f1.get(15, TimeUnit.SECONDS) + f2.get(15, TimeUnit.SECONDS);
                assertTrue(resolved >= 1);
            }

            assertEquals(1, gatewayCalls.get(), "concurrent retry workers must invoke external LLM strictly once");
            Map<String, Object> itemRow = db.queryForMap(
                    "SELECT draft_source, model_slot, draft_reply FROM pf_comment_watch_item WHERE comment_id=?",
                    commentId);
            assertEquals("MODEL_GENERATED", itemRow.get("draft_source"));
            assertEquals("comment-watch", itemRow.get("model_slot"));
            assertTrue(String.valueOf(itemRow.get("draft_reply")).contains("WatchDog"));

            Map<String, Object> retryRow = db.queryForMap(
                    "SELECT resolved_at, claim_token, claim_until FROM pf_comment_watch_retry WHERE comment_id=?",
                    commentId);
            assertNotNull(retryRow.get("resolved_at"));
            assertNull(retryRow.get("claim_token"));
            assertNull(retryRow.get("claim_until"));
        } finally {
            server.stop(0);
            db.update("DELETE FROM pf_comment_watch_retry WHERE comment_id=?", commentId);
            db.update("DELETE FROM pf_comment_watch_item WHERE comment_id=?", commentId);
            db.update("DELETE FROM pf_video_comment WHERE id=?", commentId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
            db.update("DELETE FROM pf_user WHERE id IN (?,?)", creator, viewer);
        }
    }

    @Test
    void c03WithdrawAndReplacePurgeEmbeddingsWithoutMemoryResurrectionAndForeignDraftThrows404() throws Exception {
        long creator = createSyntheticUser();
        long viewer = createSyntheticUser();
        String withdrawVideoId = UUID.randomUUID().toString();
        String replaceVideoId = UUID.randomUUID().toString();
        String draftVideoId = UUID.randomUUID().toString();
        Path tempDir = Files.createTempDirectory("pf-s5-c03-");

        try {
            for (String vid : List.of(withdrawVideoId, replaceVideoId)) {
                db.update(
                        "INSERT INTO pf_public_video("
                                + "id, owner_id, object_key, title, content_sha256, size_bytes, duration_ms, "
                                + "source_version, status, rights_confirmed_at) "
                                + "VALUES(?, ?, ?, 'C03 Video', REPEAT('c', 64), 1024, 30000, 1, 'PUBLISHED', NOW(3))",
                        vid, creator, "public-video/" + vid + "/1");
                db.update("INSERT INTO pf_video_stats(video_id) VALUES(?)", vid);
            }
            db.update(
                    "INSERT INTO pf_public_video("
                            + "id, owner_id, object_key, title, content_sha256, size_bytes, duration_ms, "
                            + "source_version, status, rights_confirmed_at) "
                            + "VALUES(?, ?, ?, 'C03 Draft', REPEAT('d', 64), 1024, 30000, 1, 'DRAFT', NOW(3))",
                    draftVideoId, creator, "public-video/" + draftVideoId + "/1");
            db.update("INSERT INTO pf_video_stats(video_id) VALUES(?)", draftVideoId);

            AnalysisModeRouter router = new AnalysisModeRouter();
            LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(db, MAPPER, router, null);
            List<RetrievalPort.IndexDocument> withdrawDocs = List.of(
                    new RetrievalPort.IndexDocument("u-w1", withdrawVideoId, 1L, 0, 10_000, "NARRATION",
                            "Raft 协议通过任期号与心跳机制完成领导者选举。"));
            List<RetrievalPort.IndexDocument> replaceDocs = List.of(
                    new RetrievalPort.IndexDocument("u-r1", replaceVideoId, 1L, 0, 10_000, "NARRATION",
                            "MySQL InnoDB 使用 MVCC 与 ReadView 实现可重复读。"));

            retriever.upsertDocuments(withdrawVideoId, 1L, withdrawDocs);
            retriever.upsertDocuments(replaceVideoId, 1L, replaceDocs);
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM pf_video_embedding WHERE video_id=? AND source_version=1",
                    Integer.class, withdrawVideoId));
            assertFalse(retriever.search(withdrawVideoId, 1L, "Raft 领导者选举", 5).isEmpty());
            assertFalse(retriever.search(replaceVideoId, 1L, "InnoDB MVCC", 5).isEmpty());

            ObjectStore objects = mock(ObjectStore.class);
            Probe probe = mock(Probe.class);
            when(probe.inspect(any(), any(Duration.class))).thenReturn(Map.of(
                    "kind", "MP4", "duration_seconds", 10.0, "width", 1280, "height", 720));
            ArtifactCleanupService cleanup = new ArtifactCleanupService(db, tx, objects);
            PublicVideoService videos = new PublicVideoService(
                    db, objects, probe, new ProbeTempFiles(tempDir.toString()), tx, CoverFrames.disabled(), cleanup);
            try {
                // 1. Withdraw deletes embeddings in MySQL AND same retriever instance returns empty (no inMemoryStore fallback).
                indexWhileChangingSource(withdrawVideoId, () -> videos.withdraw(withdrawVideoId, creator, 1L));
                assertEquals("WITHDRAWN", db.queryForObject("SELECT status FROM pf_public_video WHERE id=?", String.class, withdrawVideoId));
                assertEquals(0, db.queryForObject(
                        "SELECT COUNT(*) FROM pf_video_embedding WHERE video_id=? AND source_version=1",
                        Integer.class, withdrawVideoId));
                assertTrue(retriever.search(withdrawVideoId, 1L, "Raft 领导者选举", 5).isEmpty(),
                        "withdrawn video vectors must not resurrect from in-memory cache");

                // 2. Replace deletes v1 embeddings in MySQL AND same retriever instance returns empty for v1.
                MockMultipartFile mp4 = new MockMultipartFile("file", "v2.mp4", "video/mp4", new byte[]{1, 2, 3, 4});
                indexWhileChangingSource(replaceVideoId, () -> videos.replace(replaceVideoId, creator, 1L, "C03 Video v2", true, mp4));
                assertEquals(2L, db.queryForObject("SELECT source_version FROM pf_public_video WHERE id=?", Long.class, replaceVideoId));
                assertEquals(0, db.queryForObject(
                        "SELECT COUNT(*) FROM pf_video_embedding WHERE video_id=? AND source_version=1",
                        Integer.class, replaceVideoId));
                assertTrue(retriever.search(replaceVideoId, 1L, "InnoDB MVCC", 5).isEmpty(),
                        "replaced v1 vectors must be purged from DB and search");
            } finally {
                videos.stopHeartbeats();
            }

            // 3. Cross-user search on another owner's DRAFT video throws 404 even with a custom LexicalRetriever.
            RetrievalPort.LexicalRetriever customLexical = (vid, ver, q, lim) -> List.of(
                    new RetrievalPort.LexicalCandidate("seg-draft", 0, 1000, "NARRATION", "草稿内容", 1, 1.0));
            HybridRetrievalService hybrid = new HybridRetrievalService(
                    db, router, new PersonalMemoryService(db, tx), customLexical, retriever);

            ApiError foreignError = assertThrows(ApiError.class, () -> hybrid.searchHybrid(
                    new RetrievalPort.HybridSearchRequest(viewer, draftVideoId, 1L, "草稿", 5, false, List.of(), 1024, null)));
            assertEquals(HttpStatus.NOT_FOUND, foreignError.getStatusCode());

            // Owner querying own draft succeeds.
            RetrievalPort.HybridSearchResult ownerResult = hybrid.searchHybrid(
                    new RetrievalPort.HybridSearchRequest(creator, draftVideoId, 1L, "草稿", 5, false, List.of(), 1024, null));
            assertEquals(1, ownerResult.videoHits().size());
        } finally {
            for (String vid : List.of(withdrawVideoId, replaceVideoId, draftVideoId)) {
                db.update("DELETE FROM pf_video_segment WHERE video_id=?", vid);
                db.update("DELETE FROM pf_video_embedding WHERE video_id=?", vid);
                db.update("DELETE FROM pf_media_cleanup WHERE subject_id=?", vid);
                db.update("DELETE FROM pf_artifact_write WHERE subject_id=?", vid);
                db.update("DELETE FROM pf_video_stats WHERE video_id=?", vid);
                db.update("DELETE FROM pf_public_video WHERE id=?", vid);
            }
            db.update("DELETE FROM pf_user WHERE id IN (?,?)", creator, viewer);
            try (var paths = Files.walk(tempDir)) {
                for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    private void indexWhileChangingSource(String videoId, Executable changeSource) {
        db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin,time_precision) "
                + "VALUES(?,1,0,1000,'NARRATION','讲解','ASR','UTTERANCE')", videoId);
        DenseEmbeddingProvider provider = mock(DenseEmbeddingProvider.class);
        when(provider.isConfigured()).thenReturn(true);
        when(provider.embedBatch(List.of("讲解"))).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return List.of(new float[]{1f});
        });
        when(provider.modelNamespace(1)).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            changeSource.execute();
            return "synthetic";
        });
        var retriever = new LocalHybridVectorRetriever(db, MAPPER, new AnalysisModeRouter(), provider);
        var narration = new PublicVideoNarration(db, tx, mock(ObjectStore.class), mock(Probe.class),
                mock(ProbeTempFiles.class), mock(JobLease.class), mock(DeepgramAsr.class), MAPPER,
                mock(PolicySnapshots.class), "ffmpeg", () -> {}, null, null, retriever);
        narration.autoIndexNarrationUnits(videoId, 1L);
    }

    @Test
    void c07CommentWatchUndoWindowEnforcesMysqlUtcNow3Clock() {
        long creator = createSyntheticUser();
        long viewer = createSyntheticUser();
        String videoId = UUID.randomUUID().toString();
        String commentId = UUID.randomUUID().toString();
        String itemId = UUID.randomUUID().toString();
        try {
            db.update(
                    "INSERT INTO pf_public_video("
                            + "id, owner_id, object_key, title, content_sha256, size_bytes, duration_ms, "
                            + "source_version, status, rights_confirmed_at) "
                            + "VALUES(?, ?, ?, 'C07 DB Clock Video', REPEAT('e', 64), 1024, 60000, 1, 'PUBLISHED', NOW(3))",
                    videoId, creator, "public-video/" + videoId + "/1");
            db.update(
                    "INSERT INTO pf_video_comment("
                            + "id, video_id, author_id, root_id, body, like_count, status, source_version) "
                            + "VALUES(?, ?, ?, ?, '讲得很清楚，已三连！', 0, 'ACTIVE', 1)",
                    commentId, videoId, viewer, commentId);
            db.update(
                    "INSERT INTO pf_comment_watch_item("
                            + "id, video_id, author_id, comment_id, lane, primary_reason, draft_reply, draft_source, status, source_version, comment_revision) "
                            + "VALUES(?, ?, ?, ?, 'PRAISE_FAST', 'PURE_PRAISE_OR_BOOKMARK', '谢谢支持！', 'TEMPLATE_FALLBACK', 'PENDING', 1, 1)",
                    itemId, videoId, creator, commentId);

            // Skewed JVM clock (2020) must have zero effect: MySQL NOW(3) governs executeBatch & undoBatch.
            Clock skewed = Clock.fixed(java.time.Instant.parse("2020-01-01T00:00:00Z"), java.time.ZoneOffset.UTC);
            CommentWatchService watch = new CommentWatchService(
                    db, tx, MAPPER, new CommentWatchFastPath(new CommentWatchGuard()), skewed);

            Map<String, Object> batch = watch.executeBatch(creator, videoId, "APPROVE", List.of(itemId), null, null, Map.of(itemId, "1:1:1"));
            String batchKey = String.valueOf(batch.get("batch_key"));
            assertFalse(String.valueOf(batch.get("undo_expires_at")).startsWith("2020-"),
                    "undo_expires_at must come from MySQL NOW(3), got: " + batch.get("undo_expires_at"));

            // Immediate undo within DB 10s window succeeds.
            Map<String, Object> undone = watch.undoBatch(creator, batchKey);
            assertEquals(1, undone.get("restored_count"));
            assertEquals(1, undone.get("retracted_comment_count"));

            // Approve again, expire undo_expires_at in DB, and confirm undoBatch refuses with 409 CONFLICT.
            Map<String, Object> batch2 = watch.executeBatch(creator, videoId, "APPROVE", List.of(itemId), null, null, Map.of(itemId, "1:1:2"));
            String batchKey2 = String.valueOf(batch2.get("batch_key"));
            db.update("UPDATE pf_comment_watch_item SET undo_expires_at = DATE_SUB(NOW(3), INTERVAL 1 SECOND) WHERE id=?", itemId);
            ApiError expired = assertThrows(ApiError.class, () -> watch.undoBatch(creator, batchKey2));
            assertEquals(HttpStatus.CONFLICT, expired.getStatusCode());
            assertEquals("APPROVED", db.queryForObject(
                    "SELECT status FROM pf_comment_watch_item WHERE id=?", String.class, itemId));
        } finally {
            db.update("DELETE FROM pf_comment_watch_item WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_comment WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
            db.update("DELETE FROM pf_user WHERE id IN (?,?)", creator, viewer);
        }
    }

    private static long createSyntheticUser() {
        String name = "s5close_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        db.update("INSERT INTO pf_user(username, password_hash, role) VALUES(?, 'synthetic-test-only', 'USER')", name);
        return db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, name);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "concurrent test barrier timed out");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("concurrent test barrier interrupted", ex);
        }
    }
}
