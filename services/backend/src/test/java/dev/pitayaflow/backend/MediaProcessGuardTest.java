package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

class MediaProcessGuardTest {
    @TempDir Path tempDir;

    @Test
    void probeRejectsConcurrentProcessAndReleasesPermitAfterCompletion() throws Exception {
        Path wav = silentWav();
        var registry = new SimpleMeterRegistry();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var guard = new MediaProcessGuard(1, 1, 25, new PitayaMetrics(registry));
            var probe = new Probe(new ObjectMapper(), "ffprobe", 12, false, guard);
            var otherEntry = new Probe(new ObjectMapper(), "ffprobe", 12, false, guard);
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Duration budget = Duration.ofSeconds(10);
            var first = executor.submit(() -> probe.inspect(wav, budget, holdPermit(held, release)));
            try {
                assertTrue(held.await(5, TimeUnit.SECONDS));
                assertEquals(HttpStatus.TOO_MANY_REQUESTS,
                        assertThrows(ApiError.class, () -> otherEntry.inspect(wav, budget)).getStatusCode());
            } finally {
                release.countDown();
            }
            assertEquals("WAV", first.get(10, TimeUnit.SECONDS).get("kind"));
            assertEquals("WAV", otherEntry.inspect(wav, budget).get("kind"));
            assertProcessCounts(registry, "ffprobe");
        }
    }

    @Test
    void wholeAndWindowedExtractsShareTheSameFfmpegPermit() throws Exception {
        Path wav = silentWav();
        Path whole = tempDir.resolve("whole.wav");
        Path window = tempDir.resolve("window.wav");
        var registry = new SimpleMeterRegistry();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var guard = new MediaProcessGuard(1, 1, 25, new PitayaMetrics(registry));
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            var first = executor.submit(() -> {
                AudioExtract.toWav(guard, "ffmpeg", wav, whole, holdPermit(held, release));
                return null;
            });
            try {
                assertTrue(held.await(5, TimeUnit.SECONDS));
                assertEquals(HttpStatus.TOO_MANY_REQUESTS, assertThrows(ApiError.class,
                        () -> AudioExtract.toWavWindow(guard, "ffmpeg", wav, window, 10, 100, false, () -> false))
                        .getStatusCode());
                assertFalse(Files.exists(window));
            } finally {
                release.countDown();
            }
            first.get(10, TimeUnit.SECONDS);
            AudioExtract.toWavWindow(guard, "ffmpeg", wav, window, 10, 100, false, () -> false);
            assertTrue(Files.size(whole) > Files.size(window));
            assertTrue(Files.size(window) > 44);
            assertProcessCounts(registry, "ffmpeg");
        }
    }

    private static void assertProcessCounts(SimpleMeterRegistry registry, String tool) {
        String metric = "pitayaflow_media_process_total";
        assertEquals(1.0, registry.get(metric).tags("tool", tool, "outcome", "rejected_busy").counter().count());
        assertEquals(2.0, registry.get(metric).tags("tool", tool, "outcome", "ok").counter().count());
    }

    private static BooleanSupplier holdPermit(CountDownLatch held, CountDownLatch release) {
        return () -> {
            held.countDown();
            try {
                return !release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return true;
            }
        };
    }

    private Path silentWav() throws Exception {
        int dataBytes = 16_000 * Short.BYTES;
        ByteBuffer bytes = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + dataBytes);
        bytes.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16);
        bytes.putShort((short) 1).putShort((short) 1).putInt(16_000).putInt(32_000);
        bytes.putShort((short) 2).putShort((short) 16);
        bytes.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(dataBytes);
        return Files.write(tempDir.resolve("source.wav"), bytes.array());
    }
}
