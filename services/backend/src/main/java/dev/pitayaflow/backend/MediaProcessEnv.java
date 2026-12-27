package dev.pitayaflow.backend;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;

/**
 * Minimal child-process environment allowlist for native media tools ({@code ffprobe}, {@code ffmpeg}).
 *
 * <p>Never forwards application secrets ({@code PF_DB_PASSWORD}, {@code PF_BYOK_MASTER_KEY},
 * {@code PF_MINIO_SECRET_KEY}, {@code PF_MODEL_API_KEY}, {@code PF_ASR_API_KEY}, etc.) into
 * third-party native binaries parsing untrusted media bytes.
 */
public final class MediaProcessEnv {
    private static final List<String> ALLOWED_KEYS = List.of(
            "PATH", "HOME", "USER", "LOGNAME",
            "LANG", "LC_ALL", "LC_CTYPE",
            "TMPDIR", "TEMP", "TMP",
            "SystemRoot", "WINDIR", "ComSpec",
            "LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH"
    );

    private MediaProcessEnv() {}

    public static ProcessBuilder applyMinimal(ProcessBuilder builder) {
        applyMinimal(builder, System.getenv());
        return builder;
    }

    public static void applyMinimal(ProcessBuilder builder, Map<String, String> parentEnv) {
        Map<String, String> env = builder.environment();
        env.clear();
        if (parentEnv == null) return;
        for (String key : ALLOWED_KEYS) {
            String value = parentEnv.get(key);
            if (value != null && !value.isBlank()) {
                env.put(key, value);
            }
        }
    }

    /** Drain a subprocess pipe asynchronously so full stderr/stdout buffers cannot deadlock waitFor(). */
    public static Thread drainQuietly(InputStream in) {
        return Thread.ofVirtual().start(() -> {
            try (InputStream stream = in) {
                byte[] buffer = new byte[4096];
                while (stream.read(buffer) != -1) {
                    // discard native tool noise
                }
            } catch (IOException ignored) {
                // process exited or stream closed
            }
        });
    }
}
