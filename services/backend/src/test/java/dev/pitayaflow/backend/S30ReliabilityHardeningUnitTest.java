package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner.MergedSegment;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner.TimedUtterance;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner.TranscriptionWindow;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.retrieval.LocalHybridVectorRetriever;
import dev.pitayaflow.backend.upload.ChunkUploadService;
import dev.pitayaflow.backend.upload.HttpImportFetcher;
import dev.pitayaflow.backend.upload.ImportFetcher;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.boot.web.server.WebServer;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * S30 后端可靠性加固单元测试：覆盖活跃分片防误删、分片盘水位与节点自清、外链导入异步取消、
 * 长课 ASR 物理计量/账本续租/防重发/失败重提复用/动态提取预算/429 退避/去重收紧/白名单索引，
 * 以及 VideoQaService 账本全链路对齐。
 */
class S30ReliabilityHardeningUnitTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------ 1. 活跃分片误删防护

    @Test
    void artifactCleanupSkipsActiveUploadChunkBindingAndDeletesRetiredChunk() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        ObjectStore store = mock(ObjectStore.class);
        ArtifactCleanupService cleanup = new ArtifactCleanupService(db, tx, store);

        String activeKey = "upload-staging/up-live-1/chunk-0-" + "a".repeat(64) + ".part";
        String retiredKey = "upload-staging/up-done-2/chunk-0-" + "b".repeat(64) + ".part";
        when(db.queryForList(contains("FROM pf_media_cleanup"), eq(20)))
                .thenReturn(List.of(
                        Map.of("id", 11L, "subject_kind", "UPLOAD_CHUNK", "subject_id", "up-live-1",
                                "storage_kind", "OBJECT", "object_key", activeKey, "attempts", 0),
                        Map.of("id", 12L, "subject_kind", "UPLOAD_CHUNK", "subject_id", "up-done-2",
                                "storage_kind", "OBJECT", "object_key", retiredKey, "attempts", 0)));
        when(db.update(
                argThat((String sql) -> sql != null && sql.contains("SET claim_token = ?")),
                anyString(), eq(60), eq(60), anyLong(), eq(0)))
                .thenReturn(1);
        when(db.queryForObject(contains("FROM pf_media WHERE object_key = ?"), eq(Integer.class), anyString()))
                .thenReturn(0);
        when(db.queryForObject(contains("FROM pf_public_video"), eq(Integer.class), anyString(), anyString()))
                .thenReturn(0);
        when(db.queryForObject(
                contains("FROM pf_upload_chunk_binding b JOIN pf_upload_session s"),
                eq(Integer.class), eq("up-live-1"), eq(activeKey)))
                .thenReturn(1);
        when(db.queryForObject(
                contains("FROM pf_upload_chunk_binding b JOIN pf_upload_session s"),
                eq(Integer.class), eq("up-done-2"), eq(retiredKey)))
                .thenReturn(0);

        assertEquals(2, cleanup.processDueCleanups());
        verify(store, never()).delete(activeKey);
        verify(store).delete(retiredKey);
        verify(db).update(
                contains("last_error = ?"),
                eq("SKIPPED_ACTIVE_REFERENCE"), eq(11L), anyString());
    }

    // ------------------------------------------------------------------ 2. 分片盘水位与本地清理

    @Test
    void chunkUploadRejectsUploadAndMergeWhenUsableDiskHeadroomIsInsufficient() throws Exception {
        Map<String, Map<String, Object>> store = new LinkedHashMap<>();
        JdbcTemplate db = inMemoryUploadDb(store);
        TransactionTemplate tx = passThroughTransaction();
        String manifest = manifest("abcd");

        // 极高保留水位：uploadChunk(byte[]) 与 uploadChunk(InputStream) 均在写盘前返回 503
        ChunkUploadService tightService = new ChunkUploadService(
                db, tx, MAPPER, tempDir.resolve("tight"), Long.MAX_VALUE / 2);
        String id1 = String.valueOf(tightService.initSession(1L, "a.wav", "audio/wav", 4, 4, manifest).get("upload_id"));
        ResponseStatusException errBytes = assertThrows(ResponseStatusException.class,
                () -> tightService.uploadChunk(1L, id1, 0, "abcd".getBytes(StandardCharsets.UTF_8)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, errBytes.getStatusCode());

        ResponseStatusException errStream = assertThrows(ResponseStatusException.class,
                () -> tightService.uploadChunk(1L, id1, 0,
                        new ByteArrayInputStream("abcd".getBytes(StandardCharsets.UTF_8)), 4));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, errStream.getStatusCode());
        assertFalse(Files.exists(tightService.sessionDirectory(id1)),
                "disk guard must reject before creating staging files");

        // 正常写入分片后，合并时若水位不足返回 503
        Path sharedRoot = tempDir.resolve("shared");
        ChunkUploadService normalService = new ChunkUploadService(db, tx, MAPPER, sharedRoot, 0L);
        String id2 = String.valueOf(normalService.initSession(2L, "b.wav", "audio/wav", 4, 4, manifest).get("upload_id"));
        normalService.uploadChunk(2L, id2, 0, "abcd".getBytes(StandardCharsets.UTF_8));

        ChunkUploadService tightMergeService = new ChunkUploadService(
                db, tx, MAPPER, sharedRoot, Long.MAX_VALUE / 2);
        ResponseStatusException mergeErr = assertThrows(ResponseStatusException.class,
                () -> tightMergeService.completeSession(2L, id2, 2L));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, mergeErr.getStatusCode());
    }

    @Test
    void nodeLocalAndWorkerStagingCleanupReapMergedBinStaleTmpAndExpiredIncomingOnly() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        Path stagingRoot = tempDir.resolve("staging");
        ChunkUploadService uploads = new ChunkUploadService(db, tx, MAPPER, stagingRoot, 0L);

        // 1. 已终态会话（COMPLETED）
        Path termDir = Files.createDirectories(uploads.sessionDirectory("sess-term"));
        Path termMergedBin = Files.writeString(termDir.resolve("merged.bin"), "done");
        Path termMergedTmp = Files.writeString(termDir.resolve("merged.1.tmp"), "tmp");
        Path termOldIncoming = Files.writeString(termDir.resolve("incoming-old.tmp"), "old");
        Path termFreshIncoming = Files.writeString(termDir.resolve("incoming-new.tmp"), "new");
        Files.setLastModifiedTime(termOldIncoming, FileTime.from(Instant.now().minusSeconds(1_200)));

        // 2. 活跃 lease 的 MERGING 会话：保护 merged.* 与 merged.bin，但清理超时 incoming-*.tmp
        Path leasedDir = Files.createDirectories(uploads.sessionDirectory("sess-leased"));
        Path leasedMergedBin = Files.writeString(leasedDir.resolve("merged.bin"), "live");
        Path leasedMergedTmp = Files.writeString(leasedDir.resolve("merged.2.tmp"), "live-tmp");
        Path leasedOldIncoming = Files.writeString(leasedDir.resolve("incoming-stale.tmp"), "old");
        Files.setLastModifiedTime(leasedMergedBin, FileTime.from(Instant.now().minusSeconds(600)));
        Files.setLastModifiedTime(leasedMergedTmp, FileTime.from(Instant.now().minusSeconds(600)));
        Files.setLastModifiedTime(leasedOldIncoming, FileTime.from(Instant.now().minusSeconds(1_200)));

        // 3. OPEN 会话：清理过期 merged.bin / merged.*.tmp 和超时 incoming-*.tmp，保留 chunk-*.part 和近期文件
        Path openDir = Files.createDirectories(uploads.sessionDirectory("sess-open"));
        Path openStaleBin = Files.writeString(openDir.resolve("merged.bin"), "stale");
        Path openFreshTmp = Files.writeString(openDir.resolve("merged.recent.tmp"), "recent");
        Path openOldIncoming = Files.writeString(openDir.resolve("incoming-abandoned.tmp"), "old");
        Path openPart = Files.writeString(openDir.resolve("chunk-0.part"), "part");
        Files.setLastModifiedTime(openStaleBin, FileTime.from(Instant.now().minusSeconds(600)));
        Files.setLastModifiedTime(openOldIncoming, FileTime.from(Instant.now().minusSeconds(1_200)));

        when(db.queryForList(contains("FROM pf_upload_session WHERE upload_id=?"), eq("sess-term")))
                .thenReturn(List.of(Map.of("status", "COMPLETED", "active_lease", 0)));
        when(db.queryForList(contains("FROM pf_upload_session WHERE upload_id=?"), eq("sess-leased")))
                .thenReturn(List.of(Map.of("status", "MERGING", "active_lease", 1)));
        when(db.queryForList(contains("FROM pf_upload_session WHERE upload_id=?"), eq("sess-open")))
                .thenReturn(List.of(Map.of("status", "OPEN", "active_lease", 0)));

        int removed = uploads.cleanupLocalStagingFiles();
        assertEquals(6, removed);
        assertFalse(Files.exists(termMergedBin));
        assertFalse(Files.exists(termMergedTmp));
        assertFalse(Files.exists(termOldIncoming));
        assertTrue(Files.exists(termFreshIncoming));

        assertTrue(Files.exists(leasedMergedBin));
        assertTrue(Files.exists(leasedMergedTmp));
        assertFalse(Files.exists(leasedOldIncoming));

        assertFalse(Files.exists(openStaleBin));
        assertTrue(Files.exists(openFreshTmp));
        assertFalse(Files.exists(openOldIncoming));
        assertTrue(Files.exists(openPart));

        // 4. ObjectReconcileWorker.reapStaleMergeFiles() 同步覆盖 merged.bin 与超时 incoming-*.tmp
        Path workerDir = Files.createDirectories(uploads.sessionDirectory("sess-worker"));
        Path workerStaleBin = Files.writeString(workerDir.resolve("merged.bin"), "old-bin");
        Path workerStaleTmp = Files.writeString(workerDir.resolve("merged.old.tmp"), "old-tmp");
        Path workerStaleIncoming = Files.writeString(workerDir.resolve("incoming-stuck.tmp"), "stuck");
        Path workerFreshIncoming = Files.writeString(workerDir.resolve("incoming-live.tmp"), "live");
        Path workerPart = Files.writeString(workerDir.resolve("chunk-1.part"), "part");
        Files.setLastModifiedTime(workerStaleBin, FileTime.from(Instant.now().minusSeconds(600)));
        Files.setLastModifiedTime(workerStaleTmp, FileTime.from(Instant.now().minusSeconds(600)));
        Files.setLastModifiedTime(workerStaleIncoming, FileTime.from(Instant.now().minusSeconds(1_200)));

        when(db.queryForList(contains("FROM pf_upload_session WHERE upload_id>?"), eq(String.class), eq("")))
                .thenReturn(List.of("sess-worker"));
        ObjectReconcileWorker worker = new ObjectReconcileWorker(null, null, uploads, null, db);
        worker.reapStaleMergeFiles();

        assertFalse(Files.exists(workerStaleBin));
        assertFalse(Files.exists(workerStaleTmp));
        assertFalse(Files.exists(workerStaleIncoming));
        assertTrue(Files.exists(workerFreshIncoming));
        assertTrue(Files.exists(workerPart));
    }

    // ------------------------------------------------------------------ 3. 外链导入异步取消传播

    @Test
    void httpImportFetcherPropagatesCancellationWhileRemoteHeadersBlock() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/slow-headers.mp3", exchange -> {
            entered.countDown();
            try {
                releaseServer.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            JdbcTemplate db = mock(JdbcTemplate.class);
            ObjectStore objectStore = mock(ObjectStore.class);
            MediaService media = mock(MediaService.class);
            OutboundUrlGuard guard = new OutboundUrlGuard(true);
            OutboundHttpGateway outbound = new OutboundHttpGateway(guard);
            HttpImportFetcher fetcher = new HttpImportFetcher(
                    db, objectStore, media, guard, outbound, 1024L * 1024L, 30_000L);

            AtomicBoolean cancelled = new AtomicBoolean(false);
            ImportFetcher.FetchContext ctx = new ImportFetcher.FetchContext(cancelled::get, () -> {});
            long startedNanos = System.nanoTime();
            try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
                var task = exec.submit(() -> fetcher.fetch(
                        7L, "imp-cancel-1", "http://127.0.0.1:" + port + "/slow-headers.mp3", "Slow", ctx));
                assertTrue(entered.await(5, TimeUnit.SECONDS), "request should reach server");
                Thread.sleep(150L);
                cancelled.set(true);
                Exception ex = assertThrows(Exception.class, () -> task.get(5, TimeUnit.SECONDS));
                assertTrue(ex.getCause() instanceof CancellationException,
                        "expected CancellationException, got " + ex.getCause());
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
                assertTrue(elapsedMs < 3_000L, "cancellation should abort well before 30s timeout, took " + elapsedMs + "ms");
            }
            verify(objectStore, never()).put(anyString(), any(Path.class));
        } finally {
            releaseServer.countDown();
            server.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void httpImportFetcherCancelsFutureAndClosesBodyStreamWhenCancelled() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        ObjectStore store = mock(ObjectStore.class);
        MediaService media = mock(MediaService.class);
        OutboundUrlGuard guard = mock(OutboundUrlGuard.class);
        URI target = URI.create("https://ocw.mit.edu/courses/demo.mp3");
        when(guard.validate(target)).thenReturn(target);

        AtomicBoolean closed = new AtomicBoolean(false);
        InputStream trackableStream = new ByteArrayInputStream(new byte[]{1, 2, 3}) {
            @Override
            public void close() throws IOException {
                closed.set(true);
                super.close();
            }
        };
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(response.body()).thenReturn(trackableStream);
        CompletableFuture<HttpResponse<InputStream>> future = new CompletableFuture<>();
        OutboundHttpGateway outbound = mock(OutboundHttpGateway.class);
        when(outbound.<InputStream>sendAsync(any(), any(), any())).thenReturn(future);

        HttpImportFetcher fetcher = new HttpImportFetcher(db, store, media, guard, outbound, 1024L, 10_000L);
        AtomicInteger checks = new AtomicInteger(0);
        ImportFetcher.FetchContext ctx = new ImportFetcher.FetchContext(
                () -> checks.incrementAndGet() >= 2, () -> {});

        assertThrows(CancellationException.class,
                () -> fetcher.fetch(7L, "imp-cancel-2", target.toString(), "Demo", ctx));
        assertTrue(future.isCancelled());

        // 若 future 恰好在取消前已完成，取消路径也会关闭 response body 流
        CompletableFuture<HttpResponse<InputStream>> alreadyDone = CompletableFuture.completedFuture(response);
        when(outbound.<InputStream>sendAsync(any(), any(), any())).thenReturn(alreadyDone);
        AtomicInteger checks2 = new AtomicInteger(0);
        ImportFetcher.FetchContext ctx2 = new ImportFetcher.FetchContext(
                () -> checks2.incrementAndGet() >= 2, () -> {});
        assertThrows(CancellationException.class,
                () -> fetcher.fetch(7L, "imp-cancel-3", target.toString(), "Demo", ctx2));
        assertTrue(closed.get(), "response body stream must be closed on cancellation");
    }

    // ------------------------------------------------------------------ 4. 长课 ASR 加固

    @Test
    void deepgramAsrTracksPhysicalHttpAttemptsProviderDurationAndRequestId() throws Exception {
        Path wav = tempDir.resolve("sample.wav");
        Files.write(wav, new byte[]{1, 2, 3, 4});
        AtomicInteger mode = new AtomicInteger(0);
        AtomicInteger hits = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/listen", exchange -> {
            int call = hits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            int scenario = mode.get();
            int status;
            String body;
            if (scenario == 0) {
                status = call == 1 ? 429 : call == 2 ? 503 : 200;
                body = status == 200
                        ? "{\"metadata\":{\"duration\":123.456,\"request_id\":\"dg-req-abc-123\"},"
                        + "\"results\":{\"utterances\":[{\"start\":0.2,\"end\":1.5,\"transcript\":\"hello\"}]}}"
                        : "{}";
            } else if (scenario == 1) {
                status = 503;
                body = "{}";
            } else {
                status = 400;
                body = "{}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            DeepgramAsr asr = new DeepgramAsr(
                    MAPPER, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/listen",
                    "fixture-key", "nova-3", true);

            // 1. 429 -> 503 -> 200：记录 3 次物理尝试 + metadata.duration/request_id
            DeepgramAsr.Result ok = asr.transcribe(wav, Duration.ofSeconds(10), () -> false, 5_000L, true);
            assertEquals(3, ok.httpAttempts());
            assertEquals(123_456L, ok.providerDurationMs());
            assertEquals("dg-req-abc-123", ok.providerRequestId());

            // 2. 无 metadata 时 providerDurationMs 与 providerRequestId 为 null
            DeepgramAsr.Result bare = asr.parse(
                    "{\"results\":{\"utterances\":[{\"start\":0.1,\"end\":0.9,\"transcript\":\"hi\"}]}}",
                    3_000L, true);
            assertEquals(1, bare.httpAttempts());
            assertNull(bare.providerDurationMs());
            assertNull(bare.providerRequestId());

            // 3. 3 次 503 重试耗尽 -> Failure 记录 httpAttempts = 3
            mode.set(1);
            hits.set(0);
            DeepgramAsr.Failure exhausted = assertThrows(DeepgramAsr.Failure.class,
                    () -> asr.transcribe(wav, Duration.ofSeconds(10), () -> false, 5_000L, true));
            assertEquals("ASR_RETRY_EXHAUSTED", exhausted.code);
            assertEquals(3, exhausted.httpAttempts());

            // 4. 400 拒绝 -> Failure 记录 httpAttempts = 1
            mode.set(2);
            hits.set(0);
            DeepgramAsr.Failure rejected = assertThrows(DeepgramAsr.Failure.class,
                    () -> asr.transcribe(wav, Duration.ofSeconds(10), () -> false, 5_000L, true));
            assertEquals("ASR_REJECTED_400", rejected.code);
            assertEquals(1, rejected.httpAttempts());

            // 5. 发出前已取消 -> Failure 记录 httpAttempts = 0
            DeepgramAsr.Failure preCancelled = assertThrows(DeepgramAsr.Failure.class,
                    () -> asr.transcribe(wav, Duration.ofSeconds(10), () -> true, 5_000L, true));
            assertEquals("ASR_CANCELLED", preCancelled.code);
            assertEquals(0, preCancelled.httpAttempts());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void audioExtractComputesDynamicExtractBudgetWithinBounds() {
        // 20 分钟窗口 + 充裕剩余预算 -> 120s
        assertEquals(Duration.ofSeconds(120),
                AudioExtract.computeExtractBudget(Duration.ofSeconds(600), 1_200_000L));
        // 40 分钟窗口 -> 封顶 180s
        assertEquals(Duration.ofSeconds(180),
                AudioExtract.computeExtractBudget(Duration.ofSeconds(900), 2_400_000L));
        // 5 分钟短窗口 -> 保底 60s
        assertEquals(Duration.ofSeconds(60),
                AudioExtract.computeExtractBudget(Duration.ofSeconds(600), 300_000L));
        // 剩余预算紧张（100s）-> min(50s, 120s) = 50s
        assertEquals(Duration.ofSeconds(50),
                AudioExtract.computeExtractBudget(Duration.ofSeconds(100), 1_200_000L));
    }

    @Test
    void narrationUsesClaimEpoch60sLeaseRecoverBeforeRetryThrottledRenewAndReportedUsage() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        ObjectStore objects = mock(ObjectStore.class);
        Probe probe = mock(Probe.class);
        ProbeTempFiles temps = new ProbeTempFiles(tempDir.resolve("narration-work").toString());
        JobLease leases = mock(JobLease.class);
        DeepgramAsr asr = mock(DeepgramAsr.class);
        PolicySnapshots policies = mock(PolicySnapshots.class);
        DurableCallLedgerService ledger = mock(DurableCallLedgerService.class);
        PipelineCheckpointStore checkpoints = mock(PipelineCheckpointStore.class);

        String taskId = "job-s30-epoch2";
        String videoId = "vid-s30-1";
        long ownerId = 42L;
        long epoch = 2L;
        byte[] dummySource = "synthetic-audio".getBytes(StandardCharsets.UTF_8);
        String sourceHash = sha256(dummySource);
        String configVersion = "cfg-v30";
        String digest = TranscriptService.hash(sourceHash + "|1|" + configVersion);
        JobLease.Claim claim = new JobLease.Claim(
                taskId, epoch, "tok-2", "public-video/v/1", sourceHash, 1L, Duration.ofMinutes(10));

        Path fakeFfmpeg = createFakeFfmpegScript(tempDir.resolve("fake-ffmpeg.sh"));
        when(asr.configVersion()).thenReturn(configVersion);
        when(asr.multichannel()).thenReturn(false);
        doAnswer(inv -> {
            Files.write((Path) inv.getArgument(1), dummySource);
            return TranscriptService.hash((Path) inv.getArgument(1));
        }).when(objects).copyToAndHash(eq("public-video/v/1"), any(Path.class), anyLong(), any(Runnable.class));
        when(probe.inspect(any(Path.class), any(Duration.class), any(BooleanSupplier.class)))
                .thenReturn(Map.of("kind", "MP3", "audio_stream_count", 1, "audio_start_ms", 0L));
        when(leases.renew(eq(claim), eq(JobLease.Subject.PUBLIC_VIDEO))).thenReturn(true);
        AtomicReference<String> publishedJson = new AtomicReference<>();
        when(leases.publish(eq(claim), anyString(), eq(JobLease.Subject.PUBLIC_VIDEO))).thenAnswer(inv -> {
            publishedJson.set(inv.getArgument(1));
            return true;
        });

        when(db.queryForMap(contains("FROM pf_job j"), eq(taskId))).thenReturn(Map.of(
                "media_id", videoId, "owner_id", ownerId, "request_digest", digest, "duration_ms", 10_000L));
        when(db.queryForList(contains("FROM pf_public_video WHERE id=? FOR UPDATE"), eq(videoId)))
                .thenReturn(List.of(Map.of("source_version", 1L, "status", "DRAFT", "duration_ms", 10_000L)));
        when(db.queryForList(contains("FROM pf_job WHERE id=? FOR UPDATE"), eq(taskId)))
                .thenReturn(List.of(Map.of(
                        "status", "RUNNING", "epoch", epoch, "claim_token", "tok-2",
                        "cancel_requested", false, "live", 1, "deadline_live", 1)));

        when(checkpoints.loadCompleted(taskId, PublicVideoNarration.OPERATION)).thenReturn(Map.of());
        when(checkpoints.findLatestReusableFailedJobId(ownerId, videoId, 1L, digest, taskId)).thenReturn(null);

        when(ledger.prepareCall(eq(ownerId), eq("ASR"), eq(taskId), anyString(), eq(epoch), eq(1L),
                anyString(), eq("deepgram"), eq(configVersion))).thenReturn("call-epoch-2");
        when(ledger.markDispatching(eq("call-epoch-2"), anyString(), eq(epoch), eq(Duration.ofSeconds(60))))
                .thenReturn(true);
        when(ledger.renewLease(eq("call-epoch-2"), anyString(), eq(epoch), eq(Duration.ofSeconds(60))))
                .thenReturn(true);
        when(ledger.stageAndCommitCall(eq("call-epoch-2"), anyString(), eq(epoch), eq("REPORTED"),
                isNull(), isNull(), isNull(), eq("deepgram"), isNull(), anyInt(), eq(1L)))
                .thenReturn(true);
        when(ledger.callsByJob(ownerId, taskId)).thenReturn(List.of(Map.of(
                "call_id", "call-epoch-2", "state", "COMMITTED", "usage_status", "REPORTED")));

        when(asr.transcribe(any(Path.class), any(Duration.class), any(BooleanSupplier.class), eq(10_000L), eq(true)))
                .thenAnswer(inv -> {
                    BooleanSupplier cancelled = inv.getArgument(2);
                    // 连续多次轮询：触发节流续租（interval=40ms），120ms 内应续租至少 1 次且远少于轮询次数
                    for (int i = 0; i < 6; i++) {
                        assertFalse(cancelled.getAsBoolean());
                        Thread.sleep(25L);
                    }
                    return new DeepgramAsr.Result(
                            List.of(new DeepgramAsr.Segment("seg-00001", 200L, 1_500L, "你好课程", "speaker-0", 0, 0.98)),
                            "{}", "deepgram", "nova-3", "{}", 2, 9_850L, "dg-req-s30-001");
                });

        PublicVideoNarration narration = new PublicVideoNarration(
                db, tx, objects, probe, temps, leases, asr, MAPPER, policies, fakeFfmpeg.toString(),
                null, null, null, ledger, new SegmentedNarrationPlanner(), checkpoints, true);
        narration.setLeaseRenewIntervalForTest(Duration.ofMillis(40));

        narration.execute(claim);

        // 1. 先 recoverBeforeRetry 再 prepareCall(epoch=2) 再 markDispatching(60s)
        InOrder order = inOrder(ledger);
        order.verify(ledger).recoverBeforeRetry(taskId, ownerId, "ASR");
        order.verify(ledger).prepareCall(eq(ownerId), eq("ASR"), eq(taskId), anyString(), eq(epoch), eq(1L),
                anyString(), eq("deepgram"), eq(configVersion));
        order.verify(ledger).markDispatching(eq("call-epoch-2"), anyString(), eq(epoch), eq(Duration.ofSeconds(60)));
        order.verify(ledger, atLeastOnce()).renewLease(eq("call-epoch-2"), anyString(), eq(epoch), eq(Duration.ofSeconds(60)));
        order.verify(ledger).stageAndCommitCall(eq("call-epoch-2"), anyString(), eq(epoch), eq("REPORTED"),
                isNull(), isNull(), isNull(), eq("deepgram"), isNull(), anyInt(), eq(1L));

        // 2. 透出 http_attempts / audio_seconds_sent / provider_duration_ms / provider_request_id 到 NarrationSnapshot
        assertNotNull(publishedJson.get());
        JsonNode published = MAPPER.readTree(publishedJson.get());
        assertEquals(2, published.at("/window_stages/0/http_attempts").asInt());
        assertEquals(10.0, published.at("/window_stages/0/audio_seconds_sent").asDouble(), 0.001);
        assertEquals(9_850L, published.at("/window_stages/0/provider_duration_ms").asLong());
        assertEquals("dg-req-s30-001", published.at("/window_stages/0/provider_request_id").asText());
        assertEquals("REPORTED", published.at("/call_ledger_summary/usage_status").asText());
        assertEquals(2, published.at("/call_ledger_summary/http_attempts").asInt());
        assertEquals(9_850L, published.at("/call_ledger_summary/provider_duration_ms").asLong());
    }

    @Test
    void narrationBlocksDuplicateDispatchWhenPreviousDispatchIsStillLive() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        ObjectStore objects = mock(ObjectStore.class);
        Probe probe = mock(Probe.class);
        ProbeTempFiles temps = new ProbeTempFiles(tempDir.resolve("narration-live-block").toString());
        JobLease leases = mock(JobLease.class);
        DeepgramAsr asr = mock(DeepgramAsr.class);
        DurableCallLedgerService ledger = mock(DurableCallLedgerService.class);
        PipelineCheckpointStore checkpoints = mock(PipelineCheckpointStore.class);

        String taskId = "job-s30-live";
        String videoId = "vid-s30-live";
        long ownerId = 43L;
        byte[] dummySource = "audio-live".getBytes(StandardCharsets.UTF_8);
        String sourceHash = sha256(dummySource);
        String configVersion = "cfg-v30";
        String digest = TranscriptService.hash(sourceHash + "|1|" + configVersion);
        JobLease.Claim claim = new JobLease.Claim(
                taskId, 2L, "tok-live", "public-video/v/live", sourceHash, 1L, Duration.ofMinutes(10));

        Path fakeFfmpeg = createFakeFfmpegScript(tempDir.resolve("fake-ffmpeg-live.sh"));
        when(asr.configVersion()).thenReturn(configVersion);
        doAnswer(inv -> {
            Files.write((Path) inv.getArgument(1), dummySource);
            return TranscriptService.hash((Path) inv.getArgument(1));
        }).when(objects).copyToAndHash(eq("public-video/v/live"), any(Path.class), anyLong(), any(Runnable.class));
        when(probe.inspect(any(Path.class), any(Duration.class), any(BooleanSupplier.class)))
                .thenReturn(Map.of("kind", "MP3", "audio_stream_count", 1, "audio_start_ms", 0L));
        when(leases.renew(eq(claim), eq(JobLease.Subject.PUBLIC_VIDEO))).thenReturn(true);
        when(db.queryForMap(contains("FROM pf_job j"), eq(taskId))).thenReturn(Map.of(
                "media_id", videoId, "owner_id", ownerId, "request_digest", digest, "duration_ms", 10_000L));
        when(db.queryForList(contains("FROM pf_public_video WHERE id=? FOR UPDATE"), eq(videoId)))
                .thenReturn(List.of(Map.of("source_version", 1L, "status", "DRAFT", "duration_ms", 10_000L)));
        when(db.queryForList(contains("FROM pf_job WHERE id=? FOR UPDATE"), eq(taskId)))
                .thenReturn(List.of(Map.of(
                        "status", "RUNNING", "epoch", 2L, "claim_token", "tok-live",
                        "cancel_requested", false, "live", 1, "deadline_live", 1)));
        when(db.update(contains("SET status='FAILED'"), any(), any(), any(), any(), any())).thenReturn(1);
        when(checkpoints.loadCompleted(taskId, PublicVideoNarration.OPERATION)).thenReturn(Map.of());
        when(checkpoints.findLatestReusableFailedJobId(ownerId, videoId, 1L, digest, taskId)).thenReturn(null);
        doThrow(new IllegalStateException("previous call still live"))
                .when(ledger).recoverBeforeRetry(taskId, ownerId, "ASR");

        PublicVideoNarration narration = new PublicVideoNarration(
                db, tx, objects, probe, temps, leases, asr, MAPPER, mock(PolicySnapshots.class),
                fakeFfmpeg.toString(), null, null, null, ledger, new SegmentedNarrationPlanner(), checkpoints, true);
        narration.execute(claim);

        verify(ledger).recoverBeforeRetry(taskId, ownerId, "ASR");
        verify(ledger, never()).prepareCall(anyLong(), anyString(), anyString(), anyString(), anyLong(), anyLong(),
                anyString(), anyString(), anyString());
        verify(asr, never()).transcribe(any(), any(), any(), anyLong(), eq(true));
    }

    @Test
    void narrationRetriesTransientMediaProcessGuard429UpToThreeTimesAndSucceeds() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        ObjectStore objects = mock(ObjectStore.class);
        Probe probe = mock(Probe.class);
        ProbeTempFiles temps = new ProbeTempFiles(tempDir.resolve("narration-429").toString());
        JobLease leases = mock(JobLease.class);
        DeepgramAsr asr = mock(DeepgramAsr.class);
        MediaProcessGuard guard = new MediaProcessGuard(1, 1, 20L, null);

        String taskId = "job-s30-429";
        String videoId = "vid-s30-429";
        long ownerId = 44L;
        byte[] dummySource = "audio-429".getBytes(StandardCharsets.UTF_8);
        String sourceHash = sha256(dummySource);
        String configVersion = "cfg-v30";
        String digest = TranscriptService.hash(sourceHash + "|1|" + configVersion);
        JobLease.Claim claim = new JobLease.Claim(
                taskId, 1L, "tok-429", "public-video/v/429", sourceHash, 1L, Duration.ofMinutes(5));

        Path fakeFfmpeg = createFakeFfmpegScript(tempDir.resolve("fake-ffmpeg-429.sh"));
        when(asr.configVersion()).thenReturn(configVersion);
        doAnswer(inv -> {
            Files.write((Path) inv.getArgument(1), dummySource);
            return TranscriptService.hash((Path) inv.getArgument(1));
        }).when(objects).copyToAndHash(eq("public-video/v/429"), any(Path.class), anyLong(), any(Runnable.class));
        when(probe.inspect(any(Path.class), any(Duration.class), any(BooleanSupplier.class)))
                .thenReturn(Map.of("kind", "MP3", "audio_stream_count", 1, "audio_start_ms", 0L));
        when(leases.renew(eq(claim), eq(JobLease.Subject.PUBLIC_VIDEO))).thenReturn(true);
        when(leases.publish(eq(claim), anyString(), eq(JobLease.Subject.PUBLIC_VIDEO))).thenReturn(true);
        when(db.queryForMap(contains("FROM pf_job j"), eq(taskId))).thenReturn(Map.of(
                "media_id", videoId, "owner_id", ownerId, "request_digest", digest, "duration_ms", 5_000L));
        when(db.queryForList(contains("FROM pf_public_video WHERE id=? FOR UPDATE"), eq(videoId)))
                .thenReturn(List.of(Map.of("source_version", 1L, "status", "DRAFT", "duration_ms", 5_000L)));
        when(db.queryForList(contains("FROM pf_job WHERE id=? FOR UPDATE"), eq(taskId)))
                .thenReturn(List.of(Map.of(
                        "status", "RUNNING", "epoch", 1L, "claim_token", "tok-429",
                        "cancel_requested", false, "live", 1, "deadline_live", 1)));
        when(asr.transcribe(any(Path.class), any(Duration.class), any(BooleanSupplier.class), eq(5_000L), eq(true)))
                .thenReturn(new DeepgramAsr.Result(
                        List.of(new DeepgramAsr.Segment("seg-00001", 100L, 1_000L, "重试成功", "speaker-0", 0, 0.9)),
                        "{}", "deepgram", "nova-3", "{}", 1, 5_000L, "req-429-ok"));

        PublicVideoNarration narration = new PublicVideoNarration(
                db, tx, objects, probe, temps, leases, asr, MAPPER, mock(PolicySnapshots.class),
                fakeFfmpeg.toString(), null, null, null, null, new SegmentedNarrationPlanner(), null, true, guard);
        narration.setExtractBusyRetryBaseMsForTest(30L);

        CountDownLatch holderEntered = new CountDownLatch(1);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = exec.submit(() -> guard.withFfmpegPermit(() -> {
                holderEntered.countDown();
                // 占住 permit 70ms，足以让首次获取失败（429），然后在第 2/3 次重试时释放
                Thread.sleep(70L);
                return null;
            }));
            assertTrue(holderEntered.await(5, TimeUnit.SECONDS));
            narration.execute(claim);
            holder.get(5, TimeUnit.SECONDS);
        }

        verify(leases).publish(eq(claim), anyString(), eq(JobLease.Subject.PUBLIC_VIDEO));
        verify(leases, atLeastOnce()).renew(eq(claim), eq(JobLease.Subject.PUBLIC_VIDEO));
    }

    @Test
    void failedJobRetainsCompletedCheckpoints24hAndResubmissionReusesVerifiedWindows() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        ObjectStore objects = mock(ObjectStore.class);
        Probe probe = mock(Probe.class);
        ProbeTempFiles temps = new ProbeTempFiles(tempDir.resolve("narration-reuse").toString());
        JobLease leases = mock(JobLease.class);
        DeepgramAsr asr = mock(DeepgramAsr.class);
        DurableCallLedgerService ledger = mock(DurableCallLedgerService.class);
        PipelineCheckpointStore checkpoints = mock(PipelineCheckpointStore.class);

        String failedJobId = "job-s30-fail-1";
        String retryJobId = "job-s30-retry-2";
        String videoId = "vid-s30-long";
        long ownerId = 55L;
        long courseDurationMs = 2_400_000L; // 2 个窗口：0..1_200_000 与 1_195_000..2_400_000
        byte[] dummySource = "long-course".getBytes(StandardCharsets.UTF_8);
        String sourceHash = sha256(dummySource);
        String configVersion = "cfg-long-v30";
        String digest = TranscriptService.hash(sourceHash + "|1|" + configVersion);

        Path fakeFfmpeg = createFakeFfmpegScript(tempDir.resolve("fake-ffmpeg-reuse.sh"));
        when(asr.configVersion()).thenReturn(configVersion);
        doAnswer(inv -> {
            Files.write((Path) inv.getArgument(1), dummySource);
            return TranscriptService.hash((Path) inv.getArgument(1));
        }).when(objects).copyToAndHash(eq("public-video/v/long"), any(Path.class), anyLong(), any(Runnable.class));
        when(probe.inspect(any(Path.class), any(Duration.class), any(BooleanSupplier.class)))
                .thenReturn(Map.of("kind", "MP3", "audio_stream_count", 1, "audio_start_ms", 0L));

        // 模拟内存 checkpoint 存储，验证 FAILED 保留 COMPLETED 而 CANCELLED 清空
        Map<String, Map<Integer, PipelineCheckpointStore.ChunkCheckpoint>> cpStore = new LinkedHashMap<>();
        doAnswer(inv -> {
            String jid = inv.getArgument(0);
            int idx = inv.getArgument(2);
            long s = inv.getArgument(3);
            long e = inv.getArgument(4);
            String json = inv.getArgument(5);
            cpStore.computeIfAbsent(jid, k -> new LinkedHashMap<>())
                    .put(idx, new PipelineCheckpointStore.ChunkCheckpoint(idx, s, e, "COMPLETED", json));
            return null;
        }).when(checkpoints).saveCompleted(anyString(), eq(PublicVideoNarration.OPERATION), anyInt(), anyLong(), anyLong(), anyString());
        doAnswer(inv -> {
            String jid = inv.getArgument(0);
            int idx = inv.getArgument(2);
            long s = inv.getArgument(3);
            long e = inv.getArgument(4);
            String st = inv.getArgument(5);
            String json = inv.getArgument(6);
            cpStore.computeIfAbsent(jid, k -> new LinkedHashMap<>())
                    .put(idx, new PipelineCheckpointStore.ChunkCheckpoint(idx, s, e, st, json));
            return null;
        }).when(checkpoints).saveState(anyString(), eq(PublicVideoNarration.OPERATION), anyInt(), anyLong(), anyLong(), anyString(), any());
        when(checkpoints.loadCompleted(anyString(), eq(PublicVideoNarration.OPERATION))).thenAnswer(inv -> {
            String jid = inv.getArgument(0);
            Map<Integer, PipelineCheckpointStore.ChunkCheckpoint> out = new LinkedHashMap<>();
            for (var entry : cpStore.getOrDefault(jid, Map.of()).entrySet()) {
                if ("COMPLETED".equals(entry.getValue().status())) {
                    out.put(entry.getKey(), entry.getValue());
                }
            }
            return out;
        });
        when(checkpoints.clearIncomplete(anyString(), eq(PublicVideoNarration.OPERATION))).thenAnswer(inv -> {
            String jid = inv.getArgument(0);
            var map = cpStore.get(jid);
            if (map == null) return 0;
            int before = map.size();
            map.entrySet().removeIf(e -> !"COMPLETED".equals(e.getValue().status()));
            return before - map.size();
        });
        when(checkpoints.clear(anyString(), eq(PublicVideoNarration.OPERATION))).thenAnswer(inv -> {
            var removed = cpStore.remove((String) inv.getArgument(0));
            return removed == null ? 0 : removed.size();
        });

        // 模拟账本记录以支撑验签
        Map<String, List<Map<String, Object>>> ledgerCalls = new LinkedHashMap<>();
        AtomicInteger callSeq = new AtomicInteger(0);
        when(ledger.prepareCall(eq(ownerId), eq("ASR"), anyString(), anyString(), anyLong(), eq(1L),
                anyString(), eq("deepgram"), eq(configVersion))).thenAnswer(inv -> {
            String jid = inv.getArgument(2);
            String attemptId = inv.getArgument(3);
            String reqSha = inv.getArgument(6);
            String callId = "call-" + callSeq.incrementAndGet();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("call_id", callId);
            row.put("job_id", jid);
            row.put("attempt_id", attemptId);
            row.put("state", "DISPATCHING");
            row.put("usage_status", "UNKNOWN");
            row.put("request_sha256", reqSha);
            ledgerCalls.computeIfAbsent(jid, k -> new ArrayList<>()).add(row);
            return callId;
        });
        when(ledger.markDispatching(anyString(), anyString(), anyLong(), eq(Duration.ofSeconds(60)))).thenReturn(true);
        when(ledger.stageAndCommitCall(anyString(), anyString(), anyLong(), anyString(),
                isNull(), isNull(), isNull(), eq("deepgram"), isNull(), anyInt(), eq(1L))).thenAnswer(inv -> {
            String callId = inv.getArgument(0);
            String usageStatus = inv.getArgument(3);
            for (var list : ledgerCalls.values()) {
                for (var row : list) {
                    if (callId.equals(row.get("call_id"))) {
                        row.put("state", "COMMITTED");
                        row.put("usage_status", usageStatus);
                    }
                }
            }
            return true;
        });
        when(ledger.callsByJob(eq(ownerId), anyString())).thenAnswer(inv ->
                List.copyOf(ledgerCalls.getOrDefault((String) inv.getArgument(1), List.of())));

        // Step 1: job-1 窗口 0 成功，窗口 1 超时失败
        JobLease.Claim claim1 = new JobLease.Claim(
                failedJobId, 1L, "tok-f1", "public-video/v/long", sourceHash, 1L, Duration.ofMinutes(20));
        when(leases.renew(eq(claim1), eq(JobLease.Subject.PUBLIC_VIDEO))).thenReturn(true);
        when(db.queryForMap(contains("FROM pf_job j"), eq(failedJobId))).thenReturn(Map.of(
                "media_id", videoId, "owner_id", ownerId, "request_digest", digest, "duration_ms", courseDurationMs));
        when(db.queryForList(contains("FROM pf_public_video WHERE id=? FOR UPDATE"), eq(videoId)))
                .thenReturn(List.of(Map.of("source_version", 1L, "status", "DRAFT", "duration_ms", courseDurationMs)));
        when(db.queryForList(contains("FROM pf_job WHERE id=? FOR UPDATE"), eq(failedJobId)))
                .thenReturn(List.of(Map.of(
                        "status", "RUNNING", "epoch", 1L, "claim_token", "tok-f1",
                        "cancel_requested", false, "live", 1, "deadline_live", 1)));
        when(db.update(contains("SET status='FAILED'"), any(), any(), eq(failedJobId), eq(1L), eq("tok-f1")))
                .thenReturn(1);
        when(checkpoints.findLatestReusableFailedJobId(ownerId, videoId, 1L, digest, failedJobId)).thenReturn(null);

        AtomicInteger asrCalls = new AtomicInteger(0);
        when(asr.transcribe(any(Path.class), any(Duration.class), any(BooleanSupplier.class), anyLong(), eq(true)))
                .thenAnswer(inv -> {
                    int n = asrCalls.incrementAndGet();
                    if (n == 1) {
                        return new DeepgramAsr.Result(
                                List.of(new DeepgramAsr.Segment("seg-00001", 1_000L, 5_000L, "第一窗口讲解", "speaker-0", 0, 0.95)),
                                "{}", "deepgram", "nova-3", "{}", 1, 1_200_000L, "req-win0");
                    }
                    if (n == 2) {
                        throw new DeepgramAsr.Failure("ASR_TIMEOUT", 2);
                    }
                    return new DeepgramAsr.Result(
                            List.of(new DeepgramAsr.Segment("seg-00001", 10_000L, 15_000L, "第二窗口讲解", "speaker-0", 0, 0.95)),
                            "{}", "deepgram", "nova-3", "{}", 1, 1_205_000L, "req-win1");
                });

        PublicVideoNarration narration = new PublicVideoNarration(
                db, tx, objects, probe, temps, leases, asr, MAPPER, mock(PolicySnapshots.class),
                fakeFfmpeg.toString(), null, null, null, ledger, new SegmentedNarrationPlanner(), checkpoints, true);

        narration.execute(claim1);

        // 验证 FAILED 后保留了窗口 0 的 COMPLETED checkpoint，清理了窗口 1 的 UNKNOWN 行
        verify(checkpoints).clearIncomplete(failedJobId, PublicVideoNarration.OPERATION);
        verify(checkpoints, never()).clear(failedJobId, PublicVideoNarration.OPERATION);
        assertEquals(1, checkpoints.loadCompleted(failedJobId, PublicVideoNarration.OPERATION).size());
        assertTrue(cpStore.get(failedJobId).containsKey(0));
        assertFalse(cpStore.get(failedJobId).containsKey(1));

        // Step 2: 新提交任务 job-2 复用 job-1 已验签的窗口 0，仅调 1 次 ASR 完成窗口 1
        JobLease.Claim claim2 = new JobLease.Claim(
                retryJobId, 1L, "tok-r2", "public-video/v/long", sourceHash, 1L, Duration.ofMinutes(20));
        when(leases.renew(eq(claim2), eq(JobLease.Subject.PUBLIC_VIDEO))).thenReturn(true);
        AtomicReference<String> publishedJob2 = new AtomicReference<>();
        when(leases.publish(eq(claim2), anyString(), eq(JobLease.Subject.PUBLIC_VIDEO))).thenAnswer(inv -> {
            publishedJob2.set(inv.getArgument(1));
            return true;
        });
        when(db.queryForMap(contains("FROM pf_job j"), eq(retryJobId))).thenReturn(Map.of(
                "media_id", videoId, "owner_id", ownerId, "request_digest", digest, "duration_ms", courseDurationMs));
        when(db.queryForList(contains("FROM pf_job WHERE id=? FOR UPDATE"), eq(retryJobId)))
                .thenReturn(List.of(Map.of(
                        "status", "RUNNING", "epoch", 1L, "claim_token", "tok-r2",
                        "cancel_requested", false, "live", 1, "deadline_live", 1)));
        when(checkpoints.findLatestReusableFailedJobId(ownerId, videoId, 1L, digest, retryJobId))
                .thenReturn(failedJobId);

        narration.execute(claim2);

        assertEquals(3, asrCalls.get(), "job-2 must reuse window 0 and only invoke ASR for window 1");
        assertNotNull(publishedJob2.get());
        JsonNode done = MAPPER.readTree(publishedJob2.get());
        assertTrue(done.at("/window_stages/0/reused").asBoolean());
        assertEquals("COMMITTED", done.at("/window_stages/0/ledger_state").asText());
        assertEquals("req-win0", done.at("/window_stages/0/provider_request_id").asText());
        assertFalse(done.at("/window_stages/1/reused").asBoolean());
        assertEquals("req-win1", done.at("/window_stages/1/provider_request_id").asText());
        assertEquals(1, done.at("/call_ledger_summary/reused_windows").asInt());

        // Step 3: 验证 PipelineCheckpointStore.pruneTerminatedNarrations() 的 24 小时保留 SQL 语义
        JdbcTemplate pruneDb = mock(JdbcTemplate.class);
        when(pruneDb.queryForList(contains("INTERVAL 24 HOUR"), eq(String.class)))
                .thenReturn(List.of("job-old-failed"));
        when(pruneDb.queryForList(contains("c.status<>'COMPLETED'"), eq(String.class)))
                .thenReturn(List.of("job-recent-failed"));
        new PipelineCheckpointStore(pruneDb).pruneTerminatedNarrations();
        verify(pruneDb).update(contains("DELETE FROM pf_pipeline_checkpoint WHERE stage='VIDEO_ASR' AND job_id IN"),
                eq("job-old-failed"));
        verify(pruneDb).update(contains("status<>'COMPLETED' AND job_id IN"),
                eq("job-recent-failed"));
    }

    @Test
    void autoIndexNarrationUnitsAppliesQuotableOriginWhitelistSql() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(anyString(), eq("vid-wl"), eq(2L))).thenReturn(List.of());
        PublicVideoNarration narration = new PublicVideoNarration(
                db, passThroughTransaction(), mock(ObjectStore.class), mock(Probe.class), mock(ProbeTempFiles.class),
                mock(JobLease.class), mock(DeepgramAsr.class), MAPPER, mock(PolicySnapshots.class),
                "ffmpeg", () -> {}, null, null, mock(LocalHybridVectorRetriever.class));

        narration.autoIndexNarrationUnits("vid-wl", 2L);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(db).queryForList(sqlCaptor.capture(), eq("vid-wl"), eq(2L));
        assertTrue(sqlCaptor.getValue().contains(VideoSegmentOrigin.QUOTABLE_SQL),
                "autoIndexNarrationUnits must filter by VideoSegmentOrigin.QUOTABLE_SQL");
    }

    @Test
    void segmentedNarrationPlannerTightensCrossWindowDedupBoundaries() {
        SegmentedNarrationPlanner planner = new SegmentedNarrationPlanner();
        List<TranscriptionWindow> windows = List.of(
                new TranscriptionWindow(0, 0L, 1_200_000L, 0L),
                new TranscriptionWindow(1, 1_195_000L, 2_400_000L, 5_000L));

        // 1. 无时间重叠且相隔 800ms（大于收紧后的 500ms 容差，旧版 1500ms 会误删）的相邻短句必须保留
        List<MergedSegment> adjacentShort = planner.mergeWindowSegments(windows, List.of(
                new TimedUtterance(0, 1_196_000L, 1_196_500L, "好的"),
                new TimedUtterance(1, 1_196_800L, 1_197_200L, "好的")));
        assertEquals(2, adjacentShort.size(), "non-overlapping short utterances >500ms apart must not be dropped");

        // 1b. 真实重叠区内无时间重叠但在收紧容差内（|cur.start - prev.start| <= 500ms 且 cur.start < prev.end + 250ms）的完全一致句应去重
        List<MergedSegment> tightToleranceDup = planner.mergeWindowSegments(windows, List.of(
                new TimedUtterance(0, 1_196_000L, 1_196_300L, "好的"),
                new TimedUtterance(1, 1_196_450L, 1_196_750L, "好的")));
        assertEquals(1, tightToleranceDup.size(), "exact duplicate within tight 500ms/250ms tolerance should deduplicate");

        // 2. 包含关系但较短句长度比 < 0.6（4 / 17 = 0.235），即使 timeOverlapRatio >= 0.65（1500/1700=0.88）也不能误删独立短句
        List<MergedSegment> shortContained = planner.mergeWindowSegments(windows, List.of(
                new TimedUtterance(0, 1_196_000L, 1_198_000L, "接下来我们推导分布式一致性的核心定理"),
                new TimedUtterance(1, 1_196_500L, 1_198_200L, "核心定理")));
        assertEquals(2, shortContained.size(), "short utterance with length ratio < 0.6 must not be deduplicated");
        assertEquals("核心定理", shortContained.get(1).text());

        // 3. 落在非重叠区的跨窗句子不能触发跨窗去重
        List<TranscriptionWindow> disjointWindows = List.of(
                new TranscriptionWindow(0, 0L, 100_000L, 0L),
                new TranscriptionWindow(1, 100_000L, 200_000L, 0L));
        List<MergedSegment> noOverlapZone = planner.mergeWindowSegments(disjointWindows, List.of(
                new TimedUtterance(0, 99_600L, 100_000L, "重复短句"),
                new TimedUtterance(1, 100_050L, 100_500L, "重复短句")));
        assertEquals(2, noOverlapZone.size(), "disjoint windows have no overlap zone and must not deduplicate");

        // 4. 真实重叠区内且满足 timeOverlapRatio >= 0.65 且长度比 >= 0.6 的边界截断句仍正确去重
        List<MergedSegment> trueDuplicate = planner.mergeWindowSegments(windows, List.of(
                new TimedUtterance(0, 1_196_000L, 1_200_000L, "接下来看最左前缀匹配"),
                new TimedUtterance(1, 1_196_100L, 1_203_000L, "接下来看最左前缀匹配原则如何生效。")));
        assertEquals(1, trueDuplicate.size());
        assertEquals("接下来看最左前缀匹配原则如何生效。", trueDuplicate.getFirst().text());
    }

    // ------------------------------------------------------------------ 5. VideoQaService 账本对齐

    @Test
    void videoQaServiceAlignsLedgerWithJobIdEpochRecoverBeforeRetryLeaseRenewAndSettleCheck() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        JobLease leases = mock(JobLease.class);
        AgentService bridge = mock(AgentService.class);
        PolicySnapshots policies = mock(PolicySnapshots.class);
        VideoSearchService search = mock(VideoSearchService.class);
        VideoQaDraft draft = mock(VideoQaDraft.class);
        DurableCallLedgerService ledger = mock(DurableCallLedgerService.class);

        String jobId = "qa-job-s30-1";
        long ownerId = 77L;
        long epoch = 3L;
        JobLease.Claim claim = new JobLease.Claim(
                jobId, epoch, "qa-tok-3", "public-video/v1/1", "a".repeat(64), 1L, Duration.ofMinutes(3));

        when(policies.operationForMode("video-qa")).thenReturn("VIDEO_QA");
        when(policies.liveMode("video-qa")).thenReturn(false);
        when(policies.toolForOperation("VIDEO_QA")).thenReturn("read_video_units");
        VideoQaExecutionPolicy execPolicy = mock(VideoQaExecutionPolicy.class);
        when(execPolicy.maxQueryCalls()).thenReturn(2);
        when(execPolicy.wire()).thenReturn(Map.of("max_model_requests", 8));
        PolicySnapshots.VideoQaBound bound = new PolicySnapshots.VideoQaBound(
                execPolicy, "p".repeat(64), "pf-scripted", "pf-scripted", Instant.now().plusSeconds(120));
        when(policies.videoQa(jobId)).thenReturn(bound);

        when(leases.claim(jobId, JobLease.Subject.VIDEO_QA)).thenReturn(claim);
        when(leases.renew(claim, JobLease.Subject.VIDEO_QA)).thenReturn(true);
        when(leases.fail(eq(claim), anyString(), eq(JobLease.Subject.VIDEO_QA))).thenReturn(true);

        Map<String, Object> inputRow = new LinkedHashMap<>();
        inputRow.put("owner_id", ownerId);
        inputRow.put("media_id", "vid-qa-1");
        inputRow.put("media_version", 1L);
        inputRow.put("evidence_revision", 1L);
        inputRow.put("current_revision", 1L);
        inputRow.put("content_sha256", "a".repeat(64));
        inputRow.put("thread_id", "00000000-0000-0000-0000-000000000001");
        inputRow.put("turn_no", 1);
        inputRow.put("question", "什么是索引下推？");
        when(db.queryForList(contains("FROM pf_job j JOIN pf_public_video v"), eq(jobId)))
                .thenReturn(List.of(inputRow));
        when(db.queryForList(contains("SELECT id FROM pf_job WHERE id=? AND epoch=?"), eq(jobId), eq(epoch), eq("qa-tok-3")))
                .thenReturn(List.of(Map.of("id", jobId)));

        AtomicReference<String> capturedAttempt = new AtomicReference<>();
        when(ledger.prepareCall(eq(ownerId), eq("VIDEO_QA"), eq(jobId), anyString(), eq(epoch), eq(1L),
                anyString(), eq("pf-scripted"), eq("pf-scripted"))).thenAnswer(inv -> {
            capturedAttempt.set(inv.getArgument(3));
            return "qa-call-1";
        });
        when(ledger.markDispatching(eq("qa-call-1"), anyString(), eq(epoch), eq(Duration.ofSeconds(30))))
                .thenReturn(true);
        when(ledger.renewLease(eq("qa-call-1"), anyString(), eq(epoch), eq(Duration.ofSeconds(30))))
                .thenReturn(true);

        JsonNode outcome = MAPPER.readTree("""
                {
                  "provider":"pf-scripted",
                  "model":"pf-scripted",
                  "response_model":"pf-scripted-v1",
                  "usage":{"input":100,"output":50,"total":150},
                  "runtime_metrics":{"ttft_ms":12,"total_ms":85}
                }
                """);
        when(bridge.invoke(any(JsonNode.class), eq(claim), any(BooleanSupplier.class))).thenAnswer(inv -> {
            BooleanSupplier renew = inv.getArgument(2);
            assertTrue(renew.getAsBoolean(), "combined renew callback must renew both job lease and ledger lease");
            return outcome;
        });

        // 当 stageResult 返回 false 时，必须拒绝发布并失败结算
        when(ledger.stageResult(eq("qa-call-1"), anyString(), eq(epoch), eq("REPORTED"),
                eq(100L), eq(50L), eq(150L), eq("pf-scripted-v1"), eq(12), eq(85)))
                .thenReturn(false);

        VideoQaService service = new VideoQaService(
                db, tx, MAPPER, leases, bridge, policies, search, draft,
                "fixed-dsh", "video-qa", "success", true, 180, 24_000, 5, 3,
                null, null, null, false, ledger);
        WebServer webServer = mock(WebServer.class);
        when(webServer.getPort()).thenReturn(18080);
        WebServerInitializedEvent event = mock(WebServerInitializedEvent.class);
        when(event.getWebServer()).thenReturn(webServer);
        service.onWebServerReady(event);

        service.run(jobId);

        assertNotNull(capturedAttempt.get());
        InOrder order = inOrder(ledger, bridge);
        order.verify(ledger).recoverBeforeRetry(jobId, ownerId, "VIDEO_QA");
        order.verify(ledger).prepareCall(eq(ownerId), eq("VIDEO_QA"), eq(jobId), eq(capturedAttempt.get()),
                eq(epoch), eq(1L), anyString(), eq("pf-scripted"), eq("pf-scripted"));
        order.verify(ledger).markDispatching("qa-call-1", capturedAttempt.get(), epoch, Duration.ofSeconds(30));
        order.verify(bridge).invoke(any(JsonNode.class), eq(claim), any(BooleanSupplier.class));
        order.verify(ledger).renewLease("qa-call-1", capturedAttempt.get(), epoch, Duration.ofSeconds(30));
        order.verify(ledger).stageResult("qa-call-1", capturedAttempt.get(), epoch, "REPORTED",
                100L, 50L, 150L, "pf-scripted-v1", 12, 85);
        verify(ledger, never()).commitCall(anyString(), anyString(), anyLong(), anyLong());
        verify(leases).fail(eq(claim), eq("QA_FAILED"), eq(JobLease.Subject.VIDEO_QA));
        verify(db).update(contains("UPDATE pf_video_qa_turn SET status='FAILED'"), eq(jobId));

        // 当 stageResult=true 但 commitCall=false 时，同样不得发布
        when(ledger.stageResult(eq("qa-call-1"), anyString(), eq(epoch), eq("REPORTED"),
                eq(100L), eq(50L), eq(150L), eq("pf-scripted-v1"), eq(12), eq(85)))
                .thenReturn(true);
        when(ledger.commitCall(eq("qa-call-1"), anyString(), eq(epoch), eq(1L))).thenReturn(false);

        service.run(jobId);

        verify(ledger, times(1)).commitCall(eq("qa-call-1"), anyString(), eq(epoch), eq(1L));
        verify(leases, times(2)).fail(eq(claim), eq("QA_FAILED"), eq(JobLease.Subject.VIDEO_QA));
        verify(db, never()).update(contains("SET status='SUCCEEDED'"), any(), any(), any());
    }

    // ------------------------------------------------------------------ Helpers

    private static Path createFakeFfmpegScript(Path script) throws IOException {
        if (java.io.File.separatorChar == '\\') {
            return Files.writeString(script.resolveSibling(script.getFileName() + ".cmd"), """
                    @echo off
                    :args
                    if "%~2"=="" goto output
                    shift
                    goto args
                    :output
                    > "%~1" echo RIFF....WAVEfmt
                    """);
        }
        Files.writeString(script, """
                #!/bin/sh
                for arg in "$@"; do
                  last="$arg"
                done
                printf 'RIFF....WAVEfmt ' > "$last"
                """);
        script.toFile().setExecutable(true);
        return script;
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static String manifest(String... chunks) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String chunk : chunks) {
            digest.update(HexFormat.of().parseHex(sha256(chunk.getBytes(StandardCharsets.UTF_8))));
        }
        return HexFormat.of().formatHex(digest.digest());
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

    private static JdbcTemplate inMemoryUploadDb(Map<String, Map<String, Object>> store) {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(contains("FROM pf_user WHERE id=? FOR UPDATE"), anyLong()))
                .thenReturn(List.of(Map.of("id", 1L)));
        when(db.queryForList(contains("AS active_count"), anyLong()))
                .thenReturn(List.of(Map.of("active_count", 0, "active_bytes", 0L)));
        when(db.update(contains("INSERT INTO pf_upload_session"),
                anyString(), anyLong(), anyString(), anyString(), anyLong(), anyInt(), anyInt(),
                anyString(), anyInt(), any(), any())).thenAnswer(inv -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("upload_id", inv.getArgument(1));
            row.put("owner_id", inv.getArgument(2));
            row.put("filename", inv.getArgument(3));
            row.put("content_type", inv.getArgument(4));
            row.put("total_size", inv.getArgument(5));
            row.put("chunk_size", inv.getArgument(6));
            row.put("total_chunks", inv.getArgument(7));
            row.put("manifest_sha256", inv.getArgument(8));
            row.put("received_chunks_json", "[]");
            row.put("content_sha256", null);
            row.put("fence_token", 1L);
            row.put("status", "OPEN");
            row.put("media_id", null);
            row.put("public_title", inv.getArgument(10));
            row.put("public_rights_confirmed_at", null);
            row.put("video_id", null);
            row.put("is_expired", 0);
            store.put(String.valueOf(row.get("upload_id")), row);
            return 1;
        });
        when(db.queryForList(contains("FROM pf_upload_session WHERE upload_id=? AND owner_id=?"),
                anyString(), anyLong())).thenAnswer(inv -> {
            Map<String, Object> row = store.get(inv.<String>getArgument(1));
            if (row == null || ((Number) row.get("owner_id")).longValue() != ((Number) inv.getArgument(2)).longValue()) {
                return List.of();
            }
            return List.of(new LinkedHashMap<>(row));
        });
        when(db.update(contains("SET received_chunks_json=?"),
                anyString(), anyString(), anyLong(), anyLong())).thenAnswer(inv -> {
            Map<String, Object> row = store.get(inv.<String>getArgument(2));
            if (row == null) return 0;
            row.put("received_chunks_json", inv.getArgument(1));
            row.put("fence_token", ((Number) row.get("fence_token")).longValue() + 1L);
            return 1;
        });
        when(db.update(contains("SET status='MERGING'"),
                anyLong(), anyString(), anyLong(), anyLong())).thenAnswer(inv -> {
            Map<String, Object> row = store.get(inv.<String>getArgument(2));
            if (row == null) return 0;
            row.put("status", "MERGING");
            row.put("fence_token", ((Number) row.get("fence_token")).longValue() + 1L);
            return 1;
        });
        when(db.update(contains("SET status='FAILED'"),
                anyString(), anyLong(), anyLong())).thenAnswer(inv -> {
            Map<String, Object> row = store.get(inv.<String>getArgument(1));
            if (row != null) row.put("status", "FAILED");
            return 1;
        });
        return db;
    }
}
