package dev.pitayaflow.backend;

import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Recovery that runs in both the lightweight MySQL worker and the RocketMQ worker. */
@Component
@ConditionalOnProperty(name = "pf.role", havingValue = "worker")
final class WorkerRecoveryScheduler {
    private static final Logger log = LoggerFactory.getLogger(WorkerRecoveryScheduler.class);
    private final JobService jobs;
    private final PipelineCheckpointStore checkpoints;
    private final DurableCallLedgerService ledger;
    private final ThreadPoolExecutor executor;
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private static final int RECOVERY_PAGE_SIZE = 20;
    private static final int MAX_PAGES_PER_ROUND = 4;
    private Instant recoveryCursorCreatedAt;
    private String recoveryCursorId;

    @Autowired
    WorkerRecoveryScheduler(
            JobService jobs,
            DurableCallLedgerService ledger,
            PipelineCheckpointStore checkpoints,
            @Value("${pf.worker.recovery-concurrency:4}") int concurrency) {
        this.jobs = jobs;
        this.checkpoints = checkpoints;
        this.ledger = ledger;
        int workers = Math.max(1, Math.min(16, concurrency));
        AtomicInteger seq = new AtomicInteger(1);
        this.executor = new ThreadPoolExecutor(workers, workers, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(workers * 2), runnable -> {
            Thread thread = new Thread(runnable, "pf-recovery-" + seq.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Cleanup is bounded separately from the job expiry and recovery cadences. */
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    void pruneNarrationCheckpoints() {
        checkpoints.pruneTerminatedNarrations();
    }

    /** Dedicated schedule so long-running jobs never starve deadline/cancellation expiration. */
    @Scheduled(fixedDelay = 2000, initialDelay = 2000)
    void expireTerminated() {
        jobs.expireTerminated();
    }

    @Scheduled(fixedDelay = 2000, initialDelay = 2000)
    synchronized void recover() {
        for (int page = 0; page < MAX_PAGES_PER_ROUND; page++) {
            int available = Math.max(0, executor.getMaximumPoolSize() - executor.getActiveCount() - executor.getQueue().size());
            if (available == 0) return;
            int claimLimit = Math.min(RECOVERY_PAGE_SIZE, available);
            var candidates = jobs.recoverableCandidatesAfter(recoveryCursorCreatedAt, recoveryCursorId, claimLimit);
            if (candidates.isEmpty()) {
                recoveryCursorCreatedAt = null;
                recoveryCursorId = null;
                return;
            }
            for (JobService.RecoveryCandidate candidate : candidates) {
                submitRecovery(candidate.id());
            }
            JobService.RecoveryCandidate last = candidates.getLast();
            recoveryCursorCreatedAt = last.createdAt();
            recoveryCursorId = last.id();
            if (candidates.size() < claimLimit) {
                recoveryCursorCreatedAt = null;
                recoveryCursorId = null;
                return;
            }
        }
    }

    private void submitRecovery(String id) {
        if (!inFlight.add(id)) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    jobs.run(id);
                } catch (Throwable failure) {
                    log.warn("worker_recovery_job_failed task_id={} type={}", id, failure.getClass().getSimpleName());
                } finally {
                    inFlight.remove(id);
                }
            });
        } catch (RuntimeException rejected) {
            inFlight.remove(id);
        }
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    void reconcileCalls() {
        ledger.reconcileStalePreparedAndExpiredDispatches();
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(15, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }
}
