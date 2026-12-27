package dev.pitayaflow.backend.watch;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Worker-only scheduler for asynchronous comment-watch intake compensation and reply drafting.
 * Keeps external LLM drafting and retry loops out of {@code pf.role=api} HTTP processes.
 */
@Component
@ConditionalOnProperty(name = "pf.role", havingValue = "worker")
public final class CommentWatchRetryWorker {
    private final CommentWatchService watchService;

    public CommentWatchRetryWorker(CommentWatchService watchService) {
        this.watchService = watchService;
    }

    @Scheduled(fixedDelayString = "${pf.watch.retry-poll-ms:5000}", initialDelayString = "${pf.watch.retry-initial-delay-ms:3000}")
    void processRetryQueue() {
        watchService.processRetryQueue();
    }
}
