package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Verifies Deliverable 1: MediaService and PublicVideoService are fully wired into
 * ArtifactCleanupService for pre-write registration, post-commit acknowledgement, and
 * in-transaction cleanup enqueueing without breaking legacy intent/retired tables.
 */
class ArtifactCleanupWiringTest {
    @TempDir
    Path tempDir;

    @Test
    void mediaServiceUploadRegistersPendingWriteBeforePutCommitsAfterTxAndEnqueuesOnDelete() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        ObjectStore objects = mock(ObjectStore.class);
        Probe probe = mock(Probe.class);
        TransactionTemplate tx = passThroughTransaction();
        ArtifactCleanupService cleanup = mock(ArtifactCleanupService.class);

        when(probe.inspect(any(), any(Duration.class))).thenReturn(Map.of("kind", "WAV", "duration_seconds", 12.0));
        when(cleanup.registerPendingWrite(eq(7L), eq("MEDIA"), anyString(), eq("MINIO"), startsWith("media/"), anyInt()))
                .thenReturn("write-media-1");
        when(db.update(contains("DELETE FROM pf_object_intent"), anyString(), anyString())).thenReturn(1);

        // Capture the claim token inserted into pf_object_intent so the TX check succeeds.
        String[] recordedToken = new String[1];
        when(db.update(startsWith("INSERT INTO pf_object_intent"), anyString(), anyString())).thenAnswer(inv -> {
            recordedToken[0] = inv.getArgument(2);
            return 1;
        });
        when(db.queryForList(contains("FROM pf_object_intent WHERE object_key=? FOR UPDATE"), anyString()))
                .thenAnswer(inv -> List.of(Map.of("state", "UPLOADING", "claim_token", recordedToken[0], "live", 1)));

        MediaService mediaService = new MediaService(
                db, objects, probe, tx, new ProbeTempFiles(tempDir.toString()), cleanup);
        try {
            MockMultipartFile wav = new MockMultipartFile("file", "interview.wav", "audio/wav", new byte[]{1, 2, 3, 4});
            Map<String, Object> uploaded = mediaService.upload(7L, wav);
            String mediaId = String.valueOf(uploaded.get("media_id"));
            String expectedKey = "media/" + mediaId;

            InOrder order = inOrder(cleanup, objects, tx);
            order.verify(cleanup).registerPendingWrite(eq(7L), eq("MEDIA"), eq(mediaId), eq("MINIO"), eq(expectedKey), eq(300));
            order.verify(objects).put(eq(expectedKey), any(Path.class));
            order.verify(tx).executeWithoutResult(any());
            order.verify(cleanup).commitWrite("write-media-1");

            // Delete enqueues cleanup inside the same DB transaction.
            when(db.queryForList(contains("SELECT object_key FROM pf_media WHERE id=? AND owner_id=?"), eq(mediaId), eq(7L)))
                    .thenReturn(List.of(Map.of("object_key", expectedKey)));
            mediaService.delete(mediaId, 7L);
            verify(cleanup).enqueueCleanup("MEDIA", mediaId, "MINIO", expectedKey);
        } finally {
            mediaService.stopHeartbeats();
        }
    }

    @Test
    void mediaServiceDoesNotCommitArtifactWriteWhenDatabaseTransactionFails() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        ObjectStore objects = mock(ObjectStore.class);
        Probe probe = mock(Probe.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        ArtifactCleanupService cleanup = mock(ArtifactCleanupService.class);

        when(probe.inspect(any(), any(Duration.class))).thenReturn(Map.of("kind", "WAV", "duration_seconds", 2.0));
        when(cleanup.registerPendingWrite(eq(9L), eq("MEDIA"), anyString(), eq("MINIO"), startsWith("media/"), anyInt()))
                .thenReturn("write-failed-1");
        doThrow(new IllegalStateException("db commit failed")).when(tx).executeWithoutResult(any());

        MediaService mediaService = new MediaService(
                db, objects, probe, tx, new ProbeTempFiles(tempDir.toString()), cleanup);
        try {
            MockMultipartFile wav = new MockMultipartFile("file", "fail.wav", "audio/wav", new byte[]{5, 6, 7});
            assertThrows(IllegalStateException.class, () -> mediaService.upload(9L, wav));
            verify(cleanup).registerPendingWrite(eq(9L), eq("MEDIA"), anyString(), eq("MINIO"), startsWith("media/"), eq(300));
            verify(cleanup, never()).commitWrite(anyString());
        } finally {
            mediaService.stopHeartbeats();
        }
    }

    @Test
    void publicVideoServiceWiresUploadReplaceAndWithdrawIntoArtifactCleanup() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        ObjectStore objects = mock(ObjectStore.class);
        Probe probe = mock(Probe.class);
        TransactionTemplate tx = passThroughTransaction();
        ArtifactCleanupService cleanup = mock(ArtifactCleanupService.class);

        when(probe.inspect(any(), any(Duration.class)))
                .thenReturn(Map.of("kind", "MP4", "duration_seconds", 30.0, "width", 1280, "height", 720));
        when(cleanup.registerPendingWrite(eq(10L), eq("PUBLIC_VIDEO"), anyString(), eq("MINIO"), startsWith("public-video/"), anyInt()))
                .thenReturn("write-vid-1", "write-vid-2");

        String[] latestToken = new String[1];
        String[] latestKey = new String[1];
        when(db.update(startsWith("INSERT INTO pf_object_intent"), anyString(), anyString())).thenAnswer(inv -> {
            latestKey[0] = inv.getArgument(1);
            latestToken[0] = inv.getArgument(2);
            return 1;
        });
        when(db.queryForList(contains("FROM pf_object_intent WHERE object_key=? FOR UPDATE"), anyString()))
                .thenAnswer(inv -> List.of(Map.of("state", "UPLOADING", "claim_token", latestToken[0], "live", 1)));
        when(db.update(startsWith("DELETE FROM pf_object_intent"), anyString(), anyString())).thenReturn(1);
        when(db.queryForList(contains("FROM pf_video_stats WHERE video_id=?"), anyString()))
                .thenReturn(List.of(Map.of("play_total", 0L, "danmu_count", 0L, "danmu_revision", 0L)));
        when(db.queryForList(contains("FROM pf_video_retired_object"), eq(String.class)))
                .thenReturn(List.of());

        PublicVideoService videos = new PublicVideoService(
                db, objects, probe, new ProbeTempFiles(tempDir.toString()), tx, CoverFrames.disabled(), cleanup);
        try {
            // Mock owned() lookup used after upload/replace.
            when(db.query(contains("FROM pf_public_video WHERE id=? AND owner_id=?"),
                    any(org.springframework.jdbc.core.RowMapper.class), anyString(), eq(10L)))
                    .thenAnswer(inv -> List.of(new PublicVideoService.Video(
                            inv.getArgument(2), 10L, latestKey[0], "并发课程", "a".repeat(64),
                            4L, 30_000L, 1L, "PUBLISHED", "public-video/vid/cover/1", 1L)));

            MockMultipartFile mp4 = new MockMultipartFile("file", "lecture.mp4", "video/mp4", new byte[]{1, 2, 3, 4});
            Map<String, Object> uploaded = videos.upload(10L, "并发课程", true, mp4);
            String videoId = String.valueOf(uploaded.get("video_id"));

            InOrder uploadOrder = inOrder(cleanup, objects);
            uploadOrder.verify(cleanup).registerPendingWrite(
                    eq(10L), eq("PUBLIC_VIDEO"), eq(videoId), eq("MINIO"), eq("public-video/" + videoId + "/1"), eq(300));
            uploadOrder.verify(objects).put(eq("public-video/" + videoId + "/1"), any(Path.class));
            uploadOrder.verify(cleanup).commitWrite("write-vid-1");

            // Replace: registers new pending write, enqueues old object + old cover in TX, commits new write.
            String oldObjectKey = "public-video/" + videoId + "/1";
            String oldCoverKey = "public-video/" + videoId + "/cover/1";
            when(db.queryForList(contains("SELECT owner_id,source_version,status,object_key,cover_key FROM pf_public_video WHERE id=? FOR UPDATE"), eq(videoId)))
                    .thenReturn(List.of(Map.of(
                            "owner_id", 10L,
                            "source_version", 1L,
                            "status", "PUBLISHED",
                            "object_key", oldObjectKey,
                            "cover_key", oldCoverKey)));

            videos.replace(videoId, 10L, 1L, "并发课程 v2", true, mp4);

            // C01 single ownership: when ArtifactCleanupService is wired, replace() enqueues solely into
            // ArtifactCleanupService (no dual-write to pf_video_retired_object) and C03 deletes old embeddings.
            verify(db, never()).update(contains("INSERT INTO pf_video_retired_object"), anyString());
            verify(db).update("DELETE FROM pf_video_embedding WHERE video_id=? AND source_version=?", videoId, 1L);
            verify(cleanup).enqueueCleanup("PUBLIC_VIDEO", videoId, "MINIO", oldObjectKey);
            verify(cleanup).enqueueCleanup("PUBLIC_VIDEO", videoId, "MINIO", oldCoverKey);
            verify(cleanup).commitWrite("write-vid-2");

            // Withdraw: enqueues current video object + cover into ArtifactCleanupService in the same TX.
            String v2Key = "public-video/" + videoId + "/2";
            String v2Cover = "public-video/" + videoId + "/cover/2";
            when(db.queryForList(contains("SELECT owner_id,source_version,status,object_key,cover_key FROM pf_public_video WHERE id=? FOR UPDATE"), eq(videoId)))
                    .thenReturn(List.of(Map.of(
                            "owner_id", 10L,
                            "source_version", 2L,
                            "status", "PUBLISHED",
                            "object_key", v2Key,
                            "cover_key", v2Cover)));

            videos.withdraw(videoId, 10L, 2L);
            verify(cleanup).enqueueCleanup("PUBLIC_VIDEO", videoId, "MINIO", v2Key);
            verify(cleanup).enqueueCleanup("PUBLIC_VIDEO", videoId, "MINIO", v2Cover);
        } finally {
            videos.stopHeartbeats();
        }
    }

    @Test
    void artifactCleanupAsyncWorkerDeletesEnqueuedMediaAndPublicVideoObjects() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        ObjectStore store = mock(ObjectStore.class);
        ArtifactCleanupService cleanup = new ArtifactCleanupService(db, tx, store);

        when(db.queryForList(contains("FROM pf_media_cleanup"), eq(20)))
                .thenReturn(List.of(
                        Map.of("id", 1L, "subject_kind", "MEDIA", "subject_id", "m-1",
                                "storage_kind", "MINIO", "object_key", "media/m-1", "attempts", 0),
                        Map.of("id", 2L, "subject_kind", "PUBLIC_VIDEO", "subject_id", "v-1",
                                "storage_kind", "MINIO", "object_key", "public-video/v-1/1", "attempts", 0)));
        when(db.update(
                argThat((String sql) -> sql != null
                        && sql.contains("SET claim_token = ?")
                        && sql.contains("claim_until = DATE_ADD(NOW(3), INTERVAL ? SECOND)")),
                anyString(), eq(60), eq(60), anyLong(), eq(0)))
                .thenReturn(1);

        assertEquals(2, cleanup.processDueCleanups());
        verify(store).delete("media/m-1");
        verify(store).delete("public-video/v-1/1");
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
