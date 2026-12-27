package dev.pitayaflow.backend;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Worker-only scheduler for object intent reconciliation and retired public objects. */
@Component
@ConditionalOnProperty(name = "pf.role", havingValue = "worker")
final class ObjectReconcileWorker {
    private final MediaService media;
    private final PublicVideoService videos;

    ObjectReconcileWorker(MediaService media, PublicVideoService videos) {
        this.media = media;
        this.videos = videos;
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
}
