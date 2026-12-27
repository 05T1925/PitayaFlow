package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.pitayaflow.backend.resilience.QuotaGuardService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;

/** Real Redis 7.4 coverage for the Lua boundaries. Missing Redis is an honest integration skip. */
class RedisSecurityAndQuotaStorageTest {
    @Test
    void redisLuaScriptsKeepFailureTtlAndQuotaReservationsAtomic() {
        String host = System.getenv("PF_REDIS_HOST");
        Assumptions.assumeTrue(host != null && !host.isBlank(), "PF_REDIS_HOST is not configured");
        int port = Integer.parseInt(System.getenv().getOrDefault("PF_REDIS_PORT", "6379"));
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(host, port);
        String password = System.getenv("PF_REDIS_PASSWORD");
        if (password != null && !password.isBlank()) config.setPassword(RedisPassword.of(password));
        LettuceConnectionFactory factory = new LettuceConnectionFactory(config);
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        try {
            factory.afterPropertiesSet();
            redis.afterPropertiesSet();
            try (var connection = factory.getConnection()) {
                assertEquals("PONG", connection.ping());
            } catch (Exception unreachable) {
                Assumptions.assumeTrue(false, "configured Redis is unreachable");
                return;
            }

            String failureKey = "pf:test:login-fail:" + UUID.randomUUID();
            String username = "Alice_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            String userFailKey = IdentityService.failureKey(username);
            String sessionToken = null;
            try {
                for (int i = 1; i <= IdentityService.MAX_FAILURES; i++) {
                    assertEquals((long) i, redis.execute(IdentityService.FAILURE_SCRIPT, List.of(failureKey),
                            Long.toString(IdentityService.FAILURE_WINDOW_SECONDS)));
                }
                assertTrue(redis.getExpire(failureKey) > 0, "failure counter must have a TTL");
                redis.persist(failureKey);
                assertEquals(IdentityService.MAX_FAILURES + 1L,
                        redis.execute(IdentityService.FAILURE_SCRIPT, List.of(failureKey),
                                Long.toString(IdentityService.FAILURE_WINDOW_SECONDS)));
                assertTrue(redis.getExpire(failureKey) > 0, "the next failure repairs a missing TTL");

                JdbcTemplate db = mock(JdbcTemplate.class);
                when(db.queryForList(anyString(), anyString())).thenReturn(List.of(Map.of(
                        "id", 1L, "password_hash", "stored", "role", "USER")));
                IdentityService identity = new IdentityService(db, redis, "", (raw, stored) -> "good-password".equals(raw));
                for (int i = 0; i < IdentityService.MAX_FAILURES; i++) {
                    String variant = (i % 2 == 0) ? username : username.toUpperCase(java.util.Locale.ROOT);
                    ApiError err = assertThrows(ApiError.class, () -> identity.login(variant, "wrong-password"));
                    assertEquals(HttpStatus.UNAUTHORIZED, err.getStatusCode());
                }
                ApiError locked = assertThrows(ApiError.class, () -> identity.login(username.toLowerCase(java.util.Locale.ROOT), "good-password"));
                assertEquals(HttpStatus.TOO_MANY_REQUESTS, locked.getStatusCode());

                // Reset counter and confirm successful login clears partial failure count in real Redis.
                redis.delete(userFailKey);
                assertThrows(ApiError.class, () -> identity.login(username, "wrong-password"));
                assertEquals("1", redis.opsForValue().get(userFailKey));
                Map<String, Object> loginResult = identity.login(username, "good-password");
                sessionToken = String.valueOf(loginResult.get("token"));
                assertEquals(null, redis.opsForValue().get(userFailKey));
                assertEquals(1L, identity.resolve("Bearer " + sessionToken));
            } finally {
                redis.delete(failureKey);
                redis.delete(userFailKey);
                if (sessionToken != null) {
                    try {
                        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                                .digest(sessionToken.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        redis.delete("pf:session:" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest));
                    } catch (Exception ignored) {
                        // best-effort test key cleanup
                    }
                }
            }

            String scope = "redis-test-" + UUID.randomUUID();
            Clock clock = Clock.fixed(Instant.parse("2026-12-27T00:00:00Z"), ZoneOffset.UTC);
            QuotaGuardService guard = new QuotaGuardService(redis, 1, 1, clock);
            List<QuotaGuardService.Reservation> reservations = new ArrayList<>();
            try {
                QuotaGuardService.Reservation first = guard.reserve(1L, scope);
                reservations.add(first);
                ApiError perUser = assertThrows(ApiError.class, () -> guard.reserve(1L, scope));
                assertEquals(HttpStatus.TOO_MANY_REQUESTS, perUser.getStatusCode());
                ApiError global = assertThrows(ApiError.class, () -> guard.reserve(2L, scope));
                assertEquals(HttpStatus.SERVICE_UNAVAILABLE, global.getStatusCode());
                guard.refund(first);
                QuotaGuardService.Reservation restored = guard.reserve(1L, scope);
                reservations.add(restored);
                assertTrue(redis.getExpire(restored.userKey()) > 0 && redis.getExpire(restored.globalKey()) > 0);

                QuotaGuardService concurrent = new QuotaGuardService(redis, 2, 2, clock);
                String concurrentScope = scope + "-concurrent";
                AtomicInteger admitted = new AtomicInteger();
                List<QuotaGuardService.Reservation> concurrentReservations = new ArrayList<>();
                IntStream.range(0, 8).parallel().forEach(owner -> {
                    try {
                        synchronized (concurrentReservations) { concurrentReservations.add(concurrent.reserve(100L + owner, concurrentScope)); }
                        admitted.incrementAndGet();
                    } catch (ApiError ignored) {
                        // The limit is the assertion. Rejected attempts must not over-admit.
                    }
                });
                assertEquals(2, admitted.get());
                concurrentReservations.forEach(reservation -> {
                    redis.delete(reservation.userKey());
                    redis.delete(reservation.globalKey());
                });
            } finally {
                reservations.forEach(reservation -> {
                    redis.delete(reservation.userKey());
                    redis.delete(reservation.globalKey());
                });
            }
        } finally {
            factory.destroy();
        }
    }
}
