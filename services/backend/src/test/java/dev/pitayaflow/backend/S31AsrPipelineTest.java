package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import okhttp3.Headers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

class S31AsrPipelineTest {
    @TempDir Path dir;

    private static final class Source extends ByteArrayInputStream {
        boolean closed;

        Source(byte[] data) {
            super(data);
        }

        @Override public void close() throws IOException {
            closed = true;
            super.close();
        }
    }

    private static ObjectStore storage(Source input) throws Exception {
        var minio = mock(MinioClient.class);
        var response = new GetObjectResponse(new Headers.Builder().build(), "test", "test", "key", input);
        when(minio.getObject(any(GetObjectArgs.class))).thenReturn(response);
        return new ObjectStore(minio, minio, "test");
    }

    @Test void exactLimitHashesWhatWasWrittenAndClosesTheSource() throws Exception {
        byte[] data = new byte[950_033];
        Arrays.fill(data, (byte) 5);
        data[data.length - 1] = 3;
        Path file = dir.resolve("test.bin");
        var input = new Source(data);
        AtomicInteger checks = new AtomicInteger();
        String digest = storage(input).copyToAndHash("key", file, data.length, checks::incrementAndGet);
        assertTrue(input.closed);
        assertTrue(checks.get() > 2);
        assertArrayEquals(data, Files.readAllBytes(file));
        assertEquals(TranscriptService.hash(file), digest);

        var tooLarge = new Source(data);
        ObjectStore bounded = storage(tooLarge);
        assertThrows(IllegalStateException.class,
                () -> bounded.copyToAndHash("key", file, data.length - 1, () -> {}));
        assertTrue(tooLarge.closed);
        assertTrue(Files.size(file) < data.length);
    }

    @Test void midStreamLossReleasesStorageAndStopsBeforeTheRemainder() throws Exception {
        byte[] data = new byte[950_033];
        var source = new Source(data);
        var store = storage(source);
        Path file = dir.resolve("cancelled.bin");
        var lost = new IllegalStateException("claim lost");
        assertSame(lost, assertThrows(IllegalStateException.class, () -> store.copyToAndHash("key", file, data.length,
                () -> {
                    if (source.available() < data.length) throw lost;
                })));
        assertTrue(source.closed);
        assertTrue(source.available() > 0);
        assertEquals(0, Files.size(file));
    }

    @Test void slowDownloadLosingOwnershipNeverProbesOrDispatchesAndAlwaysReleasesTheTemp() throws Exception {
        exerciseSource(true);
    }

    @Test void wrongDigestStopsBeforeProbeAndProgressDoesNotRenewOnEveryChunk() throws Exception {
        exerciseSource(false);
    }

    private void exerciseSource(boolean loseClaim) throws Exception {
        var db = mock(JdbcTemplate.class);
        var store = mock(ObjectStore.class);
        var probe = mock(Probe.class);
        var asr = mock(DeepgramAsr.class);
        var leases = mock(JobLease.class);
        var claim = new JobLease.Claim("s31", 1L, "t", "key", "expected", 1L, Duration.ofMinutes(5));
        when(asr.configVersion()).thenReturn("cfg");
        when(db.queryForMap(contains("FROM pf_job j"), eq("s31"))).thenReturn(Map.of(
                "media_id", "vid", "owner_id", 1L, "duration_ms", 1_260_467L,
                "request_digest", TranscriptService.hash("expected|1|cfg")));
        AtomicInteger polls = new AtomicInteger();
        when(store.copyToAndHash(eq("key"), any(Path.class), eq(MediaService.MAX_CHUNKED_UPLOAD_BYTES),
                any(Runnable.class))).thenAnswer(inv -> {
                    Files.writeString(inv.getArgument(1, Path.class), "fixture");
                    Runnable check = inv.getArgument(3);
                    if (loseClaim) Thread.sleep(10L);
                    for (int i = 0; i < 1_000; i++) {
                        polls.incrementAndGet();
                        check.run();
                    }
                    return "different";
                });
        var narration = new PublicVideoNarration(db, mock(TransactionTemplate.class), store, probe,
                new ProbeTempFiles(dir.toString()), leases, asr, new ObjectMapper(), mock(PolicySnapshots.class), "ffmpeg");
        if (loseClaim) narration.setLeaseRenewIntervalForTest(Duration.ofMillis(1));
        narration.execute(claim);
        if (loseClaim) {
            assertEquals(1, polls.get());
            verify(leases).renew(claim, JobLease.Subject.PUBLIC_VIDEO);
        } else {
            assertEquals(1_000, polls.get());
            verifyNoInteractions(leases);
        }
        verifyNoInteractions(probe);
        verify(asr, never()).transcribe(any(), any(), any(BooleanSupplier.class), anyLong(), eq(true));
        try (var files = Files.list(dir)) {
            assertFalse(files.findAny().isPresent());
        }
    }
}
