package dev.pitayaflow.backend.resilience;

import dev.pitayaflow.backend.ApiError;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Per-user and global per-minute AI quota guard with unique reservation tickets
 * so rejected or deduplicated submissions can refund both scopes accurately.
 */
@Service
public final class QuotaGuardService {
    public static final DefaultRedisScript<Long> RESERVE_SCRIPT = new DefaultRedisScript<>(
            "local uKey, gKey = KEYS[1], KEYS[2] "
                    + "local ticket, uLimit, gLimit, ttl = ARGV[1], tonumber(ARGV[2]), tonumber(ARGV[3]), tonumber(ARGV[4]) "
                    + "if redis.call('SCARD', uKey) >= uLimit then return -1 end "
                    + "if redis.call('SCARD', gKey) >= gLimit then return -2 end "
                    + "redis.call('SADD', uKey, ticket); redis.call('EXPIRE', uKey, ttl) "
                    + "redis.call('SADD', gKey, ticket); redis.call('EXPIRE', gKey, ttl) "
                    + "return 1",
            Long.class);

    public static final DefaultRedisScript<Long> REFUND_SCRIPT = new DefaultRedisScript<>(
            "redis.call('SREM', KEYS[1], ARGV[1]); redis.call('SREM', KEYS[2], ARGV[1]); return 1",
            Long.class);

    public record Reservation(String ticket, String userKey, String globalKey) {}

    private final StringRedisTemplate redis;
    private final int userPerMinuteLimit;
    private final int globalPerMinuteLimit;
    private final Clock clock;
    private final Map<String, Set<String>> localBuckets = new ConcurrentHashMap<>();

    @Autowired
    public QuotaGuardService(
            @Nullable StringRedisTemplate redis,
            @Value("${pf.quota.user-per-minute:12}") int userPerMinuteLimit,
            @Value("${pf.quota.global-per-minute:200}") int globalPerMinuteLimit) {
        this(redis, userPerMinuteLimit, globalPerMinuteLimit, Clock.systemUTC());
    }

    public QuotaGuardService(
            @Nullable StringRedisTemplate redis,
            int userPerMinuteLimit,
            int globalPerMinuteLimit,
            Clock clock) {
        this.redis = redis;
        this.userPerMinuteLimit = Math.max(1, userPerMinuteLimit);
        this.globalPerMinuteLimit = Math.max(1, globalPerMinuteLimit);
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public Reservation reserve(long ownerId, String scope) {
        long minuteBucket = clock.millis() / 60_000L;
        String safeScope = (scope == null || scope.isBlank()) ? "ai" : scope.trim().toLowerCase();
        String userKey = "pf:quota:" + safeScope + ":u:" + ownerId + ":" + minuteBucket;
        String globalKey = "pf:quota:" + safeScope + ":g:" + minuteBucket;
        String ticket = UUID.randomUUID().toString();
        if (redis != null) {
            Long outcome;
            try {
                outcome = redis.execute(
                        RESERVE_SCRIPT,
                        List.of(userKey, globalKey),
                        ticket,
                        String.valueOf(userPerMinuteLimit),
                        String.valueOf(globalPerMinuteLimit),
                        "90");
            } catch (org.springframework.dao.DataAccessException error) {
                throw ApiError.serviceUnavailable("SERVICE_UNAVAILABLE");
            }
            if (Long.valueOf(-1L).equals(outcome)) {
                throw ApiError.tooManyRequests("per-user AI rate limit reached");
            }
            if (Long.valueOf(-2L).equals(outcome)) {
                throw ApiError.serviceUnavailable("global AI rate limit reached");
            }
            return new Reservation(ticket, userKey, globalKey);
        }
        synchronized (localBuckets) {
            evictExpiredLocalBuckets(minuteBucket);
            Set<String> userSet = localBuckets.computeIfAbsent(userKey, k -> ConcurrentHashMap.newKeySet());
            Set<String> globalSet = localBuckets.computeIfAbsent(globalKey, k -> ConcurrentHashMap.newKeySet());
            if (userSet.size() >= userPerMinuteLimit) {
                throw ApiError.tooManyRequests("per-user AI rate limit reached");
            }
            if (globalSet.size() >= globalPerMinuteLimit) {
                throw ApiError.serviceUnavailable("global AI rate limit reached");
            }
            userSet.add(ticket);
            globalSet.add(ticket);
            return new Reservation(ticket, userKey, globalKey);
        }
    }

    public void refund(@Nullable Reservation reservation) {
        if (reservation == null) return;
        if (redis != null) {
            try {
                redis.execute(REFUND_SCRIPT, List.of(reservation.userKey(), reservation.globalKey()), reservation.ticket());
            } catch (org.springframework.dao.DataAccessException ignored) {
                // Best-effort refund when Redis is transiently unavailable; TTL expires the bucket naturally.
            }
            return;
        }
        synchronized (localBuckets) {
            Set<String> userSet = localBuckets.get(reservation.userKey());
            if (userSet != null) userSet.remove(reservation.ticket());
            Set<String> globalSet = localBuckets.get(reservation.globalKey());
            if (globalSet != null) globalSet.remove(reservation.ticket());
        }
    }

    public int localBucketCount() {
        synchronized (localBuckets) {
            return localBuckets.size();
        }
    }

    private void evictExpiredLocalBuckets(long currentMinuteBucket) {
        long cutoff = currentMinuteBucket - 2;
        localBuckets.keySet().removeIf(key -> {
            int idx = key.lastIndexOf(':');
            if (idx < 0 || idx == key.length() - 1) return true;
            try {
                long bucket = Long.parseLong(key.substring(idx + 1));
                return bucket < cutoff;
            } catch (NumberFormatException ex) {
                return true;
            }
        });
    }
}
