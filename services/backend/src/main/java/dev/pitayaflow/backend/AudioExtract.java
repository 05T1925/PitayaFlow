package dev.pitayaflow.backend;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * PF-LV-10: the first audio track as 16 kHz PCM WAV, moved out of TranscriptService unchanged so the
 * interview transcription and public-video narration share one implementation. {@code leaseLost} is
 * polled every 250 ms (the interview path passes {@code !leases.renew(claim)}, exactly as before).
 */
final class AudioExtract {
    private AudioExtract() {}
    private static final long MAX_WAV_BYTES = 160L * 1024 * 1024;
    static void toWav(String ffmpeg,Path source,Path wav,BooleanSupplier leaseLost) throws Exception {
        Process process=MediaProcessEnv.applyMinimal(new ProcessBuilder(ffmpeg,"-nostdin","-loglevel","error","-y","-i",source.toString(),
                "-map","0:a:0","-vn","-c:a","pcm_s16le","-ar","16000","-f","wav",wav.toString())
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
