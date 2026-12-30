package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
final class Probe {
    private final ObjectMapper mapper;
    private final String executable;
    private final int timeoutSeconds;
    private final boolean faultStreamPackets;
    @Nullable
    private final MediaProcessGuard processGuard;
    Probe(ObjectMapper mapper,String executable,int timeoutSeconds) {this(mapper,executable,timeoutSeconds,false);}
    Probe(ObjectMapper mapper, String executable, int timeoutSeconds, boolean faultStreamPackets) {
        this(mapper, executable, timeoutSeconds, faultStreamPackets, null);
    }
    @Autowired Probe(ObjectMapper mapper, @Value("${pf.probe.executable}") String executable,
            @Value("${pf.probe.timeout-seconds}") int timeoutSeconds,
            @Value("${pf.probe.fault-stream-packets:false}") boolean faultStreamPackets,
            @Nullable MediaProcessGuard processGuard) {
        this.mapper = mapper; this.executable = executable; this.timeoutSeconds = timeoutSeconds;this.faultStreamPackets=faultStreamPackets;
        this.processGuard = processGuard;
    }
    Map<String,Object> inspect(Path path, Duration budget) throws IOException, InterruptedException {
        return inspect(path, budget, () -> false);
    }
    Map<String,Object> inspect(Path path, Duration budget, BooleanSupplier cancelled) throws IOException, InterruptedException {
        if (processGuard == null) return inspectNative(path, budget, cancelled);
        long waitStarted = System.nanoTime();
        try {
            return processGuard.withFfprobePermit(() ->
                    inspectNative(path, budget.minusNanos(System.nanoTime() - waitStarted), cancelled));
        } catch (IOException | InterruptedException | RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("unexpected probe failure", error);
        }
    }

    private Map<String, Object> inspectNative(Path path, Duration budget, BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        long millis = Math.min(budget.toMillis(), timeoutSeconds * 1000L);
        if (millis <= 0) throw ApiError.bad("probe deadline exceeded");
        if (cancelled.getAsBoolean()) throw ApiError.conflict("probe cancelled");
        // Isolated host-fault injection: packet listing fills the pipe while a real ffprobe remains alive.
        java.util.List<String> command=new java.util.ArrayList<>(java.util.List.of(executable,"-v","error","-show_entries",
            "format=format_name,duration:stream=codec_type,index,start_time,duration,codec_name,width,height,"
                +"r_frame_rate,avg_frame_rate,sample_rate,channels:stream_disposition=attached_pic"
                +(faultStreamPackets ? ":packet=pts_time,size" : ""),
            "-of","json"));
        if(faultStreamPackets)command.add("-show_packets");
        command.add(path.toString());
        Process process = MediaProcessEnv.applyMinimal(new ProcessBuilder(command)
                .redirectErrorStream(true)).start();
        var outputHolder = new java.util.concurrent.atomic.AtomicReference<byte[]>(new byte[0]);
        Thread reader = Thread.ofVirtual().start(() -> {
            try (var in = process.getInputStream()) {
                outputHolder.set(in.readNBytes(65_537));
            } catch (IOException ignored) {
                // exit code check handles truncated output
            }
        });
        try {
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            while (process.isAlive()) {
                if (cancelled.getAsBoolean()) { terminate(process); throw ApiError.conflict("probe cancelled"); }
                long remaining = until - System.nanoTime();
                if (remaining <= 0) { terminate(process); throw ApiError.bad("probe timeout"); }
                process.waitFor(Math.min(250, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining))), TimeUnit.MILLISECONDS);
            }
            reader.join(2000);
            byte[] output = outputHolder.get();
            if (process.exitValue() != 0 || output.length > 65_536) throw ApiError.bad("unsupported media");
            JsonNode root = mapper.readTree(output);
            String format = root.path("format").path("format_name").asText("");
            int audioCount=0,firstIndex=0,channels=0,sampleRate=0;
            int width=0,height=0;
            String videoCodec="",audioCodec="",fps="";
            double audioStart=0,videoDuration=-1,audioDuration=-1;
            for (JsonNode stream : root.path("streams")) {
                String codecType=stream.path("codec_type").asText("");
                // An album cover on an audio-only file must not qualify as a playable video track.
                if ("video".equals(codecType) && width == 0 && stream.path("disposition").path("attached_pic").asInt(0)==0) {
                    width=stream.path("width").asInt(0);
                    height=stream.path("height").asInt(0);
                    videoCodec=stream.path("codec_name").asText("");
                    fps=stream.path("r_frame_rate").asText("");
                    if (fps.isBlank() || "0/0".equals(fps)) fps=stream.path("avg_frame_rate").asText("");
                    videoDuration=parseFinite(stream.path("duration").asText(""));
                } else if ("audio".equals(codecType)) {
                    if(audioCount==0){
                        firstIndex=stream.path("index").asInt(0);
                        channels=stream.path("channels").asInt(0);
                        sampleRate=stream.path("sample_rate").asInt(0);
                        audioCodec=stream.path("codec_name").asText("");
                        audioStart=parseFinite(stream.path("start_time").asText("0"));
                        audioDuration=parseFinite(stream.path("duration").asText(""));
                    }
                    audioCount++;
                }
            }
            String kind;
            if (format.contains("wav")) {
                kind = "WAV";
            } else if (format.contains("mp4") || format.contains("mov") || format.contains("m4a")) {
                kind = "MP4";
            } else if (format.contains("mp3")) {
                kind = "MP3";
            } else if (format.contains("webm") || format.contains("matroska")) {
                kind = "WEBM";
            } else if (format.contains("flac")) {
                kind = "FLAC";
            } else if (format.contains("ogg")) {
                kind = "OGG";
            } else {
                throw ApiError.bad("unsupported media");
            }
            double duration = root.path("format").path("duration").asDouble(-1);
            if (!Double.isFinite(duration) || duration <= 0 || duration > 7200) {
                throw ApiError.bad("invalid duration");
            }
            if(audioCount>0 && (!Double.isFinite(audioStart)||audioStart<0||audioStart>=duration))throw ApiError.bad("audio timeline invalid");
            long avDiffMs = videoDuration > 0 && audioDuration > 0 && Double.isFinite(videoDuration) && Double.isFinite(audioDuration)
                    ? Math.round(Math.abs(videoDuration - audioDuration) * 1000.0) : -1L;
            double parsedFps=parseRate(fps);
            return Map.ofEntries(
                    Map.entry("kind", kind), Map.entry("duration_seconds", duration), Map.entry("format", format),
                    Map.entry("audio_stream_count",audioCount), Map.entry("audio_stream_index",firstIndex),
                    Map.entry("audio_start_ms",Math.round(audioStart*1000)), Map.entry("channels",channels),
                    Map.entry("width", width), Map.entry("height", height), Map.entry("fps", parsedFps),
                    Map.entry("videoCodec", videoCodec), Map.entry("audioCodec", audioCodec),
                    Map.entry("audioSampleRate", sampleRate), Map.entry("audioChannels", channels),
                    Map.entry("hasAudio", audioCount > 0), Map.entry("avDurationDiffMs", avDiffMs),
                    Map.entry("video_width", width), Map.entry("video_height", height),
                    Map.entry("video_fps", parsedFps), Map.entry("video_codec", videoCodec),
                    Map.entry("audio_codec", audioCodec), Map.entry("audio_sample_rate", sampleRate),
                    Map.entry("audio_channels", channels), Map.entry("has_audio", audioCount > 0),
                    Map.entry("av_duration_diff_ms", avDiffMs));
        } finally {
            if (process.isAlive()) terminate(process);
        }
    }
    private static void terminate(Process process) throws InterruptedException {
        var descendants=process.toHandle().descendants().toList();
        for (var child:descendants) child.destroyForcibly();
        process.destroyForcibly();
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime()<until && (process.isAlive() || descendants.stream().anyMatch(ProcessHandle::isAlive))) {
            process.waitFor(20,TimeUnit.MILLISECONDS);
        }
        if (process.isAlive() || descendants.stream().anyMatch(ProcessHandle::isAlive)) {
            throw new IllegalStateException("probe process did not stop");
        }
    }
    private static double parseFinite(String value) {
        try {
            double parsed=Double.parseDouble(value);
            return Double.isFinite(parsed) ? parsed : Double.NaN;
        } catch (NumberFormatException ignored) { return Double.NaN; }
    }
    private static double parseRate(String value) {
        if (value == null || value.isBlank()) return 0.0;
        String[] parts=value.split("/",2);
        try {
            if (parts.length == 2) {
                double denominator=Double.parseDouble(parts[1]);
                return denominator == 0 ? 0.0 : Double.parseDouble(parts[0]) / denominator;
            }
            return Double.parseDouble(value);
        } catch (NumberFormatException ignored) { return 0.0; }
    }
}
