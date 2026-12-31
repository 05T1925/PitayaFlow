package dev.pitayaflow.backend;

import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Initialize the S3 signing / HTTP stack off the request path, without touching any media. */
@Component
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
final class PlaybackWarmup {
    private static final Logger LOG = LoggerFactory.getLogger(PlaybackWarmup.class);
    private final ObjectStore storage;
    private final boolean enabled;
    private Thread probe;

    PlaybackWarmup(ObjectStore storage, @Value("${pf.minio.endpoint}") URI endpoint,
                   @Value("${pf.minio.warm-playback:true}") boolean enabled) {
        this.storage = storage;
        String host = endpoint.getHost();
        this.enabled = enabled && host != null && Set.of("127.0.0.1", "[::1]", "localhost").contains(host);
    }

    @EventListener(ApplicationReadyEvent.class)
    synchronized void start() {
        if (!enabled || probe != null) return;
        probe = Thread.ofVirtual().name("pf-playback-warmup").start(() -> {
            try {
                storage.probePlaybackStore();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception error) {
                // A best-effort local probe cannot gate API readiness or publish endpoint details.
                LOG.debug("Local playback probe skipped ({})", error.getClass().getSimpleName());
            }
        });
    }

    @PreDestroy
    synchronized void stop() {
        if (probe != null) probe.interrupt();
    }
}
