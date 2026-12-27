package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.interview.InterviewAnalyticsService;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import dev.pitayaflow.backend.retrieval.LexicalTokenizer;
import dev.pitayaflow.backend.visual.VideoVisualController;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Unit tests verifying S11 backend performance, stability, lexical search, ETag matching,
 * and deterministic interview analytics upgrades.
 */
final class S11BackendUpgradeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void communityReadCacheCoalescesConcurrentColdMissesWithSingleFlightAndCaches404NegativeSentinel() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenReturn(null);

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PitayaMetrics metrics = new PitayaMetrics(registry);
        CommunityReadCache cache = new CommunityReadCache(redis, MAPPER, metrics, 20);

        AtomicInteger dbLoads = new AtomicInteger();
        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(12);
        try {
            List<Callable<Map<String, Object>>> tasks = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                tasks.add(() -> {
                    gate.await(3, TimeUnit.SECONDS);
                    return cache.getOrLoadMap("feed", "hot", Duration.ofSeconds(30), () -> {
                        dbLoads.incrementAndGet();
                        try {
                            Thread.sleep(60L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        return Map.of("items", List.of("v1"));
                    });
                });
            }
            List<Future<Map<String, Object>>> futures = new ArrayList<>();
            for (Callable<Map<String, Object>> task : tasks) {
                futures.add(pool.submit(task));
            }
            gate.countDown();
            for (Future<Map<String, Object>> f : futures) {
                assertEquals(List.of("v1"), f.get(5, TimeUnit.SECONDS).get("items"));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, dbLoads.get(), "SingleFlight must coalesce all concurrent cold misses into 1 DB load");
        assertTrue(registry.counter("pitayaflow_cache_singleflight_coalesced_total", "cache", "feed").count() >= 11.0);

        // Verify TTL jitter stays within [base, base + 20%]
        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        org.mockito.Mockito.verify(ops).set(org.mockito.Mockito.eq("pf:cache:v1:feed:hot"), anyString(), ttlCaptor.capture());
        long secs = ttlCaptor.getValue().toSeconds();
        assertTrue(secs >= 30L && secs <= 36L, "Expected jittered TTL in [30, 36]s, got " + secs);

        // Verify negative 404 sentinel caches ApiError.missing() and avoids repeated DB hits
        when(ops.get("pf:cache:v1:user_space:99999")).thenReturn(null, "__PF_404__");
        AtomicInteger missLoads = new AtomicInteger();
        ApiError first = assertThrows(ApiError.class, () -> cache.getOrLoadMapAllowMissing(
                "user_space", "99999", Duration.ofSeconds(60), () -> {
                    missLoads.incrementAndGet();
                    throw ApiError.missing();
                }));
        assertEquals(404, first.getStatusCode().value());
        ApiError second = assertThrows(ApiError.class, () -> cache.getOrLoadMapAllowMissing(
                "user_space", "99999", Duration.ofSeconds(60), () -> {
                    missLoads.incrementAndGet();
                    throw ApiError.missing();
                }));
        assertEquals(404, second.getStatusCode().value());
        assertEquals(1, missLoads.get(), "Second lookup must hit 404 negative sentinel without invoking loader");
        assertEquals(1.0, registry.counter("pitayaflow_cache_requests_total", "cache", "user_space", "outcome", "negative_hit").count());
    }

    @Test
    void mediaProcessGuardEnforcesConcurrencyLimitAndPerVideoVisualSingleFlight() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PitayaMetrics metrics = new PitayaMetrics(registry);
        MediaProcessGuard guard = new MediaProcessGuard(1, 2, 100L, metrics);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> held = pool.submit(() -> guard.withFfmpegPermit(() -> {
                entered.countDown();
                release.await(3, TimeUnit.SECONDS);
                return "ok";
            }));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            ApiError busy = assertThrows(ApiError.class, () -> guard.withFfmpegPermit(() -> "second"));
            assertEquals(429, busy.getStatusCode().value());
            assertEquals("TOO_MANY_REQUESTS", busy.getReason());
            release.countDown();
            assertEquals("ok", held.get(3, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        // Duplicate concurrent visual indexing on the same (videoId, sourceVersion) is rejected cleanly with 409
        CountDownLatch vEntered = new CountDownLatch(1);
        CountDownLatch vRelease = new CountDownLatch(1);
        ExecutorService sfPool = Executors.newSingleThreadExecutor();
        try {
            Future<String> first = sfPool.submit(() -> guard.withVisualIndexSingleFlight("vid-sf-1", 1L, () -> {
                vEntered.countDown();
                vRelease.await(3, TimeUnit.SECONDS);
                return "indexed";
            }));
            assertTrue(vEntered.await(2, TimeUnit.SECONDS));
            ApiError dup = assertThrows(ApiError.class, () -> guard.withVisualIndexSingleFlight("vid-sf-1", 1L, () -> "dup"));
            assertEquals(409, dup.getStatusCode().value());
            vRelease.countDown();
            assertEquals("indexed", first.get(3, TimeUnit.SECONDS));
        } finally {
            sfPool.shutdownNow();
        }
    }

    @Test
    void rfc9110IfNoneMatchHandlesStrongWeakMultipleAndWildcardTags() {
        String etag = "\"abc123def456\"";
        assertTrue(VideoVisualController.matchesIfNoneMatch(etag, etag));
        assertTrue(VideoVisualController.matchesIfNoneMatch("W/\"abc123def456\"", etag));
        assertTrue(VideoVisualController.matchesIfNoneMatch("\"other\", W/\"abc123def456\", \"third\"", etag));
        assertTrue(VideoVisualController.matchesIfNoneMatch("*", etag));
        assertFalse(VideoVisualController.matchesIfNoneMatch("\"different\"", etag));
        assertFalse(VideoVisualController.matchesIfNoneMatch(null, etag));
    }

    @Test
    void lexicalTokenizerPreservesTechSymbolsFiltersStopwordsAndRelaxesLongQuestions() {
        // Preserves C++, B+, C# in lexical term extraction
        List<String> terms = LexicalTokenizer.extractBigramsAndTerms("请解释 C++ 内存模型和 B+树 索引，以及 C# 区别", 32);
        assertTrue(terms.contains("c++"));
        assertTrue(terms.contains("b+"));
        assertTrue(terms.contains("c#"));
        assertFalse(terms.contains("什么"));

        // Preserves <=2 mandatory rule (backwards-compatible with S9 contract)
        assertEquals("+redis +缓存击穿", LexicalTokenizer.toBooleanFulltextQuery("Redis + 缓存击穿!"));

        // Relaxes long >=3 term natural language queries: only top-2 mandatory '+'
        String longQuery = LexicalTokenizer.toBooleanFulltextQuery("Redis 缓存击穿 互斥锁 分布式 降级方案");
        long plusCount = java.util.Arrays.stream(longQuery.split("\\s+")).filter(s -> s.startsWith("+")).count();
        assertEquals(2L, plusCount, "Long natural language query should have top-2 mandatory tokens: " + longQuery);
        assertTrue(longQuery.contains("redis"));
        assertFalse(longQuery.contains("++"), "MySQL Boolean Mode query must strip '+' inside operators");

        // Optional Boolean query strips MySQL operators cleanly
        assertFalse(LexicalTokenizer.toOptionalBooleanQuery(List.of("c++", "b+", "(mvcc)"), 8).contains("+"));
    }

    @Test
    void interviewAnalyticsComputesLatencyOverlapPacingStarCuesAndLongitudinalTrends() throws Exception {
        JsonNode segments = MAPPER.readTree("""
                [
                  {"id":"s1","startMs":0,"endMs":4000,"role":"INTERVIEWER","text":"讲讲缓存击穿优化"},
                  {"id":"s2","startMs":8200,"endMs":18200,"role":"ME","text":"当时背景是商品热点流量高，我负责解决 DB 瓶颈，通过引入单飞锁方案，最终 QPS 提升 3 倍，延迟降低 60%。"},
                  {"id":"s3","startMs":19000,"endMs":24000,"role":"INTERVIEWER","text":"那如果发生雪崩怎么办？"},
                  {"id":"s4","startMs":23500,"endMs":31500,"role":"ME","text":"通过给 TTL 增加 20% 随机抖动方案，避免同时失效。"}
                ]
                """);
        Map<String, Object> flow = InterviewAnalyticsService.computeSpeechFlow(segments);
        assertEquals(false, flow.get("scoring_enabled"));
        assertEquals(4_200L, flow.get("response_latency_p50_ms"));
        assertEquals(4_200L, flow.get("response_latency_p95_ms"));
        assertEquals(1, ((List<?>) flow.get("slow_responses")).size());
        assertEquals(1, flow.get("overlap_count"), "Candidate started 500ms before interviewer finished");
        assertEquals(2, ((List<?>) flow.get("pacing_series")).size());
        assertNotNull(flow.get("cpm_min"));
        assertNotNull(flow.get("cpm_max"));
        assertNotNull(flow.get("cpm_stddev"));
        @SuppressWarnings("unchecked")
        Map<String, Object> star = (Map<String, Object>) flow.get("star_coverage");
        assertEquals("DETERMINISTIC_KEYWORD_CUE", star.get("method"));
        assertEquals(false, star.get("scoring_enabled"));
        assertEquals(4, star.get("covered_dimensions"));
        assertTrue(((Number) star.get("quantified_result_hits")).intValue() >= 2);

        // Verify cross-session trend_series & trend_deltas use batch SQL without N+1
        JdbcTemplate db = mock(JdbcTemplate.class);
        String r1 = MAPPER.writeValueAsString(Map.of("questions", List.of(
                Map.of("id", "q1", "status", "no_answer", "gaps", List.of("缺少指标")),
                Map.of("id", "q2", "status", "answered", "gaps", List.of()))));
        String r2 = MAPPER.writeValueAsString(Map.of("questions", List.of(
                Map.of("id", "q1", "status", "answered", "gaps", List.of()),
                Map.of("id", "q2", "status", "answered", "gaps", List.of()))));
        when(db.queryForList(org.mockito.ArgumentMatchers.contains("FROM pf_job j"), org.mockito.ArgumentMatchers.eq(3L)))
                .thenReturn(List.of(
                        Map.of("media_id", "m2", "filename", "round2.wav", "task_id", "t2", "result_json", r2, "created_at", "2026-12-27T12:00:00Z"),
                        Map.of("media_id", "m1", "filename", "round1.wav", "task_id", "t1", "result_json", r1, "created_at", "2026-12-26T12:00:00Z")));
        when(db.queryForList(org.mockito.ArgumentMatchers.contains("m.id IN"), any(Object[].class)))
                .thenReturn(List.of(
                        Map.of("media_id", "m1", "segment_id", "a1", "start_ms", 0L, "end_ms", 10_000L, "role_name", "ME", "text_content", "嗯然后就是缓存优化"),
                        Map.of("media_id", "m2", "segment_id", "b1", "start_ms", 0L, "end_ms", 10_000L, "role_name", "ME", "text_content", "采用单飞锁将延迟降低 50%")));
        InterviewAnalyticsService svc = new InterviewAnalyticsService(db, MAPPER);
        Map<String, Object> radar = svc.weaknessRadar(3L);
        assertEquals(false, radar.get("scoring_enabled"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> trend = (List<Map<String, Object>>) radar.get("trend_series");
        assertEquals(2, trend.size());
        assertEquals("m1", trend.getFirst().get("media_id"), "trend_series must be oldest -> newest");
        assertEquals("m2", trend.getLast().get("media_id"));
        @SuppressWarnings("unchecked")
        Map<String, Object> deltas = (Map<String, Object>) radar.get("trend_deltas");
        assertEquals(0.5, deltas.get("answered_rate_delta"));
    }
}
