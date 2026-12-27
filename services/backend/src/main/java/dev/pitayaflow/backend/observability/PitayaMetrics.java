package dev.pitayaflow.backend.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * Custom Micrometer business metrics exposed at {@code /actuator/prometheus}
 * for cache efficiency (hits/misses/singleflight/negative-cache), bilingual search telemetry,
 * real-time danmu throughput, chunked upload volume, HTTP ETag savings, slow-request tracking,
 * native FFmpeg/FFprobe concurrency protection, and multimodal keyframe deduplication.
 */
@Component
public final class PitayaMetrics {
    @Nullable
    private final MeterRegistry registry;

    @Autowired
    public PitayaMetrics(@Nullable MeterRegistry registry) {
        this.registry = registry;
        if (registry != null) {
            counter("pitayaflow_cache_requests_total", "cache", "community_feed", "outcome", "hit");
            counter("pitayaflow_cache_requests_total", "cache", "community_feed", "outcome", "miss");
            counter("pitayaflow_cache_requests_total", "cache", "user_space", "outcome", "negative_hit");
            counter("pitayaflow_cache_singleflight_coalesced_total", "cache", "community_feed");
            counter("pitayaflow_search_requests_total", "engine", "ngram");
            counter("pitayaflow_search_requests_total", "engine", "like_fallback");
            counter("pitayaflow_danmu_published_total", "relay", "local");
            counter("pitayaflow_upload_chunk_bytes_total", "staging", "minio");
            counter("pitayaflow_http_cover_etag_total", "outcome", "hit_304");
            counter("pitayaflow_http_keyframe_etag_total", "outcome", "hit_304");
            counter("pitayaflow_http_slow_requests_total", "method", "GET");
            counter("pitayaflow_http_rate_limited_total", "scope", "media_process");
            counter("pitayaflow_media_process_total", "tool", "ffmpeg", "outcome", "ok");
            counter("pitayaflow_visual_frames_total", "outcome", "kept");
            counter("pitayaflow_danmu_sse_rejected_total", "reason", "user_limit");
            counter("pitayaflow_assistant_requests_total", "outcome", "ok");
            counter("pitayaflow_outbox_events_total", "outcome", "delivered");
        }
    }

    public void recordCache(String cacheName, boolean hit) {
        Counter c = counter("pitayaflow_cache_requests_total", "cache", cacheName, "outcome", hit ? "hit" : "miss");
        if (c != null) {
            c.increment();
        }
    }

    public void recordCacheNegativeHit(String cacheName) {
        Counter c = counter("pitayaflow_cache_requests_total", "cache", cacheName, "outcome", "negative_hit");
        if (c != null) {
            c.increment();
        }
    }

    public void recordCacheSingleflightCoalesced(String cacheName) {
        Counter c = counter("pitayaflow_cache_singleflight_coalesced_total", "cache", cacheName);
        if (c != null) {
            c.increment();
        }
    }

    public void recordCacheEvict(String cacheName) {
        Counter c = counter("pitayaflow_cache_evictions_total", "cache", cacheName);
        if (c != null) {
            c.increment();
        }
    }

    public void recordSearch(String engine, long durationNanos, int hitCount) {
        String normalizedEngine = "MYSQL_NGRAM_FULLTEXT".equals(engine) ? "ngram" : "like_fallback";
        Counter c = counter("pitayaflow_search_requests_total", "engine", normalizedEngine);
        if (c != null) {
            c.increment();
        }
        if (registry != null) {
            Timer.builder("pitayaflow_search_latency_seconds")
                    .tag("engine", normalizedEngine)
                    .tag("zero_hit", hitCount == 0 ? "true" : "false")
                    .register(registry)
                    .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
        }
    }

    public void recordDanmuPublished(boolean redisRelayed) {
        Counter c = counter("pitayaflow_danmu_published_total", "relay", redisRelayed ? "redis" : "local");
        if (c != null) {
            c.increment();
        }
    }

    public void recordUploadChunkBytes(long bytes, boolean remoteStaging) {
        if (bytes <= 0L) {
            return;
        }
        Counter c = counter("pitayaflow_upload_chunk_bytes_total", "staging", remoteStaging ? "minio" : "local");
        if (c != null) {
            c.increment((double) bytes);
        }
    }

    public void recordCoverEtag(boolean notModified304) {
        Counter c = counter("pitayaflow_http_cover_etag_total", "outcome", notModified304 ? "hit_304" : "miss_200");
        if (c != null) {
            c.increment();
        }
    }

    public void recordKeyframeEtag(boolean notModified304) {
        Counter c = counter("pitayaflow_http_keyframe_etag_total", "outcome", notModified304 ? "hit_304" : "miss_200");
        if (c != null) {
            c.increment();
        }
    }

    public void recordSlowRequest(String method) {
        Counter c = counter("pitayaflow_http_slow_requests_total", "method", method == null ? "UNKNOWN" : method);
        if (c != null) {
            c.increment();
        }
    }

    public void recordRateLimited(String scope) {
        Counter c = counter("pitayaflow_http_rate_limited_total", "scope", scope == null ? "unknown" : scope);
        if (c != null) {
            c.increment();
        }
    }

    public void recordMediaProcess(String tool, String outcome, long durationNanos) {
        Counter c = counter("pitayaflow_media_process_total",
                "tool", tool == null ? "ffmpeg" : tool,
                "outcome", outcome == null ? "ok" : outcome);
        if (c != null) {
            c.increment();
        }
        if (registry != null && durationNanos > 0L) {
            Timer.builder("pitayaflow_media_process_duration_seconds")
                    .tag("tool", tool == null ? "ffmpeg" : tool)
                    .tag("outcome", outcome == null ? "ok" : outcome)
                    .register(registry)
                    .record(durationNanos, TimeUnit.NANOSECONDS);
        }
    }

    public void recordVisualFrames(int scanned, int kept, int persisted) {
        incrementBy("pitayaflow_visual_frames_total", "outcome", "scanned", scanned);
        incrementBy("pitayaflow_visual_frames_total", "outcome", "kept", kept);
        incrementBy("pitayaflow_visual_frames_total", "outcome", "persisted", persisted);
    }

    public void recordDanmuSseRejected(String reason) {
        Counter c = counter("pitayaflow_danmu_sse_rejected_total", "reason", reason == null ? "limit" : reason);
        if (c != null) {
            c.increment();
        }
    }

    public void recordAssistantRequest(String outcome, long durationNanos) {
        String norm = outcome == null ? "ok" : outcome;
        Counter c = counter("pitayaflow_assistant_requests_total", "outcome", norm);
        if (c != null) {
            c.increment();
        }
        if (registry != null && durationNanos > 0L) {
            Timer.builder("pitayaflow_assistant_latency_seconds")
                    .tag("outcome", norm)
                    .register(registry)
                    .record(durationNanos, TimeUnit.NANOSECONDS);
        }
    }

    public void recordOutboxEvent(String outcome) {
        Counter c = counter("pitayaflow_outbox_events_total", "outcome", outcome == null ? "unknown" : outcome);
        if (c != null) {
            c.increment();
        }
    }

    private void incrementBy(String name, String tagKey, String tagVal, int amount) {
        if (amount <= 0) {
            return;
        }
        Counter c = counter(name, tagKey, tagVal);
        if (c != null) {
            c.increment(amount);
        }
    }

    @Nullable
    private Counter counter(String name, String... tags) {
        if (registry == null) {
            return null;
        }
        return Counter.builder(name).tags(tags).register(registry);
    }
}
