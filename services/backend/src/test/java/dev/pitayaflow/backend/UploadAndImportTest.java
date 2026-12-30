package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import dev.pitayaflow.backend.upload.ChunkUploadController;
import dev.pitayaflow.backend.upload.ChunkUploadService;
import dev.pitayaflow.backend.upload.ImportFetcher;
import dev.pitayaflow.backend.upload.LinkImportController;
import dev.pitayaflow.backend.upload.LinkImportService;
import dev.pitayaflow.backend.upload.LinkImportWorker;
import java.nio.charset.StandardCharsets;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class UploadAndImportTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TEST_MANIFEST = "0".repeat(64);

    private static String manifest(String... chunks) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String chunk : chunks) {
            digest.update(HexFormat.of().parseHex(sha256(chunk.getBytes(StandardCharsets.UTF_8))));
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    @TempDir
    Path tempDir;

    private static MediaService mediaValidator() throws Exception {
        var media = mock(MediaService.class);
        when(media.inspectUpload(any(Path.class), org.mockito.ArgumentMatchers.eq(MediaService.MAX_CHUNKED_UPLOAD_BYTES))).thenReturn(new MediaService.UploadMetadata("WAV", 1340));
        return media;
    }

    @Test
    void chunkUploadFullLifecycleInitResumeOutOfOrderChunksAndComplete() throws Exception {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        ChunkUploadService service = new ChunkUploadService(
                inMemoryUploadDb(store), passThroughTransaction(), MAPPER, tempDir);

        byte[] fullBytes = "helloWorld".getBytes(StandardCharsets.UTF_8);
        Map<String, Object> init = service.initSession(7L, "folder/interview.wav", "audio/wav", fullBytes.length, 4, manifest("hell", "oWor", "ld"));
        String uploadId = String.valueOf(init.get("upload_id"));
        assertEquals("interview.wav", init.get("filename"));
        assertEquals(3, init.get("total_chunks"));
        assertEquals(1L, init.get("fence_token"));
        assertEquals("OPEN", init.get("status"));
        assertEquals(List.of(), init.get("received_chunks"));

        // Owner isolation on resume query
        ApiError otherOwner = assertThrows(ApiError.class, () -> service.getSession(99L, uploadId));
        assertEquals(HttpStatus.NOT_FOUND, otherOwner.getStatusCode());

        // Upload chunks out of order: 2, 0, 1
        Map<String, Object> afterChunk2 = service.uploadChunk(7L, uploadId, 2, "ld".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(2), afterChunk2.get("received_chunks"));
        assertEquals(2L, afterChunk2.get("fence_token"));

        Map<String, Object> afterChunk0 = service.uploadChunk(7L, uploadId, 0, "hell".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(0, 2), afterChunk0.get("received_chunks"));
        assertEquals(3L, afterChunk0.get("fence_token"));

        Map<String, Object> resume = service.getSession(7L, uploadId);
        assertEquals(List.of(0, 2), resume.get("received_chunks"));
        assertEquals(2, resume.get("received_count"));
        assertEquals(3L, resume.get("fence_token"));

        Map<String, Object> afterChunk1 = service.uploadChunk(7L, uploadId, 1, "oWor".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(0, 1, 2), afterChunk1.get("received_chunks"));
        assertEquals(4L, afterChunk1.get("fence_token"));

        Map<String, Object> completed = service.completeSession(7L, uploadId, 4L);
        assertEquals("COMPLETED", completed.get("status"));
        assertEquals(5L, completed.get("fence_token"));
        assertEquals((long) fullBytes.length, completed.get("merged_size"));
        assertEquals(sha256(fullBytes), completed.get("content_sha256"));

        Path mergedFile = service.mergedFilePath(uploadId);
        assertTrue(Files.isRegularFile(mergedFile));
        assertArrayEquals(fullBytes, Files.readAllBytes(mergedFile));
        assertFalse(Files.exists(service.sessionDirectory(uploadId).resolve("chunk-0.part")));

        assertEquals(completed, service.completeSession(7L, uploadId, 4L));
        ApiError repeatComplete = assertThrows(ApiError.class, () -> service.completeSession(7L, uploadId, 5L));
        assertEquals(HttpStatus.CONFLICT, repeatComplete.getStatusCode());
    }

    @Test
    void digestAndFencePreventMixedOrOverwrittenChunks() throws Exception {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        ObjectStore objects = mock(ObjectStore.class);
        ChunkUploadService service = new ChunkUploadService(inMemoryUploadDb(store),
                passThroughTransaction(), MAPPER, objects, mediaValidator(), tempDir);
        assertThrows(ApiError.class, () -> service.initSession(1, "v.wav", "audio/wav", 8, 4, null));
        String id = (String) service.initSession(1, "v.wav", "audio/wav", 8, 4, manifest("abcd", "efgh")).get("upload_id");
        byte[] first = "abcd".getBytes(StandardCharsets.UTF_8);
        byte[] other = "1234".getBytes(StandardCharsets.UTF_8);
        Map<String, Object> ack = service.uploadChunk(1, id, 0, first);
        assertEquals(ack, service.uploadChunk(1, id, 0, first));
        assertThrows(ApiError.class, () -> service.uploadChunk(1, id, 0, other));
        Path part = service.sessionDirectory(id).resolve("chunk-0.part");
        store.get(id).put("status", "MERGING");
        assertThrows(ApiError.class, () -> service.abortSession(1, id));
        assertThrows(ApiError.class, () -> service.uploadChunk(1, id, 0, other));
        assertArrayEquals(first, Files.readAllBytes(part));

        store.get(id).put("status", "OPEN");
        service.uploadChunk(1, id, 1, other);
        ApiError error = assertThrows(ApiError.class, () -> service.completeSession(1, id, 3L));
        assertEquals("UPLOAD_DIGEST_MISMATCH", error.getReason());
        assertEquals("FAILED", store.get(id).get("status"));
        org.mockito.Mockito.verifyNoInteractions(objects);
    }

    @Test
    void latePartAndAbortCannotChangeAnInFlightMergeAndLostReceiptCanBeReplayed() throws Exception {
        var store = new LinkedHashMap<String, Map<String, Object>>();
        var media = new ArrayList<Map<String, Object>>();
        ObjectStore objects = mock(ObjectStore.class);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(inv -> {
            started.countDown();
            assertTrue(resume.await(10, TimeUnit.SECONDS));
            assertEquals("abcdefgh", Files.readString((Path) inv.getArgument(1)));
            return null;
        }).when(objects).put(anyString(), any(Path.class));
        ChunkUploadService service = new ChunkUploadService(inMemoryUploadDb(store, media),
                passThroughTransaction(), MAPPER, objects, mediaValidator(), tempDir);
        String id = (String) service.initSession(7L, "sample.wav", "audio/wav", 8, 4,
                manifest("abcd", "efgh")).get("upload_id");
        service.uploadChunk(7L, id, 0, "abcd".getBytes(StandardCharsets.UTF_8));
        service.uploadChunk(7L, id, 1, "efgh".getBytes(StandardCharsets.UTF_8));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var completion = executor.submit(() -> service.completeSession(7L, id, 3L));
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS));
                assertThrows(ApiError.class, () -> service.abortSession(7L, id));
                assertThrows(ApiError.class, () -> service.completeSession(7L, id, 3L));
                assertThrows(ApiError.class, () -> service.uploadChunk(7L, id, 1, "else".getBytes(StandardCharsets.UTF_8)));
                assertEquals("efgh", Files.readString(service.sessionDirectory(id).resolve("chunk-1.part")));
            } finally {
                resume.countDown();
            }
            assertEquals(completion.get(10, TimeUnit.SECONDS), service.completeSession(7L, id, 3L));
            assertEquals(1, media.size());
            verify(objects, times(1)).put(anyString(), any(Path.class));
        }
    }

    @Test
    void expiredSessionIsReadableAndCancellableButCannotWriteOrPublish() throws Exception {
        var store = new LinkedHashMap<String, Map<String, Object>>();
        var service = new ChunkUploadService(inMemoryUploadDb(store), passThroughTransaction(), MAPPER, tempDir);
        String id = (String) service.initSession(1, "v.wav", "audio/wav", 4, 4, manifest("abcd")).get("upload_id");
        byte[] payload = "abcd".getBytes(StandardCharsets.UTF_8);
        service.uploadChunk(1, id, 0, payload);
        store.get(id).put("is_expired", 1);
        assertEquals("EXPIRED", service.getSession(1, id).get("status"));
        assertEquals("UPLOAD_EXPIRED", assertThrows(ApiError.class, () -> service.uploadChunk(1, id, 0, payload)).getReason());
        assertEquals("UPLOAD_EXPIRED", assertThrows(ApiError.class, () -> service.completeSession(1, id, 2L)).getReason());
        assertEquals("ABORTED", service.abortSession(1, id).get("status"));
        assertFalse(Files.exists(service.sessionDirectory(id)));
    }

    @Test
    void privateUploadsUseTheSameSizeProbeAndDurationRulesRegardlessOfDeclaredMimeType() throws Exception {
        var store = new LinkedHashMap<String, Map<String, Object>>();
        var mediaRows = new ArrayList<Map<String, Object>>();
        JdbcTemplate db = inMemoryUploadDb(store, mediaRows);
        ObjectStore objects = mock(ObjectStore.class);
        Probe probe = mock(Probe.class);
        when(probe.inspect(any(Path.class), any(java.time.Duration.class)))
                .thenThrow(ApiError.bad("unsupported media"))
                .thenReturn(Map.of("kind", "MP4", "duration_seconds", 15.75));
        TransactionTemplate tx = passThroughTransaction();
        MediaService media = new MediaService(db, objects, probe, tx, new ProbeTempFiles(tempDir.toString()));
        var service = new ChunkUploadService(db, tx, MAPPER, objects, media, tempDir);
        assertThrows(ApiError.class, () -> service.initSession(1, "too-big.wav", "audio/wav",
                MediaService.MAX_CHUNKED_UPLOAD_BYTES + 1, null, TEST_MANIFEST));
        assertEquals(160L * 1024 * 1024, service.maxTotalSize());
        assertEquals(32L * 1024 * 1024, MediaService.MAX_UPLOAD_BYTES);
        assertThrows(ApiError.class, () -> service.initSession(1, "oversize-part.wav", "audio/wav",
                service.maxTotalSize(), (int) MediaService.MAX_UPLOAD_BYTES + 1, TEST_MANIFEST));
        var larger = service.initSession(1, "large.wav", "audio/wav", MediaService.MAX_UPLOAD_BYTES + 1, null, TEST_MANIFEST);
        assertEquals("OPEN", larger.get("status"));
        service.abortSession(1, String.valueOf(larger.get("upload_id")));
        String first = (String) service.initSession(1, "v.wav", "audio/wav", 4, 4, manifest("abcd")).get("upload_id");
        service.uploadChunk(1, first, 0, "abcd".getBytes(StandardCharsets.UTF_8));
        assertEquals("unsupported media", assertThrows(ApiError.class, () -> service.completeSession(1, first, 2L)).getReason());
        assertTrue(mediaRows.isEmpty());
        org.mockito.Mockito.verifyNoInteractions(objects);
        String second = (String) service.initSession(1, "v.wav", "audio/wav", 4, 4, manifest("efgh")).get("upload_id");
        service.uploadChunk(1, second, 0, "efgh".getBytes(StandardCharsets.UTF_8));
        service.completeSession(1, second, 2L);
        assertEquals("MP4", mediaRows.getFirst().get("kind"));
        assertEquals(15750L, mediaRows.getFirst().get("duration_ms"));
        media.stopHeartbeats();
    }

    @Test
    void chunkUploadDefaultChunkSizeAndInputValidation() {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        ChunkUploadService service = new ChunkUploadService(
                inMemoryUploadDb(store), passThroughTransaction(), MAPPER, tempDir);

        long twelveMiB = 12L * 1024 * 1024;
        Map<String, Object> defaultSession = service.initSession(1L, "lecture.mp4", "video/mp4", twelveMiB, null, TEST_MANIFEST);
        assertEquals(ChunkUploadService.DEFAULT_CHUNK_SIZE, defaultSession.get("chunk_size"));
        assertEquals(3, defaultSession.get("total_chunks"));

        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.initSession(1L, "   ", "video/mp4", 100, 50, TEST_MANIFEST)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.initSession(1L, "a.mp4", "not-a-mime", 100, 50, TEST_MANIFEST)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.initSession(1L, "a.mp4", "video/mp4", 0, 50, TEST_MANIFEST)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.initSession(1L, "a.mp4", "video/mp4",
                        ChunkUploadService.MAX_TOTAL_SIZE + 1, null, TEST_MANIFEST)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.initSession(1L, "a.mp4", "video/mp4", 100, 0, TEST_MANIFEST)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.initSession(1L, "a.mp4", "video/mp4",
                        ChunkUploadService.MAX_TOTAL_SIZE, 1, TEST_MANIFEST)).getStatusCode());

        String uploadId = String.valueOf(defaultSession.get("upload_id"));
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.uploadChunk(1L, uploadId, -1, new byte[]{1})).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.uploadChunk(1L, uploadId, 3, new byte[]{1})).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiError.class, () -> service.uploadChunk(1L, uploadId, 0, new byte[0])).getStatusCode());
    }

    @Test
    void chunkUploadRejectsFenceTokenConflictAndMissingChunks() {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        ChunkUploadService service = new ChunkUploadService(
                inMemoryUploadDb(store), passThroughTransaction(), MAPPER, tempDir);

        Map<String, Object> init = service.initSession(3L, "clip.mp4", "video/mp4", 10, 4, TEST_MANIFEST);
        String uploadId = String.valueOf(init.get("upload_id"));
        service.uploadChunk(3L, uploadId, 0, "abcd".getBytes(StandardCharsets.UTF_8));
        service.uploadChunk(3L, uploadId, 2, "ij".getBytes(StandardCharsets.UTF_8));

        // Current fence_token is 3; stale token 1 must fail with 409 CONFLICT.
        ApiError staleFence = assertThrows(ApiError.class, () -> service.completeSession(3L, uploadId, 1L));
        assertEquals(HttpStatus.CONFLICT, staleFence.getStatusCode());

        // Matching fence_token 3, but chunk 1 is still missing -> 409 CONFLICT.
        ApiError missingChunk = assertThrows(ApiError.class, () -> service.completeSession(3L, uploadId, 3L));
        assertEquals(HttpStatus.CONFLICT, missingChunk.getStatusCode());

        // Oversized chunk (> chunk_size 4) -> 400 BAD_REQUEST.
        ApiError oversizedChunk = assertThrows(ApiError.class,
                () -> service.uploadChunk(3L, uploadId, 1, "12345".getBytes(StandardCharsets.UTF_8)));
        assertEquals(HttpStatus.BAD_REQUEST, oversizedChunk.getStatusCode());
    }

    @Test
    void chunkUploadAbortMarksAbortedAndCleansStagingFiles() {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        ChunkUploadService service = new ChunkUploadService(
                inMemoryUploadDb(store), passThroughTransaction(), MAPPER, tempDir);

        Map<String, Object> init = service.initSession(4L, "demo.wav", "audio/wav", 8, 4, TEST_MANIFEST);
        String uploadId = String.valueOf(init.get("upload_id"));
        service.uploadChunk(4L, uploadId, 0, "1234".getBytes(StandardCharsets.UTF_8));
        assertTrue(Files.exists(service.sessionDirectory(uploadId).resolve("chunk-0.part")));

        Map<String, Object> aborted = service.abortSession(4L, uploadId);
        assertEquals("ABORTED", aborted.get("status"));
        assertFalse(Files.exists(service.sessionDirectory(uploadId)));

        ApiError uploadAfterAbort = assertThrows(ApiError.class,
                () -> service.uploadChunk(4L, uploadId, 1, "5678".getBytes(StandardCharsets.UTF_8)));
        assertEquals(HttpStatus.CONFLICT, uploadAfterAbort.getStatusCode());
    }

    @Test
    void chunkUploadControllerEndpointsWorkWithOwnerAttribute() throws Exception {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        ChunkUploadService service = new ChunkUploadService(
                inMemoryUploadDb(store), passThroughTransaction(), MAPPER, tempDir);
        var mvc = MockMvcBuilders.standaloneSetup(new ChunkUploadController(service)).build();

        String initJson = mvc.perform(post("/api/v1/uploads/sessions")
                        .requestAttr("pf_user_id", 11L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filename\":\"test.wav\",\"content_type\":\"audio/wav\",\"total_size\":6,\"chunk_size\":6,\"manifest_sha256\":\"" + manifest("abcdef") + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.fence_token").value(1))
                .andReturn().getResponse().getContentAsString();
        String uploadId = MAPPER.readTree(initJson).path("upload_id").asText();

        mvc.perform(put("/api/v1/uploads/sessions/" + uploadId + "/chunks/0")
                        .requestAttr("pf_user_id", 11L)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content("abcdef".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fence_token").value(2));

        mvc.perform(get("/api/v1/uploads/sessions/" + uploadId).requestAttr("pf_user_id", 11L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received_count").value(1));

        mvc.perform(post("/api/v1/uploads/sessions/" + uploadId + "/complete")
                        .requestAttr("pf_user_id", 11L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fence_token\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        String abortInitJson = mvc.perform(post("/api/v1/uploads/sessions")
                        .requestAttr("pf_user_id", 11L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filename\":\"b.wav\",\"content_type\":\"audio/wav\",\"total_size\":4,\"chunk_size\":4,\"manifest_sha256\":\"" + TEST_MANIFEST + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String abortId = MAPPER.readTree(abortInitJson).path("upload_id").asText();

        mvc.perform(delete("/api/v1/uploads/sessions/" + abortId).requestAttr("pf_user_id", 11L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ABORTED"));
    }

    @Test
    void chunkBodyIsBoundedBeforeReadingEvenWithUnknownLength() throws Exception {
        var service = new ChunkUploadService(inMemoryUploadDb(new LinkedHashMap<>()),
                passThroughTransaction(), MAPPER, tempDir);
        var controller = new ChunkUploadController(service);
        String id = (String) service.initSession(1, "v.wav", "audio/wav", 6, 4, manifest("abcd", "ef")).get("upload_id");
        var req = mock(jakarta.servlet.http.HttpServletRequest.class);
        when(req.getAttribute("pf_user_id")).thenReturn(1L);
        when(req.getContentLengthLong()).thenReturn(100L);
        assertThrows(ApiError.class, () -> controller.uploadChunk(id, 1, req));
        verify(req, org.mockito.Mockito.never()).getInputStream();
        var bytes = new java.io.ByteArrayInputStream(new byte[100]);
        when(req.getInputStream()).thenReturn(new org.springframework.mock.web.DelegatingServletInputStream(bytes));
        when(req.getContentLengthLong()).thenReturn(-1L);
        assertThrows(ApiError.class, () -> controller.uploadChunk(id, 1, req));
        assertEquals(97, bytes.available(), "last part size 2 plus one sentinel byte");
        assertEquals(0, service.getSession(1, id).get("received_count"));
    }

    @Test
    void streamingChunkValidationUsesTempFileAndCleansItOnOversize() throws Exception {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        ChunkUploadService service = new ChunkUploadService(
                inMemoryUploadDb(store), passThroughTransaction(), MAPPER, tempDir);
        String id = (String) service.initSession(2, "stream.wav", "audio/wav", 6, 6,
                manifest("abcdef")).get("upload_id");

        Map<String, Object> result = service.uploadChunk(2, id, 0,
                new ByteArrayInputStream("abcdef".getBytes(StandardCharsets.UTF_8)), 6);
        assertEquals(sha256("abcdef".getBytes(StandardCharsets.UTF_8)), result.get("chunk_sha256"));
        try (var paths = Files.list(service.sessionDirectory(id))) {
            assertFalse(paths.anyMatch(path -> path.getFileName().toString().startsWith("incoming-")));
        }

        String oversizedId = (String) service.initSession(2, "oversized.wav", "audio/wav", 6, 6,
                manifest("abcdef")).get("upload_id");
        ApiError error = assertThrows(ApiError.class, () -> service.uploadChunk(2, oversizedId, 0,
                new ByteArrayInputStream("abcdefx".getBytes(StandardCharsets.UTF_8)), 6));
        assertEquals("UPLOAD_CHUNK_INVALID", error.getReason());
        assertTrue(Files.isDirectory(service.sessionDirectory(oversizedId)));
        try (var paths = Files.list(service.sessionDirectory(oversizedId))) {
            assertFalse(paths.anyMatch(path -> path.getFileName().toString().startsWith("incoming-")));
        }
    }

    @Test
    void chunkUploadConcurrencyLimitsReturn429AndRecoverAfterRelease() throws Exception {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        JdbcTemplate db = inMemoryUploadDb(store);
        ChunkUploadService service = new ChunkUploadService(db, passThroughTransaction(), MAPPER,
                null, null, null, null, tempDir, ChunkUploadService.MAX_TOTAL_SIZE, false, 1, 1);
        String firstId = (String) service.initSession(3, "first.wav", "audio/wav", 4, 4,
                manifest("abcd")).get("upload_id");
        String secondId = (String) service.initSession(3, "second.wav", "audio/wav", 4, 4,
                manifest("efgh")).get("upload_id");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ByteArrayInputStream source = new ByteArrayInputStream("abcd".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public int read(byte[] bytes, int offset, int length) {
                entered.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                return super.read(bytes, offset, length);
            }
        };
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> service.uploadChunk(3, firstId, 0, source, 4));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            ApiError busy = assertThrows(ApiError.class, () -> service.uploadChunk(3, secondId, 0,
                    new ByteArrayInputStream("efgh".getBytes(StandardCharsets.UTF_8)), 4));
            assertEquals(HttpStatus.TOO_MANY_REQUESTS, busy.getStatusCode());
            assertEquals("UPLOAD_CONCURRENCY_LIMIT", busy.getReason());
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            assertEquals("OPEN", service.getSession(3, secondId).get("status"));
            service.uploadChunk(3, secondId, 0,
                    new ByteArrayInputStream("efgh".getBytes(StandardCharsets.UTF_8)), 4);
            assertEquals(1, service.getSession(3, secondId).get("received_count"));
        }
    }

    @Test
    void legacyImportsCannotFetchAndCancelledClaimsNeverComplete() throws Exception {
        var store = new LinkedHashMap<String, Map<String, Object>>();
        JdbcTemplate db = inMemoryImportDb(store);
        var service = new LinkImportService(db, null, LinkImportService.DEFAULT_ALLOWED_HOSTS);
        String url = "https://ocw.mit.edu/courses/1";
        assertThrows(ApiError.class, () -> service.submit(9L, url, "No consent", false));
        assertTrue(store.isEmpty());
        String legacy = (String) service.submit(9L, url, "Legacy", true).get("id");
        assertNotNull(store.get(legacy).remove("private_study_confirmed_at"));
        String consented = (String) service.submit(9L, url, "Current", true).get("id");
        assertNotEquals(legacy, consented);
        ImportFetcher fetcher = mock(ImportFetcher.class);
        assertTrue(new LinkImportWorker(db, fetcher, service).processNextDue());
        assertEquals("IMPORT_CONFIRMATION_REQUIRED", store.get(legacy).get("failure_code"));
        org.mockito.Mockito.verifyNoInteractions(fetcher);
        ImportFetcher cancelDuringFetch = (owner, id, normalizedUrl, title) -> {
            service.cancel(owner, id);
            return "late-media-id";
        };
        assertFalse(new LinkImportWorker(db, cancelDuringFetch, service).processNextDue());
        assertEquals("CANCELLED", store.get(consented).get("status"));
        org.junit.jupiter.api.Assertions.assertNull(store.get(consented).get("media_id"));
    }

    @Test
    void linkImportRejectsSsrfTargetsAndNonWhitelistedHosts() {
        LinkImportService service = new LinkImportService(mock(JdbcTemplate.class), null, LinkImportService.DEFAULT_ALLOWED_HOSTS);
        List<String> rejectedUrls = List.of(
                "http://video.example.org/watch/demo123",
                "file:///etc/passwd",
                "ftp://archive.org/item.mp4",
                "https://localhost/video",
                "https://localhost./video",
                "https://app.localhost/video",
                "https://127.0.0.1/video",
                "https://10.0.0.5/video",
                "https://172.16.0.1/video",
                "https://192.168.1.10/video",
                "https://169.254.169.254/latest/meta-data/",
                "https://[::1]/video",
                "https://2130706433/video",
                "https://0x7f000001/video",
                "https://video.example.org@127.0.0.1/video",
                "https://video.example.org:8080/watch/demo123",
                "https://evil.example.com/video",
                "https://video.example.org/watch/1",
                "https://short.example.net/demo123",
                "https://www.youtube.com/watch?v=1",
                "https://youtu.be/demo",
                "https://archive.org/details/sample",
                "https://sub.ocw.mit.edu/lecture",
                "https://evilvideo.example.net/video",
                "https://video.example.org.attacker.com/video");

        for (String url : rejectedUrls) {
            ApiError error = assertThrows(ApiError.class, () -> service.validateAndNormalizeUrl(url), "must reject " + url);
            assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode(), "expected 400 for " + url);
        }
    }

    @Test
    void linkImportAcceptsDefaultWhitelistNormalizesDeduplicatesAndCancels() throws Exception {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        QueueAdmissionService admission = mock(QueueAdmissionService.class);
        LinkImportService service = new LinkImportService(
                inMemoryImportDb(store), admission, LinkImportService.DEFAULT_ALLOWED_HOSTS);

        // Verify all default whitelisted hosts pass validation
        for (String allowed : List.of(
                "https://ocw.mit.edu/courses/6-006",
                "https://ocw.aca.ntu.edu.tw/courses/1")) {
            LinkImportService.NormalizedUrl parsed = service.validateAndNormalizeUrl(allowed);
            assertEquals(64, parsed.urlSha256().length());
        }

        // Submit with tracking params, uppercase host, explicit :443, trailing slash and fragment
        Map<String, Object> first = service.submit(
                10L, "https://OCW.Mit.edu:443/courses/1/?spm_id_from=333.999&p=2#reply", "System Design", true);
        assertEquals("QUEUED", first.get("status"));
        assertEquals("PRIVATE", first.get("visibility"));
        assertEquals(false, first.get("reused"));
        assertEquals("https://ocw.mit.edu/courses/1?p=2", first.get("normalized_url"));
        String firstId = String.valueOf(first.get("id"));
        assertNotNull(firstId);

        // Clean equivalent URL for same owner reuses the existing task without re-consuming admission
        Map<String, Object> duplicate = service.submit(
                10L, "https://ocw.mit.edu/courses/1?p=2", "Ignored Title", true);
        assertEquals(firstId, duplicate.get("id"));
        assertEquals(true, duplicate.get("reused"));
        verify(admission, times(1)).checkAndAdmit(10L, "LINK_IMPORT");

        // Different owner gets an isolated private task
        Map<String, Object> otherOwner = service.submit(
                20L, "https://ocw.mit.edu/courses/1?p=2", "Other User Copy", true);
        assertNotEquals(firstId, otherOwner.get("id"));
        assertEquals(false, otherOwner.get("reused"));
        verify(admission, times(1)).checkAndAdmit(20L, "LINK_IMPORT");

        // List and get enforce owner isolation
        assertEquals(1, service.list(10L).size());
        assertEquals(firstId, service.get(10L, firstId).get("id"));
        assertEquals(HttpStatus.NOT_FOUND,
                assertThrows(ApiError.class, () -> service.get(20L, firstId)).getStatusCode());

        // Cancel transitions QUEUED -> CANCELLED; subsequent submit creates a fresh import
        Map<String, Object> cancelled = service.cancel(10L, firstId);
        assertEquals("CANCELLED", cancelled.get("status"));

        Map<String, Object> retried = service.submit(
                10L, "https://ocw.mit.edu/courses/1?p=2", "Retry", true);
        assertNotEquals(firstId, retried.get("id"));
        assertEquals(false, retried.get("reused"));
        verify(admission, times(2)).checkAndAdmit(10L, "LINK_IMPORT");

        // Completed import cannot be cancelled
        store.get(String.valueOf(retried.get("id"))).put("status", "COMPLETED");
        ApiError cancelCompleted = assertThrows(ApiError.class,
                () -> service.cancel(10L, String.valueOf(retried.get("id"))));
        assertEquals(HttpStatus.CONFLICT, cancelCompleted.getStatusCode());

        // Controller routes return 202 on create, 200 on reuse, and wire list/get/cancel
        LinkImportService controllerService = new LinkImportService(
                inMemoryImportDb(new LinkedHashMap<>()), null, LinkImportService.DEFAULT_ALLOWED_HOSTS);
        var mvc = MockMvcBuilders.standaloneSetup(new LinkImportController(controllerService, mock(ImportFetcher.class))).build();

        String createdBody = mvc.perform(post("/api/v1/imports/url")
                        .requestAttr("pf_user_id", 30L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://ocw.aca.ntu.edu.tw/courses/1\",\"title\":\"Talk\",\"private_study_confirmed\":true}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.reused").value(false))
                .andExpect(jsonPath("$.visibility").value("PRIVATE"))
                .andReturn().getResponse().getContentAsString();
        String importId = MAPPER.readTree(createdBody).path("id").asText();

        mvc.perform(post("/api/v1/imports/url")
                        .requestAttr("pf_user_id", 30L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source_url\":\"https://ocw.aca.ntu.edu.tw/courses/1?si=tracker\",\"private_study_confirmed\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(importId))
                .andExpect(jsonPath("$.reused").value(true));

        mvc.perform(get("/api/v1/imports/url").requestAttr("pf_user_id", 30L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(importId));

        mvc.perform(get("/api/v1/imports/url/" + importId).requestAttr("pf_user_id", 30L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"));

        mvc.perform(post("/api/v1/imports/url/" + importId + "/cancel").requestAttr("pf_user_id", 30L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    @Test
    void disabledImportAndMissingConsentNeverEnterQueue() throws Exception {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        LinkImportService service = new LinkImportService(inMemoryImportDb(store), null,
                java.util.Set.of("ocw.mit.edu", "youtube.com"));
        assertThrows(ApiError.class, () -> service.validateAndNormalizeUrl("https://youtube.com/1"));
        LinkImportController disabled = new LinkImportController(service, null);
        var mvc = MockMvcBuilders.standaloneSetup(disabled).build();
        mvc.perform(get("/api/v1/imports/url/capabilities")).andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
        mvc.perform(post("/api/v1/imports/url").requestAttr("pf_user_id", 2L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://ocw.mit.edu/1\",\"private_study_confirmed\":true}"))
                .andExpect(status().isServiceUnavailable());
        var enabled = new LinkImportController(service, mock(ImportFetcher.class));
        MockMvcBuilders.standaloneSetup(enabled).build()
                .perform(post("/api/v1/imports/url").requestAttr("pf_user_id", 2L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://ocw.mit.edu/1\"}"))
                .andExpect(status().isBadRequest());
        assertTrue(store.isEmpty());
    }

    @Test
    void linkImportPropagatesQueueAdmissionRejectionWithoutInserting() {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        QueueAdmissionService admission = mock(QueueAdmissionService.class);
        when(admission.checkAndAdmit(eq(55L), eq("LINK_IMPORT")))
                .thenThrow(ApiError.tooManyRequests("user queue capacity reached"));

        LinkImportService service = new LinkImportService(
                inMemoryImportDb(store), admission, LinkImportService.DEFAULT_ALLOWED_HOSTS);

        ApiError rejected = assertThrows(ApiError.class,
                () -> service.submit(55L, "https://ocw.mit.edu/courses/test", "Blocked", true));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, rejected.getStatusCode());
        assertTrue(store.isEmpty());
    }

    @Test
    void chunkUploadWithObjectStorePersistsMediaCleansStagingAndRejectsSizeMismatch() throws Exception {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        List<Map<String, Object>> mediaRows = new ArrayList<>();
        JdbcTemplate db = inMemoryUploadDb(store, mediaRows);
        ObjectStore objectStore = mock(ObjectStore.class);
        AtomicInteger txDepth = new AtomicInteger(0);
        AtomicInteger txCount = new AtomicInteger(0);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any(TransactionCallback.class))).thenAnswer(inv -> {
            txCount.incrementAndGet();
            txDepth.incrementAndGet();
            try {
                TransactionCallback<Object> callback = inv.getArgument(0);
                return callback.doInTransaction(null);
            } finally {
                txDepth.decrementAndGet();
            }
        });
        org.mockito.Mockito.doAnswer(inv -> {
            assertEquals(0, txDepth.get(), "objectStore.put must run outside database transaction");
            Path mergedPath = inv.getArgument(1);
            assertTrue(Files.isRegularFile(mergedPath));
            return null;
        }).when(objectStore).put(anyString(), any(Path.class));

        ChunkUploadService service = new ChunkUploadService(db, tx, MAPPER, objectStore, mediaValidator(), tempDir);
        byte[] payload = "abcdefgh".getBytes(StandardCharsets.UTF_8);
        Map<String, Object> init = service.initSession(7L, "demo.wav", "audio/wav", payload.length, 4, manifest("abcd", "efgh"));
        String uploadId = String.valueOf(init.get("upload_id"));
        service.uploadChunk(7L, uploadId, 0, "abcd".getBytes(StandardCharsets.UTF_8));
        service.uploadChunk(7L, uploadId, 1, "efgh".getBytes(StandardCharsets.UTF_8));
        txCount.set(0);

        Map<String, Object> completed = service.completeSession(7L, uploadId, 3L);
        assertEquals("COMPLETED", completed.get("status"));
        String mediaId = String.valueOf(completed.get("media_id"));
        assertNotNull(mediaId);
        assertEquals(1, mediaRows.size());
        assertEquals(mediaId, mediaRows.getFirst().get("id"));
        assertEquals("media/" + mediaId, mediaRows.getFirst().get("object_key"));
        assertEquals("WAV", mediaRows.getFirst().get("kind"));
        assertEquals(1340L, mediaRows.getFirst().get("duration_ms"));
        assertEquals(2, txCount.get(), "completeSession uses two short transactions separated by out-of-tx merge/upload");
        verify(objectStore).put(eq("media/" + mediaId), any(Path.class));
        assertFalse(Files.exists(service.sessionDirectory(uploadId)), "staging directory must be deleted after ObjectStore upload");

        assertEquals(completed, service.completeSession(7L, uploadId, 3L));
        assertEquals(1, mediaRows.size());

        // Reject short writes before acknowledgement. Corrupting a staged part still fails closed.
        Map<String, Object> mismatchInit = service.initSession(7L, "short.mp4", "video/mp4", 10, 5, TEST_MANIFEST);
        String mismatchId = String.valueOf(mismatchInit.get("upload_id"));
        service.uploadChunk(7L, mismatchId, 0, "12345".getBytes(StandardCharsets.UTF_8));
        assertThrows(ApiError.class, () -> service.uploadChunk(7L, mismatchId, 1, "67".getBytes(StandardCharsets.UTF_8)));
        service.uploadChunk(7L, mismatchId, 1, "67890".getBytes(StandardCharsets.UTF_8));
        Files.writeString(service.sessionDirectory(mismatchId).resolve("chunk-1.part"), "67");
        ApiError mismatchErr = assertThrows(ApiError.class, () -> service.completeSession(7L, mismatchId, 3L));
        assertEquals(HttpStatus.CONFLICT, mismatchErr.getStatusCode());
        assertEquals("FAILED", store.get(mismatchId).get("status"));
        assertFalse(Files.exists(service.sessionDirectory(mismatchId)));
    }

    @Test
    void linkImportTransactionalSubmitUsesAdmitInCurrentTxAndWorkerHandlesUnconfiguredAndFetcher() throws Exception {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        JdbcTemplate db = inMemoryImportDb(store);
        TransactionTemplate tx = passThroughTransaction();
        QueueAdmissionService admission = mock(QueueAdmissionService.class);

        LinkImportService service = new LinkImportService(db, tx, admission, LinkImportService.DEFAULT_ALLOWED_HOSTS);
        Map<String, Object> created = service.submit(12L, "https://ocw.mit.edu/courses/1", "Algo", true);
        String importId = String.valueOf(created.get("id"));
        var order = org.mockito.Mockito.inOrder(admission, db);
        order.verify(admission).lockLane("LINK_IMPORT");
        order.verify(db).queryForList(anyString(), any(Object[].class));
        order.verify(admission).admitInCurrentTx(12L, "LINK_IMPORT");
        Map<String, Object> loaded = service.get(12L, importId);
        assertTrue(String.valueOf(loaded.get("created_at")).endsWith("Z"),
                "timestamps must be ISO-8601 UTC: " + loaded.get("created_at"));

        // Worker without fetcher marks row FAILED with IMPORT_WORKER_UNCONFIGURED instead of stalling in QUEUED.
        LinkImportWorker unconfiguredWorker = new LinkImportWorker(db, null, service);
        assertTrue(unconfiguredWorker.processNextDue());
        assertEquals("FAILED", store.get(importId).get("status"));
        assertEquals(LinkImportWorker.FAILURE_UNCONFIGURED, store.get(importId).get("failure_code"));
        assertFalse(unconfiguredWorker.processNextDue());

        // Worker with custom ImportFetcher completes the import with media_id.
        Map<String, Object> second = service.submit(12L, "https://ocw.mit.edu/courses/2", "Talk", true);
        String secondId = String.valueOf(second.get("id"));
        ImportFetcher fetcher = (ownerId, id, normalizedUrl, title) -> "media-imported-1";
        LinkImportWorker configuredWorker = new LinkImportWorker(db, fetcher, service);
        assertTrue(configuredWorker.processNextDue());
        assertEquals("COMPLETED", store.get(secondId).get("status"));
        assertEquals("media-imported-1", store.get(secondId).get("media_id"));
    }

    private static JdbcTemplate inMemoryUploadDb(Map<String, Map<String, Object>> store) {
        return inMemoryUploadDb(store, new ArrayList<>());
    }

    private static JdbcTemplate inMemoryUploadDb(
            Map<String, Map<String, Object>> store,
            List<Map<String, Object>> mediaRows) {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            Object[] args = inv.getArguments();
            if (sql.startsWith("INSERT INTO pf_upload_session")) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("upload_id", args[1]);
                row.put("owner_id", args[2]);
                row.put("filename", args[3]);
                row.put("content_type", args[4]);
                row.put("total_size", args[5]);
                row.put("chunk_size", args[6]);
                row.put("total_chunks", args[7]);
                row.put("manifest_sha256", args[8]);
                row.put("is_expired", 0);
                row.put("received_chunks_json", "[]");
                row.put("content_sha256", null);
                row.put("fence_token", 1L);
                row.put("status", "OPEN");
                row.put("media_id", null);
                store.put(String.valueOf(args[1]), row);
                return 1;
            }
            if (sql.startsWith("INSERT INTO pf_media(")) {
                Map<String, Object> media = new LinkedHashMap<>();
                media.put("id", args[1]);
                media.put("owner_id", args[2]);
                media.put("object_key", args[3]);
                media.put("filename", args[4]);
                media.put("content_sha256", args[5]);
                media.put("size_bytes", args[6]);
                media.put("kind", args[7]);
                media.put("duration_ms", args[8]);
                mediaRows.add(media);
                return 1;
            }
            if (sql.contains("SET received_chunks_json=?")) {
                String chunksJson = String.valueOf(args[1]);
                String uploadId = String.valueOf(args[2]);
                long ownerId = ((Number) args[3]).longValue();
                long expectedFence = ((Number) args[4]).longValue();
                Map<String, Object> row = store.get(uploadId);
                if (row == null || !Long.valueOf(ownerId).equals(row.get("owner_id"))
                        || !Long.valueOf(expectedFence).equals(row.get("fence_token"))
                        || !"OPEN".equals(row.get("status"))) {
                    return 0;
                }
                row.put("received_chunks_json", chunksJson);
                row.put("fence_token", expectedFence + 1);
                return 1;
            }
            if (sql.contains("SET status='MERGING'")) {
                int offset = sql.contains("merge_lease_until") ? 1 : 0;
                String uploadId = String.valueOf(args[1 + offset]);
                long ownerId = ((Number) args[2 + offset]).longValue();
                long expectedFence = ((Number) args[3 + offset]).longValue();
                Map<String, Object> row = store.get(uploadId);
                if (row == null || !Long.valueOf(ownerId).equals(row.get("owner_id"))
                        || !Long.valueOf(expectedFence).equals(row.get("fence_token"))
                        || !"OPEN".equals(row.get("status"))) {
                    return 0;
                }
                row.put("status", "MERGING");
                row.put("fence_token", expectedFence + 1);
                return 1;
            }
            if (sql.contains("SET merge_lease_until=DATE_ADD") && sql.contains("status='MERGING'")) {
                String uploadId = String.valueOf(args[2]);
                long ownerId = ((Number) args[3]).longValue();
                Map<String, Object> row = store.get(uploadId);
                if (row == null || !Long.valueOf(ownerId).equals(row.get("owner_id"))
                        || !"MERGING".equals(row.get("status"))
                        || !Boolean.TRUE.equals(row.get("merge_lease_expired"))) {
                    return 0;
                }
                row.put("fence_token", ((Number) row.get("fence_token")).longValue() + 1);
                row.put("merge_lease_expired", false);
                return 1;
            }
            if (sql.contains("SET status='FAILED'")) {
                String uploadId = String.valueOf(args[1]);
                long ownerId = ((Number) args[2]).longValue();
                long expectedFence = ((Number) args[3]).longValue();
                Map<String, Object> row = store.get(uploadId);
                if (row == null || !Long.valueOf(ownerId).equals(row.get("owner_id"))
                        || !Long.valueOf(expectedFence).equals(row.get("fence_token"))
                        || !"MERGING".equals(row.get("status"))) {
                    return 0;
                }
                row.put("status", "FAILED");
                return 1;
            }
            if (sql.contains("SET status='COMPLETED', content_sha256=?, media_id=?")) {
                String sha256 = String.valueOf(args[1]);
                String mediaId = String.valueOf(args[2]);
                String uploadId = String.valueOf(args[3]);
                long ownerId = ((Number) args[4]).longValue();
                long expectedFence = ((Number) args[5]).longValue();
                Map<String, Object> row = store.get(uploadId);
                if (row == null || !Long.valueOf(ownerId).equals(row.get("owner_id"))
                        || !Long.valueOf(expectedFence).equals(row.get("fence_token"))
                        || !"MERGING".equals(row.get("status"))) {
                    return 0;
                }
                row.put("status", "COMPLETED");
                row.put("content_sha256", sha256);
                row.put("media_id", mediaId);
                return 1;
            }
            if (sql.contains("SET status='COMPLETED', content_sha256=?")) {
                String sha256 = String.valueOf(args[1]);
                String uploadId = String.valueOf(args[2]);
                long ownerId = ((Number) args[3]).longValue();
                long expectedFence = ((Number) args[4]).longValue();
                Map<String, Object> row = store.get(uploadId);
                if (row == null || !Long.valueOf(ownerId).equals(row.get("owner_id"))
                        || !Long.valueOf(expectedFence).equals(row.get("fence_token"))
                        || !"MERGING".equals(row.get("status"))) {
                    return 0;
                }
                row.put("status", "COMPLETED");
                row.put("content_sha256", sha256);
                return 1;
            }
            if (sql.contains("SET status='ABORTED'")) {
                String uploadId = String.valueOf(args[1]);
                long ownerId = ((Number) args[2]).longValue();
                Map<String, Object> row = store.get(uploadId);
                if (row == null || !Long.valueOf(ownerId).equals(row.get("owner_id"))
                        || !"OPEN".equals(row.get("status"))) {
                    return 0;
                }
                long fence = ((Number) row.get("fence_token")).longValue();
                row.put("status", "ABORTED");
                row.put("fence_token", fence + 1);
                return 1;
            }
            return 0;
        });

        when(db.queryForList(anyString(), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            Object[] args = inv.getArguments();
            if (sql.contains("FROM pf_upload_session WHERE upload_id=? AND owner_id=?")) {
                String uploadId = String.valueOf(args[1]);
                long ownerId = ((Number) args[2]).longValue();
                Map<String, Object> row = store.get(uploadId);
                if (row != null && Long.valueOf(ownerId).equals(row.get("owner_id"))) {
                    return List.of(new LinkedHashMap<>(row));
                }
            }
            if (sql.contains("AS active_count") && sql.contains("FROM pf_upload_session")) {
                long ownerId = ((Number) args[1]).longValue();
                int activeCount = 0;
                long activeBytes = 0L;
                for (Map<String, Object> row : store.values()) {
                    String status = String.valueOf(row.get("status"));
                    boolean expired = Integer.valueOf(1).equals(row.get("is_expired"));
                    if (Long.valueOf(ownerId).equals(row.get("owner_id"))
                            && ("OPEN".equals(status) || "MERGING".equals(status))
                            && !expired) {
                        activeCount++;
                        activeBytes += ((Number) row.get("total_size")).longValue();
                    }
                }
                return List.of(Map.of("active_count", activeCount, "active_bytes", activeBytes));
            }
            return List.of();
        });
        return db;
    }

    private static JdbcTemplate inMemoryImportDb(Map<String, Map<String, Object>> store) {
        JdbcTemplate db = mock(JdbcTemplate.class);
        AtomicLong seq = new AtomicLong(1);
        when(db.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            Object[] args = inv.getArguments();
            if (sql.startsWith("INSERT INTO pf_link_import")) {
                long order = seq.getAndIncrement();
                String ts = String.format("2026-12-24 12:00:%02d", order);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", args[1]);
                row.put("owner_id", args[2]);
                row.put("source_url", args[3]);
                row.put("private_study_confirmed_at", sql.contains("private_study_confirmed_at") ? ts : null);
                row.put("normalized_url", args[4]);
                row.put("url_sha256", args[5]);
                row.put("title", args[6]);
                row.put("status", "QUEUED");
                row.put("attempts", 0);
                row.put("media_id", null);
                row.put("failure_code", null);
                row.put("created_at", ts);
                row.put("updated_at", ts);
                store.put(String.valueOf(args[1]), row);
                return 1;
            }
            if (sql.startsWith("UPDATE pf_link_import SET status='CANCELLED'")) {
                String id = String.valueOf(args[1]);
                long ownerId = ((Number) args[2]).longValue();
                Map<String, Object> row = store.get(id);
                if (row == null || !Long.valueOf(ownerId).equals(row.get("owner_id"))) {
                    return 0;
                }
                String current = String.valueOf(row.get("status"));
                if (!"QUEUED".equals(current) && !"RUNNING".equals(current)) {
                    return 0;
                }
                row.put("status", "CANCELLED");
                return 1;
            }
            if (sql.startsWith("UPDATE pf_link_import SET status='RUNNING'")) {
                String ownerToken = String.valueOf(args[1]);
                String id = String.valueOf(args[3]);
                Map<String, Object> row = store.get(id);
                if (row == null || !"QUEUED".equals(row.get("status"))) {
                    return 0;
                }
                row.put("status", "RUNNING");
                row.put("owner_token", ownerToken);
                row.put("attempts", ((Number) row.get("attempts")).intValue() + 1);
                return 1;
            }
            if (sql.startsWith("UPDATE pf_link_import SET status='FAILED'")) {
                String failureCode = String.valueOf(args[1]);
                String id = String.valueOf(args[2]);
                String ownerToken = String.valueOf(args[3]);
                Map<String, Object> row = store.get(id);
                if (row == null || !ownerToken.equals(row.get("owner_token")) || !"RUNNING".equals(row.get("status"))) {
                    return 0;
                }
                row.put("status", "FAILED");
                row.put("failure_code", failureCode);
                return 1;
            }
            if (sql.startsWith("UPDATE pf_link_import SET status='COMPLETED'")) {
                String mediaId = String.valueOf(args[1]);
                String id = String.valueOf(args[2]);
                String ownerToken = String.valueOf(args[3]);
                Map<String, Object> row = store.get(id);
                if (row == null || !ownerToken.equals(row.get("owner_token")) || !"RUNNING".equals(row.get("status"))) {
                    return 0;
                }
                row.put("status", "COMPLETED");
                row.put("media_id", mediaId);
                row.put("failure_code", null);
                return 1;
            }
            return 0;
        });

        when(db.queryForList(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("FROM pf_link_import") && sql.contains("WHERE status = 'QUEUED'")) {
                for (Map<String, Object> row : store.values()) {
                    if ("QUEUED".equals(row.get("status"))) {
                        return List.of(new LinkedHashMap<>(row));
                    }
                }
            }
            return List.of();
        });

        when(db.queryForList(anyString(), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            Object[] args = inv.getArguments();
            if (sql.contains("WHERE owner_id=? AND url_sha256=?")) {
                long ownerId = ((Number) args[1]).longValue();
                String sha = String.valueOf(args[2]);
                List<Map<String, Object>> matches = new ArrayList<>();
                for (Map<String, Object> row : store.values()) {
                    String status = String.valueOf(row.get("status"));
                    if (Long.valueOf(ownerId).equals(row.get("owner_id"))
                            && sha.equals(row.get("url_sha256"))
                            && (!sql.contains("private_study_confirmed_at IS NOT NULL")
                                    || row.get("private_study_confirmed_at") != null)
                            && ("QUEUED".equals(status) || "RUNNING".equals(status) || "COMPLETED".equals(status))) {
                        matches.add(new LinkedHashMap<>(row));
                    }
                }
                return matches.isEmpty() ? List.of() : List.of(matches.getLast());
            }
            if (sql.contains("WHERE id=? AND owner_id=?")) {
                String id = String.valueOf(args[1]);
                long ownerId = ((Number) args[2]).longValue();
                Map<String, Object> row = store.get(id);
                if (row != null && Long.valueOf(ownerId).equals(row.get("owner_id"))) {
                    return List.of(new LinkedHashMap<>(row));
                }
                return List.of();
            }
            if (sql.contains("FROM pf_link_import WHERE owner_id=? ORDER BY")) {
                long ownerId = ((Number) args[1]).longValue();
                int limit = ((Number) args[2]).intValue();
                List<Map<String, Object>> matches = new ArrayList<>();
                for (Map<String, Object> row : store.values()) {
                    if (Long.valueOf(ownerId).equals(row.get("owner_id"))) {
                        matches.add(new LinkedHashMap<>(row));
                    }
                }
                matches.sort((a, b) -> String.valueOf(b.get("created_at")).compareTo(String.valueOf(a.get("created_at"))));
                return matches.size() > limit ? matches.subList(0, limit) : matches;
            }
            return List.of();
        });
        return db;
    }

    @SuppressWarnings("unchecked")
    private static TransactionTemplate passThroughTransaction() {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any(TransactionCallback.class))).thenAnswer(inv -> {
            TransactionCallback<Object> callback = inv.getArgument(0);
            return callback.doInTransaction(null);
        });
        return tx;
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(data));
    }
}
