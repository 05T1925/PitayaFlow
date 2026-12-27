package dev.pitayaflow.backend.resilience;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Worker-only scheduler for asynchronous artifact cleanup and expired pending-write sweeps.
 * Isolates background cleanup loops away from {@code pf.role=api} instances.
 */
@Component
@ConditionalOnProperty(name = "pf.role", havingValue = "worker")
public final class ArtifactCleanupWorker {
    private final ArtifactCleanupService cleanup;

    public ArtifactCleanupWorker(ArtifactCleanupService cleanup) {
        this.cleanup = cleanup;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    void sweepExpiredPendingWrites() {
        cleanup.sweepExpiredPendingWrites();
    }

    @Scheduled(fixedDelayString = "${pf.cleanup.poll-ms:2000}", initialDelayString = "${pf.cleanup.initial-delay-ms:2000}")
    void processDueCleanups() {
        cleanup.processDueCleanups();
    }
}
