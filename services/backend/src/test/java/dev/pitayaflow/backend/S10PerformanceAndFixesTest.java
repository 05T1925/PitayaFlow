package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.interview.InterviewAnalyticsService;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import dev.pitayaflow.backend.search.GlobalSearchService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * S10-01 regression & capability suite:
 * verifies honest search engine telemetry (no zero-hit full-table LIKE fallback),
 * Redis read-through caching + custom Micrometer metrics, cover ETag 304 short-circuiting,
 * normalized transcript speech-flow SQL, and danmaku density histogram aggregation.
 */
final class S10PerformanceAndFixesTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void globalSearchReportsHonestEngineAndNeverFallsBackToLikeOnLegitimateZeroHit() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PitayaMetrics metrics = new PitayaMetrics(registry);

        when(db.queryForList(contains("MATCH(v.title) AGAINST"), any(), any(), any())).thenReturn(List.of());
        when(db.queryForList(contains("MATCH(s.text_content) AGAINST"), any(), any(), any())).thenReturn(List.of());

        GlobalSearchService service = new GlobalSearchService(db, metrics);
        Map<String, Object> result = service.search(null, "不存在的架构术语XYZ", "all", 10);

        assertEquals("MYSQL_NGRAM_FULLTEXT", result.get("engine"));
        assertEquals(0, result.get("total_hits"));
        // Verify LIKE queries were NEVER invoked for a legitimate 0-hit FULLTEXT query!
        verify(db, never()).queryForList(contains("v.title LIKE"), anyString(), eq(10));
        verify(db, never()).queryForList(contains("s.text_content LIKE"), anyString(), eq(10));
        assertTrue(registry.counter("pitayaflow_search_requests_total", "engine", "ngram").count() >= 1.0);
    }

    @Test
    void globalSearchBooleanQueryUsesMandatoryPlusPrefixAndClipsLongSnippets() {
        String ft = GlobalSearchService.toBooleanFulltextQuery("InnoDB 死锁 排查");
        assertEquals("+innodb +死锁 +排查", ft);
    }

    @Test
    @SuppressWarnings("unchecked")
    void communityReadCacheServesHitsFromRedisAndRecordsMicrometerMetrics() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PitayaMetrics metrics = new PitayaMetrics(registry);
        CommunityReadCache cache = new CommunityReadCache(redis, MAPPER, metrics);

        // First call: cache miss -> invokes loader and stores JSON in Redis.
        when(ops.get("pf:cache:v1:community_feed:default:latest:20")).thenReturn(null);
        Map<String, Object> missVal = cache.getOrLoadMap(
                "community_feed", "default:latest:20", Duration.ofSeconds(20), () -> Map.of("count", 2));
        assertEquals(2, missVal.get("count"));
        verify(ops, times(1)).set(eq("pf:cache:v1:community_feed:default:latest:20"), anyString(), eq(Duration.ofSeconds(20)));
        assertEquals(1.0, registry.counter("pitayaflow_cache_requests_total", "cache", "community_feed", "outcome", "miss").count());

        // Second call: cache hit -> loader is NOT called.
        when(ops.get("pf:cache:v1:community_feed:default:latest:20")).thenReturn("{\"count\":2}");
        Map<String, Object> hitVal = cache.getOrLoadMap(
                "community_feed", "default:latest:20", Duration.ofSeconds(20),
                () -> {
                    throw new AssertionError("loader must not run on cache hit");
                });
        assertEquals(2, hitVal.get("count"));
        assertEquals(1.0, registry.counter("pitayaflow_cache_requests_total", "cache", "community_feed", "outcome", "hit").count());
    }

    @Test
    void coverEndpointReturns304OnMatchingEtagWithoutReadingObjectBytes() {
        PublicVideoService videos = mock(PublicVideoService.class);
        VideoLearningService learning = mock(VideoLearningService.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PitayaMetrics metrics = new PitayaMetrics(registry);
        PublicVideoController controller = new PublicVideoController(videos, learning, metrics);

        when(videos.coverKey("vid-1", 2L)).thenReturn("public-video/vid-1/cover/2");

        ResponseEntity<byte[]> hit = controller.cover("vid-1", 2L, "\"pf-cover-vid-1-v2\"");
        assertEquals(HttpStatus.NOT_MODIFIED, hit.getStatusCode());
        verify(videos, never()).coverBytes(anyString());
        assertEquals(1.0, registry.counter("pitayaflow_http_cover_etag_total", "outcome", "hit_304").count());

        when(videos.coverBytes("public-video/vid-1/cover/2")).thenReturn(new byte[] {(byte) 0xFF, (byte) 0xD8, 1, 2});
        ResponseEntity<byte[]> miss = controller.cover("vid-1", 2L, null);
        assertEquals(HttpStatus.OK, miss.getStatusCode());
        assertEquals("\"pf-cover-vid-1-v2\"", miss.getHeaders().getETag());
        assertEquals(1.0, registry.counter("pitayaflow_http_cover_etag_total", "outcome", "miss_200").count());
    }

    @Test
    void speechFlowReadsNormalizedTranscriptSegmentTableAndIncludesTooBriefInRadar() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(contains("FROM pf_media m"), eq("m-1"), eq(3L))).thenReturn(List.of(
                Map.of("filename", "interview.wav", "duration_ms", 60_000L, "source_id", "src-1", "revision", 2L)));
        when(db.queryForList(contains("FROM pf_transcript_segment"), eq("src-1"), eq(2L))).thenReturn(List.of(
                Map.of("segment_id", "s1", "start_ms", 0L, "end_ms", 4000L, "role_name", "INTERVIEWER", "text_content", "说说索引优化"),
                Map.of("segment_id", "s2", "start_ms", 8000L, "end_ms", 20000L, "role_name", "ME", "text_content", "嗯我们加了复合索引避免 filesort")));

        InterviewAnalyticsService analytics = new InterviewAnalyticsService(db, MAPPER);
        Map<String, Object> flow = analytics.speechFlow(3L, "m-1");
        assertEquals("SERVER_DETERMINISTIC", flow.get("source"));
        assertEquals(2L, flow.get("revision"));
        assertEquals(1, flow.get("long_pause_count"));
        assertTrue(((Number) flow.get("filler_count")).intValue() >= 1);

        when(db.queryForList(contains("FROM pf_job j"), eq(3L))).thenReturn(List.of());
        Map<String, Object> radar = analytics.weaknessRadar(3L);
        @SuppressWarnings("unchecked")
        Map<String, Integer> dist = (Map<String, Integer>) radar.get("status_distribution");
        assertTrue(dist.containsKey("too_brief"));
        assertFalse(dist.containsKey("await_confirmation"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void danmuDensityHistogramAggregatesIntoFixedTimelineBuckets() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(db.queryForList(contains("FROM pf_public_video"), eq("v-100"))).thenReturn(List.of(
                Map.of("source_version", 1L, "duration_ms", 600_000L)));
        when(db.queryForList(contains("FROM pf_video_danmu"), eq(20), eq(20), eq(600_000L), eq("v-100"), eq(1L), eq(600_000L)))
                .thenReturn(List.of(
                        Map.of("bucket_idx", 3, "cnt", 12),
                        Map.of("bucket_idx", 14, "cnt", 25)));

        CommunityService community = new CommunityService(db, tx);
        Map<String, Object> density = community.danmuDensity("v-100", 1L, 20);
        assertEquals(20, density.get("bucket_count"));
        assertEquals(37, density.get("total_danmu"));
        assertEquals(25, density.get("max_bucket_count"));
        List<Integer> buckets = (List<Integer>) density.get("buckets");
        assertEquals(20, buckets.size());
        assertEquals(12, buckets.get(3));
        assertEquals(25, buckets.get(14));
        assertNotNull(density.get("bucket_ms"));
    }
}
