package dev.pitayaflow.backend;

import java.nio.file.Files;
import java.nio.file.Path;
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
    static void toWav(@Nullable MediaProcessGuard guard, String ffmpeg, Path source, Path wav,
            BooleanSupplier leaseLost) throws Exception {
        toWavWindow(guard, ffmpeg, source, wav, 0L, 0L, true, leaseLost);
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
        if (guard == null) {
            extract(ffmpeg, source, wav, startMs, durationMs, preserveChannels, leaseLost);
        } else {
            guard.withFfmpegPermit(() -> {
                extract(ffmpeg, source, wav, startMs, durationMs, preserveChannels, leaseLost);
                return null;
            });
        }
    }

    private static void extract(
            String ffmpeg,
            Path source,
            Path wav,
            long startMs,
            long durationMs,
            boolean preserveChannels,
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
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(60);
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
