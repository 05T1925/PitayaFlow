package dev.pitayaflow.backend.upload;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.MediaService;
import dev.pitayaflow.backend.ObjectStore;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
    private static final Logger log = LoggerFactory.getLogger(HttpImportFetcher.class);
    private static final long GATEWAY_MAX_BYTES = 32L * 1024 * 1024;
    private static final int CHECKPOINT_BYTES = 256 * 1024;
    private static final long CHECKPOINT_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long ASYNC_POLL_MS = 250L;
    private final JdbcTemplate db;
    private final ObjectStore objectStore;
    private final MediaService mediaService;
    private final OutboundUrlGuard urlGuard;
    private final OutboundHttpGateway outbound;
    private final long maxBytes;
    private final long timeoutMs;
    @Nullable
    private final ArtifactCleanupService artifactCleanup;

    public HttpImportFetcher(JdbcTemplate db, ObjectStore objectStore, MediaService mediaService,
            OutboundUrlGuard urlGuard, OutboundHttpGateway outbound, long maxBytes, long timeoutMs) {
        this(db, objectStore, mediaService, urlGuard, outbound, maxBytes, timeoutMs, null);
    }

    @Autowired
    public HttpImportFetcher(
            JdbcTemplate db,
            ObjectStore objectStore,
            MediaService mediaService,
            OutboundUrlGuard urlGuard,
            OutboundHttpGateway outbound,
            @Value("${pf.import.max-bytes:33554432}") long maxBytes,
            @Value("${pf.import.timeout-ms:30000}") long timeoutMs,
            @Nullable ArtifactCleanupService artifactCleanup) {
        this.db = db;
        this.objectStore = objectStore;
        this.mediaService = mediaService;
        this.urlGuard = urlGuard;
        this.outbound = outbound;
        this.artifactCleanup = artifactCleanup;
        this.maxBytes = maxBytes <= 0 ? GATEWAY_MAX_BYTES : Math.min(maxBytes, GATEWAY_MAX_BYTES);
        this.timeoutMs = Math.clamp(timeoutMs <= 0 ? 30_000L : timeoutMs, 2_000L, 120_000L);
    }

    @Override
    public String fetch(long ownerId, String importId, String approvedUrl, @Nullable String title) throws Exception {
        return fetch(ownerId, importId, approvedUrl, title, new FetchContext(() -> false, () -> {}));
    }

    @Override
    public String fetch(long ownerId, String importId, String approvedUrl, @Nullable String title,
            FetchContext context) throws Exception {
        context.checkpoint();
        URI uri = urlGuard.validate(URI.create(approvedUrl));
        Duration timeout = Duration.ofMillis(timeoutMs);
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .GET()
                .build();
        Path tempFile = Files.createTempFile("pf-import-", ".bin");
        try {
            HttpResponse<InputStream> response = sendWithCancellation(req, timeout, context);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long total = 0L;
            try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(tempFile)) {
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IllegalStateException("import remote HTTP " + response.statusCode());
                }
                context.checkpoint();
                long nextCheck = System.nanoTime() + CHECKPOINT_NANOS;
                long nextBytes = CHECKPOINT_BYTES;
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > maxBytes) {
                        throw ApiError.bad("BAD_REQUEST");
                    }
                    if (total >= nextBytes || System.nanoTime() - nextCheck >= 0) {
                        context.checkpoint();
                        nextBytes = total + CHECKPOINT_BYTES;
                        nextCheck = System.nanoTime() + CHECKPOINT_NANOS;
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            if (total <= 0L) {
                throw ApiError.bad("BAD_REQUEST");
            }
            context.checkpoint();
            MediaService.UploadMetadata meta = mediaService.inspectUpload(tempFile, maxBytes);
            String mediaId = UUID.randomUUID().toString();
            String objectKey = "media/" + mediaId;
            String sha256 = HexFormat.of().formatHex(md.digest());
            String filename = resolveFilename(title, uri, meta.kind());
            context.checkpoint();
            String writeId = artifactCleanup == null ? null : artifactCleanup.registerPendingWrite(
                    ownerId, "LINK_IMPORT", mediaId, "OBJECT_STORE", objectKey, 15 * 60);
            long sizeBytes = total;
            context.checkpoint();
            objectStore.put(objectKey, tempFile);
            try {
                context.checkpoint();
                context.commitMedia().accept(mediaId, () -> {
                    if (writeId != null && db.queryForList("SELECT id FROM pf_artifact_write "
                            + "WHERE id=? AND owner_id=? AND object_key=? AND status='PENDING' "
                            + "AND expires_at>NOW(3) FOR UPDATE", writeId, ownerId, objectKey).isEmpty()) {
                        throw new IllegalStateException("import write expired before commit");
                    }
                    db.update(
                            "INSERT INTO pf_media(id, owner_id, object_key, filename, content_sha256, size_bytes, kind, status, duration_ms) "
                                    + "VALUES(?,?,?,?,?,?,?,'ACTIVE',?)",
                            mediaId, ownerId, objectKey, filename, sha256, sizeBytes, meta.kind(), meta.durationMs());
                    if (artifactCleanup != null && writeId != null) artifactCleanup.commitWrite(writeId);
                });
            } catch (RuntimeException dbFailure) {
                try {
                    // A connection can fail while reporting a successful commit. Never remove a referenced object.
                    if (db.queryForList("SELECT id FROM pf_media WHERE id=? AND owner_id=? AND object_key=?",
                            mediaId, ownerId, objectKey).isEmpty()) {
                        objectStore.remove(objectKey);
                    }
                } catch (Exception cleanupFailure) {
                    dbFailure.addSuppressed(cleanupFailure);
                    log.warn("link_import_cleanup_deferred import_id={} type={}", importId, cleanupFailure.getClass().getSimpleName());
                }
                throw dbFailure;
            }
            return mediaId;
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    private HttpResponse<InputStream> sendWithCancellation(
            HttpRequest req, Duration timeout, FetchContext context) throws Exception {
        CompletableFuture<HttpResponse<InputStream>> future =
                outbound.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream(), timeout);
        if (future == null) {
            // Preserve compatibility with unit mocks that only stub OutboundHttpGateway.send().
            return outbound.send(req, HttpResponse.BodyHandlers.ofInputStream(), timeout);
        }
        AtomicBoolean abandoned = new AtomicBoolean(false);
        future.whenComplete((resp, err) -> {
            if (abandoned.get() && resp != null) {
                closeResponseQuietly(resp);
            }
        });
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        long nextLeaseRenewNanos = System.nanoTime() + CHECKPOINT_NANOS;
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted() || context.shouldCancel().getAsBoolean()) {
                    abandoned.set(true);
                    cancelAndClose(future);
                    throw new CancellationException("import cancelled or lease lost");
                }
                long now = System.nanoTime();
                if (now - nextLeaseRenewNanos >= 0L) {
                    context.checkpoint();
                    nextLeaseRenewNanos = now + CHECKPOINT_NANOS;
                }
                long leftNanos = deadlineNanos - now;
                if (leftNanos <= 0L) {
                    abandoned.set(true);
                    cancelAndClose(future);
                    throw new HttpTimeoutException("import remote HTTP timed out");
                }
                long waitMs = Math.min(ASYNC_POLL_MS, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(leftNanos)));
                try {
                    HttpResponse<InputStream> response = future.get(waitMs, TimeUnit.MILLISECONDS);
                    if (Thread.currentThread().isInterrupted() || context.shouldCancel().getAsBoolean()) {
                        closeResponseQuietly(response);
                        throw new CancellationException("import cancelled or lease lost");
                    }
                    return response;
                } catch (TimeoutException waiting) {
                    // Poll cancellation and lease renewal while remote response headers are in flight.
                }
            }
        } catch (ExecutionException execEx) {
            abandoned.set(true);
            cancelAndClose(future);
            Throwable cause = execEx.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw new IOException("import remote HTTP failed", cause);
        } catch (InterruptedException interrupted) {
            abandoned.set(true);
            cancelAndClose(future);
            Thread.currentThread().interrupt();
            CancellationException cancelled = new CancellationException("import cancelled or interrupted");
            cancelled.initCause(interrupted);
            throw cancelled;
        } catch (CancellationException cancelled) {
            abandoned.set(true);
            cancelAndClose(future);
            throw cancelled;
        }
    }

    private static void cancelAndClose(CompletableFuture<HttpResponse<InputStream>> future) {
        if (future.isDone() && !future.isCancelled() && !future.isCompletedExceptionally()) {
            closeResponseQuietly(future.getNow(null));
        }
        future.cancel(true);
    }

    private static void closeResponseQuietly(@Nullable HttpResponse<InputStream> response) {
        if (response == null) {
            return;
        }
        InputStream body = response.body();
        if (body == null) {
            return;
        }
        try {
            body.close();
        } catch (IOException closeError) {
            log.debug("link_import_cancelled_stream_close_failed type={}", closeError.getClass().getSimpleName());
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
