package dev.pitayaflow.backend;

import dev.pitayaflow.backend.upload.ChunkUploadService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Worker-only scheduler for object intent reconciliation, retired public objects, and expired chunk uploads. */
@Component
@ConditionalOnProperty(name = "pf.role", havingValue = "worker")
final class ObjectReconcileWorker {
    private static final Logger log = LoggerFactory.getLogger(ObjectReconcileWorker.class);
    private static final String STAGING_PREFIX = "upload-staging/";
    private static final Pattern STAGING_PART = Pattern.compile(
            "^upload-staging/([A-Za-z0-9_-]{1,64})/chunk-[0-9]+-[0-9a-f]{64}[.]part$");
    private final MediaService media;
    private final PublicVideoService videos;
    @Nullable
    private final ChunkUploadService chunkUploads;
    @Nullable
    private final ObjectStore objects;
    @Nullable
    private final JdbcTemplate db;
    private String stagingCursor;
    @Value("${pf.upload.merge-lease-seconds:120}")
    private long mergeLeaseSeconds = 120L;
    private String localCursor = "";

    @Autowired
    ObjectReconcileWorker(
            MediaService media,
            PublicVideoService videos,
            @Nullable ChunkUploadService chunkUploads,
            @Nullable ObjectStore objects,
            @Nullable JdbcTemplate db) {
        this.media = media;
        this.videos = videos;
        this.chunkUploads = chunkUploads;
        this.objects = objects;
        this.db = db;
    }

    ObjectReconcileWorker(MediaService media, PublicVideoService videos, @Nullable ChunkUploadService chunkUploads) {
        this(media, videos, chunkUploads, null, null);
    }

    ObjectReconcileWorker(MediaService media, PublicVideoService videos) {
        this(media, videos, null);
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    void reconcileMedia() {
        media.reconcile();
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    void reconcilePublicVideoIntents() {
        videos.reconcileObjectIntents();
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    void reapRetiredPublicVideoObjects() {
        videos.reapRetired();
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 120_000)
    void cleanupExpiredChunkUploads() {
        if (chunkUploads != null) {
            chunkUploads.cleanupExpiredSessions();
            try {
                reapStaleMergeFiles();
            } catch (RuntimeException failure) {
                log.warn("chunk_upload_merge_scan_failed type={}", failure.getClass().getSimpleName());
            }
            try {
                reapOrphanRemoteStagingObjects(Duration.ofHours(24), 500);
            } catch (Exception failure) {
                log.warn("chunk_upload_remote_scan_failed type={}", failure.getClass().getSimpleName());
            }
        }
    }

    void reapStaleMergeFiles() {
        if (db == null || chunkUploads == null) return;
        Instant cutoff = Instant.now().minusSeconds(Math.max(1L, mergeLeaseSeconds));
        var sessions = db.queryForList("SELECT upload_id FROM pf_upload_session WHERE upload_id>? "
                + "AND (status='OPEN' OR (status='MERGING' AND (merge_lease_until IS NULL OR merge_lease_until<=NOW(3)))) "
                + "ORDER BY upload_id LIMIT 100", String.class, localCursor);
        localCursor = sessions.size() < 100 ? "" : sessions.getLast();
        for (String id : sessions) {
            var dir = chunkUploads.sessionDirectory(id);
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
            try (var files = Files.newDirectoryStream(dir, "merged.*.tmp")) {
                for (var file : files) {
                    if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                            && Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff)) {
                        Files.deleteIfExists(file);
                    }
                }
            } catch (IOException failure) {
                log.warn("chunk_upload_merge_cleanup_failed upload_id={} type={}", id, failure.getClass().getSimpleName());
            }
        }
    }

    int reapOrphanRemoteStagingObjects(Duration ttl, int limit) throws Exception {
        if (objects == null || db == null || limit <= 0 || ttl.isNegative()) return 0;
        Instant cutoff = Instant.now().minus(ttl);
        var entries = stagingCursor == null ? objects.listPrefix(STAGING_PREFIX, limit)
                : objects.listPrefix(STAGING_PREFIX, limit, stagingCursor);
        // Continue beyond a full page of live sessions. Wrap after reaching the end of the prefix.
        stagingCursor = entries.size() < limit ? null : entries.getLast().key();
        record Candidate(String uploadId, ObjectStore.ObjectEntry entry) {}
        var candidates = new ArrayList<Candidate>();
        Set<String> ids = new HashSet<>();
        for (var entry : entries) {
            var match = STAGING_PART.matcher(entry.key());
            if (!match.matches() || !entry.lastModified().isBefore(cutoff)) continue;
            candidates.add(new Candidate(match.group(1), entry));
            ids.add(match.group(1));
        }
        if (ids.isEmpty()) return 0;
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        var active = new HashSet<>(db.queryForList("SELECT upload_id FROM pf_upload_session WHERE upload_id IN ("
                + placeholders + ") AND status IN ('OPEN','MERGING')", String.class, ids.toArray()));
        int removed = 0;
        for (Candidate candidate : candidates) {
            String uploadId = candidate.uploadId();
            if (active.contains(uploadId)) continue;
            var entry = candidate.entry();
            try {
                objects.remove(entry.key());
                removed++;
                log.info("chunk_upload_remote_orphan_removed upload_id={} bytes={}", uploadId, entry.sizeBytes());
            } catch (Exception failure) {
                log.warn("chunk_upload_remote_orphan_deferred upload_id={} type={}", uploadId, failure.getClass().getSimpleName());
            }
        }
        return removed;
    }
}
