package dev.pitayaflow.backend.community;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * Redis read-through cache for hot public community endpoints (channels, page-1 feed,
 * trending leaderboard, creator spaces, and danmaku density curves) with explicit write-path
 * invalidation and graceful fallback when Redis is disabled or unavailable.
 */
@Component
public final class CommunityReadCache {
    private static final Logger log = LoggerFactory.getLogger(CommunityReadCache.class);
    private static final String PREFIX = "pf:cache:v1:";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> LIST_MAP_TYPE = new TypeReference<>() {};

    @Nullable
    private final StringRedisTemplate redis;
    @Nullable
    private final ObjectMapper mapper;
    @Nullable
    private final PitayaMetrics metrics;

    @Autowired
    public CommunityReadCache(
            @Nullable StringRedisTemplate redis,
            @Nullable ObjectMapper mapper,
            @Nullable PitayaMetrics metrics) {
        this.redis = redis;
        this.mapper = mapper;
        this.metrics = metrics;
    }

    public Map<String, Object> getOrLoadMap(String cacheName, String keySuffix, Duration ttl, Supplier<Map<String, Object>> loader) {
        if (redis == null || mapper == null) {
            return loader.get();
        }
        String fullKey = PREFIX + cacheName + ":" + keySuffix;
        try {
            String cached = redis.opsForValue().get(fullKey);
            if (cached != null && !cached.isBlank()) {
                if (metrics != null) {
                    metrics.recordCache(cacheName, true);
                }
                return mapper.readValue(cached, MAP_TYPE);
            }
        } catch (Exception ex) {
            log.debug("cache_read_skipped key={} type={}", cacheName, ex.getClass().getSimpleName());
        }
        if (metrics != null) {
            metrics.recordCache(cacheName, false);
        }
        Map<String, Object> fresh = loader.get();
        try {
            if (fresh != null) {
                redis.opsForValue().set(fullKey, mapper.writeValueAsString(fresh), ttl);
            }
        } catch (Exception ex) {
            log.debug("cache_write_skipped key={} type={}", cacheName, ex.getClass().getSimpleName());
        }
        return fresh;
    }

    public List<Map<String, Object>> getOrLoadList(
            String cacheName, String keySuffix, Duration ttl, Supplier<List<Map<String, Object>>> loader) {
        if (redis == null || mapper == null) {
            return loader.get();
        }
        String fullKey = PREFIX + cacheName + ":" + keySuffix;
        try {
            String cached = redis.opsForValue().get(fullKey);
            if (cached != null && !cached.isBlank()) {
                if (metrics != null) {
                    metrics.recordCache(cacheName, true);
                }
                return mapper.readValue(cached, LIST_MAP_TYPE);
            }
        } catch (Exception ex) {
            log.debug("cache_read_skipped key={} type={}", cacheName, ex.getClass().getSimpleName());
        }
        if (metrics != null) {
            metrics.recordCache(cacheName, false);
        }
        List<Map<String, Object>> fresh = loader.get();
        try {
            if (fresh != null) {
                redis.opsForValue().set(fullKey, mapper.writeValueAsString(fresh), ttl);
            }
        } catch (Exception ex) {
            log.debug("cache_write_skipped key={} type={}", cacheName, ex.getClass().getSimpleName());
        }
        return fresh;
    }

    public void evictKey(String cacheName, String keySuffix) {
        if (redis == null) {
            return;
        }
        try {
            redis.delete(PREFIX + cacheName + ":" + keySuffix);
            if (metrics != null) {
                metrics.recordCacheEvict(cacheName);
            }
        } catch (Exception ex) {
            log.debug("cache_evict_skipped key={} type={}", cacheName, ex.getClass().getSimpleName());
        }
    }

    public void evictFeedAndTrending() {
        evictKey("community_feed", "default:latest:20");
        evictKey("community_feed", "default:hot:20");
        evictKey("community_feed", "default:plays:20");
        evictKey("community_feed", "default:danmu:20");
        evictKey("community_trending", "top6");
        evictKey("community_trending", "top10");
        evictKey("community_trending", "top20");
    }

    public void evictUserSpace(long userId) {
        evictKey("user_space", "anon:" + userId);
    }

    public void evictDanmuDensity(String videoId, long sourceVersion) {
        evictKey("danmu_density", videoId + ":v" + sourceVersion + ":b60");
    }
}
