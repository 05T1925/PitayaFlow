package dev.pitayaflow.backend;

import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.async.WebAsyncUtils;

/**
 * StreamingResponseBody writes block on slow clients. Reserve independent capacity for seeks
 * and leave the application executor available to captions and other MVC async work.
 * This bean deliberately does not implement Executor (Boot would back off its default pool).
 */
@Component
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
final class PlaybackStreams {
    static final class Busy extends RuntimeException {}

    private static final long SHORT_RANGE_BYTES = 1024 * 1024;
    private final ThreadPoolExecutor streams;
    private final ThreadPoolExecutor seeks;

    PlaybackStreams(@Value("${pf.playback.stream-workers:16}") int streamWorkers,
                    @Value("${pf.playback.seek-workers:8}") int seekWorkers) {
        streams = pool("pf-play-stream-", streamWorkers);
        seeks = pool("pf-play-seek-", seekWorkers);
    }

    private static ThreadPoolExecutor pool(String name, int limit) {
        if (limit < 1 || limit > 256) {
            throw new IllegalArgumentException("playback worker count must be between 1 and 256");
        }
        // Hand off immediately or refuse before opening the object. A queued seek may already
        // have been abandoned by the time a slow connection releases its worker.
        return new ThreadPoolExecutor(0, limit, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
                Thread.ofPlatform().daemon().name(name, 1).factory(),
                (task, executor) -> { throw new Busy(); });
    }

    void bind(HttpServletRequest request, long length) {
        ThreadPoolExecutor pool = length <= SHORT_RANGE_BYTES ? seeks : streams;
        AsyncTaskExecutor executor = pool::execute;
        WebAsyncUtils.getAsyncManager(request).setTaskExecutor(executor);
    }

    @PreDestroy
    void close() {
        streams.shutdownNow();
        seeks.shutdownNow();
    }
}
