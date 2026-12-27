package dev.pitayaflow.backend;

import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Recovery that runs in both the lightweight MySQL worker and the RocketMQ worker. */
@Component
@ConditionalOnProperty(name = "pf.role", havingValue = "worker")
final class WorkerRecoveryScheduler {
    private final JobService jobs;
    private final DurableCallLedgerService ledger;

    WorkerRecoveryScheduler(JobService jobs, DurableCallLedgerService ledger) {
        this.jobs = jobs;
        this.ledger = ledger;
    }

    @Scheduled(fixedDelay = 2000, initialDelay = 2000)
    void recover() {
        jobs.expireTerminated();
        for (String id : jobs.recoverable()) jobs.run(id);
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    void reconcileCalls() { ledger.reconcileStalePreparedAndExpiredDispatches(); }
}
