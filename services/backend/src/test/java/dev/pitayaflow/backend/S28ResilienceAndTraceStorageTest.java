package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import dev.pitayaflow.backend.trace.TraceStudioService;
import dev.pitayaflow.backend.upload.ChunkUploadService;
import dev.pitayaflow.backend.upload.HttpImportFetcher;
import dev.pitayaflow.backend.upload.LinkImportService;
import dev.pitayaflow.backend.upload.LinkImportWorker;
import io.minio.MinioClient;
import io.minio.RemoveBucketArgs;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class S28ResilienceAndTraceStorageTest {
    private static final String URL = "https://ocw.mit.edu/courses/sample.mp3";
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path temp;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private ObjectStore objects;
    private ArtifactCleanupService cleanup;
    private long owner;

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource(System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        objects = new ObjectStore(System.getenv("PF_MINIO_ENDPOINT"), System.getenv("PF_MINIO_ACCESS_KEY"),
                System.getenv("PF_MINIO_SECRET_KEY"), System.getenv("PF_MINIO_BUCKET"));
        cleanup = new ArtifactCleanupService(db, tx, objects);
        String username = "s28_" + UUID.randomUUID().toString().substring(0, 12);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,'test','USER')", username);
        owner = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, username);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (owner == 0) return;
        for (String key : db.queryForList("SELECT object_key FROM pf_artifact_write WHERE owner_id=? "
                + "UNION SELECT object_key FROM pf_attempt_trace WHERE owner_id=?", String.class, owner, owner)) {
            objects.remove(key);
            db.update("DELETE FROM pf_media_cleanup WHERE object_key=?", key);
        }
        db.update("DELETE FROM pf_artifact_write WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_attempt_metrics WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_attempt_trace WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_link_import WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_upload_session WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_job WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_media WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_user WHERE id=?", owner);
    }

    @Test
    void stagingScanSkipsLiveSessionsAndRecoversObjectsWithoutBindingsAcrossPages() throws Exception {
        // A zero-TTL sweep must only see this test's objects.
        String bucket = "s28-staging-" + UUID.randomUUID();
        var client = MinioClient.builder().endpoint(System.getenv("PF_MINIO_ENDPOINT"))
                .credentials(System.getenv("PF_MINIO_ACCESS_KEY"), System.getenv("PF_MINIO_SECRET_KEY")).build();
        var objects = new ObjectStore(client, client, bucket);
        var uploads = new ChunkUploadService(db, tx, mapper, objects, mock(MediaService.class), cleanup,
                temp, ChunkUploadService.MAX_TOTAL_SIZE, true);
        var worker = new ObjectReconcileWorker(null, null, uploads, objects, db);
        String live = (String) uploads.initSession(owner, "sample.wav", "audio/wav", 4, 4, "a".repeat(64)).get("upload_id");
        String activeKey = "upload-staging/" + live + "/chunk-0-" + "a".repeat(64) + ".part";
        String orphanKey = "upload-staging/z" + UUID.randomUUID() + "/chunk-0-" + "b".repeat(64) + ".part";
        try {
            objects.putBytes(activeKey, new byte[4]);
            objects.putBytes(orphanKey, new byte[8]);
            var first = objects.listPrefix("upload-staging/", 1);
            assertEquals(1, first.size());
            assertEquals(activeKey, first.getFirst().key());
            assertEquals(4, first.getFirst().sizeBytes());
            assertEquals(0, worker.reapOrphanRemoteStagingObjects(Duration.ofDays(1), 10));
            assertEquals(0, worker.reapOrphanRemoteStagingObjects(Duration.ZERO, 1));
            assertEquals(1, worker.reapOrphanRemoteStagingObjects(Duration.ZERO, 1));
            assertTrue(objects.listPrefix(orphanKey, 1).isEmpty());
            assertEquals(4, objects.size(activeKey));
            db.update("UPDATE pf_upload_session SET status='MERGING' WHERE upload_id=?", live);
            assertEquals(0, worker.reapOrphanRemoteStagingObjects(Duration.ZERO, 10));
            assertEquals(0, worker.reapOrphanRemoteStagingObjects(Duration.ZERO, 10));
            assertEquals(4, objects.size(activeKey));
            db.update("UPDATE pf_upload_session SET status='FAILED' WHERE upload_id=?", live);
            assertEquals(1, worker.reapOrphanRemoteStagingObjects(Duration.ZERO, 10));
            assertEquals(0, worker.reapOrphanRemoteStagingObjects(Duration.ZERO, 10));
            assertTrue(objects.listPrefix(activeKey, 1).isEmpty());
        } finally {
            objects.remove(activeKey);
            objects.remove(orphanKey);
            client.removeBucket(RemoveBucketArgs.builder().bucket(bucket).build());
        }
    }

    @Test
    void expiredLeaseReapsOnlyStaleMergeTemps() throws Exception {
        var uploads = new ChunkUploadService(db, tx, mapper, temp);
        var worker = new ObjectReconcileWorker(null, null, uploads, objects, db);
        String id = (String) uploads.initSession(owner, "sample.wav", "audio/wav", 4, 4, "a".repeat(64)).get("upload_id");
        var dir = Files.createDirectories(uploads.sessionDirectory(id));
        var stale = Files.createFile(dir.resolve("merged.old.tmp"));
        var recent = Files.createFile(dir.resolve("merged.new.tmp"));
        var part = Files.createFile(dir.resolve("chunk-0.part"));
        Files.setLastModifiedTime(stale, FileTime.from(Instant.now().minusSeconds(600)));
        db.update("UPDATE pf_upload_session SET status='MERGING',merge_lease_until=DATE_ADD(NOW(3), INTERVAL 1 MINUTE) "
                + "WHERE upload_id=?", id);
        worker.reapStaleMergeFiles();
        assertTrue(Files.exists(stale));
        db.update("UPDATE pf_upload_session SET merge_lease_until=DATE_SUB(NOW(3), INTERVAL 1 MINUTE) WHERE upload_id=?", id);
        worker.reapStaleMergeFiles();
        assertFalse(Files.exists(stale));
        assertTrue(Files.exists(recent));
        assertTrue(Files.exists(part));
    }

    @Test
    void guardSurvivesAsyncWritesMetricsRefreshAndLegacyObjectFallback() throws Exception {
        var attempts = new AttemptTraceService(db, objects, mapper);
        var studio = new TraceStudioService(db, mapper, attempts);
        String id = UUID.randomUUID().toString();
        List<Map<String, Object>> spans = List.of(Map.of("type", "gate", "name", "security_guard",
                "status", "blocked", "error_code", "SECURITY_GUARD_BLOCKED"));
        studio.cacheInlineSpans(owner, id, "companion", spans);
        var input = new TraceStudioService.AttemptMetricsInput(id, owner, " companion-chat ", null, 34L,
                null, null, null, null, "UNREPORTED", Map.of("system", 19));
        studio.recordMetrics(input);
        assertBlocked(new TraceStudioService(db, mapper, attempts), id);
        attempts.recordInlineSpans(id, null, owner, "companion", spans);
        var fresh = new TraceStudioService(db, mapper, attempts);
        fresh.recordMetrics(input);
        assertEquals("COMPANION_CHAT", db.queryForObject("SELECT scenario FROM pf_attempt_metrics WHERE attempt_id=?", String.class, id));
        assertEquals(0, db.queryForObject("SELECT error_count FROM pf_attempt_trace WHERE attempt_id=?", Integer.class, id));
        assertBlocked(new TraceStudioService(db, mapper, null), id);
        db.update("UPDATE pf_attempt_metrics SET scenario='companion-chat',context_breakdown_json=? WHERE attempt_id=?",
                "{\"system\":19}", id);
        assertBlocked(new TraceStudioService(db, mapper, attempts), id);
    }

    private void assertBlocked(TraceStudioService studio, String id) throws Exception {
        var run = studio.listRecent(owner).getFirst();
        assertEquals("BLOCKED", run.get("status"));
        assertEquals("COMPANION_CHAT", run.get("scenario"));
        JsonNode detail = mapper.valueToTree(studio.getDetail(owner, id));
        assertEquals("BLOCKED", detail.path("status").asText());
        assertEquals(19, detail.at("/context_breakdown/total_context_tokens").asInt());
        assertEquals(1, detail.at("/context_breakdown/segments").size());
        var stats = studio.analytics(owner);
        assertEquals(1, stats.get("blocked_count"));
        assertEquals(0.0, stats.get("success_rate"));
        JsonNode diff = mapper.valueToTree(studio.compare(owner, id, id));
        assertEquals("BLOCKED", diff.at("/candidate/status").asText());
        assertEquals("DESCRIPTIVE_ONLY", diff.at("/diff/verdict").asText());
    }

    @Test
    void fileTraceAndSlotMetricsRetainIndependentScenarioAndOutcome() throws Exception {
        var studio = new TraceStudioService(db, mapper, null);
        var attempts = new AttemptTraceService(db, objects, mapper, studio);
        String id = UUID.randomUUID().toString();
        String job = UUID.randomUUID().toString();
        String media = UUID.randomUUID().toString();
        db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,content_version,kind,status) "
                + "VALUES(?,?,?,?,?,100,1,'WAV','ACTIVE')", media, owner, "s28/" + media, "test.wav", "a".repeat(64));
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at) "
                + "VALUES(?,?,?,1,'AGENT',?,?,'SUCCEEDED',DATE_ADD(NOW(3),INTERVAL 10 MINUTE))",
                job, owner, media, id, "a".repeat(64));
        Path file = Files.writeString(temp.resolve("agent.jsonl"), """
                {"kind":"meta","scenario":"interview-review"}
                {"seq":1,"type":"tool","status":"interrupted","error_code":"TOOL_RESULT_MISSING"}
                """);
        attempts.record(id, job, owner, file);
        studio.recordMetrics(new TraceStudioService.AttemptMetricsInput(id, owner, "interview-review", null, 100L,
                8, 4, 0, null, "REPORTED", Map.of("tools", 8), "interview-review", null, null, null));
        var run = studio.listRecent(owner).getFirst();
        assertEquals("interview-review", run.get("model_slot"));
        assertEquals("INTERVIEW_REVIEW", run.get("scenario"));
        assertEquals("INCOMPLETE", run.get("status"));
        assertEquals(1, studio.analytics(owner).get("incomplete_count"));
        var detail = new TraceStudioService(db, mapper, attempts).getDetail(owner, id);
        assertEquals("INCOMPLETE", detail.get("status"));
        assertEquals(1, detail.get("executed_tool_calls"));
    }

    @SuppressWarnings("unchecked")
    private HttpImportFetcher fetcher(InputStream body, ObjectStore store) throws Exception {
        var guard = mock(OutboundUrlGuard.class);
        when(guard.validate(URI.create(URL))).thenReturn(URI.create(URL));
        var outbound = mock(OutboundHttpGateway.class);
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(body);
        when(outbound.<InputStream>send(any(), any(), any())).thenReturn(response);
        var inspector = mock(MediaService.class);
        when(inspector.inspectUpload(any(), anyLong())).thenReturn(new MediaService.UploadMetadata("MP3", 1000));
        return new HttpImportFetcher(db, store, inspector, guard, outbound, 0, 30_000, cleanup);
    }

    @Test
    void cancelledReadAndLostClaimAfterPutLeaveNoActiveMediaAndSweepRetriesFailedRemoval() throws Exception {
        var imports = new LinkImportService(db, tx, null, LinkImportService.DEFAULT_ALLOWED_HOSTS);
        String first = (String) imports.submit(owner, URL, null, true).get("id");
        var body = new ByteArrayInputStream(new byte[1024 * 1024]) {
            @Override public int read(byte[] buf, int off, int len) {
                int count = super.read(buf, off, len);
                if (pos == 256 * 1024) imports.cancel(owner, first);
                return count;
            }
        };
        var store = spy(objects);
        assertFalse(new LinkImportWorker(db, fetcher(body, store), imports).processNextDue());
        assertEquals("CANCELLED", imports.get(owner, first).get("status"));
        assertEquals(768 * 1024, body.available());
        verify(store, never()).put(any(), any());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_artifact_write WHERE owner_id=?", Integer.class, owner));

        String second = (String) imports.submit(owner, URL, null, true).get("id");
        doAnswer(call -> {
            call.callRealMethod();
            imports.cancel(owner, second);
            return null;
        }).when(store).put(anyString(), any());
        doThrow(new IOException("synthetic outage")).when(store).remove(anyString());
        assertFalse(new LinkImportWorker(db, fetcher(new ByteArrayInputStream(new byte[12]), store), imports).processNextDue());
        assertEquals("CANCELLED", imports.get(owner, second).get("status"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_media WHERE owner_id=?", Integer.class, owner));
        String key = db.queryForObject("SELECT object_key FROM pf_artifact_write WHERE owner_id=? AND status='PENDING'",
                String.class, owner);
        assertEquals(12L, objects.size(key));
        db.update("UPDATE pf_artifact_write SET expires_at=DATE_SUB(NOW(3),INTERVAL 1 SECOND) WHERE owner_id=?", owner);
        assertTrue(cleanup.sweepExpiredPendingWrites() > 0);
        assertTrue(cleanup.processDueCleanups() > 0);
        assertTrue(objects.listPrefix(key, 1).isEmpty());
        assertEquals("EXPIRED", db.queryForObject("SELECT status FROM pf_artifact_write WHERE owner_id=?", String.class, owner));
    }

    @Test
    void sweptWriteRollsBackImportSettlementAndCannotBecomeAnActiveReference() throws Exception {
        var imports = new LinkImportService(db, tx, null, LinkImportService.DEFAULT_ALLOWED_HOSTS);
        var id = (String) imports.submit(owner, URL, null, true).get("id");
        var store = spy(objects);
        doAnswer(call -> {
            call.callRealMethod();
            db.update("UPDATE pf_artifact_write SET expires_at=DATE_SUB(NOW(3),INTERVAL 1 SECOND) WHERE owner_id=?", owner);
            cleanup.sweepExpiredPendingWrites();
            cleanup.processDueCleanups();
            return null;
        }).when(store).put(anyString(), any());
        var worker = new LinkImportWorker(db, fetcher(new ByteArrayInputStream(new byte[12]), store), imports);
        assertTrue(worker.processNextDue());
        var result = imports.get(owner, id);
        assertEquals("FAILED", result.get("status"));
        assertNull(result.get("media_id"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_media WHERE owner_id=?", Integer.class, owner));
        String key = db.queryForObject("SELECT object_key FROM pf_artifact_write WHERE owner_id=? AND status='EXPIRED'",
                String.class, owner);
        assertTrue(objects.listPrefix(key, 1).isEmpty());
    }

    @Test
    void completedImportHasOneCommittedWriteAndOneMediaReference() throws Exception {
        var imports = new LinkImportService(db, tx, null, LinkImportService.DEFAULT_ALLOWED_HOSTS);
        var id = (String) imports.submit(owner, URL, null, true).get("id");
        var worker = new LinkImportWorker(db, fetcher(new ByteArrayInputStream(new byte[12]), objects), imports);
        assertTrue(worker.processNextDue());
        assertFalse(worker.processNextDue());
        var result = imports.get(owner, id);
        assertEquals("COMPLETED", result.get("status"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM pf_media m JOIN pf_artifact_write w "
                + "ON w.subject_id=m.id AND w.owner_id=m.owner_id AND w.object_key=m.object_key "
                + "WHERE m.owner_id=? AND m.id=? AND w.status='COMMITTED' AND w.subject_kind='LINK_IMPORT'",
                Integer.class, owner, result.get("media_id")));
    }

    @Test
    void chunkUploadEnforcesPerUserOpenSessionAndByteQuotasAndTracksRemoteChunkIntent() throws Exception {
        var mediaInspector = mock(MediaService.class);
        var uploads = new ChunkUploadService(db, tx, mapper, objects, mediaInspector, cleanup, null,
                temp, ChunkUploadService.MAX_TOTAL_SIZE, true, 16, 4, 1, 2, 1024L);
        String manifest = "c".repeat(64);
        String first = (String) uploads.initSession(owner, "a.mp4", "video/mp4", 600, 600, manifest).get("upload_id");
        // Cumulative open bytes cap (600 + 500 > 1024) must reject with 429 TOO_MANY_REQUESTS.
        ApiError bytesCap = assertThrows(ApiError.class, () ->
                uploads.initSession(owner, "b.mp4", "video/mp4", 500, 500, manifest));
        assertEquals(429, bytesCap.getStatusCode().value());

        String second = (String) uploads.initSession(owner, "b.mp4", "video/mp4", 400, 400, manifest).get("upload_id");
        // Active open session count cap (2 >= 2) must reject with 429 TOO_MANY_REQUESTS.
        ApiError countCap = assertThrows(ApiError.class, () ->
                uploads.initSession(owner, "c.mp4", "video/mp4", 16, 16, manifest));
        assertEquals(429, countCap.getStatusCode().value());

        // Remote chunk staging registers and commits a pf_artifact_write intent row.
        byte[] payload = new byte[400];
        uploads.uploadChunk(owner, second, 0, new ByteArrayInputStream(payload), payload.length);
        assertEquals(1, db.queryForObject(
                "SELECT COUNT(*) FROM pf_artifact_write WHERE owner_id=? AND subject_kind='UPLOAD_CHUNK' "
                        + "AND subject_id=? AND status='COMMITTED'",
                Integer.class, owner, second));
        uploads.abortSession(owner, first);
        uploads.abortSession(owner, second);
    }
}
