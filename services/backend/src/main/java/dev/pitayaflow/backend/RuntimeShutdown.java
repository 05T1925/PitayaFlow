package dev.pitayaflow.backend;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Process-local stop marker watcher used by the supervised runtime. */
@Component
final class RuntimeShutdown {
    private final AtomicBoolean closing = new AtomicBoolean();
    private final String marker;
    private final ConfigurableApplicationContext context;
    RuntimeShutdown(@Value("${pf.shutdown-file:}") String marker, ConfigurableApplicationContext context) {
        this.marker=marker;this.context=context;
    }
    /** Closes this application context when the local supervisor marker appears. */
    @Scheduled(fixedDelay=500)
    void check() {
        // Closing inline would make Spring wait for its own active scheduler task.
        if (!marker.isBlank() && Files.isRegularFile(Path.of(marker)) && closing.compareAndSet(false, true)) {
            Thread.ofPlatform().daemon(false).name("pf-runtime-close").start(context::close);
        }
    }
}
