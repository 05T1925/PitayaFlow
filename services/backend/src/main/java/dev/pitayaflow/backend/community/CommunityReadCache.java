package dev.pitayaflow.backend.community;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * Redis read-through cache for hot public community endpoints (channels, page-1/channel/search feeds,
 * trending leaderboard, creator spaces, comments, related recommendations, search suggestions, and
 * danmaku density curves) fortified with:
 * <ul>
 *   <li>In-process SingleFlight request coalescing (prevents cache-stampede DB thundering herds);</li>
 *   <li>Short-TTL negative caching for 404 lookups (prevents cache-penetration DB floods);</li>
 *   <li>Positive random TTL jitter (prevents synchronized cache-avalanche expirations);</li>
 *   <li>Single-RTT batch invalidation and graceful fallback when Redis is disabled or unavailable.</li>
 * </ul>
 */
@Component
public final class CommunityReadCache {
    private static final Logger log = LoggerFactory.getLogger(CommunityReadCache.class);
    private static final String PREFIX = "pf:cache:v1:";
    private static final String MISSING_SENTINEL = "__PF_404__";
    private static final Duration NEGATIVE_TTL = Duration.ofSeconds(15);
    private static final long SINGLEFLIGHT_WAIT_MS = 3_000L;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> LIST_MAP_TYPE = new TypeReference<>() {};
    private static final DefaultRedisScript<Long> HOT_SEARCH_SCRIPT = new DefaultRedisScript<>(
            "redis.call('ZINCRBY',KEYS[1],ARGV[1],ARGV[2]); "
                    + "local size=redis.call('ZCARD',KEYS[1]); "
                    + "local cap=tonumber(ARGV[3]); "
                    + "if size>cap then redis.call('ZREMRANGEBYRANK',KEYS[1],0,size-cap-1); end; "
                    + "return redis.call('EXPIRE',KEYS[1],ARGV[4]);",
            Long.class);

    @Nullable
    private final StringRedisTemplate redis;
    @Nullable
    private final ObjectMapper mapper;
    @Nullable
    private final PitayaMetrics metrics;
    private final int ttlJitterPercent;
    private final boolean readThroughEnabled;
    private final ConcurrentHashMap<String, CompletableFuture<Object>> inFlight = new ConcurrentHashMap<>();
    private final AtomicLong localPublicSearchGeneration = new AtomicLong();

    @Autowired
    public CommunityReadCache(
            @Nullable StringRedisTemplate redis,
            @Nullable ObjectMapper mapper,
            @Nullable PitayaMetrics metrics,
            @Value("${pf.cache.ttl-jitter-percent:20}") int ttlJitterPercent,
            @Value("${pf.cache.read-through-enabled:true}") boolean readThroughEnabled) {
        this.redis = redis;
        this.mapper = mapper;
        this.metrics = metrics;
        this.ttlJitterPercent = Math.clamp(ttlJitterPercent, 0, 50);
        this.readThroughEnabled = readThroughEnabled;
    }

    /** Backwards-compatible 4-arg constructor with read-through cache enabled. */
    public CommunityReadCache(
            @Nullable StringRedisTemplate redis,
            @Nullable ObjectMapper mapper,
            @Nullable PitayaMetrics metrics,
            int ttlJitterPercent) {
        this(redis, mapper, metrics, ttlJitterPercent, true);
    }

    /** Backwards-compatible constructor preserving deterministic zero-jitter TTL for unit tests. */
    public CommunityReadCache(
            @Nullable StringRedisTemplate redis,
            @Nullable ObjectMapper mapper,
            @Nullable PitayaMetrics metrics) {
        this(redis, mapper, metrics, 0, true);
    }

    public Map<String, Object> getOrLoadMap(String cacheName, String keySuffix, Duration ttl, Supplier<Map<String, Object>> loader) {
        return getOrLoadMapInternal(cacheName, keySuffix, ttl, loader, false);
    }

    /**
     * Same as {@link #getOrLoadMap} but caches 404 {@link ApiError} outcomes with a short negative sentinel
     * to block cache-penetration scans against nonexistent user IDs or video IDs.
     */
    public Map<String, Object> getOrLoadMapAllowMissing(
            String cacheName, String keySuffix, Duration ttl, Supplier<Map<String, Object>> loader) {
        return getOrLoadMapInternal(cacheName, keySuffix, ttl, loader, true);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> getOrLoadMapInternal(
            String cacheName,
            String keySuffix,
            Duration ttl,
            Supplier<Map<String, Object>> loader,
            boolean cacheMissing) {
        if (!readThroughEnabled || redis == null || mapper == null) {
            return loader.get();
        }
        String fullKey = keySuffix.startsWith("pf:")
                ? keySuffix : PREFIX + cacheName + ":" + keySuffix;
        String cached = readRaw(cacheName, fullKey);
        if (cached != null && !cached.isBlank()) {
            if (cacheMissing && MISSING_SENTINEL.equals(cached)) {
                if (metrics != null) {
                    metrics.recordCacheNegativeHit(cacheName);
                }
                throw ApiError.missing();
            }
            try {
                Map<String, Object> parsed = mapper.readValue(cached, MAP_TYPE);
                if (metrics != null) {
                    metrics.recordCache(cacheName, true);
                }
                return parsed;
            } catch (Exception ex) {
                log.debug("cache_parse_skipped key={} type={}", cacheName, ex.getClass().getSimpleName());
            }
        }
        return (Map<String, Object>) runSingleFlight(cacheName, fullKey, () -> {
            if (metrics != null) {
                metrics.recordCache(cacheName, false);
            }
            try {
                Map<String, Object> fresh = loader.get();
                if (fresh != null) {
                    writeRaw(cacheName, fullKey, mapper.writeValueAsString(fresh), applyJitter(ttl));
                }
                return fresh;
            } catch (ApiError err) {
                if (cacheMissing && err.getStatusCode().value() == HttpStatus.NOT_FOUND.value()) {
                    writeRaw(cacheName, fullKey, MISSING_SENTINEL, applyJitter(NEGATIVE_TTL));
                }
                throw err;
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> getOrLoadList(
            String cacheName, String keySuffix, Duration ttl, Supplier<List<Map<String, Object>>> loader) {
        if (!readThroughEnabled || redis == null || mapper == null) {
            return loader.get();
        }
        String fullKey = keySuffix.startsWith("pf:")
                ? keySuffix : PREFIX + cacheName + ":" + keySuffix;
        String cached = readRaw(cacheName, fullKey);
        if (cached != null && !cached.isBlank()) {
            try {
                List<Map<String, Object>> parsed = mapper.readValue(cached, LIST_MAP_TYPE);
                if (metrics != null) {
                    metrics.recordCache(cacheName, true);
                }
                return parsed;
            } catch (Exception ex) {
                log.debug("cache_parse_skipped key={} type={}", cacheName, ex.getClass().getSimpleName());
            }
        }
        return (List<Map<String, Object>>) runSingleFlight(cacheName, fullKey, () -> {
            if (metrics != null) {
                metrics.recordCache(cacheName, false);
            }
            try {
                List<Map<String, Object>> fresh = loader.get();
                if (fresh != null) {
                    writeRaw(cacheName, fullKey, mapper.writeValueAsString(fresh), applyJitter(ttl));
                }
                return fresh;
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    /** Versioned scalar read-through used by long comment threads. Redis failures fall back to the loader. */
    public long getOrLoadLong(String cacheName, String keySuffix, Duration ttl, Supplier<Long> loader) {
        if (!readThroughEnabled || redis == null) {
            return loader.get();
        }
        String fullKey = keySuffix.startsWith("pf:") ? keySuffix : PREFIX + cacheName + ":" + keySuffix;
        String cached = readRaw(cacheName, fullKey);
        if (cached != null && !cached.isBlank()) {
            try {
                return Long.parseLong(cached);
            } catch (NumberFormatException ex) {
                log.debug("cache_scalar_parse_skipped key={}", cacheName);
            }
        }
        Object value = runSingleFlight(cacheName, fullKey, () -> {
            long fresh = loader.get();
            writeRaw(cacheName, fullKey, Long.toString(fresh), applyJitter(ttl));
            return fresh;
        });
        return ((Number) value).longValue();
    }

    private Object runSingleFlight(String cacheName, String fullKey, Supplier<Object> leaderAction) {
        CompletableFuture<Object> created = new CompletableFuture<>();
        CompletableFuture<Object> existing = inFlight.putIfAbsent(fullKey, created);
        if (existing != null) {
            if (metrics != null) {
                metrics.recordCacheSingleflightCoalesced(cacheName);
            }
            try {
                return existing.get(SINGLEFLIGHT_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw ApiError.serviceUnavailable("request interrupted while waiting for cache");
            } catch (Exception ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof ApiError apiError) {
                    throw apiError;
                }
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                // Fallback direct load if leader timed out.
                return leaderAction.get();
            }
        }
        try {
            Object value = leaderAction.get();
            created.complete(value);
            return value;
        } catch (Throwable error) {
            created.completeExceptionally(error);
            if (error instanceof ApiError apiError) {
                throw apiError;
            }
            if (error instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new RuntimeException(error);
        } finally {
            inFlight.remove(fullKey, created);
        }
    }

    @Nullable
    private String readRaw(String cacheName, String fullKey) {
        try {
            return redis.opsForValue().get(fullKey);
        } catch (Exception ex) {
            log.debug("cache_read_skipped key={} type={}", cacheName, ex.getClass().getSimpleName());
            return null;
        }
    }

    private void writeRaw(String cacheName, String fullKey, String payload, Duration ttl) {
        try {
            redis.opsForValue().set(fullKey, payload, ttl);
        } catch (Exception ex) {
            log.debug("cache_write_skipped key={} type={}", cacheName, ex.getClass().getSimpleName());
        }
    }

    Duration applyJitter(Duration baseTtl) {
        if (ttlJitterPercent <= 0 || baseTtl == null || baseTtl.isZero() || baseTtl.isNegative()) {
            return baseTtl;
        }
        long baseMs = baseTtl.toMillis();
        long maxExtra = Math.max(1L, (baseMs * ttlJitterPercent) / 100L);
        long extra = ThreadLocalRandom.current().nextLong(maxExtra + 1L);
        return Duration.ofMillis(baseMs + extra);
    }

    /** Record a valid public search query into a rolling daily Redis ZSET leaderboard (best-effort). */
    public void recordHotSearch(String normalizedQuery) {
        if (redis == null || normalizedQuery == null) {
            return;
        }
        String trimmed = normalizedQuery.trim();
        if (trimmed.length() < 2 || trimmed.length() > 40) {
            return;
        }
        try {
            String key = PREFIX + "search_hot:" + java.time.LocalDate.now(java.time.ZoneOffset.UTC);
            try {
                redis.execute(HOT_SEARCH_SCRIPT, List.of(key), "1", trimmed, "500", "259200");
            } catch (Exception scriptFailure) {
                // Older Redis clients may not expose script execution. Preserve the best-effort write path.
                redis.opsForZSet().incrementScore(key, trimmed, 1.0);
                redis.opsForZSet().removeRange(key, 0, -501);
                redis.expire(key, Duration.ofDays(3));
            }
        } catch (Exception ex) {
            log.debug("hot_search_record_skipped type={}", ex.getClass().getSimpleName());
        }
    }

    /** Read top hot search queries from Redis ZSET (empty list if Redis unavailable or cold). */
    public List<Map<String, Object>> topHotSearches(int limit) {
        if (redis == null || limit <= 0) {
            return List.of();
        }
        try {
            String key = PREFIX + "search_hot:" + java.time.LocalDate.now(java.time.ZoneOffset.UTC);
            var tuples = redis.opsForZSet().reverseRangeWithScores(key, 0, Math.min(limit, 20) - 1);
            if (tuples == null || tuples.isEmpty()) {
                return List.of();
            }
            List<Map<String, Object>> out = new ArrayList<>(tuples.size());
            int rank = 1;
            for (var t : tuples) {
                if (t.getValue() == null || t.getValue().isBlank()) {
                    continue;
                }
                Map<String, Object> item = new java.util.LinkedHashMap<>();
                item.put("rank", rank++);
                item.put("query", t.getValue());
                item.put("score", t.getScore() == null ? 0L : Math.round(t.getScore()));
                out.add(item);
            }
            return out;
        } catch (Exception ex) {
            log.debug("hot_search_read_skipped type={}", ex.getClass().getSimpleName());
            return List.of();
        }
    }

    /** Short SHA-256 hex digest for safely hashing arbitrary user query cache keys. */
    public static String hashKeyPart(String raw) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((raw == null ? "" : raw).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format(java.util.Locale.ROOT, "%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception ex) {
            return Integer.toHexString(raw == null ? 0 : raw.hashCode());
        }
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

    /** Returns the current public-search cache generation, using Redis when available. */
    public long publicSearchGeneration() {
        if (redis != null) {
            try {
                String raw = redis.opsForValue().get("pf:gen:public_search");
                if (raw != null && !raw.isBlank()) {
                    long generation = Long.parseLong(raw);
                    localPublicSearchGeneration.accumulateAndGet(generation, Math::max);
                    return generation;
                }
            } catch (Exception ex) {
                log.debug("public_search_generation_read_skipped type={}", ex.getClass().getSimpleName());
            }
        }
        return localPublicSearchGeneration.get();
    }

    /** Advances public-search generation so withdrawn or replaced videos cannot remain in cached results. */
    public void evictPublicSearch() {
        if (redis != null) {
            try {
                Long generation = redis.opsForValue().increment("pf:gen:public_search");
                if (generation != null) {
                    localPublicSearchGeneration.accumulateAndGet(generation, Math::max);
                    return;
                }
            } catch (Exception ex) {
                log.debug("public_search_generation_evict_skipped type={}", ex.getClass().getSimpleName());
            }
        }
        localPublicSearchGeneration.incrementAndGet();
    }

    private void evictBatch(String cacheName, Collection<String> fullKeys) {
        if (redis == null || fullKeys.isEmpty()) {
            return;
        }
        try {
            redis.delete(fullKeys);
            if (metrics != null) {
                metrics.recordCacheEvict(cacheName);
            }
        } catch (Exception ex) {
            log.debug("cache_evict_batch_skipped key={} type={}", cacheName, ex.getClass().getSimpleName());
        }
    }

    /** Single-RTT batch invalidation of default page-1 feeds and trending leaderboards. */
    public void evictFeedAndTrending() {
        List<String> keys = List.of(
                PREFIX + "community_feed:default:latest:20",
                PREFIX + "community_feed:default:hot:20",
                PREFIX + "community_feed:default:plays:20",
                PREFIX + "community_feed:default:danmu:20",
                PREFIX + "community_trending:top6",
                PREFIX + "community_trending:top10",
                PREFIX + "community_trending:top20");
        evictBatch("community_feed", keys);
    }

    public void evictFeedChannel(@Nullable String channelSlug) {
        if (channelSlug == null || channelSlug.isBlank()) {
            return;
        }
        String slug = channelSlug.trim().toLowerCase(java.util.Locale.ROOT);
        List<String> keys = new ArrayList<>(4);
        for (String sort : List.of("latest", "hot", "plays", "danmu")) {
            keys.add(PREFIX + "community_feed:ch:" + slug + ":" + sort + ":20");
        }
        evictBatch("community_feed", keys);
    }

    public void evictUserSpace(long userId) {
        evictKey("user_space", "anon:" + userId);
    }

    public void evictDanmuDensity(String videoId, long sourceVersion) {
        List<String> keys = List.of(
                PREFIX + "danmu_density:" + videoId + ":v" + sourceVersion + ":b40",
                PREFIX + "danmu_density:" + videoId + ":v" + sourceVersion + ":b60");
        evictBatch("danmu_density", keys);
    }

    public void evictComments(String videoId) {
        List<String> keys = List.of(
                PREFIX + "community_comments:" + videoId + ":latest",
                PREFIX + "community_comments:" + videoId + ":hot");
        evictBatch("community_comments", keys);
    }

    public String commentKey(String videoId, long commentRevision, String sort) {
        return "pf:comments:v2:" + videoId + ":cr" + commentRevision + ":" + sort;
    }

    public String commentRootCountKey(String videoId, long commentRevision) {
        return "pf:comments:v2:" + videoId + ":cr" + commentRevision + ":root-count";
    }

    public String commentRootCountKey(String videoId, long sourceVersion, long commentRevision) {
        return "pf:comments:v2:" + videoId + ":v" + sourceVersion + ":cr" + commentRevision + ":root-count";
    }

    public String commentActiveCountKey(String videoId, long sourceVersion, long commentRevision) {
        return "pf:comments:v2:" + videoId + ":v" + sourceVersion + ":cr" + commentRevision + ":active-count";
    }

    public String danmuWindowKey(
            String videoId, long sourceVersion, long danmuRevision, long afterMs, long afterId, int limit) {
        return "pf:danmu:win:v1:" + videoId + ":v" + sourceVersion + ":r" + danmuRevision
                + ":" + afterMs + ":" + afterId + ":" + limit;
    }

    public String danmuListKey(String videoId, long sourceVersion, long danmuRevision, int limit) {
        return "pf:danmu:list:v1:" + videoId + ":v" + sourceVersion + ":r" + danmuRevision
                + ":" + limit;
    }

    public void evictRelated(String videoId) {
        List<String> keys = List.of(
                PREFIX + "community_related:" + videoId + ":6",
                PREFIX + "community_related:" + videoId + ":8");
        evictBatch("community_related", keys);
    }

    public void evictCreatorOverview(long creatorId) {
        evictKey("creator_overview", "u:" + creatorId);
    }
}
