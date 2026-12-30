package dev.pitayaflow.backend.upload;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.MediaService;
import dev.pitayaflow.backend.ObjectStore;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class LinkImportServiceTest {
    private static final String URL = "https://ocw.mit.edu/courses/test.mp3";
    private static final int MIB = 1024 * 1024;
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final MediaService media = mock(MediaService.class);
    private final ObjectStore objects = mock(ObjectStore.class);
    private final ArtifactCleanupService cleanup = mock(ArtifactCleanupService.class);

    @SuppressWarnings("unchecked")
    private HttpImportFetcher fetcher(InputStream body) throws Exception {
        var guard = mock(OutboundUrlGuard.class);
        when(guard.validate(URI.create(URL))).thenReturn(URI.create(URL));
        var outbound = mock(OutboundHttpGateway.class);
        when(jdbc.queryForList(contains("FROM pf_artifact_write"), eq("write"), eq(5L), anyString()))
                .thenReturn(List.of(Map.of("id", "write")));
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(body);
        when(outbound.<InputStream>send(any(), any(), any())).thenReturn(response);
        return new HttpImportFetcher(jdbc, objects, media, guard, outbound, 160L * MIB, 30_000L, cleanup);
    }

    @Test
    void cancellationStopsAtTheFirstByteCheckpointAndClosesTheStream() throws Exception {
        var body = spy(new ByteArrayInputStream(new byte[MIB]));
        var renewals = new AtomicInteger();
        var context = new ImportFetcher.FetchContext(() -> body.available() <= 3 * MIB / 4, renewals::incrementAndGet);
        var fetcher = fetcher(body);
        assertThrows(CancellationException.class, () -> fetcher.fetch(5L, "import", URL, null, context));
        assertEquals(3 * MIB / 4, body.available());
        verify(body).close();
        assertTrue(renewals.get() > 0);
        verifyNoInteractions(objects, media, jdbc, cleanup);
    }

    @Test
    void workerRenewsWithTheSameTokenAndStopsWhenClaimChanges() throws Exception {
        var body = new ByteArrayInputStream(new byte[MIB]);
        var service = new LinkImportService(jdbc, null, LinkImportService.DEFAULT_ALLOWED_HOSTS);
        when(jdbc.queryForList(contains("WHERE status = 'QUEUED'"))).thenReturn(List.of(Map.of(
                "id", "import", "owner_id", 5L, "normalized_url", URL, "private_study_confirmed_at", "confirmed")));
        when(jdbc.update(startsWith("UPDATE pf_link_import SET status='RUNNING'"), anyString(), eq(120), eq("import")))
                .thenReturn(1);
        when(jdbc.queryForList(contains("AND owner_token=?"), eq("import"), anyString()))
                .thenAnswer(invocation -> body.available() == MIB ? List.of(Map.of("id", "import")) : List.of());
        when(jdbc.update(startsWith("UPDATE pf_link_import SET lease_until"), eq(120), eq("import"), anyString()))
                .thenReturn(1);
        assertFalse(new LinkImportWorker(jdbc, fetcher(body), service).processNextDue());
        var token = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("SET status='RUNNING'"), token.capture(), eq(120), eq("import"));
        verify(jdbc).update(contains("SET lease_until=DATE_ADD"), eq(120), eq("import"), eq(token.getValue()));
        verify(jdbc, never()).update(contains("SET status='FAILED'"), any(Object[].class));
        assertEquals(3 * MIB / 4, body.available());
        verifyNoInteractions(objects, media, cleanup);
    }

    @Test
    void gatewayLimitIsInclusiveAndSuccessfulInsertCommitsIntent() throws Exception {
        when(media.inspectUpload(any(), eq(32L * MIB))).thenReturn(new MediaService.UploadMetadata("MP3", 1000));
        when(cleanup.registerPendingWrite(eq(5L), eq("LINK_IMPORT"), anyString(), eq("OBJECT_STORE"), anyString(), eq(900)))
                .thenReturn("write");
        byte[] bytes = new byte[32 * MIB + 1];
        var tooLarge = fetcher(new ByteArrayInputStream(bytes));
        assertThrows(ApiError.class, () -> tooLarge.fetch(5L, "large", URL, null));
        verifyNoInteractions(objects, media, jdbc, cleanup);
        var exact = fetcher(new ByteArrayInputStream(bytes, 0, bytes.length - 1));
        String id = exact.fetch(5L, "exact", URL, null);
        var order = inOrder(cleanup, objects, jdbc);
        order.verify(cleanup).registerPendingWrite(5L, "LINK_IMPORT", id, "OBJECT_STORE", "media/" + id, 900);
        var tempFile = ArgumentCaptor.forClass(Path.class);
        order.verify(objects).put(eq("media/" + id), tempFile.capture());
        order.verify(jdbc).update(startsWith("INSERT INTO pf_media"), any(Object[].class));
        order.verify(cleanup).commitWrite("write");
        assertFalse(Files.exists(tempFile.getValue()));
    }

    @Test
    void insertFailurePreservesPendingIntentWhenImmediateRemovalFails() throws Exception {
        var fetcher = fetcher(new ByteArrayInputStream(new byte[8]));
        when(media.inspectUpload(any(), anyLong())).thenReturn(new MediaService.UploadMetadata("MP3", 1000));
        when(cleanup.registerPendingWrite(anyLong(), anyString(), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn("write");
        when(jdbc.update(startsWith("INSERT INTO pf_media"), any(Object[].class)))
                .thenThrow(new DataIntegrityViolationException("synthetic failure"));
        doThrow(new IOException("synthetic cleanup failure")).when(objects).remove(anyString());
        var failure = assertThrows(DataIntegrityViolationException.class, () -> fetcher.fetch(5L, "import", URL, null));
        assertEquals(1, failure.getSuppressed().length);
        var key = ArgumentCaptor.forClass(String.class);
        verify(cleanup).registerPendingWrite(eq(5L), eq("LINK_IMPORT"), anyString(), eq("OBJECT_STORE"), key.capture(), eq(900));
        verify(objects).remove(key.getValue());
        verify(cleanup, never()).commitWrite(anyString());
    }

    @Test
    void productionConstructorRejectsMissingTransaction() {
        assertThrows(NullPointerException.class, () -> new LinkImportService(
                mock(JdbcTemplate.class), null, mock(QueueAdmissionService.class), "ocw.mit.edu"));
    }

    @Test
    void failedInsertRollsBackTheTransactionThatAdmittedTheImport() {
        var db = mock(JdbcTemplate.class);
        var admission = mock(QueueAdmissionService.class);
        var manager = mock(PlatformTransactionManager.class);
        var transaction = new TransactionTemplate(manager);
        var status = mock(TransactionStatus.class);
        when(manager.getTransaction(transaction)).thenReturn(status);
        when(db.update(startsWith("INSERT INTO pf_link_import"), any(Object[].class)))
                .thenThrow(new DataIntegrityViolationException("synthetic insert failure"));
        var service = new LinkImportService(db, transaction, admission, "ocw.mit.edu");

        assertThrows(DataIntegrityViolationException.class,
                () -> service.submit(5L, "https://ocw.mit.edu/courses/test", null, true));
        var order = inOrder(manager, admission, db);
        order.verify(manager).getTransaction(transaction);
        order.verify(admission).lockLane("LINK_IMPORT");
        order.verify(db).queryForList(contains("FROM pf_link_import"), eq(5L), anyString());
        order.verify(admission).admitInCurrentTx(5L, "LINK_IMPORT");
        order.verify(db).update(startsWith("INSERT INTO pf_link_import"), any(Object[].class));
        order.verify(manager).rollback(status);
        verify(manager, never()).commit(any());
    }
}
