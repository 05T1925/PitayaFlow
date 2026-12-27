package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Assumptions;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

class ProbeTest {
    @TempDir Path dir;
    private final Probe probe=new Probe(new ObjectMapper(),"ffprobe",12);

    private static void requireFfmpegToolchain() {
        String pathEnv=System.getenv("PATH");
        requireTool("ffmpeg",pathEnv);
        requireTool("ffprobe",pathEnv);
    }

    /** Fails loudly with actionable installation/skip instructions when ffmpeg/ffprobe is absent on PATH. */
    static void requireTool(String binary,String pathEnv) {
        if(isExecutableAvailable(binary,pathEnv))return;
        fail("Missing required external binary '"+binary+"' on PATH. "
                +"ProbeTest requires both ffmpeg and ffprobe to synthesize and inspect real WAV/MP4 fixtures. "
                +"Install via Homebrew (`brew install ffmpeg`), apt (`sudo apt-get install ffmpeg`), "
                +"or winget (`winget install Gyan.FFmpeg`); "
                +"for offline test runs without ffmpeg, exclude ProbeTest via `-Dtest='!ProbeTest'`.");
    }

    private static boolean isExecutableAvailable(String binary,String pathEnv) {
        if(binary==null||binary.isBlank()||pathEnv==null||pathEnv.isBlank())return false;
        boolean windows=System.getProperty("os.name","").startsWith("Windows");
        List<String> candidates=windows
                ?List.of(binary,binary+".exe",binary+".cmd",binary+".bat")
                :List.of(binary);
        for(String entry:pathEnv.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if(entry.isBlank())continue;
            Path base=Path.of(entry.trim());
            for(String name:candidates) {
                Path candidate=base.resolve(name);
                if(Files.isRegularFile(candidate)&&(windows||Files.isExecutable(candidate)))return true;
            }
        }
        return false;
    }

    @Test void acceptsRealWavAndAudioMp4RejectsDisguisedBytes() throws Exception {
        requireFfmpegToolchain();
        Path wav=dir.resolve("tone.wav"), mp4=dir.resolve("tone.mp4"), fake=dir.resolve("fake.wav");
        assertEquals(0,new ProcessBuilder("ffmpeg","-v","error","-f","lavfi","-i","sine=frequency=440:duration=1","-y",wav.toString()).start().waitFor());
        assertEquals(0,new ProcessBuilder("ffmpeg","-v","error","-f","lavfi","-i","sine=frequency=440:duration=1","-c:a","aac","-y",mp4.toString()).start().waitFor());
        assertEquals("WAV",probe.inspect(wav,Duration.ofSeconds(3)).get("kind"));
        assertEquals("MP4",probe.inspect(mp4,Duration.ofSeconds(3)).get("kind"));
        Files.writeString(fake,"not an audio file");
        assertThrows(ApiError.class,()->probe.inspect(fake,Duration.ofSeconds(3)));
    }
    @Test void cancelledProbeCannotReturnResult() throws Exception {
        requireFfmpegToolchain();
        Path wav=dir.resolve("tone.wav");
        assertEquals(0,new ProcessBuilder("ffmpeg","-v","error","-f","lavfi","-i","sine=frequency=440:duration=1","-y",wav.toString()).start().waitFor());
        assertThrows(ApiError.class,()->probe.inspect(wav,Duration.ofSeconds(3),()->true));
    }
    @Test void runningProbeIsStoppedWithinBoundAfterCancellation() throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        Path slow=dir.resolve("slow.cmd");
        Files.writeString(slow,"@echo off\r\nping -n 30 127.0.0.1 >nul\r\n");
        Probe waiting=new Probe(new ObjectMapper(),slow.toString(),12);
        AtomicBoolean cancel=new AtomicBoolean();
        try(var executor=Executors.newSingleThreadExecutor()) {
            long start=System.nanoTime();
            var future=executor.submit(()->waiting.inspect(slow,Duration.ofSeconds(12),cancel::get));
            Thread.sleep(300);
            cancel.set(true);
            ExecutionException error=assertThrows(ExecutionException.class,()->future.get(5,TimeUnit.SECONDS));
            assertInstanceOf(ApiError.class,error.getCause());
            assertEquals("probe cancelled",((ApiError)error.getCause()).getReason());
            assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-start)<5);
        }
    }
    @Test void deadlineStopsSlowProbeAndItsChild() throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        Path slow=dir.resolve("timeout.cmd");
        Files.writeString(slow,"@echo off\r\nping -n 30 127.0.0.1 >nul\r\n");
        Probe waiting=new Probe(new ObjectMapper(),slow.toString(),12);
        long start=System.nanoTime();
        ApiError error=assertThrows(ApiError.class,()->waiting.inspect(slow,Duration.ofMillis(400)));
        assertEquals("probe timeout",error.getReason());
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-start)<5);
    }
}
