package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.interview.MaterialExcerptService;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import dev.pitayaflow.backend.retrieval.LocalHybridVectorRetriever;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
import dev.pitayaflow.backend.watch.CommentWatchDraftGateway;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Red-then-green regression tests for PF-S5-AUDIT-01 Batch 1 (C01, C02, C03, C04, S1).
 */
class S5ClosureHardeningTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void c01ArtifactCleanupScheduledIsolatedToWorkerRole() throws Exception {
        for (Method method : ArtifactCleanupService.class.getDeclaredMethods()) {
            assertNull(method.getAnnotation(Scheduled.class),
                    "ArtifactCleanupService." + method.getName() + " must not declare @Scheduled on shared service");
        }
        Class<?> workerClass = Class.forName("dev.pitayaflow.backend.resilience.ArtifactCleanupWorker");
        ConditionalOnProperty cond = workerClass.getAnnotation(ConditionalOnProperty.class);
        assertNotNull(cond, "ArtifactCleanupWorker must carry @ConditionalOnProperty");
        assertEquals("pf.role", cond.name()[0]);
        assertEquals("worker", cond.havingValue());

        int scheduledCount = 0;
        for (Method method : workerClass.getDeclaredMethods()) {
            if (method.getAnnotation(Scheduled.class) != null) {
                scheduledCount++;
            }
        }
        assertEquals(2, scheduledCount, "ArtifactCleanupWorker must host both 60s sweep and 30s cleanup schedules");

        for (Method method : MediaService.class.getDeclaredMethods()) {
            assertNull(method.getAnnotation(Scheduled.class), "MediaService must not schedule object reconciliation on api");
        }
        for (Method method : PublicVideoService.class.getDeclaredMethods()) {
            assertNull(method.getAnnotation(Scheduled.class), "PublicVideoService must not schedule object reconciliation on api");
        }
        Class<?> objectWorker = Class.forName("dev.pitayaflow.backend.ObjectReconcileWorker");
        ConditionalOnProperty objectCondition = objectWorker.getAnnotation(ConditionalOnProperty.class);
        assertNotNull(objectCondition);
        assertEquals("pf.role", objectCondition.name()[0]);
        assertEquals("worker", objectCondition.havingValue());
        assertEquals(4, java.util.Arrays.stream(objectWorker.getDeclaredMethods())
                .filter(method -> method.getAnnotation(Scheduled.class) != null).count());
        String yml = Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);
        assertTrue(yml.contains("size: 6"));
        assertTrue(yml.contains("thread-name-prefix: pf-sched-"));
    }

    @Test
    void c01ArtifactCleanupUsesStrictCasLeaseAndExactIdSweep() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        ObjectStore store = mock(ObjectStore.class);
        ArtifactCleanupService cleanup = new ArtifactCleanupService(db, tx, store);

        // 1. processDueCleanups must check claim_until and next_retry_at <= NOW(3) and CAS-claim with claim_token.
        when(db.queryForList(
                argThat((String sql) -> sql != null
                        && sql.contains("FROM pf_media_cleanup")
                        && sql.contains("next_retry_at <= NOW(3)")
                        && sql.contains("claim_until IS NULL OR claim_until < NOW(3)")),
                eq(20)))
                .thenReturn(List.of(
                        Map.of("id", 51L, "subject_kind", "MEDIA", "subject_id", "m-51",
                                "storage_kind", "MINIO", "object_key", "media/m-51", "attempts", 0),
                        Map.of("id", 52L, "subject_kind", "PUBLIC_VIDEO", "subject_id", "v-52",
                                "storage_kind", "MINIO", "object_key", "public-video/v-52/1", "attempts", 1)));

        // Row 51 wins CAS; row 52 loses CAS (returns 0) and must NOT trigger objectStore.delete.
        when(db.update(
                argThat((String sql) -> sql != null
                        && sql.contains("SET claim_token = ?")
                        && sql.contains("claim_until = DATE_ADD(NOW(3), INTERVAL ? SECOND)")
                        && sql.contains("next_retry_at = DATE_ADD(NOW(3), INTERVAL ? SECOND)")
                        && sql.contains("next_retry_at <= NOW(3)")
                        && sql.contains("claim_until IS NULL OR claim_until < NOW(3)")),
                anyString(), eq(60), eq(60), eq(51L), eq(0)))
                .thenReturn(1);
        when(db.update(
                argThat((String sql) -> sql != null
                        && sql.contains("SET claim_token = ?")
                        && sql.contains("claim_until IS NULL OR claim_until < NOW(3)")),
                anyString(), eq(60), eq(60), eq(52L), eq(1)))
                .thenReturn(0);

        int completed = cleanup.processDueCleanups();
        assertEquals(1, completed);
        verify(store).delete("media/m-51");
        verify(store, never()).delete("public-video/v-52/1");
        verify(db).update(
                argThat((String sql) -> sql != null
                        && sql.contains("SET completed_at = NOW(3)")
                        && sql.contains("claim_token = NULL")
                        && sql.contains("claim_until = NULL")
                        && sql.contains("WHERE id = ? AND claim_token = ?")),
                eq(51L), anyString());

        // 2. sweepExpiredPendingWrites must lock exact rows FOR UPDATE and update by exact id.
        when(db.queryForList(
                argThat((String sql) -> sql != null
                        && sql.contains("SELECT id, subject_kind, subject_id, storage_kind, object_key")
                        && sql.contains("FROM pf_artifact_write")
                        && sql.contains("status = 'PENDING'")
                        && sql.contains("expires_at < NOW(3)")
                        && sql.contains("FOR UPDATE")),
                any(Object[].class)))
                .thenReturn(List.of(Map.of(
                        "id", "w-1", "subject_kind", "MEDIA", "subject_id", "m-9",
                        "storage_kind", "MINIO", "object_key", "media/m-9")));
        when(db.update(
                argThat((String sql) -> sql != null
                        && sql.contains("UPDATE pf_artifact_write SET status = 'EXPIRED' WHERE id = ? AND status = 'PENDING'")),
                eq("w-1")))
                .thenReturn(1);

        assertEquals(1, cleanup.sweepExpiredPendingWrites());
        verify(db).update(
                contains("INSERT INTO pf_media_cleanup(subject_kind, subject_id, storage_kind, object_key)"),
                eq("MEDIA"), eq("m-9"), eq("MINIO"), eq("media/m-9"));
        verify(db).update(
                argThat((String sql) -> sql != null
                        && sql.contains("UPDATE pf_artifact_write SET status = 'EXPIRED' WHERE id = ? AND status = 'PENDING'")),
                eq("w-1"));
    }

    @Test
    void c01SingleCleanupOwnershipWhenArtifactCleanupWiredInMediaAndPublicVideo() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        ObjectStore objects = mock(ObjectStore.class);
        Probe probe = mock(Probe.class);
        TransactionTemplate tx = passThroughTransaction();
        ArtifactCleanupService cleanup = mock(ArtifactCleanupService.class);

        when(db.queryForList(contains("SELECT object_key FROM pf_media WHERE id=? AND owner_id=?"), eq("m-1"), eq(7L)))
                .thenReturn(List.of(Map.of("object_key", "media/m-1")));

        MediaService mediaService = new MediaService(
                db, objects, probe, tx, new ProbeTempFiles(tempDir.toString()), cleanup);
        try {
            mediaService.delete("m-1", 7L);
            verify(cleanup).enqueueCleanup("MEDIA", "m-1", "MINIO", "media/m-1");
            // Single ownership: delete() must NOT also synchronously remove the same MinIO key.
            verify(objects, never()).remove("media/m-1");
        } finally {
            mediaService.stopHeartbeats();
        }

        // PublicVideoService.replace() with ArtifactCleanupService wired must NOT dual-write pf_video_retired_object.
        JdbcTemplate vdb = mock(JdbcTemplate.class);
        ObjectStore vobjects = mock(ObjectStore.class);
        when(probe.inspect(any(), any(Duration.class)))
                .thenReturn(Map.of("kind", "MP4", "duration_seconds", 10.0, "width", 1280, "height", 720));
        when(cleanup.registerPendingWrite(eq(10L), eq("PUBLIC_VIDEO"), eq("vid-1"), eq("MINIO"), startsWith("public-video/"), anyInt()))
                .thenReturn("w-vid-2");
        String[] tokenRef = new String[1];
        when(vdb.update(startsWith("INSERT INTO pf_object_intent"), anyString(), anyString())).thenAnswer(inv -> {
            tokenRef[0] = inv.getArgument(2);
            return 1;
        });
        when(vdb.queryForList(contains("FROM pf_object_intent WHERE object_key=? FOR UPDATE"), anyString()))
                .thenAnswer(inv -> List.of(Map.of("state", "UPLOADING", "claim_token", tokenRef[0], "live", 1)));
        when(vdb.update(startsWith("DELETE FROM pf_object_intent"), anyString(), anyString())).thenReturn(1);
        when(vdb.query(contains("FROM pf_public_video WHERE id=? AND owner_id=?"), any(RowMapper.class), eq("vid-1"), eq(10L)))
                .thenReturn(List.of(new PublicVideoService.Video(
                        "vid-1", 10L, "public-video/vid-1/1", "t", "a".repeat(64),
                        4L, 10_000L, 1L, "PUBLISHED", "public-video/vid-1/cover/1", 1L)));
        when(vdb.queryForList(contains("SELECT owner_id,source_version,status,object_key,cover_key FROM pf_public_video WHERE id=? FOR UPDATE"), eq("vid-1")))
                .thenReturn(List.of(Map.of(
                        "owner_id", 10L, "source_version", 1L, "status", "PUBLISHED",
                        "object_key", "public-video/vid-1/1", "cover_key", "public-video/vid-1/cover/1")));
        when(vdb.queryForList(contains("FROM pf_video_stats WHERE video_id=?"), eq("vid-1")))
                .thenReturn(List.of(Map.of("play_total", 0L, "danmu_count", 0L, "danmu_revision", 0L)));

        PublicVideoService videos = new PublicVideoService(
                vdb, vobjects, probe, new ProbeTempFiles(tempDir.toString()), tx, CoverFrames.disabled(), cleanup);
        try {
            MockMultipartFile mp4 = new MockMultipartFile("file", "v2.mp4", "video/mp4", new byte[]{1, 2, 3, 4});
            videos.replace("vid-1", 10L, 1L, "v2", true, mp4);
            verify(cleanup).enqueueCleanup("PUBLIC_VIDEO", "vid-1", "MINIO", "public-video/vid-1/1");
            verify(cleanup).enqueueCleanup("PUBLIC_VIDEO", "vid-1", "MINIO", "public-video/vid-1/cover/1");
            verify(vdb, never()).update(contains("INSERT INTO pf_video_retired_object"), anyString());
            verify(vdb, never()).queryForList(contains("FROM pf_video_retired_object"), eq(String.class));
        } finally {
            videos.stopHeartbeats();
        }
    }

    @Test
    void c02CommentWatchScheduledIsolatedToWorkerRole() throws Exception {
        for (Method method : CommentWatchService.class.getDeclaredMethods()) {
            assertNull(method.getAnnotation(Scheduled.class),
                    "CommentWatchService." + method.getName() + " must not declare @Scheduled on shared service");
        }
        Class<?> workerClass = Class.forName("dev.pitayaflow.backend.watch.CommentWatchRetryWorker");
        ConditionalOnProperty cond = workerClass.getAnnotation(ConditionalOnProperty.class);
        assertNotNull(cond, "CommentWatchRetryWorker must carry @ConditionalOnProperty");
        assertEquals("pf.role", cond.name()[0]);
        assertEquals("worker", cond.havingValue());
    }

    @Test
    void c02CommentPublishNeverCallsExternalLlmSynchronously() throws Exception {
        AtomicInteger llmHttpCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            llmHttpCalls.incrementAndGet();
            String resp = MAPPER.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", "异步拟稿回复内容")))));
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            CommentWatchGuard guard = new CommentWatchGuard();
            CommentWatchDraftGateway gateway = new CommentWatchDraftGateway(
                    MAPPER, guard, null, "http://127.0.0.1:" + server.getAddress().getPort(),
                    "sk-watch-c02", "deepseek-flash", 5_000,
                    new CommentWatchDraftGateway.SlotConfig("comment-watch", "auxiliary", "off", 1024));
            JdbcTemplate db = mock(JdbcTemplate.class);
            TransactionTemplate tx = passThroughTransaction();
            when(db.queryForList(contains("FROM pf_comment_watch_config"), eq(10L), eq("vid-c02")))
                    .thenReturn(List.of());

            CommentWatchService service = new CommentWatchService(
                    db, tx, MAPPER, new CommentWatchFastPath(guard),
                    Clock.fixed(Instant.parse("2026-12-25T08:00:00Z"), ZoneOffset.UTC), gateway);

            service.onCommentPublished("vid-c02", 10L, "c-c02", 21L, "请问 Redisson WatchDog 默认多久续期一次？");

            assertEquals(0, llmHttpCalls.get(),
                    "HTTP publish path must NOT invoke external LLM synchronously");
            verify(db).update(
                    contains("INSERT INTO pf_comment_watch_item"),
                    anyString(), eq("vid-c02"), eq(10L), eq("c-c02"),
                    eq("NEEDS_REPLY"), eq("AUDIENCE_QUESTION"), anyString(), eq(80), eq("NONE"), anyString(),
                    anyString(), eq(CommentWatchDraftGateway.SOURCE_TEMPLATE_FALLBACK), eq(null), eq("PENDING"),
                    eq(1L), eq("c-c02"), eq("vid-c02"), eq(21L), eq(10L));
            verify(db).update(
                    contains("INSERT INTO pf_comment_watch_retry"),
                    eq("c-c02"), eq("vid-c02"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void c02RetryQueueClaimsAtomicallyWithLeaseAndGuardsManualEdits() throws Exception {
        AtomicInteger llmHttpCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            llmHttpCalls.incrementAndGet();
            String resp = MAPPER.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", "WatchDog 默认每 10 秒自动续期。")))));
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            CommentWatchGuard guard = new CommentWatchGuard();
            CommentWatchDraftGateway gateway = new CommentWatchDraftGateway(
                    MAPPER, guard, null, "http://127.0.0.1:" + server.getAddress().getPort(),
                    "sk-watch-c02", "deepseek-flash", 5_000,
                    new CommentWatchDraftGateway.SlotConfig("comment-watch", "auxiliary", "off", 1024));
            JdbcTemplate db = mock(JdbcTemplate.class);
            TransactionTemplate tx = passThroughTransaction();
            CommentWatchService service = new CommentWatchService(
                    db, tx, MAPPER, new CommentWatchFastPath(guard),
                    Clock.fixed(Instant.parse("2026-12-25T08:00:00Z"), ZoneOffset.UTC), gateway);

            when(db.queryForList(
                    argThat((String sql) -> sql != null
                            && sql.contains("FROM pf_comment_watch_retry r")
                            && sql.contains("claim_until IS NULL OR r.claim_until < NOW(3)")),
                    eq(CommentWatchService.MAX_INTAKE_RETRY_ATTEMPTS), anyInt()))
                    .thenReturn(List.of(
                            Map.of("comment_id", "c-win", "body_revision", 1L, "video_id", "vid-1", "attempts", 0,
                                    "comment_author_id", 21L, "comment_body", "请问 WatchDog 怎么续期？",
                                    "comment_status", "ACTIVE", "video_owner_id", 10L, "video_status", "PUBLISHED"),
                            Map.of("comment_id", "c-lose", "video_id", "vid-1", "attempts", 0,
                                    "comment_author_id", 22L, "comment_body", "请问 Lua 脚本怎么保证原子性？",
                                    "comment_status", "ACTIVE", "video_owner_id", 10L, "video_status", "PUBLISHED")));

            // c-win wins lease claim; c-lose loses lease claim (0) -> must NOT invoke LLM for c-lose.
            when(db.update(
                    argThat((String sql) -> sql != null
                            && sql.contains("UPDATE pf_comment_watch_retry")
                            && sql.contains("SET claim_token = ?, claim_until = DATE_ADD(NOW(3), INTERVAL 60 SECOND)")
                            && sql.contains("claim_until IS NULL OR claim_until < NOW(3)")),
                    anyString(), eq("c-win")))
                    .thenReturn(1);
            when(db.update(
                    argThat((String sql) -> sql != null
                            && sql.contains("UPDATE pf_comment_watch_retry")
                            && sql.contains("SET claim_token = ?, claim_until = DATE_ADD(NOW(3), INTERVAL 60 SECOND)")),
                    anyString(), eq("c-lose")))
                    .thenReturn(0);
            when(db.queryForList(contains("FROM pf_comment_watch_config"), eq(10L), eq("vid-1")))
                    .thenReturn(List.of());
            when(db.queryForList(contains("SELECT title FROM pf_public_video"), eq("vid-1")))
                    .thenReturn(List.of(Map.of("title", "Redis 锁实战")));

            when(db.queryForList(contains("SELECT draft_revision FROM pf_comment_watch_item"),
                    eq("c-win"), eq("vid-1"), eq(1L), anyString())).thenReturn(List.of(Map.of("draft_revision", 1L)));
            int resolved = service.processRetryQueue();
            assertEquals(1, resolved);
            assertEquals(1, llmHttpCalls.get(), "Only the lease winner may call CommentWatchDraftGateway");
            verify(db).update(
                    argThat((String sql) -> sql != null
                            && sql.contains("UPDATE pf_comment_watch_item")
                            && sql.contains("status = 'PENDING'")
                            && sql.contains("draft_source <> 'MANUAL_EDITED'")),
                    anyString(), eq(CommentWatchDraftGateway.SOURCE_MODEL_GENERATED), eq("comment-watch"),
                    eq("c-win"), eq("vid-1"), eq(1L), eq(1L), anyString());
            verify(db).update(
                    argThat((String sql) -> sql != null
                            && sql.contains("UPDATE pf_comment_watch_retry")
                            && sql.contains("resolved_at = NOW(3)")
                            && sql.contains("WHERE comment_id = ? AND claim_token = ?")),
                    eq("c-win"), anyString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void c03WithdrawAndReplaceDeleteEmbeddingsInTransaction() throws Exception {
        // PublicVideoService.withdraw() and replace() delete pf_video_embedding for the old version.
        JdbcTemplate vdb = mock(JdbcTemplate.class);
        ObjectStore objects = mock(ObjectStore.class);
        Probe probe = mock(Probe.class);
        TransactionTemplate tx = passThroughTransaction();
        when(probe.inspect(any(), any(Duration.class)))
                .thenReturn(Map.of("kind", "MP4", "duration_seconds", 10.0, "width", 1280, "height", 720));
        String[] tokenRef = new String[1];
        when(vdb.update(startsWith("INSERT INTO pf_object_intent"), anyString(), anyString())).thenAnswer(inv -> {
            tokenRef[0] = inv.getArgument(2);
            return 1;
        });
        when(vdb.queryForList(contains("FROM pf_object_intent WHERE object_key=? FOR UPDATE"), anyString()))
                .thenAnswer(inv -> List.of(Map.of("state", "UPLOADING", "claim_token", tokenRef[0], "live", 1)));
        when(vdb.update(startsWith("DELETE FROM pf_object_intent"), anyString(), anyString())).thenReturn(1);
        when(vdb.query(contains("FROM pf_public_video WHERE id=? AND owner_id=?"), any(RowMapper.class), eq("vid-c03"), eq(10L)))
                .thenReturn(List.of(new PublicVideoService.Video(
                        "vid-c03", 10L, "public-video/vid-c03/1", "t", "a".repeat(64),
                        4L, 10_000L, 1L, "PUBLISHED", null, null)));
        when(vdb.queryForList(contains("SELECT owner_id,source_version,status,object_key,cover_key FROM pf_public_video WHERE id=? FOR UPDATE"), eq("vid-c03")))
                .thenReturn(List.of(Map.of(
                        "owner_id", 10L, "source_version", 1L, "status", "PUBLISHED",
                        "object_key", "public-video/vid-c03/1")));
        when(vdb.queryForList(contains("FROM pf_video_stats WHERE video_id=?"), eq("vid-c03")))
                .thenReturn(List.of(Map.of("play_total", 0L, "danmu_count", 0L, "danmu_revision", 0L)));
        when(vdb.queryForList(contains("FROM pf_video_retired_object"), eq(String.class))).thenReturn(List.of());

        PublicVideoService videos = new PublicVideoService(
                vdb, objects, probe, new ProbeTempFiles(tempDir.toString()), tx, CoverFrames.disabled());
        try {
            videos.replace("vid-c03", 10L, 1L, "t v2", true,
                    new MockMultipartFile("file", "v2.mp4", "video/mp4", new byte[]{1, 2, 3}));
            verify(vdb).update("DELETE FROM pf_video_embedding WHERE video_id=? AND source_version=?", "vid-c03", 1L);

            when(vdb.queryForList(contains("SELECT owner_id,source_version,status,object_key,cover_key FROM pf_public_video WHERE id=? FOR UPDATE"), eq("vid-c03")))
                    .thenReturn(List.of(Map.of(
                            "owner_id", 10L, "source_version", 2L, "status", "PUBLISHED",
                            "object_key", "public-video/vid-c03/2")));
            videos.withdraw("vid-c03", 10L, 2L);
            verify(vdb).update("DELETE FROM pf_video_embedding WHERE video_id=? AND source_version=?", "vid-c03", 2L);
        } finally {
            videos.stopHeartbeats();
        }
    }

    @Test
    void c03DbBackedVectorRetrieverNeverFallsBackToInMemoryStore() {
        // LocalHybridVectorRetriever in DB mode must NEVER write to or fall back to inMemoryStore.
        JdbcTemplate rdb = mock(JdbcTemplate.class);
        LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(rdb, MAPPER, new AnalysisModeRouter(), null);
        retriever.upsertDocuments("vid-mem", 1L, List.of(
                new RetrievalPort.IndexDocument("u1", "vid-mem", 1L, 0, 5_000, "NARRATION", "Raft 协议选主与日志复制")));
        // Simulate DB deleted rows -> queryForList returns empty; retriever MUST return empty, NOT resurrect memory!
        when(rdb.queryForList(contains("FROM pf_video_embedding"), eq("vid-mem"), eq(1L), anyString()))
                .thenReturn(List.of());
        List<RetrievalPort.VectorCandidate> afterDbDelete = retriever.search("vid-mem", 1L, "Raft 选主", 5);
        assertTrue(afterDbDelete.isEmpty(),
                "DB-backed LocalHybridVectorRetriever must NOT fall back to inMemoryStore when DB rows are absent");
    }

    @Test
    void c03HybridRetrievalEnforcesVisibilityAtEntryEvenWithCustomLexicalRetriever() {
        // HybridRetrievalService.searchHybrid must enforce requireVisibleVideoVersion at entry even with custom lexicalRetriever.
        JdbcTemplate hdb = mock(JdbcTemplate.class);
        when(hdb.queryForList(contains("FROM pf_public_video WHERE id=?"), eq("vid-draft")))
                .thenReturn(List.of(Map.of("owner_id", 10L, "source_version", 1L, "status", "DRAFT")));
        RetrievalPort.LexicalRetriever customLexical = (vid, ver, q, lim) -> List.of(
                new RetrievalPort.LexicalCandidate("seg-secret", 0, 1000, "NARRATION", "草稿机密内容", 1, 1.0));
        HybridRetrievalService hybrid = new HybridRetrievalService(
                hdb, new AnalysisModeRouter(), mock(PersonalMemoryService.class), customLexical, null);

        ApiError forbiddenDraft = assertThrows(ApiError.class, () -> hybrid.searchHybrid(
                new RetrievalPort.HybridSearchRequest(99L, "vid-draft", 1L, "草稿机密", 5, false, List.of(), 1024, null)));
        assertEquals(HttpStatus.NOT_FOUND, forbiddenDraft.getStatusCode());
    }

    @Test
    void c04DeepgramAsrDefaultsMultichannelFalseAcrossCodeYamlAndFixture() throws Exception {
        // 1. @Value default on DeepgramAsr constructor must be false.
        Constructor<?> autowiredCtor = null;
        for (Constructor<?> ctor : DeepgramAsr.class.getDeclaredConstructors()) {
            if (ctor.isAnnotationPresent(org.springframework.beans.factory.annotation.Autowired.class)) {
                autowiredCtor = ctor;
                break;
            }
        }
        assertNotNull(autowiredCtor);
        String multichannelValue = null;
        for (Parameter param : autowiredCtor.getParameters()) {
            Value val = param.getAnnotation(Value.class);
            if (val != null && val.value().contains("pf.asr.multichannel")) {
                multichannelValue = val.value();
            }
        }
        assertEquals("${pf.asr.multichannel:false}", multichannelValue);

        // 2. application.yml default must be false.
        String yml = Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);
        assertTrue(yml.contains("multichannel: ${PF_ASR_MULTICHANNEL:false}"),
                "application.yml must default PF_ASR_MULTICHANNEL to false");

        // 3. Convenience constructor must send multichannel=false over HTTP and record false in parameters.
        Path wav = Files.createTempFile(tempDir, "c04-", ".wav");
        Files.write(wav, new byte[]{1, 2, 3, 4});
        String[] capturedQuery = new String[1];
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/listen", exchange -> {
            capturedQuery[0] = exchange.getRequestURI().getQuery();
            exchange.getRequestBody().readAllBytes();
            byte[] body = DeepgramAsrTest.RESPONSE.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            DeepgramAsr asr = new DeepgramAsr(
                    MAPPER, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/listen",
                    "fixture-key", "nova-3", true);
            DeepgramAsr.Result res = asr.transcribe(wav, Duration.ofSeconds(5), () -> false, 3000);
            assertTrue(capturedQuery[0].contains("multichannel=false"),
                    "default DeepgramAsr query must send multichannel=false, got: " + capturedQuery[0]);
            assertTrue(res.parameters().contains("\"multichannel\":false"),
                    "default DeepgramAsr parameters must record multichannel=false");
        } finally {
            server.stop(0);
        }

        // 4. scripts/asr_fixture.mjs must default to checking multichannel=false (not hardcoded 'true').
        String fixtureJs = Files.readString(Path.of("../../scripts/asr_fixture.mjs"), StandardCharsets.UTF_8);
        assertFalse(fixtureJs.contains("query.get('multichannel')!=='true'"),
                "scripts/asr_fixture.mjs must not hardcode multichannel==='true'");
    }

    @Test
    @SuppressWarnings("unchecked")
    void s1QuestionReviewAuthorizedExcerptsMassive90kCjkMaterialBelow262KbAndKeepsSmallMaterialUnchanged() throws Exception {
        // Construct a ~90,000 CJK character material (> 270,000 UTF-8 bytes > 262,144 DSH tool cliff).
        StringBuilder doc = new StringBuilder(95_000);
        doc.append("# 个人项目与架构经历总览\n\n");
        for (int i = 0; i < 400; i++) {
            doc.append("## 背景模块 ").append(i).append("\n");
            doc.append("负责常规运营后台页面维护与日常报表导出工作，按周迭代同步需求文档与排期计划。").append("备".repeat(180)).append("\n\n");
        }
        doc.append("## 核心项目：高并发交易风控与 Redis 分布式锁\n");
        String targetFact = "在交易风控网关中基于 Redisson 实现分布式锁与 WatchDog 自动续期，结合 Lua 原子脚本防止误删他人的锁，并用令牌桶将峰值 QPS 稳在 12000。";
        doc.append(targetFact).append("\n\n");
        for (int i = 0; i < 30; i++) {
            doc.append("补充测试归档记录与环境部署清单说明。").append("录".repeat(150)).append("\n\n");
        }
        String massiveText = doc.toString();
        assertTrue(massiveText.length() >= 90_000);
        assertTrue(massiveText.getBytes(StandardCharsets.UTF_8).length > MaterialExcerptService.DSH_TOOL_RESPONSE_LIMIT_BYTES);

        String matSha = sha256(massiveText);
        Map<String, Object> seg1 = new LinkedHashMap<>();
        seg1.put("id", "seg-00001");
        seg1.put("start_ms", 100L);
        seg1.put("end_ms", 2000L);
        seg1.put("text", "请介绍你在高并发场景下怎么用 Redis 分布式锁、WatchDog 续期和 Lua 原子脚本的？");
        seg1.put("speaker_id", "speaker-0");
        seg1.put("role", "INTERVIEWER");
        seg1.put("track", 0);
        seg1.put("confidence", 0.95);

        Map<String, Object> seg2 = new LinkedHashMap<>();
        seg2.put("id", "seg-00002");
        seg2.put("start_ms", 2100L);
        seg2.put("end_ms", 6000L);
        seg2.put("text", "我们在风控网关里用了 Redisson 看门狗机制和 Lua 脚本来保障原子释放锁。");
        seg2.put("speaker_id", "speaker-1");
        seg2.put("role", "ME");
        seg2.put("track", 0);
        seg2.put("confidence", 0.92);

        List<Map<String, Object>> segments = List.of(seg1, seg2);
        List<TranscriptService.Segment> records = segments.stream().map(s -> new TranscriptService.Segment(
                (String) s.get("id"), ((Number) s.get("start_ms")).longValue(), ((Number) s.get("end_ms")).longValue(),
                (String) s.get("text"), (String) s.get("speaker_id"), (String) s.get("role"),
                ((Number) s.get("track")).intValue(), (Double) s.get("confidence"))).toList();
        String sourceSha = TranscriptService.hash(MAPPER.writeValueAsString(records));
        String outlineJson = "{\"groups\":[{\"id\":\"q-1\",\"question_ids\":[\"seg-00001\"],\"answer_ids\":[\"seg-00002\"]}]}";
        String outlineSha = sha256(outlineJson);
        String selectionJson = "[{\"material_id\":\"mat-90k\",\"revision\":3,\"sha256\":\"" + matSha + "\"}]";

        String token = "g".repeat(48);
        String tokenSha = sha256(token);

        JdbcTemplate db = mock(JdbcTemplate.class);
        MaterialService materialService = mock(MaterialService.class);
        PracticeService practiceService = mock(PracticeService.class);

        when(db.queryForList(contains("FROM pf_agent_grant WHERE attempt_id=?"), eq("att-s1"), eq(tokenSha)))
                .thenReturn(List.of(Map.of("state", "ACTIVE", "expired_micros", -60_000_000L)));
        when(db.queryForList(contains("FROM pf_agent_grant g JOIN pf_job j"), eq("att-s1"), eq(tokenSha)))
                .thenReturn(List.of(Map.of(
                        "job_id", "job-s1", "source_id", "src-s1", "source_revision", 2L,
                        "source_sha256", sourceSha, "speaker_revision", 1L,
                        "outline_revision", 1L, "outline_sha256", outlineSha,
                        "owner_id", 7L, "media_id", "media-s1")));
        Map<String, Object> inputRow = new LinkedHashMap<>();
        inputRow.put("source_id", "src-s1");
        inputRow.put("source_revision", 2L);
        inputRow.put("source_sha256", sourceSha);
        inputRow.put("speaker_revision", 1L);
        inputRow.put("outline_revision", 1L);
        inputRow.put("outline_sha256", outlineSha);
        inputRow.put("selection_revision", 1L);
        inputRow.put("materials_json", selectionJson);
        inputRow.put("practice_json", "[]");
        inputRow.put("rule_version", QuestionReviewService.RULE);
        inputRow.put("model_version", QuestionReviewService.MODEL);
        inputRow.put("tool_version", QuestionReviewService.TOOL);
        inputRow.put("media_id", "media-s1");
        inputRow.put("media_version", 1L);
        inputRow.put("owner_id", 7L);
        when(db.queryForList(contains("FROM pf_review_input i JOIN pf_job j"), eq("job-s1")))
                .thenReturn(List.of(inputRow));
        when(db.queryForList(contains("SELECT transcript_revision FROM pf_review_outline_revision"), eq("src-s1"), eq(1L)))
                .thenReturn(List.of(Map.of("transcript_revision", 2L)));
        when(db.queryForList(contains("SELECT content_sha256,content_json FROM pf_review_outline_revision"), eq("src-s1"), eq(1L)))
                .thenReturn(List.of(Map.of("content_sha256", outlineSha, "content_json", outlineJson)));
        when(db.queryForList(contains("SELECT content_json FROM pf_review_outline_revision"), eq("src-s1"), eq(1L)))
                .thenReturn(List.of(Map.of("content_json", outlineJson)));
        when(db.query(contains("FROM pf_transcript_segment"), any(RowMapper.class), eq("src-s1"), eq(2L)))
                .thenReturn(segments);
        when(materialService.matches(eq(7L), eq("media-s1"), any())).thenReturn(true);
        when(practiceService.matches(eq(7L), eq("media-s1"), eq(2L), eq(1L), any(), eq(false))).thenReturn(true);

        // Case 1: Massive 90k CJK material -> must trigger excerpting & stay strictly < 262,144 UTF-8 bytes.
        when(materialService.authorized(eq(7L), eq("media-s1"), any())).thenReturn(List.of(Map.of(
                "material_id", "mat-90k",
                "revision", 3L,
                "sha256", matSha,
                "name", "完整项目简历.md",
                "kind", "MD",
                "text", massiveText)));

        QuestionReviewService reviewService = new QuestionReviewService(
                db, passThroughTransaction(), MAPPER, null, null, materialService, practiceService,
                "fixed-dsh", "success", "review", true, 0, 300,
                new PolicySnapshots(null, MAPPER, "../../packages/contracts"),
                new ReviewDraftContract(MAPPER, "../../packages/contracts"));

        JsonNode largePage = reviewService.authorized("att-s1", token, "media-s1", "7");
        byte[] serializedLarge = MAPPER.writeValueAsBytes(largePage);
        assertTrue(serializedLarge.length < MaterialExcerptService.DSH_TOOL_RESPONSE_LIMIT_BYTES,
                "Response must stay strictly below 262,144 bytes to avoid TOOL_EVIDENCE_TOO_LARGE, actual="
                        + serializedLarge.length);
        // Segments, outline, next_cursor fully preserved.
        assertEquals(2, largePage.path("segments").size());
        assertEquals("seg-00001", largePage.path("segments").get(0).path("id").asText());
        assertEquals(1, largePage.path("outline").path("groups").size());
        assertTrue(largePage.has("next_cursor"));
        // Material disclosure and version/sha fidelity.
        JsonNode matNode = largePage.path("materials").get(0);
        assertEquals("mat-90k", matNode.path("material_id").asText());
        assertEquals(3L, matNode.path("revision").asLong());
        assertEquals(3L, matNode.path("material_version").asLong());
        assertEquals(matSha, matNode.path("sha256").asText());
        assertTrue(matNode.path("excerpted").asBoolean());
        assertTrue(matNode.path("truncated_material_bytes").asInt() > 0);
        assertTrue(matNode.path("excerpt_count").asInt() > 0);
        String excerptedText = matNode.path("text").asText();
        assertTrue(excerptedText.contains("Redisson") && excerptedText.contains("WatchDog"),
                "Relevant Redis/WatchDog section must be surfaced in excerpted text");
        assertTrue(QuestionReviewService.groundedInMaterial(targetFact, massiveText));
        // Each joined excerpt paragraph must ground verbatim against original material text.
        for (String chunk : excerptedText.split("\n\n")) {
            if (!chunk.isBlank()) {
                assertTrue(QuestionReviewService.groundedInMaterial(chunk, massiveText),
                        "Excerpt snippet must match original material verbatim for citation verification");
            }
        }

        // Case 2: Small material (<= SAFE_PAGE_BYTES) -> completely unchanged response structure.
        String smallText = "简短简历背景：熟悉 Java 并发与分布式缓存。";
        String smallSha = sha256(smallText);
        when(materialService.authorized(eq(7L), eq("media-s1"), any())).thenReturn(List.of(Map.of(
                "material_id", "mat-small",
                "revision", 1L,
                "sha256", smallSha,
                "name", "简版简历.md",
                "kind", "MD",
                "text", smallText)));
        JsonNode smallPage = reviewService.authorized("att-s1", token, "media-s1", "7");
        JsonNode smallMat = smallPage.path("materials").get(0);
        assertEquals(smallText, smallMat.path("text").asText());
        assertFalse(smallMat.has("excerpted"), "Small material response must stay byte-for-byte unchanged");
    }

    @Test
    void c07CommentWatchUndoWindowUsesDatabaseUtcClockNow3InsteadOfJvmClock() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        CommentWatchFastPath fastPath = new CommentWatchFastPath(new CommentWatchGuard());
        // Deliberately skew JVM clock far into the past; DB clock SQL expressions must be authoritative.
        Clock skewedClock = Clock.fixed(Instant.parse("2020-01-01T00:00:00Z"), ZoneOffset.UTC);
        CommentWatchService service = new CommentWatchService(db, tx, MAPPER, fastPath, skewedClock);

        when(db.queryForList(contains("FROM pf_public_video WHERE id = ? AND owner_id = ?"), eq("vid-c07"), eq(10L)))
                .thenReturn(List.of(Map.of(
                        "id", "vid-c07", "owner_id", 10L, "title", "DB Clock Undo",
                        "source_version", 1L, "duration_ms", 60_000L, "status", "PUBLISHED")));
        when(db.queryForList(contains("FROM pf_comment_watch_item WHERE author_id = ? AND video_id = ? AND id IN"),
                any(Object[].class)))
                .thenReturn(List.of(Map.of(
                        "source_version", 1L, "comment_revision", 1L, "draft_revision", 1L,
                        "id", "item-c07", "comment_id", "c-c07", "lane", "PRAISE_FAST",
                        "draft_reply", "感谢支持", "status", "PENDING")));
        when(db.queryForList(contains("SELECT id, author_id, root_id, body_revision FROM pf_video_comment"),
                eq("c-c07"), eq("vid-c07"), eq(1L)))
                .thenReturn(List.of(Map.of("id", "c-c07", "author_id", 31L, "root_id", "c-c07", "body_revision", 1L)));
        when(db.queryForList(contains("SELECT MIN(undo_expires_at)"), anyString(), eq(10L)))
                .thenReturn(List.of(Map.of(
                        "undo_expires_at", java.sql.Timestamp.from(Instant.parse("2026-12-25T10:00:10Z")))));

        Map<String, Object> executed = service.executeBatch(10L, "vid-c07", "APPROVE", List.of("item-c07"), null, null,
                Map.of("item-c07", "1:1:1"));
        String batchKey = String.valueOf(executed.get("batch_key"));
        when(db.queryForList(contains("SELECT video_id FROM pf_comment_watch_item"), eq(10L), eq(batchKey)))
                .thenReturn(List.of(Map.of("video_id", "vid-c07")));
        // DB-computed undo_expires_at returned in ISO-8601 UTC, NOT the skewed 2020 JVM clock!
        assertEquals("2026-12-25T10:00:10Z", executed.get("undo_expires_at"));
        verify(db).update(
                argThat((String sql) -> sql != null
                        && sql.contains("UPDATE pf_comment_watch_item")
                        && sql.contains("undo_expires_at = DATE_ADD(NOW(3), INTERVAL 10 SECOND)")),
                eq("感谢支持"), eq(batchKey), anyString(), eq("item-c07"), eq(10L));

        // Expired batch according to DB NOW(3) must fail with 409 CONFLICT even though skewed JVM clock is 2020!
        when(db.queryForList(
                argThat((String sql) -> sql != null
                        && sql.contains("WHERE batch_key = ? AND author_id = ? FOR UPDATE")
                        && sql.contains("undo_expires_at >= NOW(3)")),
                eq(batchKey), eq(10L)))
                .thenReturn(List.of(Map.of(
                        "id", "item-c07", "video_id", "vid-c07", "source_version", 1L, "status", "APPROVED",
                        "undo_expires_at", java.sql.Timestamp.from(Instant.parse("2026-12-25T10:00:10Z")),
                        "undo_within_window", 0,
                        "published_comment_id", "pub-1")));
        ApiError expired = assertThrows(ApiError.class, () -> service.undoBatch(10L, batchKey));
        assertEquals(HttpStatus.CONFLICT, expired.getStatusCode());
        verify(db, never()).update(contains("UPDATE pf_video_comment SET status = 'DELETED'"), anyString(), eq(10L));

        // Within DB NOW(3) window: UPDATE enforces AND undo_expires_at >= NOW(3) and succeeds.
        when(db.queryForList(
                argThat((String sql) -> sql != null
                        && sql.contains("WHERE batch_key = ? AND author_id = ? FOR UPDATE")
                        && sql.contains("undo_expires_at >= NOW(3)")),
                eq(batchKey), eq(10L)))
                .thenReturn(List.of(Map.of(
                        "id", "item-c07", "video_id", "vid-c07", "source_version", 1L, "status", "APPROVED",
                        "undo_expires_at", java.sql.Timestamp.from(Instant.parse("2026-12-25T10:00:10Z")),
                        "undo_within_window", 1,
                        "published_comment_id", "pub-1")));
        when(db.update(
                argThat((String sql) -> sql != null
                        && sql.contains("SET status = 'PENDING'")
                        && sql.contains("AND undo_expires_at >= NOW(3)")),
                eq("item-c07"), eq(10L), eq(batchKey)))
                .thenReturn(1);
        when(db.update(contains("UPDATE pf_video_comment SET status = 'DELETED'"), eq("pub-1"), eq(10L)))
                .thenReturn(1);

        Map<String, Object> undone = service.undoBatch(10L, batchKey);
        assertEquals(1, undone.get("restored_count"));
        assertEquals(1, undone.get("retracted_comment_count"));
    }

    @Test
    void c07ProbeTestMissingBinaryEmitsActionableDiagnosticInsteadOfRawExecError() {
        AssertionError error = assertThrows(AssertionError.class,
                () -> ProbeTest.requireTool("ffmpeg", ""));
        assertTrue(error.getMessage().contains("ffmpeg"), error.getMessage());
        assertTrue(error.getMessage().contains("brew install ffmpeg"), error.getMessage());
        assertTrue(error.getMessage().contains("-Dtest='!ProbeTest'"), error.getMessage());
    }

    @Test
    void c05AgentServiceHandlesUnobservedNullCapReducedAndProjectedToolResultsCleanly() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        dev.pitayaflow.backend.trace.TraceStudioService studioMock =
                mock(dev.pitayaflow.backend.trace.TraceStudioService.class);
        AgentService agentService = new AgentService(
                db, null, null, null, MAPPER, null,
                "", "node", "http://127.0.0.1:18080", "../../packages/contracts", "success", 0,
                null, null, studioMock);

        JsonNode spec = MAPPER.readTree("{\"attempt_id\":\"att-null-cap\",\"task_id\":\"job-1\",\"owner_id\":\"7\",\"mode\":\"review\"}");
        JsonNode bridgeResult = MAPPER.readTree("""
                {
                  "attempt_id": "att-null-cap",
                  "runtime_metrics": {
                    "model_slot": "interview-review",
                    "slot_tier": "primary",
                    "reasoning_effort": "high",
                    "ttft_ms": null,
                    "total_ms": 920,
                    "input_tokens": 0,
                    "output_tokens": 0,
                    "cached_tokens": 0,
                    "prefix_hit_ratio": null,
                    "usage_status": "UNREPORTED",
                    "fitted_output_cap": null,
                    "cap_reduced": null,
                    "tool_circuit_trips": null,
                    "projected_tool_results": null,
                    "context_breakdown": {"task": 40, "tool_results": 0, "tools": 0, "assistant": 0}
                  }
                }
                """);
        agentService.recordRuntimeMetrics(spec, bridgeResult);
        var captor = org.mockito.ArgumentCaptor.forClass(
                dev.pitayaflow.backend.trace.TraceStudioService.AttemptMetricsInput.class);
        verify(studioMock).recordMetrics(captor.capture());
        assertEquals("interview-review", captor.getValue().modelSlot());
        assertEquals("high", captor.getValue().reasoningEffort());
        assertNull(captor.getValue().fittedOutputCap());
        assertNull(captor.getValue().capReduced());
        assertNull(captor.getValue().inputTokens());
        assertNull(captor.getValue().outputTokens());
        assertNull(captor.getValue().prefixHitRatio());
    }

    private static String sha256(String text) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    @SuppressWarnings("unchecked")
    private static TransactionTemplate passThroughTransaction() {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any(TransactionCallback.class))).thenAnswer(inv -> {
            TransactionCallback<Object> cb = inv.getArgument(0);
            return cb.doInTransaction(null);
        });
        doAnswer(inv -> {
            Consumer<TransactionStatus> action = inv.getArgument(0);
            action.accept(null);
            return null;
        }).when(tx).executeWithoutResult(any(Consumer.class));
        return tx;
    }
}
