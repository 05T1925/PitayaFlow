package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Opt-in direct provider checks. This exercises only the ASR adapter, not the MR1 runtime chain. */
@EnabledIfEnvironmentVariable(named = "PF_ASR_LIVE", matches = "1")
class DeepgramAsrLiveTest {
    private static final Duration REQUEST_BUDGET = Duration.ofMinutes(30);
    private static final String ENDPOINT = "https://api.deepgram.com/v1/listen";

    @Test
    void parsesReal720SecondResponse() throws Exception {
        verifyAudio("sample-02-first12m-16k-mono.wav", "720s");
    }

    @Test
    void parsesRealFullSessionResponse() throws Exception {
        verifyAudio("sample-01-16k-mono.wav", "full");
    }

    @Test
    void classifiesWrongKeyZeroByteAndUnreachableEndpoint() throws Exception {
        Path local = repositoryLocal();
        Path shortWav = local.resolve("real-samples/smoke-60s.wav");
        long shortDuration = durationMillis(shortWav);

        DeepgramAsr.Failure wrongKey = expectFailure("wrong-key",
                configured("invalid-pf-asr-live-test-key"), shortWav, shortDuration);

        Path empty = local.resolve("asr-raw/empty-live-test.wav");
        Files.createDirectories(empty.getParent());
        Files.write(empty, new byte[0]);
        DeepgramAsr.Failure zeroByte;
        try {
            zeroByte = expectFailure("zero-byte", configured(requiredEnv("PF_ASR_API_KEY")), empty, 1);
        } finally {
            Files.deleteIfExists(empty);
        }

        DeepgramAsr unreachableAdapter = new DeepgramAsr(new ObjectMapper(), "https://127.0.0.1:1/v1/listen",
                        requiredEnv("PF_ASR_API_KEY"), requiredEnv("PF_ASR_MODEL"), false,
                        requiredEnvOr("PF_ASR_LANGUAGE", "multi"),
                        requiredEnvOr("PF_ASR_LANGUAGE_HINTS", "zh,en"),
                        Boolean.parseBoolean(requiredEnvOr("PF_ASR_MULTICHANNEL", "false")));
        DeepgramAsr.Failure unreachable = expectFailure("unreachable",
                unreachableAdapter, shortWav, shortDuration);

        assertEquals("ASR_REJECTED_401", wrongKey.code);
        assertTrue(zeroByte.code.startsWith("ASR_REJECTED_") || zeroByte.code.equals("ASR_MALFORMED"), zeroByte.code);
        assertEquals("ASR_NETWORK", unreachable.code);
    }

    private static void verifyAudio(String wavName, String label) throws Exception {
        Path wav = repositoryLocal().resolve("real-samples").resolve(wavName);
        assertTrue(Files.isRegularFile(wav), "missing local WAV: " + wav.getFileName());
        assertMonoPcm16k(wav);
        long durationMs = durationMillis(wav);
        DeepgramAsr adapter = configured(requiredEnv("PF_ASR_API_KEY"));
        long started = System.nanoTime();
        DeepgramAsr.Result result;
        try {
            result = adapter.transcribe(wav, REQUEST_BUDGET, () -> false, durationMs);
        } catch (DeepgramAsr.Failure failure) {
            logFailure(label, failure, started);
            throw failure;
        }

        Path raw = repositoryLocal().resolve("asr-raw").resolve(label + ".json");
        Files.createDirectories(raw.getParent());
        Files.writeString(raw, result.raw(), StandardCharsets.UTF_8);

        assertFalse(result.segments().isEmpty(), "real provider response has no segments");
        long previousStart = -1;
        Map<String, Integer> speakers = new TreeMap<>();
        for (DeepgramAsr.Segment segment : result.segments()) {
            assertTrue(segment.startMs() >= previousStart, "segment start time moved backwards");
            assertTrue(segment.endMs() * 1000 <= durationMs * 1000 + 250_000,
                    "segment exceeds decoded WAV duration tolerance");
            assertTrue(segment.speakerId().matches("speaker-[0-9]+"),
                    "speaker id is not normalized: " + segment.speakerId());
            previousStart = segment.startMs();
            speakers.merge(segment.speakerId(), 1, Integer::sum);
        }
        System.out.printf("ASR_LIVE_RESULT sample=%s provider=%s model=%s segments=%d speakers=%s "
                        + "first_start_ms=%d last_end_ms=%d duration_ms=%d wav_bytes=%d raw_bytes=%d "
                        + "elapsed_ms=%d raw_file=%s%n",
                label, result.provider(), result.model(), result.segments().size(), speakers,
                result.segments().getFirst().startMs(), result.segments().getLast().endMs(), durationMs,
                Files.size(wav), Files.size(raw), elapsedMillis(started), raw.getFileName());
    }

    private static long durationMillis(Path wav) throws Exception {
        try (var audio = AudioSystem.getAudioInputStream(wav.toFile())) {
            assertTrue(audio.getFrameLength() > 0, "WAV must have a known decoded frame count");
            return Math.round(audio.getFrameLength() * 1000.0 / audio.getFormat().getFrameRate());
        }
    }

    private static void assertMonoPcm16k(Path wav) throws Exception {
        try (var audio = AudioSystem.getAudioInputStream(wav.toFile())) {
            assertEquals(1, audio.getFormat().getChannels(), "WAV must be mono");
            assertEquals(16_000, Math.round(audio.getFormat().getSampleRate()), "WAV must be 16 kHz");
            assertEquals(16, audio.getFormat().getSampleSizeInBits(), "WAV must be 16-bit PCM");
        }
    }

    private static DeepgramAsr configured(String apiKey) {
        return new DeepgramAsr(new ObjectMapper(), requiredEnvOr("PF_ASR_ENDPOINT", ENDPOINT), apiKey,
                requiredEnvOr("PF_ASR_MODEL", "nova-3"), false,
                requiredEnvOr("PF_ASR_LANGUAGE", "multi"),
                requiredEnvOr("PF_ASR_LANGUAGE_HINTS", "zh,en"),
                Boolean.parseBoolean(requiredEnvOr("PF_ASR_MULTICHANNEL", "false")));
    }

    private static Path repositoryLocal() throws IOException {
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isDirectory(current.resolve(".local/real-samples"))) return current.resolve(".local");
            current = current.getParent();
        }
        throw new IOException("repository .local/real-samples directory not found");
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " is not set");
        return value;
    }

    private static String requiredEnvOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void logFailure(String sample, DeepgramAsr.Failure failure, long started) {
        System.err.printf("ASR_LIVE_FAILURE case=%s code=%s elapsed_ms=%d%n",
                sample, failure.code, elapsedMillis(started));
    }

    private static DeepgramAsr.Failure expectFailure(String sample, DeepgramAsr adapter, Path wav,
            long durationMs) throws Exception {
        long started = System.nanoTime();
        try {
            adapter.transcribe(wav, REQUEST_BUDGET, () -> false, durationMs);
        } catch (DeepgramAsr.Failure failure) {
            logFailure(sample, failure, started);
            return failure;
        }
        throw new AssertionError(sample + " unexpectedly returned a response");
    }

    private static long elapsedMillis(long started) {
        return Duration.ofNanos(System.nanoTime() - started).toMillis();
    }
}
