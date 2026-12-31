package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.pitayaflow.backend.resilience.ActiveTasksController;
import dev.pitayaflow.backend.resilience.ActiveTasksService;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import dev.pitayaflow.backend.resilience.QuotaGuardService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class ResilienceServicesTest {

    @Test
    void quotaGuardEnforcesPerUserLimitAndRefundsExactTicket() {
        QuotaGuardService guard = new QuotaGuardService(null, 2, 5);
        QuotaGuardService.Reservation first = guard.reserve(101L, "review");
        QuotaGuardService.Reservation second = guard.reserve(101L, "review");
        assertNotNull(first.ticket());
        assertNotNull(second.ticket());

        ApiError userLimit = assertThrows(ApiError.class, () -> guard.reserve(101L, "review"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, userLimit.getStatusCode());

        // Refunding null or refunding the same ticket twice must not over-refund another ticket's slot.
        guard.refund(null);
        guard.refund(first);
        guard.refund(first);

        QuotaGuardService.Reservation replacement = guard.reserve(101L, "review");
        assertNotNull(replacement.ticket());
        ApiError limitedAgain = assertThrows(ApiError.class, () -> guard.reserve(101L, "review"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, limitedAgain.getStatusCode());
    }

    @Test
    void quotaGuardEnforcesGlobalLimitWith503AndRefundReleasesCapacity() {
        QuotaGuardService guard = new QuotaGuardService(null, 5, 2);
        QuotaGuardService.Reservation user1 = guard.reserve(1L, "qa");
        guard.reserve(2L, "qa");

        ApiError globalLimit = assertThrows(ApiError.class, () -> guard.reserve(3L, "qa"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, globalLimit.getStatusCode());

        guard.refund(user1);
        QuotaGuardService.Reservation user3 = guard.reserve(3L, "qa");
        assertNotNull(user3.ticket());

        ApiError globalLimitAgain = assertThrows(ApiError.class, () -> guard.reserve(4L, "qa"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, globalLimitAgain.getStatusCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void quotaGuardRedisPathHandlesReserveLimitsAndRefund() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(1L, -1L, -2L);
        QuotaGuardService guard = new QuotaGuardService(redis, 3, 10);

        QuotaGuardService.Reservation reservation = guard.reserve(7L, "Review");
        assertTrue(reservation.userKey().contains("pf:quota:review:u:7:"));
        assertTrue(reservation.globalKey().contains("pf:quota:review:g:"));

        ApiError perUser = assertThrows(ApiError.class, () -> guard.reserve(7L, "Review"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, perUser.getStatusCode());

        ApiError global = assertThrows(ApiError.class, () -> guard.reserve(8L, "Review"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, global.getStatusCode());

        guard.refund(reservation);
        verify(redis).execute(
                any(RedisScript.class),
                eq(List.of(reservation.userKey(), reservation.globalKey())),
                eq(reservation.ticket()));
    }

    @Test
    void queueAdmissionLocksLaneAndAdmitsReviewAndLinkImport() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        when(db.queryForList(contains("FROM pf_queue_admission WHERE lane=? FOR UPDATE"), eq("REVIEW")))
                .thenReturn(List.of(Map.of("max_global", 64, "max_per_user", 4)));
        when(db.queryForObject(contains("FROM pf_job WHERE operation=?"), eq(Integer.class), eq("REVIEW")))
                .thenReturn(12);
        when(db.queryForObject(contains("FROM pf_job WHERE owner_id=? AND operation=?"), eq(Integer.class), eq(9L), eq("REVIEW")))
                .thenReturn(1);

        when(db.queryForList(contains("FROM pf_queue_admission WHERE lane=? FOR UPDATE"), eq("LINK_IMPORT")))
                .thenReturn(List.of(Map.of("max_global", 64, "max_per_user", 6)));
        when(db.queryForObject(contains("FROM pf_link_import WHERE status IN"), eq(Integer.class)))
                .thenReturn(5);
        when(db.queryForObject(contains("FROM pf_link_import WHERE owner_id=?"), eq(Integer.class), eq(9L)))
                .thenReturn(2);

        QueueAdmissionService admission = new QueueAdmissionService(db, tx);

        QueueAdmissionService.CapacitySnapshot review = admission.checkAndAdmit(9L, "REVIEW");
        assertEquals("REVIEW", review.lane());
        assertEquals(12, review.activeGlobal());
        assertEquals(64, review.maxGlobal());
        assertEquals(1, review.activeUser());
        assertEquals(4, review.maxPerUser());

        QueueAdmissionService.CapacitySnapshot linkImport = admission.checkAndAdmit(9L, "LINK_IMPORT");
        assertEquals("LINK_IMPORT", linkImport.lane());
        assertEquals(5, linkImport.activeGlobal());
        assertEquals(2, linkImport.activeUser());

        verify(db).queryForList(contains("FOR UPDATE"), eq("REVIEW"));
        verify(db).queryForList(contains("FOR UPDATE"), eq("LINK_IMPORT"));
    }

    @Test
    void queueAdmissionRejectsOverUserGlobalUnsupportedAndMissingLane() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        QueueAdmissionService admission = new QueueAdmissionService(db, tx);

        ApiError badLane = assertThrows(ApiError.class, () -> admission.checkAndAdmit(1L, "UNKNOWN"));
        assertEquals(HttpStatus.BAD_REQUEST, badLane.getStatusCode());

        when(db.queryForList(contains("FOR UPDATE"), eq("TRANSCRIBE"))).thenReturn(List.of());
        ApiError missingLane = assertThrows(ApiError.class, () -> admission.checkAndAdmit(1L, "TRANSCRIBE"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, missingLane.getStatusCode());

        when(db.queryForList(contains("FOR UPDATE"), eq("VIDEO_QA")))
                .thenReturn(List.of(Map.of("max_global", 10, "max_per_user", 2)));
        when(db.queryForObject(contains("FROM pf_job WHERE operation=?"), eq(Integer.class), eq("VIDEO_QA")))
                .thenReturn(3);
        when(db.queryForObject(contains("FROM pf_job WHERE owner_id=?"), eq(Integer.class), eq(1L), eq("VIDEO_QA")))
                .thenReturn(2);
        ApiError userFull = assertThrows(ApiError.class, () -> admission.checkAndAdmit(1L, "VIDEO_QA"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, userFull.getStatusCode());

        when(db.queryForObject(contains("FROM pf_job WHERE operation=?"), eq(Integer.class), eq("VIDEO_QA")))
                .thenReturn(10);
        when(db.queryForObject(contains("FROM pf_job WHERE owner_id=?"), eq(Integer.class), eq(2L), eq("VIDEO_QA")))
                .thenReturn(0);
        ApiError globalFull = assertThrows(ApiError.class, () -> admission.checkAndAdmit(2L, "VIDEO_QA"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, globalFull.getStatusCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void activeTasksAggregatesJobsAndImportsSortedByActiveStatusThenUpdatedAt() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        Map<String, Object> completedJob = new LinkedHashMap<>();
        completedJob.put("id", "job-done");
        completedJob.put("subject_kind", "MEDIA");
        completedJob.put("media_id", "m-1");
        completedJob.put("media_version", 1);
        completedJob.put("operation", "REVIEW");
        completedJob.put("status", "COMPLETED");
        completedJob.put("cancel_requested", false);
        completedJob.put("failure_code", null);
        completedJob.put("created_at", "2026-12-24 10:00:00");
        completedJob.put("updated_at", "2026-12-24 10:05:00");

        Map<String, Object> runningJob = new LinkedHashMap<>();
        runningJob.put("id", "job-run");
        runningJob.put("subject_kind", "MEDIA");
        runningJob.put("media_id", "m-2");
        runningJob.put("media_version", 2);
        runningJob.put("operation", "TRANSCRIBE");
        runningJob.put("status", "RUNNING");
        runningJob.put("cancel_requested", false);
        runningJob.put("failure_code", null);
        runningJob.put("created_at", "2026-12-24 10:01:00");
        runningJob.put("updated_at", "2026-12-24 10:02:00");

        Map<String, Object> queuedImport = new LinkedHashMap<>();
        queuedImport.put("id", "imp-q");
        queuedImport.put("source_url", "https://video.example.org/watch/demo01");
        queuedImport.put("title", "Lecture 1");
        queuedImport.put("status", "QUEUED");
        queuedImport.put("media_id", null);
        queuedImport.put("failure_code", null);
        queuedImport.put("created_at", "2026-12-24 10:03:00");
        queuedImport.put("updated_at", "2026-12-24 10:04:00");

        Map<String, Object> failedImport = new LinkedHashMap<>();
        failedImport.put("id", "imp-fail");
        failedImport.put("source_url", "https://youtu.be/abc");
        failedImport.put("title", "Lecture 2");
        failedImport.put("status", "FAILED");
        failedImport.put("media_id", null);
        failedImport.put("failure_code", "FETCH_FAILED");
        failedImport.put("created_at", "2026-12-24 09:59:00");
        failedImport.put("updated_at", "2026-12-24 10:01:00");

        when(db.queryForList(contains("FROM pf_job"), eq(7L), eq(30)))
                .thenReturn(List.of(runningJob, completedJob));
        when(db.queryForList(contains("FROM pf_link_import"), eq(7L)))
                .thenReturn(List.of(queuedImport, failedImport));

        ActiveTasksService service = new ActiveTasksService(db);
        Map<String, Object> snap = service.snapshot(7L);

        assertEquals(2, snap.get("active_count"));
        assertEquals(15_000, snap.get("recommended_poll_ms"));
        assertEquals(3, snap.get("max_concurrent_sse"));

        List<Map<String, Object>> tasks = (List<Map<String, Object>>) snap.get("tasks");
        assertEquals(4, tasks.size());
        assertEquals("imp-q", tasks.get(0).get("task_id"));
        assertEquals("LINK_IMPORT", tasks.get(0).get("kind"));
        assertEquals("job-run", tasks.get(1).get("task_id"));
        assertEquals("JOB", tasks.get(1).get("kind"));
        assertEquals("job-done", tasks.get(2).get("task_id"));
        assertEquals("imp-fail", tasks.get(3).get("task_id"));
        assertEquals("FETCH_FAILED", tasks.get(3).get("failure_code"));

        var mvc = MockMvcBuilders.standaloneSetup(new ActiveTasksController(service)).build();
        mvc.perform(get("/api/v1/tasks/active").requestAttr("pf_user_id", 7L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active_count").value(2))
                .andExpect(jsonPath("$.tasks[0].task_id").value("imp-q"))
                .andExpect(jsonPath("$.tasks[1].task_id").value("job-run"));

        when(db.queryForList(contains("FROM pf_job"), eq(8L), eq(30))).thenReturn(List.of());
        when(db.queryForList(contains("FROM pf_link_import"), eq(8L))).thenReturn(List.of());
        Map<String, Object> idleSnap = service.snapshot(8L);
        assertEquals(0, idleSnap.get("active_count"));
        assertEquals(30_000, idleSnap.get("recommended_poll_ms"));
    }

    @Test
    void artifactCleanupRegistersCommitsEnqueuesAndSweepsExpiredWrites() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        ArtifactCleanupService cleanup = new ArtifactCleanupService(db);

        String writeId = cleanup.registerPendingWrite(5L, "MEDIA", "m-1", "MINIO", "media/m-1", 10);
        assertNotNull(writeId);
        verify(db).update(
                contains("INSERT INTO pf_artifact_write"),
                eq(writeId), eq(5L), eq("MEDIA"), eq("m-1"), eq("MINIO"), eq("media/m-1"), eq(30));

        cleanup.commitWrite(writeId);
        verify(db).update(contains("SET status='COMMITTED'"), eq(writeId));

        cleanup.enqueueCleanup("MEDIA", "m-1", "MINIO", "media/m-1");
        verify(db).update(
                contains("INSERT INTO pf_media_cleanup(subject_kind"),
                eq("MEDIA"), eq("m-1"), eq("MINIO"), eq("media/m-1"));

        when(db.queryForList(
                argThat((String sql) -> sql != null
                        && sql.contains("FROM pf_artifact_write")
                        && sql.contains("FOR UPDATE")),
                anyInt()))
                .thenReturn(
                        List.of(),
                        List.of(
                                Map.of("id", "w-1", "subject_kind", "MEDIA", "subject_id", "m-1", "storage_kind", "MINIO", "object_key", "media/m-1"),
                                Map.of("id", "w-2", "subject_kind", "MEDIA", "subject_id", "m-2", "storage_kind", "MINIO", "object_key", "media/m-2"),
                                Map.of("id", "w-3", "subject_kind", "MEDIA", "subject_id", "m-3", "storage_kind", "MINIO", "object_key", "media/m-3")));
        when(db.update(contains("SET status = 'EXPIRED' WHERE id = ? AND status = 'PENDING'"), anyString()))
                .thenReturn(1);

        assertEquals(0, cleanup.sweepExpiredPendingWrites());
        verify(db, never()).update(contains("SET status = 'EXPIRED'"), anyString());

        assertEquals(3, cleanup.sweepExpiredPendingWrites());
        verify(db).update(contains("SET status = 'EXPIRED' WHERE id = ? AND status = 'PENDING'"), eq("w-1"));
        verify(db).update(contains("SET status = 'EXPIRED' WHERE id = ? AND status = 'PENDING'"), eq("w-2"));
        verify(db).update(contains("SET status = 'EXPIRED' WHERE id = ? AND status = 'PENDING'"), eq("w-3"));
    }

    @Test
    void quotaGuardEvictsExpiredLocalBucketsAcrossMinutes() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-24T12:00:10Z"));
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        QuotaGuardService guard = new QuotaGuardService(null, 5, 20, clock);

        guard.reserve(1L, "review");
        assertEquals(2, guard.localBucketCount());

        now.set(Instant.parse("2026-12-24T12:01:10Z"));
        guard.reserve(1L, "review");
        assertEquals(4, guard.localBucketCount());

        // Advancing 5 minutes evicts buckets older than minuteBucket - 2.
        now.set(Instant.parse("2026-12-24T12:06:10Z"));
        guard.reserve(1L, "review");
        assertEquals(2, guard.localBucketCount());
    }

    @Test
    void queueAdmissionSupportsAllHardenedLanesAndAdmitInCurrentTx() {
        assertTrue(QueueAdmissionService.SUPPORTED_LANES.containsAll(
                List.of("REVIEW", "TRANSCRIBE", "VIDEO_QA", "VIDEO_ANALYZE", "LINK_IMPORT", "VIDEO_ASR", "PROBE", "AGENT")));
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(db.queryForList(contains("FROM pf_queue_admission WHERE lane=? FOR UPDATE"), eq("VIDEO_ASR")))
                .thenReturn(List.of(Map.of("max_global", 64, "max_per_user", 4)));
        when(db.queryForObject(contains("FROM pf_job WHERE operation=?"), eq(Integer.class), eq("VIDEO_ASR")))
                .thenReturn(2);
        when(db.queryForObject(contains("FROM pf_job WHERE owner_id=? AND operation=?"), eq(Integer.class), eq(3L), eq("VIDEO_ASR")))
                .thenReturn(1);

        QueueAdmissionService admission = new QueueAdmissionService(db, tx);
        QueueAdmissionService.CapacitySnapshot snap = admission.admitInCurrentTx(3L, "VIDEO_ASR");
        assertEquals("VIDEO_ASR", snap.lane());
        assertEquals(2, snap.activeGlobal());
        assertEquals(1, snap.activeUser());
        verify(tx, never()).execute(any());
    }

    @Test
    void outboxPublisherDeadLettersPoisonMessageAfterTenAttemptsWithoutBlockingNextMessage() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        RocketMQTemplate mq = mock(RocketMQTemplate.class);
        Map<String, Object> poison = Map.of("id", 1L, "job_id", "job-poison", "delivery_seq", 9L, "attempts", 9);
        Map<String, Object> healthy = Map.of("id", 2L, "job_id", "job-ok", "delivery_seq", 0L, "attempts", 0);

        when(db.queryForList(contains("dead_lettered_at IS NULL"), eq(8)))
                .thenReturn(List.of(poison, healthy));
        when(db.update(contains("SET delivery_seq = delivery_seq + 1"), eq(45), eq(1L), eq(9L))).thenReturn(1);
        when(db.update(contains("SET delivery_seq = delivery_seq + 1"), eq(45), eq(2L), eq(0L))).thenReturn(1);
        when(db.queryForList(contains("SELECT status FROM pf_job"), eq(String.class), anyString()))
                .thenReturn(List.of("QUEUED"));
        when(db.update(contains("dead_lettered_at = NOW(3)"), eq(10), anyString(), eq(1L), eq(10L))).thenReturn(1);
        when(db.update(contains("OUTBOX_DEAD_LETTERED"), eq("job-poison"))).thenReturn(1);
        when(mq.syncSend("pf-s1-probe", "job-poison", 3000))
                .thenThrow(new RuntimeException("broker refused Bearer secret-token-123"));

        OutboxPublisher publisher = new OutboxPublisher(db, mq);
        publisher.deliver();

        verify(db).update(
                contains("dead_lettered_at = NOW(3)"),
                eq(10),
                Mockito.argThat((String err) -> err != null && err.contains("***") && !err.contains("secret-token-123")),
                eq(1L),
                eq(10L));
        verify(db).update(contains("OUTBOX_DEAD_LETTERED"), eq("job-poison"));
        verify(mq).syncSend("pf-s1-probe", "job-ok", 3000);
        verify(db).update(contains("SET delivered_at = NOW(3)"), eq(2L), eq(1L));
    }

    @Test
    void outboxDeadLetterCommitsWhenAssociatedJobIsAlreadyTerminal() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        RocketMQTemplate mq = mock(RocketMQTemplate.class);
        Map<String, Object> poison = Map.of("id", 3L, "job_id", "job-terminal", "delivery_seq", 9L, "attempts", 9);
        when(db.queryForList(contains("dead_lettered_at IS NULL"), eq(8))).thenReturn(List.of(poison));
        when(db.update(contains("SET delivery_seq = delivery_seq + 1"), eq(45), eq(3L), eq(9L))).thenReturn(1);
        when(db.queryForList(contains("SELECT status FROM pf_job"), eq(String.class), eq("job-terminal")))
                .thenReturn(List.of("QUEUED"));
        when(db.update(contains("dead_lettered_at = NOW(3)"), eq(10), anyString(), eq(3L), eq(10L))).thenReturn(1);
        when(db.update(contains("OUTBOX_DEAD_LETTERED"), eq("job-terminal"))).thenReturn(0);
        when(mq.syncSend("pf-s1-probe", "job-terminal", 3000))
                .thenThrow(new RuntimeException("terminal job fixture"));

        new OutboxPublisher(db, mq).deliver();

        verify(db).update(contains("dead_lettered_at = NOW(3)"), eq(10), anyString(), eq(3L), eq(10L));
        verify(db).update(contains("OUTBOX_DEAD_LETTERED"), eq("job-terminal"));
    }

    @Test
    void artifactCleanupProcessesDueCleanupsDeletesObjectsAndBacksOffOnFailure() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        ObjectStore store = mock(ObjectStore.class);
        ArtifactCleanupService cleanup = new ArtifactCleanupService(db, tx, store);

        when(db.queryForList(contains("FROM pf_media_cleanup"), eq(20)))
                .thenReturn(List.of(
                        Map.of("id", 11L, "subject_kind", "MEDIA", "subject_id", "m-ok",
                                "storage_kind", "MINIO", "object_key", "media/ok", "attempts", 0),
                        Map.of("id", 12L, "subject_kind", "MEDIA", "subject_id", "m-fail",
                                "storage_kind", "MINIO", "object_key", "media/fail", "attempts", 2)));
        when(db.update(
                argThat((String sql) -> sql != null
                        && sql.contains("SET claim_token = ?")
                        && sql.contains("claim_until = DATE_ADD(NOW(3), INTERVAL ? SECOND)")),
                anyString(), eq(60), eq(60), eq(11L), eq(0)))
                .thenReturn(1);
        when(db.update(
                argThat((String sql) -> sql != null
                        && sql.contains("SET claim_token = ?")
                        && sql.contains("claim_until = DATE_ADD(NOW(3), INTERVAL ? SECOND)")),
                anyString(), eq(60), eq(60), eq(12L), eq(2)))
                .thenReturn(1);
        Mockito.doThrow(new RuntimeException("minio timeout token=abc123")).when(store).delete("media/fail");

        int completed = cleanup.processDueCleanups();
        assertEquals(1, completed);
        verify(store).delete("media/ok");
        verify(db).update(contains("SET completed_at = NOW(3)"), eq(11L), anyString());
        verify(db).update(contains("UPDATE pf_media SET status = 'DELETED'"), eq("m-ok"));
        verify(db).update(
                contains("SET attempts = ?"),
                eq(3),
                eq(40),
                Mockito.argThat((String err) -> err != null && err.contains("***") && !err.contains("abc123")),
                eq(12L),
                anyString());
    }

    @Test
    void coreTaskChainAdmitsInCurrentTxAndRefundsQuotaOnReuseOrRejection() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = passThroughTransaction();
        DeepgramAsr asr = mock(DeepgramAsr.class);
        when(asr.configured()).thenReturn(true);
        when(asr.configVersion()).thenReturn("dg-v1");
        PolicySnapshots policies = mock(PolicySnapshots.class);
        QueueAdmissionService admission = mock(QueueAdmissionService.class);
        QuotaGuardService quota = new QuotaGuardService(null, 1, 10);

        TranscriptService service = new TranscriptService(
                db, tx, mock(MediaService.class), mock(ObjectStore.class), mock(Probe.class),
                mock(ProbeTempFiles.class), mock(JobLease.class), asr, new com.fasterxml.jackson.databind.ObjectMapper(),
                mock(TranscriptEvents.class), "ffmpeg", policies, admission, quota);

        String hash = "a".repeat(64);
        String digest = TranscriptService.hash(hash + "|1|dg-v1");
        when(db.queryForList(contains("FROM pf_media WHERE id=?"), eq("m-1"), eq(7L)))
                .thenReturn(List.of(Map.of("content_version", 1L, "content_sha256", hash, "duration_ms", 5_000L)));
        // Case 1: idempotent replay -> refunds quota immediately so limit=1 is NOT consumed.
        when(db.queryForList(contains("AND idempotency_key=?"), eq(7L), eq("m-1"), eq(1L), eq("idem-key-01")))
                .thenReturn(List.of(Map.of("id", "job-existing", "request_digest", digest)));
        Map<String, Object> reused = service.accept(7L, "m-1", "idem-key-01");
        assertEquals("existing", reused.get("status"));
        var reads = Mockito.inOrder(admission, db);
        reads.verify(admission).lockLane("TRANSCRIBE");
        reads.verify(db).queryForList(contains("FROM pf_media WHERE id=?"), eq("m-1"), eq(7L));
        verify(admission, never()).admitInCurrentTx(eq(7L), eq("TRANSCRIBE"));

        // Case 2: queue admission rejects -> refunds quota immediately so a subsequent call still has quota.
        when(db.queryForList(contains("AND idempotency_key=?"), eq(7L), eq("m-1"), eq(1L), eq("idem-key-02")))
                .thenReturn(List.of());
        when(db.queryForList(contains("AND status IN ('QUEUED','RUNNING')"), eq(7L), eq("m-1"), eq(1L)))
                .thenReturn(List.of());
        when(db.queryForObject(contains("FROM pf_transcript_source"), eq(Integer.class), eq("m-1"), eq(1L)))
                .thenReturn(0);
        when(admission.admitInCurrentTx(7L, "TRANSCRIBE"))
                .thenThrow(ApiError.tooManyRequests("user queue capacity reached for lane TRANSCRIBE"))
                .thenReturn(new QueueAdmissionService.CapacitySnapshot("TRANSCRIBE", 0, 64, 0, 4));
        ApiError queueFull = assertThrows(ApiError.class, () -> service.accept(7L, "m-1", "idem-key-02"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, queueFull.getStatusCode());

        // Case 3: retry succeeds because previous failed admission refunded its quota slot!
        Map<String, Object> queued = service.accept(7L, "m-1", "idem-key-02");
        assertEquals("QUEUED", queued.get("status"));
        verify(admission, Mockito.times(2)).admitInCurrentTx(7L, "TRANSCRIBE");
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
}
