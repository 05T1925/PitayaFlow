package dev.pitayaflow.backend;

import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnExpression("'worker'.equals('${pf.role:api}') and ${pf.mq.enabled:true}")
@RocketMQMessageListener(topic="pf-s1-probe",consumerGroup="pf-s1-probe-worker")
final class ProbeWorker implements RocketMQListener<String> {
    private final JobService jobs;
    private final DurableCallLedgerService ledger;
    ProbeWorker(JobService jobs, DurableCallLedgerService ledger) {
        this.jobs = jobs;
        this.ledger = ledger;
    }
    @Override public void onMessage(String id) { jobs.run(id); }
}
