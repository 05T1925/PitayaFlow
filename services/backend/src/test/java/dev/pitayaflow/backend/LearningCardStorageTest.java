package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

/** PF-S5-01: real MySQL + MinIO learning-card tests, three synthetic accounts,
 * generated MP4. Owner isolation, version binding, SOURCE_STALE, revision
 * conflict, restart persistence and versioned play are covered. */
@EnabledIfEnvironmentVariable(named="PF_S5_INTEGRATION", matches="1")
class LearningCardStorageTest {
    static JdbcTemplate db;
    static ObjectStore store;
    static PublicVideoService videos;
    static VideoLearningService learning;
    static LearningCardService cards;
    static long author, viewer, other;
    static Path mp4, tempDir;
    static final List<String> ids = new ArrayList<>();
    static final List<String> cardIds = new ArrayList<>();
    static final List<String> orphanKeys = new ArrayList<>();
    static final String prefix = "s5_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    @BeforeAll static void setup() throws Exception {
        var source = new DriverManagerDataSource(
                System.getenv().getOrDefault("PF_DB_URL", "jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),
                "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        store = new ObjectStore(
                System.getenv().getOrDefault("PF_MINIO_ENDPOINT", "http://127.0.0.1:19001"),
                System.getenv("PF_MINIO_ACCESS_KEY"), System.getenv("PF_MINIO_SECRET_KEY"),
                System.getenv().getOrDefault("PF_MINIO_BUCKET", "pf-s1-private"));
        tempDir = Files.createTempDirectory("pf-s5-synthetic-");
        mp4 = tempDir.resolve("synthetic.mp4");
        Process p = new ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "color=c=blue:s=160x90:r=12:d=2",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-c:v", "mpeg4", "-c:a", "aac", "-shortest", "-y", mp4.toString())
                .redirectErrorStream(true).start();
        assertTrue(p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), new String(p.getInputStream().readAllBytes()));
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", prefix + "a", "synthetic-test-only");
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", prefix + "b", "synthetic-test-only");
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", prefix + "c", "synthetic-test-only");
        author = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, prefix + "a");
        viewer = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, prefix + "b");
        other = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, prefix + "c");
        videos = new PublicVideoService(db, store, new Probe(new ObjectMapper(), "ffprobe", 12),
                new ProbeTempFiles(tempDir.resolve("probe").toString()), tx);
        learning = new VideoLearningService(db, videos, tx);
        cards = new LearningCardService(db, videos, tx);
    }

    @AfterAll static void cleanup() throws Exception {
        if (db != null) {
            for (String id : cardIds) db.update("DELETE FROM pf_learning_card WHERE id=?", id);
            for (String id : ids) {
                db.update("DELETE FROM pf_video_danmu WHERE video_id=?", id);
                db.update("DELETE FROM pf_video_segment WHERE video_id=?", id);
                var keys = db.queryForList("SELECT object_key FROM pf_public_video WHERE id=?", String.class, id);
                db.update("DELETE FROM pf_public_video WHERE id=?", id);
                for (String key : keys) store.remove(key);
            }
            for (String key : orphanKeys) { db.update("DELETE FROM pf_object_intent WHERE object_key=?", key); store.remove(key); }
            if (author > 0) db.update("DELETE FROM pf_user WHERE id=?", author);
            if (viewer > 0) db.update("DELETE FROM pf_user WHERE id=?", viewer);
            if (other > 0) db.update("DELETE FROM pf_user WHERE id=?", other);
        }
        if (videos != null) videos.stopHeartbeats();
        if (tempDir != null) try (var paths = Files.walk(tempDir)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private MockMultipartFile file() throws Exception {
        return new MockMultipartFile("file", "synthetic.mp4", "video/mp4", Files.readAllBytes(mp4));
    }

    /** Publish a synthetic video with one NARRATION + one INTERACTION segment, return video id. */
    private String publishSynthetic() throws Exception {
        var created = videos.upload(author, "s5 synthetic " + UUID.randomUUID(), true, file());
        String id = (String) created.get("video_id"); ids.add(id);
        learning.addSegment(id, author, 1, 100, 1500, "NARRATION", "合成讲解：先保存草稿再提交", true);
        learning.addSegment(id, author, 1, 0, 1000, "INTERACTION", "观众说点赞应改变结论", true);
        videos.publish(id, author, 1);
        return id;
    }

    private long segmentId(String videoId, String sourceType) {
        return db.queryForObject("SELECT id FROM pf_video_segment WHERE video_id=? AND source_version=1 AND source_type=? ORDER BY id LIMIT 1",
                Long.class, videoId, sourceType);
    }

    @Test void ownerIsolationVersionBindingAndSourceState() throws Exception {
        String videoId = publishSynthetic();
        long seg = segmentId(videoId, "NARRATION");
        long interaction = segmentId(videoId, "INTERACTION");

        // Non-citable source type and wrong version/publish state fail closed.
        assertThrows(ApiError.class, () -> cards.create(viewer, videoId, 1, interaction, "q", "note"));
        assertThrows(ApiError.class, () -> cards.create(viewer, videoId, 2, seg, "q", "note"));
        assertThrows(ApiError.class, () -> cards.create(viewer, videoId, 1, 999999L, "q", "note"));

        var created = cards.create(viewer, videoId, 1, seg, "为什么这样？", "我自己的笔记");
        String cardId = (String) created.get("card_id"); cardIds.add(cardId);
        assertEquals("AVAILABLE", created.get("source_status"));
        assertEquals(1L, ((Number) created.get("revision")).longValue());

        // Owner can read; other account and the author cannot.
        assertEquals("AVAILABLE", cards.detail(viewer, cardId).get("source_status"));
        assertThrows(ApiError.class, () -> cards.detail(other, cardId));
        assertThrows(ApiError.class, () -> cards.detail(author, cardId));
        assertThrows(ApiError.class, () -> cards.delete(other, cardId));

        // Source link carries expected version; stale when version changes.
        var src = cards.source(viewer, cardId);
        assertEquals("AVAILABLE", src.get("source_status"));
        assertTrue(((String) src.get("play_url")).contains("sourceVersion=1"));

        videos.replace(videoId, author, 1, "synthetic v2", true, file());
        learning.addSegment(videoId, author, 2, 100, 1500, "NARRATION", "新版合成讲解", true);
        videos.publish(videoId, author, 2);
        assertEquals("SOURCE_STALE", cards.detail(viewer, cardId).get("source_status"));
        var stale = cards.source(viewer, cardId);
        assertEquals("SOURCE_STALE", stale.get("source_status"));
        assertFalse(stale.containsKey("play_url"), "stale source must not expose a play URL");
        assertEquals("我自己的笔记", cards.detail(viewer, cardId).get("note"), "viewer's own note survives");

        // A card bound to v1 must not land on the replaced v2 object: the source
        // resolver omits the play URL, and a direct versioned play request for
        // the stale version fails closed with 404 even though v2 is playable.
        assertEquals(2L, videos.visible(videoId).version());
        assertFalse(cards.source(viewer, cardId).containsKey("play_url"));
        var controller = new PublicVideoController(videos, learning);
        assertThrows(ApiError.class, () -> controller.play(videoId, 1L, null));
        assertEquals(200, controller.play(videoId, 2L, null).getStatusCode().value());

        videos.withdraw(videoId, author, 2);
        assertEquals("SOURCE_STALE", cards.detail(viewer, cardId).get("source_status"));
        assertThrows(ApiError.class, () -> cards.create(viewer, videoId, 2, seg, "q", "note"));
    }

    @Test void revisionConflictRestartPersistenceAndDeletion() throws Exception {
        String videoId = publishSynthetic();
        long seg = segmentId(videoId, "NARRATION");
        var created = cards.create(viewer, videoId, 1, seg, null, "第一条笔记");
        String cardId = (String) created.get("card_id"); cardIds.add(cardId);

        assertThrows(ApiError.class, () -> cards.revise(viewer, cardId, 2, "q", "stale write"));
        var r2 = cards.revise(viewer, cardId, 1, "为什么？", "第二条笔记");
        assertEquals(2L, ((Number) r2.get("revision")).longValue());
        assertThrows(ApiError.class, () -> cards.revise(other, cardId, 2, "q", "foreign write"));

        // Fresh service instances see the same durable card (restart persistence).
        var source = new DriverManagerDataSource(
                System.getenv().getOrDefault("PF_DB_URL", "jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),
                "pf_s1", System.getenv("PF_DB_PASSWORD"));
        var tx2 = new TransactionTemplate(new DataSourceTransactionManager(source));
        var reloaded = new LearningCardService(new JdbcTemplate(source), videos, tx2);
        assertEquals("第二条笔记", reloaded.detail(viewer, cardId).get("note"));
        assertEquals(2L, ((Number) reloaded.detail(viewer, cardId).get("revision")).longValue());

        assertTrue(cards.list(viewer).stream().anyMatch(c -> cardId.equals(c.get("card_id"))));
        assertTrue(cards.list(other).stream().noneMatch(c -> cardId.equals(c.get("card_id"))));
        cards.delete(viewer, cardId);
        assertThrows(ApiError.class, () -> cards.detail(viewer, cardId));
        assertThrows(ApiError.class, () -> cards.revise(viewer, cardId, 2, "q", "after delete"));
    }
}
