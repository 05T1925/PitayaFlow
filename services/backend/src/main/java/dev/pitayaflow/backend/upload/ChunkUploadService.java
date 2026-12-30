package dev.pitayaflow.backend.upload;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.MediaService;
import dev.pitayaflow.backend.ObjectStore;
import dev.pitayaflow.backend.PublicVideoService;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Resumable chunked upload session manager backed by {@code pf_upload_session}
 * with optimistic fencing tokens, out-of-transaction streaming merge, optional
 * object-store persistence into {@code pf_media}, and guaranteed staging cleanup.
 */
@Service
public final class ChunkUploadService {
    public static final long MAX_TOTAL_SIZE = MediaService.MAX_CHUNKED_UPLOAD_BYTES;
    public static final int DEFAULT_CHUNK_SIZE = 5 * 1024 * 1024;
    public static final int MAX_CHUNK_SIZE = (int) MediaService.MAX_UPLOAD_BYTES;
    public static final int MAX_CHUNKS = 10_000;

    private static final Logger log = LoggerFactory.getLogger(ChunkUploadService.class);
    private static final int SESSION_TTL_HOURS = 24;
    private static final long DEFAULT_MERGE_LEASE_SECONDS = 120L;
    private static final int DEFAULT_IN_FLIGHT_UPLOADS = 16;
    private static final int DEFAULT_IN_FLIGHT_UPLOADS_PER_USER = 4;
    private static final int DEFAULT_IN_FLIGHT_MERGES = 4;
    private static final int DEFAULT_MAX_OPEN_SESSIONS_PER_USER = 8;
    private static final long DEFAULT_MAX_OPEN_BYTES_PER_USER = 512L * 1024 * 1024;
    private static final long DEFAULT_MIN_FREE_DISK_BYTES = 512L * 1024 * 1024;
    private static final long INCOMING_TEMP_STALE_SECONDS = 15L * 60L;
    private static final int LOCAL_CLEANUP_SCAN_LIMIT = 200;
    private static final int REMOTE_CHUNK_PENDING_TTL_SECONDS = 1_800;
    private static final int STREAM_BUFFER_SIZE = 64 * 1024;
    private static final int MAX_FILENAME_LENGTH = 255;
    private static final int MAX_CONTENT_TYPE_LENGTH = 128;
    private static final Pattern SAFE_UPLOAD_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern MIME_TYPE = Pattern.compile(
            "^[A-Za-z0-9][A-Za-z0-9.+-]*/[A-Za-z0-9][A-Za-z0-9.+-]*(?:\\s*;.*)?$");
    private static final TypeReference<List<Integer>> INT_LIST_TYPE = new TypeReference<>() {};

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ObjectMapper mapper;
    @Nullable
    private final ObjectStore objectStore;
    @Nullable
    private final MediaService media;
    @Nullable
    private final ArtifactCleanupService artifactCleanup;
    @Nullable
    private final PitayaMetrics metrics;
    private final Path stagingRoot;
    private final long maxTotalSize;
    private final boolean remoteChunkStaging;
    private final Semaphore inFlightUploads;
    private final Semaphore inFlightMerges;
    private final ConcurrentHashMap<Long, AtomicInteger> inFlightByUser = new ConcurrentHashMap<>();
    private final int maxInFlightUploadsPerUser;
    private final int maxOpenSessionsPerUser;
    private final long maxOpenBytesPerUser;
    private final long minFreeDiskBytes;
    @Value("${pf.upload.merge-lease-seconds:120}")
    private long mergeLeaseSeconds = DEFAULT_MERGE_LEASE_SECONDS;

    @Autowired
    public ChunkUploadService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            ObjectStore objectStore,
            MediaService media,
            @Nullable ArtifactCleanupService artifactCleanup,
            @Nullable PitayaMetrics metrics,
            @Value("${pf.upload.staging-dir:}") String stagingDir,
            @Value("${pf.upload.max-total-bytes:167772160}") long maxTotalSize,
            @Value("${pf.upload.remote-staging-enabled:true}") boolean remoteChunkStaging,
            @Value("${pf.upload.max-in-flight:16}") int maxInFlightUploads,
            @Value("${pf.upload.max-in-flight-per-user:4}") int maxInFlightUploadsPerUser,
            @Value("${pf.upload.max-in-flight-merges:4}") int maxInFlightMerges,
            @Value("${pf.upload.max-open-sessions-per-user:8}") int maxOpenSessionsPerUser,
            @Value("${pf.upload.max-open-bytes-per-user:536870912}") long maxOpenBytesPerUser,
            @Value("${pf.upload.min-free-disk-bytes:536870912}") long minFreeDiskBytes) {
        this(db, transaction, mapper, objectStore, media, artifactCleanup, metrics,
                resolveStagingRoot(stagingDir), maxTotalSize, remoteChunkStaging,
                maxInFlightUploads, maxInFlightUploadsPerUser,
                maxInFlightMerges, maxOpenSessionsPerUser, maxOpenBytesPerUser, minFreeDiskBytes);
    }

    public ChunkUploadService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            @Nullable ObjectStore objectStore,
            @Nullable MediaService media,
            Path stagingRoot) {
        this(db, transaction, mapper, objectStore, media, null, null, stagingRoot, MAX_TOTAL_SIZE, false,
                DEFAULT_IN_FLIGHT_UPLOADS, DEFAULT_IN_FLIGHT_UPLOADS_PER_USER);
    }

    public ChunkUploadService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            @Nullable ObjectStore objectStore,
            @Nullable MediaService media,
            @Nullable ArtifactCleanupService artifactCleanup,
            Path stagingRoot) {
        this(db, transaction, mapper, objectStore, media, artifactCleanup, null, stagingRoot, MAX_TOTAL_SIZE, false,
                DEFAULT_IN_FLIGHT_UPLOADS, DEFAULT_IN_FLIGHT_UPLOADS_PER_USER);
    }

    public ChunkUploadService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            @Nullable ObjectStore objectStore,
            @Nullable MediaService media,
            @Nullable ArtifactCleanupService artifactCleanup,
            Path stagingRoot,
            long maxTotalSize,
            boolean remoteChunkStaging) {
        this(db, transaction, mapper, objectStore, media, artifactCleanup, null,
                stagingRoot, maxTotalSize, remoteChunkStaging,
                DEFAULT_IN_FLIGHT_UPLOADS, DEFAULT_IN_FLIGHT_UPLOADS_PER_USER);
    }

    public ChunkUploadService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            @Nullable ObjectStore objectStore,
            @Nullable MediaService media,
            @Nullable ArtifactCleanupService artifactCleanup,
            @Nullable PitayaMetrics metrics,
            Path stagingRoot,
            long maxTotalSize,
            boolean remoteChunkStaging) {
        this(db, transaction, mapper, objectStore, media, artifactCleanup, metrics, stagingRoot, maxTotalSize,
                remoteChunkStaging, DEFAULT_IN_FLIGHT_UPLOADS, DEFAULT_IN_FLIGHT_UPLOADS_PER_USER);
    }

    public ChunkUploadService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            @Nullable ObjectStore objectStore,
            @Nullable MediaService media,
            @Nullable ArtifactCleanupService artifactCleanup,
            @Nullable PitayaMetrics metrics,
            Path stagingRoot,
            long maxTotalSize,
            boolean remoteChunkStaging,
            int maxInFlightUploads,
            int maxInFlightUploadsPerUser) {
        this(db, transaction, mapper, objectStore, media, artifactCleanup, metrics, stagingRoot, maxTotalSize,
                remoteChunkStaging, maxInFlightUploads, maxInFlightUploadsPerUser,
                DEFAULT_IN_FLIGHT_MERGES, DEFAULT_MAX_OPEN_SESSIONS_PER_USER, DEFAULT_MAX_OPEN_BYTES_PER_USER);
    }

    public ChunkUploadService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            @Nullable ObjectStore objectStore,
            @Nullable MediaService media,
            @Nullable ArtifactCleanupService artifactCleanup,
            @Nullable PitayaMetrics metrics,
            Path stagingRoot,
            long maxTotalSize,
            boolean remoteChunkStaging,
            int maxInFlightUploads,
            int maxInFlightUploadsPerUser,
            int maxInFlightMerges,
            int maxOpenSessionsPerUser,
            long maxOpenBytesPerUser) {
        this(db, transaction, mapper, objectStore, media, artifactCleanup, metrics, stagingRoot, maxTotalSize,
                remoteChunkStaging, maxInFlightUploads, maxInFlightUploadsPerUser,
                maxInFlightMerges, maxOpenSessionsPerUser, maxOpenBytesPerUser, DEFAULT_MIN_FREE_DISK_BYTES);
    }

    public ChunkUploadService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            @Nullable ObjectStore objectStore,
            @Nullable MediaService media,
            @Nullable ArtifactCleanupService artifactCleanup,
            @Nullable PitayaMetrics metrics,
            Path stagingRoot,
            long maxTotalSize,
            boolean remoteChunkStaging,
            int maxInFlightUploads,
            int maxInFlightUploadsPerUser,
            int maxInFlightMerges,
            int maxOpenSessionsPerUser,
            long maxOpenBytesPerUser,
            long minFreeDiskBytes) {
        this.db = db;
        this.transaction = transaction;
        this.mapper = mapper;
        this.objectStore = objectStore;
        this.media = objectStore == null ? null : Objects.requireNonNull(media, "private media validator");
        this.artifactCleanup = artifactCleanup;
        this.metrics = metrics;
        this.stagingRoot = stagingRoot.toAbsolutePath().normalize();
        this.maxTotalSize = maxTotalSize <= 0 ? MAX_TOTAL_SIZE : Math.min(maxTotalSize, MAX_TOTAL_SIZE);
        this.remoteChunkStaging = remoteChunkStaging && objectStore != null;
        this.inFlightUploads = new Semaphore(Math.max(1, maxInFlightUploads), true);
        this.inFlightMerges = new Semaphore(Math.max(1, maxInFlightMerges), true);
        this.maxInFlightUploadsPerUser = Math.max(1, maxInFlightUploadsPerUser);
        this.maxOpenSessionsPerUser = Math.max(1, maxOpenSessionsPerUser);
        this.maxOpenBytesPerUser = maxOpenBytesPerUser <= 0 ? DEFAULT_MAX_OPEN_BYTES_PER_USER : maxOpenBytesPerUser;
        this.minFreeDiskBytes = minFreeDiskBytes < 0 ? DEFAULT_MIN_FREE_DISK_BYTES : minFreeDiskBytes;
    }

    public ChunkUploadService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            Path stagingRoot) {
        this(db, transaction, mapper, null, null, stagingRoot);
    }

    public ChunkUploadService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            Path stagingRoot,
            long minFreeDiskBytes) {
        this(db, transaction, mapper, null, null, null, null, stagingRoot, MAX_TOTAL_SIZE, false,
                DEFAULT_IN_FLIGHT_UPLOADS, DEFAULT_IN_FLIGHT_UPLOADS_PER_USER,
                DEFAULT_IN_FLIGHT_MERGES, DEFAULT_MAX_OPEN_SESSIONS_PER_USER,
                DEFAULT_MAX_OPEN_BYTES_PER_USER, minFreeDiskBytes);
    }

    private record SessionRow(
            String uploadId,
            long ownerId,
            String filename,
            String contentType,
            long totalSize,
            int chunkSize,
            int totalChunks,
            String receivedChunksJson,
            String manifestSha256,
            String contentSha256,
            long fenceToken,
            String status,
            String mediaId,
            String publicTitle,
            boolean rightsConfirmed,
            String videoId,
            boolean expired) {}

    private record MergeClaim(SessionRow session, List<Integer> received, long mergingFence) {}

    private record MergeResult(String sha256, String manifestSha256, long mergedSize, Path mergedFile) {}

    public Map<String, Object> initSession(
            long ownerId, String rawFilename, String rawContentType, long totalSize,
            @Nullable Integer requestedChunkSize, String manifestSha256) {
        return beginSession(ownerId, rawFilename, rawContentType, totalSize, requestedChunkSize, manifestSha256, null);
    }

    public long maxTotalSize() {
        return maxTotalSize;
    }

    public Map<String, Object> initPublicDraft(
            long ownerId, String filename, String contentType, long totalSize, Integer requestedChunkSize,
            String manifestSha256, String title, boolean rightsConfirmed) {
        PublicVideoService.validatePublication(title, rightsConfirmed);
        return beginSession(ownerId, filename, contentType, totalSize, requestedChunkSize, manifestSha256, title.strip());
    }

    private Map<String, Object> beginSession(
            long ownerId, String rawFilename, String rawContentType, long totalSize,
            @Nullable Integer requestedChunkSize, String manifestSha256, @Nullable String publicTitle) {
        if (manifestSha256 == null || !manifestSha256.matches("[a-f0-9]{64}")) {
            throw ApiError.bad("UPLOAD_CHUNK_INVALID");
        }
        String filename = validateFilename(rawFilename);
        String contentType = validateContentType(rawContentType);
        if (totalSize <= 0 || totalSize > maxTotalSize) {
            throw ApiError.bad("invalid file size");
        }
        int chunkSize = requestedChunkSize == null ? DEFAULT_CHUNK_SIZE : requestedChunkSize;
        if (chunkSize <= 0 || chunkSize > MAX_CHUNK_SIZE) {
            throw ApiError.bad("invalid chunk_size");
        }
        long computedChunks = (totalSize + chunkSize - 1L) / chunkSize;
        if (computedChunks <= 0 || computedChunks > MAX_CHUNKS) {
            throw ApiError.bad("chunk count exceeds limit");
        }
        int totalChunks = (int) computedChunks;
        String uploadId = UUID.randomUUID().toString();
        transaction.execute(txStatus -> {
            db.queryForList("SELECT id FROM pf_user WHERE id=? FOR UPDATE", ownerId);
            List<Map<String, Object>> quotaRows = db.queryForList(
                    "SELECT COUNT(*) AS active_count, COALESCE(SUM(total_size), 0) AS active_bytes "
                            + "FROM pf_upload_session WHERE owner_id=? AND status IN ('OPEN','MERGING') AND expires_at>NOW(3)",
                    ownerId);
            if (!quotaRows.isEmpty()) {
                Map<String, Object> quota = quotaRows.getFirst();
                int activeCount = ((Number) quota.get("active_count")).intValue();
                long activeBytes = ((Number) quota.get("active_bytes")).longValue();
                if (activeCount >= maxOpenSessionsPerUser || activeBytes + totalSize > maxOpenBytesPerUser) {
                    throw ApiError.tooManyRequests("TOO_MANY_REQUESTS");
                }
            }
            db.update(
                    "INSERT INTO pf_upload_session("
                            + "upload_id, owner_id, filename, content_type, total_size, chunk_size, total_chunks, "
                            + "manifest_sha256, received_chunks_json, fence_token, status, expires_at, public_title, public_rights_confirmed_at) "
                            + "VALUES(?,?,?,?,?,?,?,?,'[]',1,'OPEN', DATE_ADD(NOW(3), INTERVAL ? HOUR),?,IF(? IS NULL,NULL,NOW(3)))",
                    uploadId, ownerId, filename, contentType, totalSize, chunkSize, totalChunks, manifestSha256, SESSION_TTL_HOURS,
                    publicTitle, publicTitle);
            return null;
        });
        var view = buildView(uploadId, filename, contentType, totalSize, chunkSize, totalChunks, List.of(), manifestSha256, null, 1L, "OPEN", null);
        return withDestination(view, publicTitle, null);
    }

    private static Map<String, Object> withDestination(Map<String, Object> view, String publicTitle, String videoId) {
        if (publicTitle != null) {
            view.put("public_title", publicTitle);
            if (videoId != null) view.put("video_id", videoId);
        }
        return view;
    }

    public Map<String, Object> getSession(long ownerId, String uploadId) {
        String safeId = requireSafeUploadId(uploadId);
        SessionRow row = loadOwnedSession(ownerId, safeId, false);
        return sessionView(row);
    }

    private Map<String, Object> sessionView(SessionRow row) {
        List<Integer> received = List.copyOf(parseReceivedChunks(row.receivedChunksJson()));
        return withDestination(buildView(
                row.uploadId(),
                row.filename(),
                row.contentType(),
                row.totalSize(),
                row.chunkSize(),
                row.totalChunks(),
                received,
                row.manifestSha256(),
                row.contentSha256(),
                row.fenceToken(),
                row.expired() && "OPEN".equals(row.status()) ? "EXPIRED" : row.status(),
                row.mediaId()), row.publicTitle(), row.videoId());
    }

    int expectedChunkSize(long ownerId, String uploadId, int index) {
        return expectedChunkSize(loadOwnedSession(ownerId, requireSafeUploadId(uploadId), false), index);
    }

    private int expectedChunkSize(SessionRow session, int index) {
        if (!"OPEN".equals(session.status())) {
            throw ApiError.conflict("UPLOAD_SESSION_NOT_OPEN");
        }
        if (index < 0 || index >= session.totalChunks()) {
            throw ApiError.bad("UPLOAD_CHUNK_INVALID");
        }
        requireWritable(session);
        long size = Math.min(session.chunkSize(), session.totalSize() - (long) index * session.chunkSize());
        if (size < 1 || size > MAX_CHUNK_SIZE) {
            throw ApiError.bad("UPLOAD_CHUNK_INVALID");
        }
        return (int) size;
    }

    public Map<String, Object> uploadChunk(long ownerId, String uploadId, int index, byte[] payload) {
        if (payload == null || payload.length == 0 || payload.length > MAX_CHUNK_SIZE) {
            throw ApiError.bad(payload == null || payload.length == 0 ? "chunk payload is empty" : "UPLOAD_CHUNK_INVALID");
        }
        try {
            return withUploadPermit(ownerId, () -> {
                String safeId = requireSafeUploadId(uploadId);
                requireDiskHeadroom(payload.length);
                Path sessionDir = resolveSessionDir(safeId);
                Files.createDirectories(sessionDir);
                Path staged = Files.createTempFile(sessionDir, "incoming-", ".tmp");
                try {
                    Files.write(staged, payload);
                    return uploadChunkFile(ownerId, safeId, index, staged, payload.length, sha256Hex(payload));
                } finally {
                    deleteQuietly(staged, safeId);
                }
            });
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("failed to stage upload chunk", failure);
        }
    }

    public Map<String, Object> uploadChunk(long ownerId, String uploadId, int index, InputStream input, int expectedSize)
            throws IOException {
        if (input == null || expectedSize <= 0 || expectedSize > MAX_CHUNK_SIZE) {
            throw ApiError.bad("UPLOAD_CHUNK_INVALID");
        }
        try {
            return withUploadPermit(ownerId, () -> {
                String safeId = requireSafeUploadId(uploadId);
                requireDiskHeadroom(expectedSize);
                Path sessionDir = resolveSessionDir(safeId);
                Files.createDirectories(sessionDir);
                Path staged = Files.createTempFile(sessionDir, "incoming-", ".tmp");
                try {
                    String digest = copyExactChunk(input, staged, expectedSize);
                    return uploadChunkFile(ownerId, safeId, index, staged, expectedSize, digest);
                } finally {
                    deleteQuietly(staged, safeId);
                }
            });
        } catch (RuntimeException failure) {
            throw failure;
        } catch (IOException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException("failed to stage upload chunk", failure);
        }
    }

    private Map<String, Object> uploadChunkFile(
            long ownerId, String safeId, int index, Path staged, long payloadSize, String chunkSha256) {
        if (index < 0) {
            throw ApiError.bad("chunk index must be non-negative");
        }
        // Remote object-store I/O remains outside the row lock. The digest and exact size were verified before entry.
        boolean stagedBeforeLock = false;
        String remoteWriteId = null;
        if (remoteChunkStaging) {
            SessionRow snapshot = loadOwnedSession(ownerId, safeId, false);
            int preflightSize = expectedChunkSize(snapshot, index);
            if (payloadSize != preflightSize) {
                throw ApiError.bad("UPLOAD_CHUNK_INVALID");
            }
            TreeSet<Integer> preflightReceived = parseReceivedChunks(snapshot.receivedChunksJson());
            if (!preflightReceived.contains(index)) {
                if (artifactCleanup != null) {
                    remoteWriteId = artifactCleanup.registerPendingWrite(
                            ownerId, "UPLOAD_CHUNK", safeId, "OBJECT",
                            remotePartKey(safeId, index, chunkSha256), REMOTE_CHUNK_PENDING_TTL_SECONDS);
                }
                writeChunkPart(safeId, index, chunkSha256, staged);
                stagedBeforeLock = true;
            }
        }
        final boolean alreadyStagedRemotely = stagedBeforeLock;
        final String pendingRemoteWriteId = remoteWriteId;
        final boolean[] verifyDuplicateOutsideLock = {false};
        Map<String, Object> result;
        try {
            result = transaction.execute(txStatus -> {
                SessionRow locked = loadOwnedSession(ownerId, safeId, true);
                int expectedSize = expectedChunkSize(locked, index);
                if (payloadSize != expectedSize) {
                    throw ApiError.bad("UPLOAD_CHUNK_INVALID");
                }
                TreeSet<Integer> received = parseReceivedChunks(locked.receivedChunksJson());
                if (remoteChunkStaging) {
                    List<Map<String, Object>> bindings = db.queryForList(
                            "SELECT sha256,object_key,size_bytes FROM pf_upload_chunk_binding WHERE upload_id=? AND part_index=? FOR UPDATE",
                            safeId, index);
                    if (!bindings.isEmpty()) {
                        String boundSha = String.valueOf(bindings.getFirst().get("sha256"));
                        if (!boundSha.equals(chunkSha256)) {
                            throw ApiError.conflict("UPLOAD_CHUNK_CONFLICT");
                        }
                    } else {
                        db.update("INSERT INTO pf_upload_chunk_binding(upload_id,part_index,sha256,object_key,size_bytes) VALUES(?,?,?,?,?)",
                                safeId, index, chunkSha256, remotePartKey(safeId, index, chunkSha256), payloadSize);
                    }
                    if (artifactCleanup != null && pendingRemoteWriteId != null) {
                        artifactCleanup.commitWrite(pendingRemoteWriteId);
                    }
                }
                if (received.contains(index)) {
                    verifyDuplicateOutsideLock[0] = true;
                    Map<String, Object> replay = sessionView(locked);
                    replay.put("chunk_index", index);
                    replay.put("chunk_size_bytes", payloadSize);
                    replay.put("chunk_sha256", chunkSha256);
                    return replay;
                }
                if (!alreadyStagedRemotely) writeChunkPart(safeId, index, chunkSha256, staged);
                received.add(index);
                String updatedJson = serializeReceivedChunks(received);
                int updated = db.update(
                        "UPDATE pf_upload_session SET received_chunks_json=?, fence_token=fence_token+1, updated_at=NOW(3) "
                                + "WHERE upload_id=? AND owner_id=? AND fence_token=? AND status='OPEN' AND expires_at>NOW(3)",
                        updatedJson, safeId, ownerId, locked.fenceToken());
                if (updated != 1) throw ApiError.conflict("upload session changed concurrently");
                Map<String, Object> view = buildView(locked.uploadId(), locked.filename(), locked.contentType(),
                        locked.totalSize(), locked.chunkSize(), locked.totalChunks(), List.copyOf(received),
                        locked.manifestSha256(), locked.contentSha256(), locked.fenceToken() + 1,
                        locked.status(), locked.mediaId());
                withDestination(view, locked.publicTitle(), locked.videoId());
                view.put("chunk_index", index);
                view.put("chunk_size_bytes", payloadSize);
                view.put("chunk_sha256", chunkSha256);
                return view;
            });
        } catch (RuntimeException failure) {
            if (remoteChunkStaging && stagedBeforeLock) cleanupRemotePartIfUnbound(safeId, index, chunkSha256);
            throw failure;
        }
        if (verifyDuplicateOutsideLock[0]
                && !stagedDigestForPart(safeId, index, (int) payloadSize).equals(chunkSha256)) {
            throw ApiError.conflict("UPLOAD_CHUNK_CONFLICT");
        }
        if (metrics != null) metrics.recordUploadChunkBytes(payloadSize, remoteChunkStaging);
        return result;
    }

    public Map<String, Object> completeSession(long ownerId, String uploadId, long expectedFenceToken) {
        return completeSession(ownerId, uploadId, expectedFenceToken, null);
    }

    public Map<String, Object> completeSession(long ownerId, String uploadId, long expectedFenceToken,
                                               @Nullable PublicVideoService publicDrafts) {
        String safeId = requireSafeUploadId(uploadId);
        if (expectedFenceToken < 1) {
            throw ApiError.bad("invalid fence_token");
        }

        boolean mergePermitAcquired = false;
        try {
            mergePermitAcquired = inFlightMerges.tryAcquire(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw ApiError.tooManyRequests("TOO_MANY_REQUESTS");
        }
        if (!mergePermitAcquired) {
            throw ApiError.tooManyRequests("TOO_MANY_REQUESTS");
        }
        try {
            return completeSessionWithPermit(ownerId, safeId, expectedFenceToken, publicDrafts);
        } finally {
            inFlightMerges.release();
        }
    }

    private Map<String, Object> completeSessionWithPermit(long ownerId, String safeId, long expectedFenceToken,
                                                          @Nullable PublicVideoService publicDrafts) {

        // Phase 1 (short transaction): validate fence token & chunk completeness, claim MERGING state.
        MergeClaim claim = Objects.requireNonNull(transaction.execute(txStatus -> {
            SessionRow locked = loadOwnedSession(ownerId, safeId, true);
            if ((publicDrafts != null) != (locked.publicTitle() != null)) {
                throw ApiError.conflict("upload destination mismatch");
            }
            if ("COMPLETED".equals(locked.status())) {
                if (locked.fenceToken() - 1 != expectedFenceToken) {
                    throw ApiError.conflict("fence token mismatch");
                }
                return new MergeClaim(locked, List.of(), locked.fenceToken());
            }
            if ("MERGING".equals(locked.status())) {
                requireWritable(locked);
                if (locked.fenceToken() != expectedFenceToken) throw ApiError.conflict("fence token mismatch");
                int reclaimed = db.update(
                        "UPDATE pf_upload_session SET merge_lease_until=DATE_ADD(NOW(3),INTERVAL ? SECOND),"
                                + "fence_token=fence_token+1,updated_at=NOW(3) WHERE upload_id=? AND owner_id=? "
                                + "AND status='MERGING' AND merge_lease_until<NOW(3)",
                        mergeLeaseSeconds, safeId, ownerId);
                if (reclaimed != 1) {
                    throw ApiError.conflict("upload merge is leased by another worker");
                }
                return new MergeClaim(
                        locked, List.copyOf(parseReceivedChunks(locked.receivedChunksJson())), locked.fenceToken() + 1);
            }
            if (!"OPEN".equals(locked.status())) {
                throw ApiError.conflict("upload session is not open");
            }
            requireWritable(locked);
            if (locked.fenceToken() != expectedFenceToken) {
                throw ApiError.conflict("fence token mismatch");
            }
            TreeSet<Integer> received = parseReceivedChunks(locked.receivedChunksJson());
            for (int i = 0; i < locked.totalChunks(); i++) {
                if (!received.contains(i)) {
                    throw ApiError.conflict("missing upload chunk " + i);
                }
            }
            int claimed = db.update(
                    "UPDATE pf_upload_session SET status='MERGING', fence_token=fence_token+1,"
                            + "merge_lease_until=DATE_ADD(NOW(3),INTERVAL ? SECOND), updated_at=NOW(3) "
                            + "WHERE upload_id=? AND owner_id=? AND fence_token=? AND status='OPEN' AND expires_at>NOW(3)",
                    mergeLeaseSeconds, safeId, ownerId, expectedFenceToken);
            if (claimed != 1) {
                throw ApiError.conflict("upload session changed concurrently");
            }
            return new MergeClaim(locked, List.copyOf(received), expectedFenceToken + 1);
        }), "merge claim transaction returned null");

        if ("COMPLETED".equals(claim.session().status())) {
            Map<String, Object> replay = sessionView(claim.session());
            replay.put("merged_size", claim.session().totalSize());
            return replay;
        }

        // Phase 2 (outside transaction): stream-merge chunk files, verify exact total size, upload to ObjectStore.
        String uploadedObjectKey = null;
        boolean finalized = false;
        boolean markedFailed = false;
        try {
            MergeResult merged = mergeChunkFiles(safeId, claim.session().totalChunks(), claim.session().totalSize());
            if (merged.mergedSize() != claim.session().totalSize()) {
                markSessionFailed(ownerId, safeId, claim.mergingFence());
                markedFailed = true;
                throw ApiError.conflict("merged file size mismatch");
            }

            if (!merged.manifestSha256().equals(claim.session().manifestSha256())) {
                throw ApiError.conflict("UPLOAD_DIGEST_MISMATCH");
            }

            if (publicDrafts != null) {
                SessionRow session = claim.session();
                String videoId = publicDrafts.uploadChunkedDraft(ownerId, session.publicTitle(), session.rightsConfirmed(),
                        session.filename(), merged.mergedFile(), merged.sha256(), id -> {
                            int updated = db.update("UPDATE pf_upload_session SET status='COMPLETED',content_sha256=?,"
                                    + "video_id=?,merge_lease_until=NULL,updated_at=NOW(3) WHERE upload_id=? AND owner_id=? "
                                    + "AND fence_token=? AND status='MERGING' AND expires_at>NOW(3) AND public_title=? "
                                    + "AND public_rights_confirmed_at IS NOT NULL AND media_id IS NULL",
                                    merged.sha256(), id, safeId, ownerId, claim.mergingFence(), session.publicTitle());
                            if (updated != 1) throw ApiError.conflict("upload session changed concurrently");
                        });
                finalized = true;
                var view = buildView(safeId, session.filename(), session.contentType(), session.totalSize(),
                        session.chunkSize(), session.totalChunks(), claim.received(), session.manifestSha256(),
                        merged.sha256(), claim.mergingFence(), "COMPLETED", null);
                view.put("merged_size", merged.mergedSize());
                return withDestination(view, session.publicTitle(), videoId);
            }
            String createdMediaId = claim.session().mediaId();
            MediaService.UploadMetadata metadata = null;
            String artifactWriteId = null;
            if (objectStore != null) {
                createdMediaId = UUID.randomUUID().toString();
                String objectKey = "media/" + createdMediaId;
                metadata = Objects.requireNonNull(media).inspectUpload(merged.mergedFile(), this.maxTotalSize);
                if (artifactCleanup != null) {
                    artifactWriteId = artifactCleanup.registerPendingWrite(
                            ownerId, "MEDIA", createdMediaId, "OBJECT", objectKey, 600);
                }
                objectStore.put(objectKey, merged.mergedFile());
                uploadedObjectKey = objectKey;
            }

            // Phase 3 (short transaction): insert pf_media (when ObjectStore is configured) and mark COMPLETED.
            String finalMediaId = createdMediaId;
            String finalObjectKey = uploadedObjectKey;
            String finalArtifactWriteId = artifactWriteId;
            MediaService.UploadMetadata inspected = metadata;
            Map<String, Object> result = Objects.requireNonNull(transaction.execute(txStatus -> {
                if (finalObjectKey != null && finalMediaId != null) {
                    db.update(
                            "INSERT INTO pf_media(id, owner_id, object_key, filename, content_sha256, size_bytes, kind, status, duration_ms) "
                                    + "VALUES(?,?,?,?,?,?,?,'ACTIVE',?)",
                            finalMediaId,
                            ownerId,
                            finalObjectKey,
                            claim.session().filename(),
                            merged.sha256(),
                            merged.mergedSize(),
                            Objects.requireNonNull(inspected).kind(), inspected.durationMs());
                    int updated = db.update(
                            "UPDATE pf_upload_session SET status='COMPLETED', content_sha256=?, media_id=?, merge_lease_until=NULL, updated_at=NOW(3) "
                                    + "WHERE upload_id=? AND owner_id=? AND fence_token=? AND status='MERGING' AND expires_at>NOW(3)",
                            merged.sha256(), finalMediaId, safeId, ownerId, claim.mergingFence());
                    if (updated != 1) {
                        throw ApiError.conflict("upload session changed concurrently");
                    }
                    if (finalArtifactWriteId != null && artifactCleanup != null) {
                        artifactCleanup.commitWrite(finalArtifactWriteId);
                    }
                } else {
                    int updated = db.update(
                            "UPDATE pf_upload_session SET status='COMPLETED', content_sha256=?, merge_lease_until=NULL, updated_at=NOW(3) "
                                    + "WHERE upload_id=? AND owner_id=? AND fence_token=? AND status='MERGING' AND expires_at>NOW(3)",
                            merged.sha256(), safeId, ownerId, claim.mergingFence());
                    if (updated != 1) {
                        throw ApiError.conflict("upload session changed concurrently");
                    }
                }
                Map<String, Object> view = buildView(
                        claim.session().uploadId(),
                        claim.session().filename(),
                        claim.session().contentType(),
                        claim.session().totalSize(),
                        claim.session().chunkSize(),
                        claim.session().totalChunks(),
                        claim.received(),
                        claim.session().manifestSha256(),
                        merged.sha256(),
                        claim.mergingFence(),
                        "COMPLETED",
                        finalMediaId);
                view.put("merged_size", merged.mergedSize());
                return view;
            }), "complete session transaction returned null");
            finalized = true;
            return result;
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            if (uploadedObjectKey != null && !finalized && objectStore != null) {
                try {
                    objectStore.remove(uploadedObjectKey);
                } catch (Exception cleanupEx) {
                    log.warn("chunk_upload_object_compensate_failed upload_id={} type={}",
                            safeId, cleanupEx.getClass().getSimpleName());
                }
            }
            if (!finalized && !markedFailed) {
                markSessionFailed(ownerId, safeId, claim.mergingFence());
            }
            if (ex instanceof RuntimeException runtimeEx) {
                throw runtimeEx;
            }
            throw new IllegalStateException("failed to finalize chunk upload", ex);
        } finally {
            boolean terminal = finalized || canCleanupAfterMerge(ownerId, safeId, claim.mergingFence());
            if (terminal && objectStore != null) {
                cleanupRemoteChunkParts(safeId);
                deleteSessionDirectory(safeId);
            } else if (terminal) {
                cleanupChunkParts(safeId, claim.session().totalChunks());
            } else {
                log.debug("chunk_upload_stale_worker_cleanup_skipped upload_id={} fence={}",
                        safeId, claim.mergingFence());
            }
        }
    }

    public Map<String, Object> abortSession(long ownerId, String uploadId) {
        String safeId = requireSafeUploadId(uploadId);
        long nextFence = transaction.execute(txStatus -> {
            SessionRow locked = loadOwnedSession(ownerId, safeId, true);
            if (!"OPEN".equals(locked.status()) && !"ABORTED".equals(locked.status())) {
                throw ApiError.conflict("UPLOAD_SESSION_NOT_OPEN");
            }
            if ("OPEN".equals(locked.status())) {
                db.update(
                        "UPDATE pf_upload_session SET status='ABORTED', fence_token=fence_token+1, updated_at=NOW(3) "
                                + "WHERE upload_id=? AND owner_id=? AND status='OPEN'",
                        safeId, ownerId);
                return locked.fenceToken() + 1;
            }
            return locked.fenceToken();
        });
        cleanupRemoteChunkParts(safeId);
        deleteSessionDirectory(safeId);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("upload_id", safeId);
        view.put("status", "ABORTED");
        view.put("fence_token", nextFence);
        return view;
    }

    // An expired merge lease is still recoverable while the session is live. The claim and
    // expiry paths recheck the fence under the same row lock before changing ownership.
    private static final String RECLAIMABLE =
            "expires_at<=NOW(3) AND (status='OPEN' OR (status='MERGING' AND "
            + "(merge_lease_until IS NULL OR merge_lease_until<=NOW(3))))";

    public int cleanupExpiredSessions() {
        List<Map<String, Object>> stale = db.queryForList(
                "SELECT upload_id,status,fence_token FROM pf_upload_session WHERE " + RECLAIMABLE
                + " ORDER BY expires_at ASC LIMIT 100");
        int cleaned = 0;
        for (Map<String, Object> row : stale) {
            String uploadId = String.valueOf(row.get("upload_id"));
            String status = String.valueOf(row.get("status"));
            int changed = db.update(
                    "UPDATE pf_upload_session SET status=?,fence_token=fence_token+1,merge_lease_until=NULL,updated_at=NOW(3) "
                    + "WHERE upload_id=? AND status=? AND fence_token=? AND " + RECLAIMABLE,
                    "MERGING".equals(status) ? "FAILED" : "EXPIRED", uploadId, status, row.get("fence_token"));
            if (changed == 1) {
                if (SAFE_UPLOAD_ID.matcher(uploadId).matches()) deleteSessionDirectory(uploadId);
                cleaned++;
            }
        }
        // A crash between the terminal transition and object deletion must leave a retryable list.
        if (remoteChunkStaging) {
            List<String> retired = db.queryForList("SELECT DISTINCT b.upload_id FROM pf_upload_chunk_binding b "
                    + "JOIN pf_upload_session s ON s.upload_id=b.upload_id "
                    + "WHERE s.status IN ('EXPIRED','FAILED','ABORTED','COMPLETED') LIMIT 100", String.class);
            for (String id : retired) {
                if (SAFE_UPLOAD_ID.matcher(id).matches()) cleanupRemoteChunkParts(id);
            }
        }
        reapOrphanLocalStagingDirs();
        return cleaned;
    }

    /** Periodic lightweight local staging cleanup on every API/worker node hosting {@code stagingRoot}. */
    @Scheduled(
            fixedDelayString = "${pf.upload.local-cleanup-interval-ms:300000}",
            initialDelayString = "${pf.upload.local-cleanup-initial-delay-ms:120000}")
    public void scheduledLocalStagingCleanup() {
        try {
            cleanupLocalStagingFiles();
        } catch (RuntimeException ex) {
            log.warn("chunk_upload_local_cleanup_failed type={}", ex.getClass().getSimpleName());
        }
    }

    /**
     * Reaps stale local staging artifacts under this node's {@code stagingRoot}:
     * terminal sessions' {@code merged.*.tmp}/{@code merged.bin}, expired-lease/open sessions'
     * stale {@code merged.*.tmp}/{@code merged.bin}, and {@code incoming-*.tmp} older than 15 minutes.
     */
    public int cleanupLocalStagingFiles() {
        if (!Files.isDirectory(stagingRoot, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        Instant now = Instant.now();
        Instant mergeCutoff = now.minusSeconds(Math.max(1L, mergeLeaseSeconds));
        Instant incomingCutoff = now.minusSeconds(INCOMING_TEMP_STALE_SECONDS);
        int removed = 0;
        try (Stream<Path> dirs = Files.list(stagingRoot)) {
            for (Path dir : dirs.limit(LOCAL_CLEANUP_SCAN_LIMIT).toList()) {
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String uploadId = dir.getFileName().toString();
                if (!SAFE_UPLOAD_ID.matcher(uploadId).matches()) {
                    continue;
                }
                List<Map<String, Object>> rows = db.queryForList(
                        "SELECT status, CASE WHEN merge_lease_until IS NOT NULL AND merge_lease_until > NOW(3) "
                                + "THEN 1 ELSE 0 END AS active_lease FROM pf_upload_session WHERE upload_id=?",
                        uploadId);
                boolean terminal;
                boolean activeLease = false;
                if (rows.isEmpty()) {
                    terminal = true;
                } else {
                    String status = String.valueOf(rows.getFirst().get("status"));
                    terminal = !"OPEN".equals(status) && !"MERGING".equals(status);
                    if ("MERGING".equals(status)) {
                        Object leaseFlag = rows.getFirst().get("active_lease");
                        activeLease = Boolean.TRUE.equals(leaseFlag)
                                || (leaseFlag instanceof Number n && n.intValue() == 1);
                    }
                }
                removed += reapLocalSessionArtifacts(dir, terminal, activeLease, mergeCutoff, incomingCutoff);
            }
        } catch (IOException | RuntimeException ex) {
            log.debug("chunk_upload_local_reap_skipped type={}", ex.getClass().getSimpleName());
        }
        return removed;
    }

    /** Shared helper used by both node-local API cleanup and worker reconciliation. */
    public static int reapStaleTempFilesInDir(
            Path dir, Instant mergeCutoff, Instant incomingCutoff, boolean deleteMergeUnconditionally) {
        return reapLocalSessionArtifacts(dir, deleteMergeUnconditionally, false, mergeCutoff, incomingCutoff);
    }

    private static int reapLocalSessionArtifacts(
            Path dir,
            boolean deleteMergeUnconditionally,
            boolean activeMergeLease,
            Instant mergeCutoff,
            Instant incomingCutoff) {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        int removed = 0;
        try (var stream = Files.newDirectoryStream(dir)) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String name = file.getFileName().toString();
                boolean isMergeArtifact = "merged.bin".equals(name)
                        || (name.startsWith("merged.") && name.endsWith(".tmp"));
                boolean isIncomingTemp = name.startsWith("incoming-") && name.endsWith(".tmp");
                if (!isMergeArtifact && !isIncomingTemp) {
                    continue;
                }
                Instant modified = Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant();
                boolean shouldDelete;
                if (isMergeArtifact) {
                    shouldDelete = !activeMergeLease
                            && (deleteMergeUnconditionally || modified.isBefore(mergeCutoff));
                } else {
                    shouldDelete = modified.isBefore(incomingCutoff);
                }
                if (shouldDelete && Files.deleteIfExists(file)) {
                    removed++;
                }
            }
        } catch (IOException failure) {
            log.warn("chunk_upload_temp_reap_failed dir={} type={}",
                    dir.getFileName(), failure.getClass().getSimpleName());
        }
        return removed;
    }

    /** Removes local staging directories whose session row is already terminal or expired on another node. */
    private void reapOrphanLocalStagingDirs() {
        if (!Files.isDirectory(stagingRoot)) {
            return;
        }
        try (Stream<Path> dirs = Files.list(stagingRoot)) {
            for (Path dir : dirs.limit(100).toList()) {
                String uploadId = dir.getFileName().toString();
                if (!SAFE_UPLOAD_ID.matcher(uploadId).matches()) continue;
                List<Map<String, Object>> rows = db.queryForList(
                        "SELECT status FROM pf_upload_session WHERE upload_id=?", uploadId);
                if (rows.isEmpty()) {
                    deleteSessionDirectory(uploadId);
                } else {
                    String status = String.valueOf(rows.getFirst().get("status"));
                    if (!"OPEN".equals(status) && !"MERGING".equals(status)) {
                        deleteSessionDirectory(uploadId);
                    }
                }
            }
        } catch (IOException | RuntimeException ex) {
            log.debug("chunk_upload_orphan_reap_skipped type={}", ex.getClass().getSimpleName());
        }
    }

    public Path sessionDirectory(String uploadId) {
        return resolveSessionDir(requireSafeUploadId(uploadId));
    }

    public Path mergedFilePath(String uploadId) {
        return sessionDirectory(uploadId).resolve("merged.bin");
    }

    private void markSessionFailed(long ownerId, String safeId, long mergingFence) {
        try {
            transaction.execute(txStatus -> db.update(
                    "UPDATE pf_upload_session SET status='FAILED', merge_lease_until=NULL, updated_at=NOW(3) "
                            + "WHERE upload_id=? AND owner_id=? AND fence_token=? AND status='MERGING'",
                    safeId, ownerId, mergingFence));
        } catch (RuntimeException ex) {
            log.warn("chunk_upload_mark_failed_error upload_id={} type={}", safeId, ex.getClass().getSimpleName());
        }
    }

    private boolean canCleanupAfterMerge(long ownerId, String safeId, long mergingFence) {
        try {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT fence_token,status FROM pf_upload_session WHERE upload_id=? AND owner_id=?", safeId, ownerId);
            if (rows.size() != 1) return false;
            long currentFence = ((Number) rows.getFirst().get("fence_token")).longValue();
            String status = String.valueOf(rows.getFirst().get("status"));
            return currentFence == mergingFence && ("COMPLETED".equals(status) || "FAILED".equals(status));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private SessionRow loadOwnedSession(long ownerId, String uploadId, boolean forUpdate) {
        String sql = "SELECT upload_id, owner_id, filename, content_type, total_size, chunk_size, total_chunks, "
                + "received_chunks_json, manifest_sha256, content_sha256, fence_token, status, media_id, "
                + "public_title, public_rights_confirmed_at, video_id, "
                + "CASE WHEN expires_at<=NOW(3) THEN 1 ELSE 0 END AS is_expired "
                + "FROM pf_upload_session WHERE upload_id=? AND owner_id=?"
                + (forUpdate ? " FOR UPDATE" : "");
        List<Map<String, Object>> rows = db.queryForList(sql, uploadId, ownerId);
        if (rows.isEmpty()) {
            throw ApiError.missing();
        }
        Map<String, Object> row = rows.getFirst();
        return new SessionRow(
                String.valueOf(row.get("upload_id")),
                ((Number) row.get("owner_id")).longValue(),
                String.valueOf(row.get("filename")),
                String.valueOf(row.get("content_type")),
                ((Number) row.get("total_size")).longValue(),
                ((Number) row.get("chunk_size")).intValue(),
                ((Number) row.get("total_chunks")).intValue(),
                row.get("received_chunks_json") == null ? "[]" : String.valueOf(row.get("received_chunks_json")),
                (String) row.get("manifest_sha256"),
                row.get("content_sha256") == null ? null : String.valueOf(row.get("content_sha256")),
                ((Number) row.get("fence_token")).longValue(),
                String.valueOf(row.get("status")),
                row.get("media_id") == null ? null : String.valueOf(row.get("media_id")),
                (String) row.get("public_title"), row.get("public_rights_confirmed_at") != null, (String) row.get("video_id"),
                ((Number) row.get("is_expired")).intValue() == 1);
    }

    private void requireWritable(SessionRow session) {
        if (session.expired()) {
            throw ApiError.conflict("UPLOAD_EXPIRED");
        }
        if (session.totalSize() > maxTotalSize) {
            throw ApiError.bad("invalid file size");
        }
        if (session.manifestSha256() == null) {
            throw ApiError.conflict("UPLOAD_SESSION_NOT_OPEN");
        }
    }

    private static String stagedDigest(Path path) {
        MessageDigest digest = newSha256();
        try (InputStream input = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            for (int n; (n = input.read(buffer)) != -1; ) {
                digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException error) {
            throw new IllegalStateException("failed to verify staged chunk", error);
        }
    }

    private static String copyExactChunk(InputStream input, Path destination, int expectedSize) throws IOException {
        MessageDigest digest = newSha256();
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        long total = 0L;
        try (OutputStream output = Files.newOutputStream(destination)) {
            while (total < expectedSize) {
                int requested = (int) Math.min(buffer.length, expectedSize - total + 1L);
                int read = input.read(buffer, 0, requested);
                if (read < 0) break;
                if (read == 0) continue;
                int accepted = (int) Math.min(read, expectedSize - total);
                output.write(buffer, 0, accepted);
                digest.update(buffer, 0, accepted);
                total += accepted;
                if (read > accepted) throw ApiError.bad("UPLOAD_CHUNK_INVALID");
            }
            if (total != expectedSize) throw ApiError.bad("UPLOAD_CHUNK_INVALID");
            int extra = input.read();
            if (extra != -1) throw ApiError.bad("UPLOAD_CHUNK_INVALID");
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    @FunctionalInterface
    private interface UploadWork<T> {
        T run() throws Exception;
    }

    private <T> T withUploadPermit(long ownerId, UploadWork<T> work) throws Exception {
        boolean[] userAdmitted = {false};
        inFlightByUser.compute(ownerId, (ignored, current) -> {
            int next = current == null ? 1 : current.get() + 1;
            if (next > maxInFlightUploadsPerUser) return current;
            userAdmitted[0] = true;
            if (current == null) return new AtomicInteger(1);
            current.set(next);
            return current;
        });
        if (!userAdmitted[0]) {
            throw ApiError.tooManyRequests("UPLOAD_CONCURRENCY_LIMIT");
        }
        boolean acquired = false;
        try {
            acquired = inFlightUploads.tryAcquire(1, TimeUnit.MILLISECONDS);
            if (!acquired) throw ApiError.tooManyRequests("UPLOAD_CONCURRENCY_LIMIT");
            return work.run();
        } finally {
            if (acquired) inFlightUploads.release();
            releaseUserPermit(ownerId);
        }
    }

    private void releaseUserPermit(long ownerId) {
        inFlightByUser.computeIfPresent(ownerId, (ignored, current) -> {
            int remaining = current.decrementAndGet();
            return remaining <= 0 ? null : current;
        });
    }

    private static String remotePartKey(String uploadId, int index, String sha256) {
        return "upload-staging/" + uploadId + "/chunk-" + index + "-" + sha256 + ".part";
    }
    private String boundRemotePartKey(String uploadId, int index) {
        List<Map<String,Object>> rows = db.queryForList(
                "SELECT object_key FROM pf_upload_chunk_binding WHERE upload_id=? AND part_index=?", uploadId, index);
        if (rows.size() != 1) throw ApiError.conflict("staged chunk binding missing for index " + index);
        return String.valueOf(rows.getFirst().get("object_key"));
    }
    private List<String> readBoundRemotePartKeys(String uploadId) {
        return db.queryForList(
                "SELECT object_key FROM pf_upload_chunk_binding WHERE upload_id=? ORDER BY part_index", uploadId)
                .stream().map(row -> String.valueOf(row.get("object_key"))).toList();
    }

    private String stagedDigestForPart(String uploadId, int index, int expectedSize) {
        if (remoteChunkStaging) {
            try {
                byte[] existing = Objects.requireNonNull(objectStore)
                        .getBytes(boundRemotePartKey(uploadId, index), Math.max(expectedSize, 1));
                return sha256Hex(existing);
            } catch (Exception ex) {
                Path fallback = sessionDirectory(uploadId).resolve("chunk-" + index + ".part");
                if (Files.isRegularFile(fallback)) {
                    return stagedDigest(fallback);
                }
                throw new IllegalStateException("failed to verify remote staged chunk", ex);
            }
        }
        return stagedDigest(sessionDirectory(uploadId).resolve("chunk-" + index + ".part"));
    }

    private void writeChunkPart(String uploadId, int index, String sha256, Path staged) {
        if (remoteChunkStaging) {
            try {
                Objects.requireNonNull(objectStore).putFile(remotePartKey(uploadId, index, sha256), staged,
                        "application/octet-stream");
                return;
            } catch (Exception ex) {
                throw new IllegalStateException("failed to stage upload chunk in object store", ex);
            }
        }
        writeChunkFile(uploadId, index, staged);
    }

    /** Called only after a terminal transition. Keep bindings through any storage or SQL outage. */
    private void cleanupRemoteChunkParts(String uploadId) {
        if (!remoteChunkStaging) return;
        try {
            List<String> keys = readBoundRemotePartKeys(uploadId);
            for (String key : keys) {
                if (!key.startsWith("upload-staging/" + uploadId + "/")) {
                    throw new IllegalStateException("invalid staging object reference");
                }
                Objects.requireNonNull(objectStore).remove(key);
            }
            if (!keys.isEmpty()) db.update("DELETE FROM pf_upload_chunk_binding WHERE upload_id=?", uploadId);
        } catch (Exception failure) {
            log.warn("chunk_upload_remote_cleanup_deferred upload_id={} type={}",
                    uploadId, failure.getClass().getSimpleName());
        }
    }

    private void cleanupRemotePartIfUnbound(String uploadId, int index, String sha256) {
        try {
            List<Map<String,Object>> rows = db.queryForList(
                    "SELECT sha256,object_key FROM pf_upload_chunk_binding WHERE upload_id=? AND part_index=?",
                    uploadId, index);
            if (rows.isEmpty() || !sha256.equals(String.valueOf(rows.getFirst().get("sha256")))) {
                Objects.requireNonNull(objectStore).remove(remotePartKey(uploadId, index, sha256));
            }
        } catch (Exception cleanupFailure) {
            log.debug("chunk_upload_loser_object_cleanup_skipped upload_id={} index={} type={}",
                    uploadId, index, cleanupFailure.getClass().getSimpleName());
        }
    }

    private void writeChunkFile(String uploadId, int index, Path staged) {
        Path sessionDir = resolveSessionDir(uploadId);
        Path targetFile = sessionDir.resolve("chunk-" + index + ".part");
        try {
            Files.createDirectories(sessionDir);
            Files.move(staged, targetFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            throw new IllegalStateException("failed to stage upload chunk", ex);
        }
    }

    private void requireDiskHeadroom(long requiredBytes) {
        long safeRequired = Math.max(0L, requiredBytes);
        long threshold = safeRequired > Long.MAX_VALUE - minFreeDiskBytes
                ? Long.MAX_VALUE
                : safeRequired + minFreeDiskBytes;
        try {
            Files.createDirectories(stagingRoot);
            long usable = Files.getFileStore(stagingRoot).getUsableSpace();
            if (usable < threshold) {
                log.warn("chunk_upload_disk_low usable_bytes={} required_bytes={} min_free_bytes={}",
                        usable, safeRequired, minFreeDiskBytes);
                throw new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE, "insufficient upload staging disk space");
            }
        } catch (ResponseStatusException unavailable) {
            throw unavailable;
        } catch (IOException ex) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "upload staging storage unavailable", ex);
        }
    }

    private MergeResult mergeChunkFiles(String uploadId, int totalChunks, long expectedTotalSize) {
        requireDiskHeadroom(expectedTotalSize);
        Path sessionDir = resolveSessionDir(uploadId);
        if (!remoteChunkStaging) {
            for (int i = 0; i < totalChunks; i++) {
                Path part = sessionDir.resolve("chunk-" + i + ".part");
                if (!Files.isRegularFile(part)) {
                    throw ApiError.conflict("staged chunk file missing for index " + i);
                }
            }
        }
        Path tempMerged = sessionDir.resolve("merged." + UUID.randomUUID() + ".tmp");
        Path mergedFile = sessionDir.resolve("merged.bin");
        try {
            Files.createDirectories(sessionDir);
            MessageDigest digest = newSha256();
            // manifest = SHA-256(concat(SHA-256(part_i))) in index order, using binary digests.
            MessageDigest manifest = newSha256();
            long mergedSize = 0L;
            byte[] buffer = new byte[8192];
            try (OutputStream out = Files.newOutputStream(tempMerged)) {
                for (int i = 0; i < totalChunks; i++) {
                    MessageDigest chunkDigest = newSha256();
                    try (InputStream in = openPartStream(uploadId, sessionDir, i)) {
                        int read;
                        while ((read = in.read(buffer)) != -1) {
                            digest.update(buffer, 0, read);
                            chunkDigest.update(buffer, 0, read);
                            out.write(buffer, 0, read);
                            mergedSize += read;
                        }
                    }
                    manifest.update(chunkDigest.digest());
                }
            }
            Files.move(tempMerged, mergedFile, StandardCopyOption.REPLACE_EXISTING);
            return new MergeResult(HexFormat.of().formatHex(digest.digest()),
                    HexFormat.of().formatHex(manifest.digest()), mergedSize, mergedFile);
        } catch (ResponseStatusException statusError) {
            deleteQuietly(tempMerged, uploadId);
            throw statusError;
        } catch (Exception ex) {
            deleteQuietly(tempMerged, uploadId);
            throw new IllegalStateException("failed to merge uploaded chunks", ex);
        }
    }

    private InputStream openPartStream(String uploadId, Path sessionDir, int index) throws Exception {
        if (remoteChunkStaging) {
            try {
                return Objects.requireNonNull(objectStore).openStream(boundRemotePartKey(uploadId, index));
            } catch (Exception ex) {
                Path localFallback = sessionDir.resolve("chunk-" + index + ".part");
                if (Files.isRegularFile(localFallback)) {
                    return Files.newInputStream(localFallback);
                }
                throw ApiError.conflict("staged chunk object missing for index " + index);
            }
        }
        return Files.newInputStream(sessionDir.resolve("chunk-" + index + ".part"));
    }

    private void cleanupChunkParts(String uploadId, int totalChunks) {
        Path sessionDir = resolveSessionDir(uploadId);
        for (int i = 0; i < totalChunks; i++) {
            deleteQuietly(sessionDir.resolve("chunk-" + i + ".part"), uploadId);
        }
    }

    private void deleteSessionDirectory(String uploadId) {
        Path sessionDir = resolveSessionDir(uploadId);
        if (!Files.exists(sessionDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(sessionDir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ex) {
            log.warn("chunk_upload_cleanup_failed upload_id={} exception_type={}", uploadId, ex.getClass().getSimpleName());
        }
    }

    private void deleteQuietly(Path file, String uploadId) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ex) {
            log.warn("chunk_upload_file_delete_failed upload_id={} exception_type={}", uploadId, ex.getClass().getSimpleName());
        }
    }

    private Path resolveSessionDir(String safeUploadId) {
        Path resolved = stagingRoot.resolve(safeUploadId).normalize();
        if (!resolved.startsWith(stagingRoot) || resolved.equals(stagingRoot)) {
            throw ApiError.bad("invalid upload_id");
        }
        return resolved;
    }

    private TreeSet<Integer> parseReceivedChunks(String json) {
        if (json == null || json.isBlank()) {
            return new TreeSet<>();
        }
        try {
            List<Integer> list = mapper.readValue(json, INT_LIST_TYPE);
            return new TreeSet<>(list);
        } catch (Exception ex) {
            throw new IllegalStateException("corrupt received_chunks_json", ex);
        }
    }

    private String serializeReceivedChunks(Set<Integer> received) {
        try {
            return mapper.writeValueAsString(received);
        } catch (Exception ex) {
            throw new IllegalStateException("failed to serialize received_chunks_json", ex);
        }
    }

    private static Map<String, Object> buildView(
            String uploadId,
            String filename,
            String contentType,
            long totalSize,
            int chunkSize,
            int totalChunks,
            List<Integer> receivedChunks,
            @Nullable String manifestSha256,
            @Nullable String contentSha256,
            long fenceToken,
            String status,
            @Nullable String mediaId) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("upload_id", uploadId);
        view.put("filename", filename);
        view.put("content_type", contentType);
        view.put("total_size", totalSize);
        view.put("chunk_size", chunkSize);
        view.put("total_chunks", totalChunks);
        view.put("received_chunks", receivedChunks);
        view.put("received_count", receivedChunks.size());
        view.put("fence_token", fenceToken);
        view.put("status", status);
        view.put("manifest_sha256", manifestSha256);
        if (contentSha256 != null) {
            view.put("content_sha256", contentSha256);
        }
        if (mediaId != null) {
            view.put("media_id", mediaId);
        }
        return view;
    }

    private static Path resolveStagingRoot(String configured) {
        if (configured == null || configured.isBlank()) {
            return Path.of(System.getProperty("java.io.tmpdir"), "pitayaflow-chunk-uploads");
        }
        return Path.of(configured.trim());
    }

    private static String requireSafeUploadId(String uploadId) {
        if (uploadId == null || !SAFE_UPLOAD_ID.matcher(uploadId).matches()) {
            throw ApiError.bad("invalid upload_id");
        }
        return uploadId;
    }

    private static String validateFilename(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiError.bad("filename is required");
        }
        String normalized = raw.replace('\\', '/');
        normalized = normalized.substring(normalized.lastIndexOf('/') + 1);
        normalized = normalized.replaceAll("[\\p{Cntrl}]", "").trim();
        if (normalized.isBlank() || ".".equals(normalized) || "..".equals(normalized)) {
            throw ApiError.bad("invalid filename");
        }
        if (normalized.length() > MAX_FILENAME_LENGTH) {
            throw ApiError.bad("filename too long");
        }
        return normalized;
    }

    private static String validateContentType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiError.bad("content_type is required");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_CONTENT_TYPE_LENGTH || !MIME_TYPE.matcher(trimmed).matches()) {
            throw ApiError.bad("invalid content_type");
        }
        return trimmed;
    }

    private static String sha256Hex(byte[] data) {
        return HexFormat.of().formatHex(newSha256().digest(data));
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
