package dev.pitayaflow.backend.upload;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.MediaService;
import dev.pitayaflow.backend.ObjectStore;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * Optional isolated HTTPS media importer for approved public OCW links.
 * Disabled by default ({@code pf.import.fetcher-enabled=false}); when explicitly enabled,
 * strictly validates URLs via {@link OutboundUrlGuard}, streams with hard byte and timeout caps
 * via {@link OutboundHttpGateway}, inspects container bytes via {@link MediaService},
 * and persists privately into {@code pf_media}.
 */
@Component
@ConditionalOnProperty(name = "pf.import.fetcher-enabled", havingValue = "true")
public final class HttpImportFetcher implements ImportFetcher {
    private final JdbcTemplate db;
    private final ObjectStore objectStore;
    private final MediaService mediaService;
    private final OutboundUrlGuard urlGuard;
    private final OutboundHttpGateway outbound;
    private final long maxBytes;
    private final long timeoutMs;

    @Autowired
    public HttpImportFetcher(
            JdbcTemplate db,
            ObjectStore objectStore,
            MediaService mediaService,
            OutboundUrlGuard urlGuard,
            OutboundHttpGateway outbound,
            @Value("${pf.import.max-bytes:33554432}") long maxBytes,
            @Value("${pf.import.timeout-ms:30000}") long timeoutMs) {
        this.db = db;
        this.objectStore = objectStore;
        this.mediaService = mediaService;
        this.urlGuard = urlGuard;
        this.outbound = outbound;
        this.maxBytes = maxBytes <= 0
                ? MediaService.MAX_UPLOAD_BYTES
                : Math.min(maxBytes, MediaService.MAX_CHUNKED_UPLOAD_BYTES);
        this.timeoutMs = Math.clamp(timeoutMs <= 0 ? 30_000L : timeoutMs, 2_000L, 120_000L);
    }

    @Override
    public String fetch(long ownerId, String importId, String approvedUrl, @Nullable String title) throws Exception {
        URI uri = urlGuard.validate(URI.create(approvedUrl));
        Duration timeout = Duration.ofMillis(timeoutMs);
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .GET()
                .build();
        Path tempFile = Files.createTempFile("pf-import-", ".bin");
        try {
            HttpResponse<InputStream> response = outbound.send(req, HttpResponse.BodyHandlers.ofInputStream(), timeout);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("import remote HTTP " + response.statusCode());
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long total = 0L;
            try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(tempFile)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > maxBytes) {
                        throw ApiError.bad("invalid file size");
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            if (total <= 0L) {
                throw ApiError.bad("invalid file size");
            }
            MediaService.UploadMetadata meta = mediaService.inspectUpload(tempFile, maxBytes);
            String mediaId = UUID.randomUUID().toString();
            String objectKey = "media/" + mediaId;
            String sha256 = HexFormat.of().formatHex(md.digest());
            String filename = resolveFilename(title, uri, meta.kind());
            objectStore.put(objectKey, tempFile);
            try {
                db.update(
                        "INSERT INTO pf_media(id, owner_id, object_key, filename, content_sha256, size_bytes, kind, status, duration_ms) "
                                + "VALUES(?,?,?,?,?,?,?,'ACTIVE',?)",
                        mediaId, ownerId, objectKey, filename, sha256, total, meta.kind(), meta.durationMs());
            } catch (RuntimeException dbFailure) {
                try {
                    objectStore.remove(objectKey);
                } catch (Exception ignored) {
                    // Best-effort cleanup to prevent orphan objects on DB write failure.
                }
                throw dbFailure;
            }
            return mediaId;
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    private static String resolveFilename(@Nullable String title, URI uri, String kind) {
        if (title != null && !title.isBlank()) {
            String clean = title.replaceAll("[\\\\/\\p{Cntrl}]", "").trim();
            if (!clean.isEmpty()) {
                return clean.length() > 120 ? clean.substring(0, 120) : clean;
            }
        }
        String path = uri.getPath();
        if (path != null && path.contains("/")) {
            String tail = path.substring(path.lastIndexOf('/') + 1).trim();
            if (!tail.isEmpty() && tail.length() <= 120) {
                return tail;
            }
        }
        return "imported-course." + kind.toLowerCase(java.util.Locale.ROOT);
    }
}
