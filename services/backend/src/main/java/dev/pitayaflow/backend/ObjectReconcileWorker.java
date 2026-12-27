package dev.pitayaflow.backend;

import dev.pitayaflow.backend.upload.ChunkUploadService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Worker-only scheduler for object intent reconciliation, retired public objects, and expired chunk uploads. */
@Component
@ConditionalOnProperty(name = "pf.role", havingValue = "worker")
final class ObjectReconcileWorker {
    private final MediaService media;
    private final PublicVideoService videos;
    @Nullable
    private final ChunkUploadService chunkUploads;

    @Autowired
    ObjectReconcileWorker(
            MediaService media,
            PublicVideoService videos,
            @Nullable ChunkUploadService chunkUploads) {
        this.media = media;
        this.videos = videos;
        this.chunkUploads = chunkUploads;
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
        }
    }
}
