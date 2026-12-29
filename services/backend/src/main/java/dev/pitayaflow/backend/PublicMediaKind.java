package dev.pitayaflow.backend;

import java.util.Locale;
import java.util.Map;
import org.springframework.lang.Nullable;

/** The requested publication medium and the probed tracks must agree before writing a public object. */
enum PublicMediaKind {
    MP4("video/mp4"), MP3("audio/mpeg");

    private final String contentType;

    PublicMediaKind(String contentType) {
        this.contentType = contentType;
    }

    String contentType() {
        return contentType;
    }

    static PublicMediaKind inspect(@Nullable String filename, Map<String, Object> probe) {
        // Legacy clients may omit the filename for MP4. An audio upload is always explicit.
        boolean audio = filename != null && filename.strip().toLowerCase(Locale.ROOT).endsWith(".mp3");
        if (audio && "MP3".equals(probe.get("kind")) && "mp3".equals(probe.get("format"))
                && "mp3".equals(probe.get("audio_codec")) && Boolean.TRUE.equals(probe.get("has_audio"))
                && Integer.valueOf(1).equals(probe.get("audio_stream_count"))
                && positive(probe.get("audio_channels")) && positive(probe.get("audio_sample_rate"))
                && Integer.valueOf(0).equals(probe.get("width")) && Integer.valueOf(0).equals(probe.get("height"))) {
            return MP3;
        }
        if (!audio && "MP4".equals(probe.get("kind"))
                && positive(probe.get("width")) && positive(probe.get("height"))) {
            return MP4;
        }
        throw ApiError.bad("invalid public media format");
    }

    private static boolean positive(Object value) {
        return value instanceof Number number && number.intValue() > 0;
    }
}
