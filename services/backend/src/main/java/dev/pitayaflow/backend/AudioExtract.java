package dev.pitayaflow.backend;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.springframework.lang.Nullable;

/**
 * PF-LV-10: the first audio track as 16 kHz PCM WAV, moved out of TranscriptService unchanged so the
 * interview transcription and public-video narration share one implementation. {@code leaseLost} is
 * polled every 250 ms (the interview path passes {@code !leases.renew(claim)}, exactly as before).
 */
final class AudioExtract {
    private AudioExtract() {}
    private static final long MAX_WAV_BYTES = 160L * 1024 * 1024;
    static final Duration DEFAULT_EXTRACT_BUDGET = Duration.ofSeconds(60);
    static final Duration MAX_EXTRACT_BUDGET = Duration.ofSeconds(180);

    static Duration computeExtractBudget(@Nullable Duration remainingBudget, long windowDurationMs) {
        long baseMs = Math.max(DEFAULT_EXTRACT_BUDGET.toMillis(), Math.max(0L, windowDurationMs) / 10L);
        long cappedMs = Math.min(MAX_EXTRACT_BUDGET.toMillis(), baseMs);
        if (remainingBudget == null || remainingBudget.isNegative() || remainingBudget.isZero()) {
            return Duration.ofMillis(cappedMs);
        }
        long halfRemainingMs = Math.max(1_000L, remainingBudget.toMillis() / 2L);
        return Duration.ofMillis(Math.min(halfRemainingMs, cappedMs));
    }

    static void toWav(@Nullable MediaProcessGuard guard, String ffmpeg, Path source, Path wav,
            BooleanSupplier leaseLost) throws Exception {
        toWavWindow(guard, ffmpeg, source, wav, 0L, 0L, true, DEFAULT_EXTRACT_BUDGET, leaseLost);
    }

    /** Keep private channels. A single-channel course request downmixes before the WAV is written. */
    static void toWavWindow(
            @Nullable MediaProcessGuard guard,
            String ffmpeg,
            Path source,
            Path wav,
            long startMs,
            long durationMs,
            boolean preserveChannels,
            BooleanSupplier leaseLost) throws Exception {
        toWavWindow(guard, ffmpeg, source, wav, startMs, durationMs, preserveChannels,
                DEFAULT_EXTRACT_BUDGET, leaseLost);
    }

    static void toWavWindow(
            @Nullable MediaProcessGuard guard,
            String ffmpeg,
            Path source,
            Path wav,
            long startMs,
            long durationMs,
            boolean preserveChannels,
            @Nullable Duration extractBudget,
            BooleanSupplier leaseLost) throws Exception {
        Duration effectiveBudget = clampBudget(extractBudget);
        if (guard == null) {
            extract(ffmpeg, source, wav, startMs, durationMs, preserveChannels, effectiveBudget, leaseLost);
        } else {
            guard.withFfmpegPermit(() -> {
                extract(ffmpeg, source, wav, startMs, durationMs, preserveChannels, effectiveBudget, leaseLost);
                return null;
            });
        }
    }

    private static Duration clampBudget(@Nullable Duration budget) {
        if (budget == null || budget.isNegative() || budget.isZero()) {
            return DEFAULT_EXTRACT_BUDGET;
        }
        long clampedMs = Math.clamp(budget.toMillis(), 100L, MAX_EXTRACT_BUDGET.toMillis());
        return Duration.ofMillis(clampedMs);
    }

    private static void extract(
            String ffmpeg,
            Path source,
            Path wav,
            long startMs,
            long durationMs,
            boolean preserveChannels,
            Duration extractBudget,
            BooleanSupplier leaseLost) throws Exception {
        if (leaseLost.getAsBoolean()) throw new DeepgramAsr.Failure("ASR_CANCELLED");
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(ffmpeg);
        cmd.add("-nostdin");
        cmd.add("-loglevel");
        cmd.add("error");
        cmd.add("-y");
        if (startMs > 0L) {
            cmd.add("-ss");
            cmd.add(String.format(java.util.Locale.ROOT, "%.3f", startMs / 1000.0));
        }
        cmd.add("-i");
        cmd.add(source.toString());
        if (durationMs > 0L) {
            cmd.add("-t");
            cmd.add(String.format(java.util.Locale.ROOT, "%.3f", durationMs / 1000.0));
        }
        if (!preserveChannels) cmd.addAll(java.util.List.of("-ac", "1"));
        cmd.addAll(java.util.List.of("-map_metadata", "-1", "-map", "0:a:0", "-vn", "-c:a", "pcm_s16le", "-ar", "16000", "-f", "wav", wav.toString()));
        Process process=MediaProcessEnv.applyMinimal(new ProcessBuilder(cmd)
                .redirectErrorStream(true)).start();
        Thread drain=MediaProcessEnv.drainQuietly(process.getInputStream());
        try {
            long until=System.nanoTime()+extractBudget.toNanos();
            while(process.isAlive()){
                if(leaseLost.getAsBoolean()){process.destroyForcibly();throw new DeepgramAsr.Failure("ASR_CANCELLED");}
                if(System.nanoTime()>until){process.destroyForcibly();throw new DeepgramAsr.Failure("ASR_EXTRACT_TIMEOUT");}
                if(Files.exists(wav)&&Files.size(wav)>MAX_WAV_BYTES){process.destroyForcibly();throw new DeepgramAsr.Failure("ASR_EXTRACT_SIZE");}
                process.waitFor(250,TimeUnit.MILLISECONDS);
            }
            drain.join(1000);
            if(process.exitValue()!=0 || !Files.exists(wav) || Files.size(wav)==0 || Files.size(wav)>MAX_WAV_BYTES)throw new DeepgramAsr.Failure("ASR_EXTRACT_FAILED");
        } finally {if(process.isAlive()){process.destroyForcibly();process.waitFor(2,TimeUnit.SECONDS);}}
    }
}
