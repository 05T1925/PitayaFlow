package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.community.CommunityService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** Real zero-segment publication, two senders and persistent replay. Timing is opt-in and never a CI threshold. */
@EnabledIfEnvironmentVariable(named = "PF_MEDIA_INTEGRATION", matches = "1")
final class S19PlaybackStorageTest {
    private static final int PAGE = 500;
    private static final int WARMUP = 10;
    private static final int SAMPLES = 50;
    private static final int ROUNDS = 3;
    private final HikariDataSource pool = new HikariDataSource();
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path dir;
    private ObjectStore store;
    private PublicVideoService videos;
    private JdbcTemplate db;
    private TransactionTemplate transaction;
    private long creator;
    private long viewer;
    private String video;

    @BeforeEach
    void publish() throws Exception {
        pool.setJdbcUrl(System.getenv("PF_DB_URL"));
        pool.setUsername("pf_s1");
        pool.setPassword(System.getenv("PF_DB_PASSWORD"));
        pool.setMaximumPoolSize(4);
        Flyway.configure().dataSource(pool).load().migrate();
        db = new JdbcTemplate(pool);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(pool));
        store = new ObjectStore(System.getenv("PF_MINIO_ENDPOINT"), System.getenv("PF_MINIO_ACCESS_KEY"),
                System.getenv("PF_MINIO_SECRET_KEY"), System.getenv("PF_MINIO_BUCKET"));
        videos = new PublicVideoService(db, store, new Probe(mapper, "ffprobe", 12),
                new ProbeTempFiles(dir.resolve("probe").toString()), transaction);
        creator = createUser();
        viewer = createUser();
        var draft = videos.upload(creator, "Synthetic playback", true, clip("blue"));
        video = (String) draft.get("video_id");
        assertEquals(true, draft.get("has_audio"));
        videos.publish(video, creator, 1);
        assertTrue(new VideoLearningService(db, videos, transaction).segments(video, 1).isEmpty());
    }

    private long createUser() {
        String name = "playback_" + UUID.randomUUID().toString().substring(0, 12);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,'test','USER')", name);
        return db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, name);
    }

    private MockMultipartFile clip(String color) throws Exception {
        Path path = dir.resolve(color + ".mp4");
        Process ffmpeg = MediaProcessEnv.applyMinimal(new ProcessBuilder(
                "ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "color=c=" + color + ":s=160x90:r=12:d=2",
                "-f", "lavfi", "-i", "sine=frequency=480:duration=2", "-c:v", "mpeg4", "-c:a", "aac",
                "-shortest", "-y", path.toString()).redirectErrorStream(true)).start();
        try {
            assertTrue(ffmpeg.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, ffmpeg.exitValue());
            return new MockMultipartFile("file", "clip.mp4", "video/mp4", Files.readAllBytes(path));
        } finally {
            if (ffmpeg.isAlive()) ffmpeg.destroyForcibly();
        }
    }

    @AfterEach
    void cleanup() throws Exception {
        try {
            if (videos != null) videos.stopHeartbeats();
            if (video != null) {
                db.update("DELETE FROM pf_video_comment WHERE video_id=?", video);
                db.update("DELETE FROM pf_video_danmu_rate WHERE video_id=?", video);
                db.update("DELETE FROM pf_danmu_ingest WHERE video_id=?", video);
                db.update("DELETE FROM pf_video_danmu WHERE video_id=?", video);
                var key = db.queryForObject("SELECT object_key FROM pf_public_video WHERE id=?", String.class, video);
                db.update("DELETE FROM pf_public_video WHERE id=?", video);
                store.remove(key);
            }
            if (db != null && creator != 0) {
                db.update("DELETE FROM pf_user WHERE id IN (?,?)", creator, viewer);
            }
        } finally {
            pool.close();
        }
    }

    @Test
    void concurrentRetriesPersistOnceAndFreshReadersObserveOnlyTheCurrentPublication() throws Exception {
        var writer = new VideoLearningService(db, videos, transaction);
        String event = UUID.randomUUID().toString();
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        Callable<Map<String, Object>> send = () -> {
            ready.countDown();
            assertTrue(go.await(10, TimeUnit.SECONDS));
            return writer.sendDanmu(video, viewer, 1, 1000, "viewer question", event, "#c0ffee", "top");
        };
        long first;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var original = pool.submit(send);
            var retry = pool.submit(send);
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            var saved = original.get(15, TimeUnit.SECONDS);
            assertEquals(saved, retry.get(15, TimeUnit.SECONDS));
            first = number(saved, "danmu_id");
        }
        assertEquals(HttpStatus.CONFLICT, assertThrows(ApiError.class, () ->
                writer.sendDanmu(video, viewer, 1, 1000, "changed payload", event)).getStatusCode());
        // Event IDs are scoped to the sender. A different author at the exact same clock tick is independent.
        long second = number(writer.sendDanmu(video, creator, 1, 1000, "creator response", event), "danmu_id");
        assertNotEquals(first, second);
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM pf_video_danmu WHERE video_id=?", Integer.class, video));
        var community = new CommunityService(db, transaction);
        String root = (String) community.postComment(viewer, video, 1, "Can you elaborate?", null, null).get("comment_id");
        String reply = (String) community.postComment(creator, video, 1, "See the opening.", root, viewer).get("comment_id");

        var reader = new PublicVideoController(videos, new VideoLearningService(db, videos, transaction));
        var page = reader.danmuWindow(video, 1, 0, 0, 1);
        assertEquals(2L, number(page, "revision"));
        assertEquals(true, page.get("has_more"));
        Map<?, ?> sent = (Map<?, ?>) ((List<?>) page.get("items")).getFirst();
        assertEquals(first, number(sent, "danmu_id"));
        assertEquals(viewer, number(sent, "sender_id"));
        assertEquals("#C0FFEE", sent.get("color"));
        assertEquals("top", sent.get("mode"));
        var tail = reader.danmuWindow(video, 1, number(page, "next_after_ms"), number(page, "next_after_id"), 1);
        assertEquals(false, tail.get("has_more"));
        assertEquals(second, number(tail, "next_after_id"));
        assertEquals(1000L, number(tail, "next_after_ms"));
        var reopened = new CommunityService(db, transaction).listComments(video, viewer, "latest");
        var thread = (Map<?, ?>) ((List<?>) reopened.get("items")).getFirst();
        assertEquals(root, thread.get("comment_id"));
        assertEquals(reply, ((Map<?, ?>) ((List<?>) thread.get("replies")).getFirst()).get("comment_id"));
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ApiError.class, () ->
                writer.deleteDanmu(video, viewer, second)).getStatusCode());
        writer.deleteDanmu(video, viewer, first);
        var remaining = reader.danmuWindow(video, 1, 0, 0, PAGE);
        assertEquals(3L, number(remaining, "revision"));
        assertEquals(1, ((List<?>) remaining.get("items")).size());
        assertEquals(second, number(remaining, "next_after_id"));

        videos.replace(video, creator, 1, "Replacement", true, clip("green"));
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ApiError.class, () ->
                reader.danmuWindow(video, 1, 0, 0, PAGE)).getStatusCode());
        videos.publish(video, creator, 2);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ApiError.class, () ->
                reader.danmuWindow(video, 1, 0, 0, PAGE)).getStatusCode());
        assertEquals(List.of(), reader.danmuWindow(video, 2, 0, 0, PAGE).get("items"));
        assertEquals(0, community.listComments(video, viewer).get("total_active"));
        // Advance the rate fixture without sleeping. A brand-new stale send must fail the source check.
        db.update("UPDATE pf_video_danmu_rate SET last_sent_at=NOW(3)-INTERVAL 1 MINUTE WHERE video_id=?", video);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ApiError.class, () ->
                writer.sendDanmu(video, viewer, 1, 1000, "expired", UUID.randomUUID().toString())).getStatusCode());
        long current = number(writer.sendDanmu(video, viewer, 2, 1000, "current", UUID.randomUUID().toString()), "danmu_id");
        var currentRows = (List<?>) reader.danmuWindow(video, 2, 0, 0, PAGE).get("items");
        assertEquals(1, currentRows.size());
        assertEquals(current, number((Map<?, ?>) currentRows.getFirst(), "danmu_id"));
        assertDanmuStats(2, 4);
        writer.deleteDanmu(video, viewer, current);
        assertDanmuStats(1, 5);
        assertEquals(List.of(), reader.danmuWindow(video, 2, 0, 0, PAGE).get("items"));
        videos.withdraw(video, creator, 2);
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ApiError.class, () ->
                reader.danmuWindow(video, 2, 0, 0, PAGE)).getStatusCode());
    }

    private void assertDanmuStats(long retained, long revision) {
        assertEquals(retained, db.queryForObject("SELECT COUNT(*) FROM pf_video_danmu WHERE video_id=?", Long.class, video));
        var details = videos.viewFor(videos.visible(video));
        assertEquals(retained, number(details, "danmu_count"));
        assertEquals(revision, number(details, "danmu_revision"));
    }

    @Test
    void replacementRetainsHistoricalCountsThroughIngestConcurrentSendsAndDeletion() throws Exception {
        var learning = new VideoLearningService(db, videos, transaction);
        var queue = new DanmuMicroBatchService(db, transaction);
        long old = number(learning.sendDanmu(video, creator, 1, 100, "previous", UUID.randomUUID().toString()), "danmu_id");
        var stale = queue.enqueue(video, viewer, 1, 200, "stale", UUID.randomUUID().toString(), null, null);
        videos.replace(video, creator, 1, "Replacing queued video", true, clip("green"));
        videos.publish(video, creator, 2);
        assertDanmuStats(1, 1);
        String key = UUID.randomUUID().toString();
        queue.enqueue(video, viewer, 2, 300, "batched", key, null, null);
        assertEquals(2, queue.flushPendingBatch(200));
        assertEquals("STALE_DROPPED", db.queryForObject("SELECT status FROM pf_danmu_ingest WHERE ingest_id=?",
                String.class, stale.get("ingest_id")));
        long current = number(queue.enqueue(video, viewer, 2, 300, "batched", key, null, null), "danmu_id");
        assertDanmuStats(2, 2);
        // A prior single-version recount may have left a bad total. The next direct mutation repairs it.
        db.update("UPDATE pf_video_stats SET danmu_count=99 WHERE video_id=?", video);
        db.update("UPDATE pf_video_danmu_rate SET last_sent_at=NOW(3)-INTERVAL 1 MINUTE WHERE video_id=?", video);
        queue.enqueue(video, viewer, 2, 350, "mixed", UUID.randomUUID().toString(), null, null);
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(4);
        try (var workers = Executors.newFixedThreadPool(4)) {
            var batch = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return queue.flushPendingBatch(200);
            });
            List<java.util.concurrent.Future<Map<String, Object>>> written = new ArrayList<>();
            for (long sender : List.of(creator, viewer)) {
                written.add(workers.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    return learning.sendDanmu(video, sender, 2, 400, "direct", UUID.randomUUID().toString());
                }));
            }
            var deletion = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return learning.deleteDanmu(video, viewer, current);
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (var sent : written) assertEquals(2L, number(sent.get(15, TimeUnit.SECONDS), "source_version"));
            assertEquals("DELETED", deletion.get(15, TimeUnit.SECONDS).get("status"));
            assertEquals(1, batch.get(15, TimeUnit.SECONDS));
        }
        assertDanmuStats(4, 6);
        var page = learning.window(video, 2, 0, 0, PAGE);
        assertEquals(3, ((List<?>) page.get("items")).size());
        assertEquals(1, learning.searchDanmu(video, 2, "mixed", 20).get("count"));
        assertEquals(0, learning.searchDanmu(video, 2, "previous", 20).get("count"));
        assertEquals(0, learning.searchDanmu(video, 2, "stale", 20).get("count"));
        var revision = db.queryForObject("SELECT feedback_revision FROM pf_public_video WHERE id=?", Long.class, video);
        learning.deleteDanmu(video, creator, old);
        assertDanmuStats(3, 7);
        assertEquals(revision, db.queryForObject("SELECT feedback_revision FROM pf_public_video WHERE id=?", Long.class, video));
        assertEquals(page.get("items"), learning.window(video, 2, 0, 0, PAGE).get("items"));
    }

    @Test
    void twoFullWindowsRetainEveryIdAcrossATieAndASeek() {
        // Set up the high-cardinality fixture directly. This measures reads, not ingest throughput.
        db.update("""
                INSERT INTO pf_video_danmu(video_id,source_version,sender_id,playback_ms,text_content)
                WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<1000)
                SELECT ?,1,IF(n%2=0,?,?),CASE WHEN n=1 THEN 0 WHEN n=1000 THEN 1800 ELSE 1000 END,
                       CONCAT('Synthetic playback ',n) FROM seq
                """, video, creator, viewer);
        db.update("UPDATE pf_video_stats SET danmu_count=1000,danmu_revision=danmu_revision+1 WHERE video_id=?", video);
        var expected = db.queryForList("SELECT id FROM pf_video_danmu WHERE video_id=? AND source_version=1 ORDER BY playback_ms,id",
                Long.class, video);
        assertEquals(1000, expected.size());
        var direct = new PublicVideoController(videos, new VideoLearningService(db, videos, transaction));
        var pages = read(direct);
        verify(pages, expected);
        var seek = direct.danmuWindow(video, 1, 1000, 0, PAGE);
        assertEquals(expected.get(1).longValue(), number((Map<?, ?>) ((List<?>) seek.get("items")).getFirst(), "danmu_id"));
        assertEquals(1000L, number(seek, "next_after_ms"));
        if ("1".equals(System.getenv("PF_S19_PLAYBACK_BENCHMARK"))) benchmark(direct, expected);
    }

    private record Windows(Map<String, Object> first, Map<String, Object> second) {}

    private Windows read(PublicVideoController api) {
        var first = api.danmuWindow(video, 1, 0, 0, PAGE);
        return new Windows(first, api.danmuWindow(video, 1, number(first, "next_after_ms"), number(first, "next_after_id"), PAGE));
    }

    private void verify(Windows pages, List<Long> expected) {
        assertEquals(true, pages.first().get("has_more"));
        assertEquals(false, pages.second().get("has_more"));
        assertEquals(1000L, number(pages.first(), "next_after_ms"));
        assertEquals(1800L, number(pages.second(), "next_after_ms"));
        List<Long> actual = new ArrayList<>(expected.size());
        for (var page : List.of(pages.first(), pages.second())) {
            var rows = (List<?>) page.get("items");
            assertEquals(PAGE, rows.size());
            for (Object row : rows) {
                var item = (Map<?, ?>) row;
                assertEquals(video, item.get("video_id"));
                assertEquals(1L, number(item, "source_version"));
                actual.add(number(item, "danmu_id"));
            }
        }
        assertEquals(expected, actual);
    }

    private static long number(Map<?, ?> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    private void benchmark(PublicVideoController direct, List<Long> expected) {
        var config = new RedisStandaloneConfiguration(System.getenv("PF_REDIS_HOST"),
                Integer.parseInt(System.getenv().getOrDefault("PF_REDIS_PORT", "6379")));
        String password = System.getenv("PF_REDIS_PASSWORD");
        if (password != null && !password.isBlank()) config.setPassword(RedisPassword.of(password));
        var connection = new LettuceConnectionFactory(config);
        connection.afterPropertiesSet();
        try {
            var redis = new StringRedisTemplate(connection);
            var cache = new CommunityReadCache(redis, mapper, null);
            var cached = new PublicVideoController(videos, new VideoLearningService(db, videos, transaction, null, cache));
            var keys = List.of(cache.danmuWindowKey(video, 1, 1, 0, 0, PAGE),
                    cache.danmuWindowKey(video, 1, 1, 1000, expected.get(PAGE - 1), PAGE));
            try {
                System.out.printf(Locale.ROOT, "PF_S19_PLAYBACK mysql=%s java=%s page_size=%d rows=%d tie=998 "
                                + "rounds=%d warmup_pairs=%d measured_pairs=%d threads=1%n",
                        db.queryForObject("SELECT VERSION()", String.class), System.getProperty("java.version"),
                        PAGE, expected.size(), ROUNDS, WARMUP, SAMPLES);
                for (int round = 1; round <= ROUNDS; round++) {
                    long[] jdbc = new long[SAMPLES];
                    long[] readThrough = new long[SAMPLES];
                    for (int i = -WARMUP; i < SAMPLES; i++) {
                        boolean directFirst = (i + round) % 2 == 0;
                        if (i == 0) assertEquals(2L, redis.countExistingKeys(keys));
                        long a = measure(directFirst ? direct : cached, expected);
                        long b = measure(directFirst ? cached : direct, expected);
                        if (i >= 0) {
                            jdbc[i] = directFirst ? a : b;
                            readThrough[i] = directFirst ? b : a;
                        }
                    }
                    assertEquals(2L, redis.countExistingKeys(keys));
                    summarize(round, "mysql", jdbc);
                    summarize(round, "redis_read_through", readThrough);
                }
            } finally {
                redis.delete(keys);
            }
        } finally {
            connection.destroy();
        }
    }

    private long measure(PublicVideoController api, List<Long> expected) {
        long start = System.nanoTime();
        Windows pages = read(api);
        long elapsed = System.nanoTime() - start;
        verify(pages, expected);
        return elapsed;
    }

    private static void summarize(int round, String path, long[] timings) {
        Arrays.sort(timings);
        System.out.printf(Locale.ROOT, "PF_S19_PLAYBACK round=%d path=%s p50_ms=%.3f p95_ms=%.3f max_ms=%.3f validated=%d%n",
                round, path, timings[(int) Math.ceil(timings.length * 0.50) - 1] / 1e6,
                timings[(int) Math.ceil(timings.length * 0.95) - 1] / 1e6, timings[timings.length - 1] / 1e6, timings.length);
    }
}
