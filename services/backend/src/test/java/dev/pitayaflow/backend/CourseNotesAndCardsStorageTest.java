package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.notes.CourseNotesService;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.notes.CourseNotesModelGateway;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real MySQL 8.4 storage integration tests for V34 deterministic course notes and spaced learning cards.
 */
@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class CourseNotesAndCardsStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static JdbcTemplate db;
    private static TransactionTemplate tx;
    private static long ownerA;
    private static long ownerB;
    private static final String PREFIX = "notes_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final List<String> VIDEO_IDS = new ArrayList<>();
    private static final List<String> CARD_IDS = new ArrayList<>();

    @BeforeAll
    static void setup() {
        var ds = new DriverManagerDataSource(System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(ds).load().migrate();
        db = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        for (String name : List.of(PREFIX + "_a", PREFIX + "_b")) {
            db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", name, "synthetic-test-only");
        }
        ownerA = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, PREFIX + "_a");
        ownerB = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, PREFIX + "_b");
    }

    @AfterAll
    static void cleanup() {
        if (db == null) {
            return;
        }
        for (String cid : CARD_IDS) {
            db.update("DELETE FROM pf_learning_card WHERE id=?", cid);
        }
        for (String vid : VIDEO_IDS) {
            db.update("DELETE FROM pf_course_note WHERE video_id=?", vid);
            db.update("DELETE FROM pf_video_unit WHERE video_id=?", vid);
            db.update("DELETE FROM pf_job WHERE subject_kind='PUBLIC_VIDEO' AND media_id=?", vid);
            db.update("DELETE FROM pf_video_segment WHERE video_id=?", vid);
            db.update("DELETE FROM pf_video_stats WHERE video_id=?", vid);
            db.update("DELETE FROM pf_public_video WHERE id=?", vid);
        }
        db.update("DELETE FROM pf_user WHERE id IN (?,?)", ownerA, ownerB);
    }

    private String publishedVideo() {
        String vid = UUID.randomUUID().toString();
        VIDEO_IDS.add(vid);
        db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) "
                + "VALUES(?,?,?,'合成课程',REPEAT('a',64),1024,60000,1,'PUBLISHED',NOW(3))", vid, ownerA, "notes/" + vid);
        return vid;
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "RUNNING", "FAILED"})
    void blocksIncompleteNarration(String state) {
        String vid = publishedVideo();
        db.update("INSERT INTO pf_video_unit(video_id,source_version,modality,unit_key,start_ms,end_ms,status) "
                + "VALUES(?,1,'NARRATION','coverage',0,60000,?)", vid, state);
        assertNotReady(vid);
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "RUNNING"})
    void blocksActiveAsrBeforeCoverageExists(String state) {
        String vid = publishedVideo();
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at,subject_kind) "
                + "VALUES(UUID(),?,?,1,'VIDEO_ASR',UUID(),REPEAT('f',64),?,DATE_ADD(NOW(3),INTERVAL 5 MINUTE),'PUBLIC_VIDEO')",
                ownerA, vid, state);
        assertNotReady(vid);
    }

    private void assertNotReady(String vid) {
        var notes = new CourseNotesService(db, tx, MAPPER);
        var error = assertThrows(ApiError.class, () -> notes.generate(ownerB, vid, 1L));
        assertEquals(409, error.getStatusCode().value());
        assertEquals("NOTES_SOURCE_NOT_READY", error.getReason());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_course_note WHERE video_id=?", Integer.class, vid));
    }

    @Test
    void concurrentGenerationReturnsOneCommittedNoteEvenForEmptySpeech() throws Exception {
        String vid = publishedVideo();
        var bothReadEmpty = new CyclicBarrier(2);
        var synchronizedDb = new JdbcTemplate(db.getDataSource()) {
            @Override
            public int update(String sql, Object... args) {
                if (sql.startsWith("INSERT INTO pf_course_note(")) {
                    try {
                        bothReadEmpty.await(10, TimeUnit.SECONDS);
                    } catch (Exception failure) {
                        throw new AssertionError("both transactions must reach the first insert", failure);
                    }
                }
                return super.update(sql, args);
            }
        };
        var notes = new CourseNotesService(synchronizedDb, tx, MAPPER);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> notes.generate(ownerB, vid, 1L));
            var second = workers.submit(() -> notes.generate(ownerB, vid, 1L));
            var created = first.get(20, TimeUnit.SECONDS);
            assertEquals("NO_EVIDENCE", created.get("status"));
            assertEquals(created.get("notes_id"), second.get(20, TimeUnit.SECONDS).get("notes_id"));
        }
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM pf_course_note WHERE video_id=?", Integer.class, vid));
    }

    @Test
    @SuppressWarnings("unchecked")
    void v34CourseNotesGenerateReviseOneChapterMarkStaleAndWithdrawCleanup() throws Exception {
        String vid = UUID.randomUUID().toString();
        VIDEO_IDS.add(vid);
        db.update(
                "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,NOW(3))",
                vid, ownerA, "notes-v34/" + vid, "系统设计精讲", "d".repeat(64), 1024L, 1_100_000L, 1L, "PUBLISHED");
        db.update("INSERT INTO pf_video_stats(video_id) VALUES(?)", vid);
        db.update(
                "INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin,time_precision) VALUES "
                        + "(?,1,1000,200000,'NARRATION','一致性哈希通过虚拟节点缓解数据倾斜问题','ASR','UTTERANCE'),"
                        + "(?,1,201000,480000,'NARRATION','注意缓存击穿与缓存雪崩的边界区别，避免同时失效','ASR','UTTERANCE'),"
                        + "(?,1,490000,955000,'NARRATION','令牌桶算法允许突发流量同时保持长期平均速率','ASR','UTTERANCE'),"
                        + "(?,1,960000,1080000,'NARRATION','降级熔断要配置独立超时避免线程池耗尽','ASR','UTTERANCE'),"
                        + "(?,1,10000,12000,'INTERACTION','观众互动弹幕不应进入课程笔记','SYNTHETIC_SCRIPT','SYNTHETIC')",
                vid, vid, vid, vid, vid);

        CourseNotesService notes = new CourseNotesService(db, tx, MAPPER);

        // Generate twice -> idempotent same notes_id, 2 chapters, zero INTERACTION leakage.
        Map<String, Object> created = notes.generate(ownerA, vid, 1L);
        String notesId = String.valueOf(created.get("notes_id"));
        assertEquals("READY", created.get("status"));
        assertEquals(2, created.get("total_chapters"));
        assertFalse(created.toString().contains("观众互动弹幕"));
        Map<String, Object> replay = notes.generate(ownerA, vid, 1L);
        assertEquals(notesId, replay.get("notes_id"));

        // Owner isolation: ownerB cannot read ownerA's note.
        assertThrows(ApiError.class, () -> notes.detail(ownerB, notesId));

        // Local single-chapter revision: chapter 1 rev 1->2, chapter 2 stays untouched at rev 1.
        Map<String, Object> revised = notes.reviseChapter(ownerA, notesId, 1, "缓存雪崩");
        List<Map<String, Object>> chapters = (List<Map<String, Object>>) revised.get("chapters");
        assertEquals(2, chapters.get(0).get("rev"));
        assertEquals(1, chapters.get(0).get("revision_count"));
        assertEquals(1, chapters.get(1).get("rev"));
        assertEquals(0, chapters.get(1).get("revision_count"));
        assertEquals(201000L, MAPPER.valueToTree(chapters).at("/0/key_points/0/citations/0/start_ms").asLong());
        var miss = notes.reviseChapter(ownerA, notesId, 1, "请重点整理量子纠缠");
        assertEquals("一致性哈希通过虚拟节点缓解数据倾斜问题", MAPPER.valueToTree(miss).at("/chapters/0/key_points/0/text").asText());

        // Video version replacement -> old note becomes read-only STALE and rejects revision with 409.
        db.update("UPDATE pf_public_video SET source_version=2 WHERE id=?", vid);
        Map<String, Object> staleView = notes.detail(ownerA, notesId);
        assertEquals("STALE", staleView.get("status"));
        assertEquals(true, staleView.get("read_only"));
        ApiError staleErr = assertThrows(ApiError.class, () -> notes.reviseChapter(ownerA, notesId, 1, "再次修订"));
        assertEquals(409, staleErr.getStatusCode().value());

        // Withdraw cleans up pf_course_note and cascades pf_course_note_chapter under video lock.
        var store = new ObjectStore(
                System.getenv("PF_MINIO_ENDPOINT"), System.getenv("PF_MINIO_ACCESS_KEY"),
                System.getenv("PF_MINIO_SECRET_KEY"), System.getenv("PF_MINIO_BUCKET"));
        PublicVideoService videos = new PublicVideoService(
                db, store, new Probe(MAPPER, "ffprobe", 12),
                new ProbeTempFiles(Files.createTempDirectory("pf-notes-v34-probe-").toString()), tx);
        try {
            videos.withdraw(vid, ownerA, 2L);
        } finally {
            videos.stopHeartbeats();
        }
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_course_note WHERE video_id=?", Integer.class, vid));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_course_note_chapter WHERE notes_id=?", Integer.class, notesId));
    }

    @Test
    void concurrentRevisionsAndWithdrawCompleteWithoutDeadlock() throws Exception {
        String vid = publishedVideo();
        db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin,time_precision) VALUES(?,1,0,30000,'NARRATION','并发修订锁序验证','ASR','UTTERANCE')", vid);
        CourseNotesService notes = new CourseNotesService(db, tx, MAPPER);
        String notesA = String.valueOf(notes.generate(ownerA, vid, 1L).get("notes_id"));
        String notesB = String.valueOf(notes.generate(ownerB, vid, 1L).get("notes_id"));
        var probeDir = Files.createTempDirectory("pf-notes-concurrent-probe-");
        var barrier = new java.util.concurrent.CyclicBarrier(3);

        try (var workers = Executors.newFixedThreadPool(3)) {
            var revisionA = workers.submit(() -> capture(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return notes.reviseChapter(ownerA, notesA, 1, "并发修订 A");
            }));
            var revisionB = workers.submit(() -> capture(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return notes.reviseChapter(ownerB, notesB, 1, "并发修订 B");
            }));
            var withdrawal = workers.submit(() -> capture(() -> {
                var store = new ObjectStore(
                        System.getenv("PF_MINIO_ENDPOINT"), System.getenv("PF_MINIO_ACCESS_KEY"),
                        System.getenv("PF_MINIO_SECRET_KEY"), System.getenv("PF_MINIO_BUCKET"));
                PublicVideoService videos = new PublicVideoService(
                        db, store, new Probe(MAPPER, "ffprobe", 12),
                        new ProbeTempFiles(probeDir.toString()), tx);
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    videos.withdraw(vid, ownerA, 1L);
                    return null;
                } finally {
                    videos.stopHeartbeats();
                }
            }));
            String outcomeA = revisionA.get(20, TimeUnit.SECONDS);
            String outcomeB = revisionB.get(20, TimeUnit.SECONDS);
            String outcomeWithdraw = withdrawal.get(20, TimeUnit.SECONDS);
            assertEquals("completed", outcomeWithdraw, "withdraw must succeed without deadlock");
            assertTrue("completed".equals(outcomeA) || "api:404".equals(outcomeA) || "api:409".equals(outcomeA),
                    "unexpected revisionA outcome: " + outcomeA);
            assertTrue("completed".equals(outcomeB) || "api:404".equals(outcomeB) || "api:409".equals(outcomeB),
                    "unexpected revisionB outcome: " + outcomeB);
        } finally {
            Files.deleteIfExists(probeDir);
        }
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_course_note WHERE video_id=?", Integer.class, vid));
    }

    private static String capture(java.util.concurrent.Callable<?> action) {
        try {
            action.call();
            return "completed";
        } catch (ApiError apiError) {
            return "api:" + apiError.getStatusCode().value();
        } catch (Exception error) {
            return error.getClass().getSimpleName() + ":" + error.getMessage();
        }
    }

    @Test
    void v38ModelFallbackPersistsReasonAndFailedModelRevisionPreservesChapter() {
        String vid = publishedVideo();
        db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin,time_precision) "
                + "VALUES(?,1,1000,15000,'NARRATION','数据库时间戳必须来自服务端','ASR','UTTERANCE')", vid);
        var disabledGateway = new CourseNotesModelGateway(
                MAPPER, null, new OutboundUrlGuard(true), false, "http://127.0.0.1:1", "key", "model", 500);
        var notes = new CourseNotesService(db, tx, MAPPER, disabledGateway);
        Map<String, Object> created = notes.generate(ownerA, vid, 1L, CourseNotesService.MODE_MODEL_GENERATED);
        String notesId = String.valueOf(created.get("notes_id"));
        assertEquals(CourseNotesService.MODE_EXTRACTIVE_LOCAL, created.get("generation_mode"));
        assertEquals(CourseNotesModelGateway.REASON_DISABLED, created.get("fallback_reason"));
        assertEquals(CourseNotesModelGateway.REASON_DISABLED,
                db.queryForObject("SELECT fallback_reason FROM pf_course_note_chapter WHERE notes_id=? AND chapter_no=1", String.class, notesId));
        String oldJson = db.queryForObject("SELECT result_json FROM pf_course_note_chapter WHERE notes_id=? AND chapter_no=1", String.class, notesId);
        int oldRev = db.queryForObject("SELECT current_rev FROM pf_course_note_chapter WHERE notes_id=? AND chapter_no=1", Integer.class, notesId);
        int oldCount = db.queryForObject("SELECT revision_count FROM pf_course_note_chapter WHERE notes_id=? AND chapter_no=1", Integer.class, notesId);
        assertThrows(ApiError.class, () -> notes.reviseChapter(ownerA, notesId, 1, "数据库", CourseNotesService.MODE_MODEL_GENERATED));
        assertEquals(oldJson, db.queryForObject("SELECT result_json FROM pf_course_note_chapter WHERE notes_id=? AND chapter_no=1", String.class, notesId));
        assertEquals(oldRev, db.queryForObject("SELECT current_rev FROM pf_course_note_chapter WHERE notes_id=? AND chapter_no=1", Integer.class, notesId));
        assertEquals(oldCount, db.queryForObject("SELECT revision_count FROM pf_course_note_chapter WHERE notes_id=? AND chapter_no=1", Integer.class, notesId));
    }

    @Test
    void v34LearningCardSpacedReviewUpdatesMasteryAndNextReviewAt() throws Exception {
        String vid = UUID.randomUUID().toString();
        VIDEO_IDS.add(vid);
        db.update(
                "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,NOW(3))",
                vid, ownerA, "card-v34/" + vid, "网络协议课", "e".repeat(64), 1024L, 60_000L, 1L, "PUBLISHED");
        db.update("INSERT INTO pf_video_stats(video_id) VALUES(?)", vid);
        db.update(
                "INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin,time_precision) "
                        + "VALUES(?,1,1000,15000,'NARRATION','TCP 三次握手建立可靠双向连接','ASR','UTTERANCE')",
                vid);
        long segId = db.queryForObject(
                "SELECT id FROM pf_video_segment WHERE video_id=? AND source_version=1 LIMIT 1", Long.class, vid);

        var store = new ObjectStore(
                System.getenv("PF_MINIO_ENDPOINT"), System.getenv("PF_MINIO_ACCESS_KEY"),
                System.getenv("PF_MINIO_SECRET_KEY"), System.getenv("PF_MINIO_BUCKET"));
        PublicVideoService videos = new PublicVideoService(
                db, store, new Probe(MAPPER, "ffprobe", 12),
                new ProbeTempFiles(Files.createTempDirectory("pf-card-v34-probe-").toString()), tx);
        try {
            LearningCardService cards = new LearningCardService(db, videos, tx);
            Map<String, Object> created = cards.create(ownerB, vid, 1L, segId, "为什么需要三次握手？", "确认双方收发能力均正常");
            String cardId = String.valueOf(created.get("card_id"));
            CARD_IDS.add(cardId);

            Map<String, Object> reviewed = cards.recordReview(ownerB, cardId, "GOOD");
            assertEquals(1, reviewed.get("mastery_level"));
            assertEquals(1, reviewed.get("review_count"));
            assertNotNull(reviewed.get("next_review_at"));

            Map<String, Object> mastered = cards.recordReview(ownerB, cardId, "EASY");
            assertEquals(2, mastered.get("mastery_level"));
            assertEquals(2, mastered.get("review_count"));
            assertEquals(2, cards.recordReview(ownerB, cardId, "GOOD").get("mastery_level"));
            assertInterval(cardId, 7);
            assertEquals(2, cards.recordReview(ownerB, cardId, "EASY").get("mastery_level"));
            assertInterval(cardId, 14);
            assertEquals(0, cards.recordReview(ownerB, cardId, "AGAIN").get("mastery_level"));
            assertInterval(cardId, 1);

            // Non-owner cannot review someone else's card.
            assertThrows(ApiError.class, () -> cards.recordReview(ownerA, cardId, "EASY"));
            assertThrows(ApiError.class, () -> cards.recordReview(ownerB, cardId, "INVALID"));
        } finally {
            videos.stopHeartbeats();
        }
    }

    private void assertInterval(String cardId, int days) {
        assertEquals(days, db.queryForObject("SELECT TIMESTAMPDIFF(DAY,updated_at,next_review_at) FROM pf_learning_card WHERE id=?",
                Integer.class, cardId));
    }

    @Test
    void courseNotePostPersistsKindAndDueOnlyUsesServerClock() throws Exception {
        String vid = publishedVideo();
        db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin,time_precision) "
                + "VALUES(?,1,0,5000,'NARRATION','并发','ASR','UTTERANCE')", vid);
        long seg = db.queryForObject("SELECT id FROM pf_video_segment WHERE video_id=?", Long.class, vid);
        var cards = new LearningCardService(db, org.mockito.Mockito.mock(PublicVideoService.class), tx);
        var mvc = MockMvcBuilders.standaloneSetup(new LearningCardController(cards)).build();
        var created = mvc.perform(post("/api/v1/learning-cards").requestAttr("pf_user_id", ownerA)
                        .contentType(MediaType.APPLICATION_JSON).content(MAPPER.writeValueAsBytes(Map.of(
                                "videoId", vid, "sourceVersion", 1, "segmentId", seg, "note", "课程要点", "source_kind", "COURSE_NOTE"))))
                .andExpect(status().isCreated()).andReturn().getResponse();
        String id = MAPPER.readTree(created.getContentAsByteArray()).path("card_id").asText();
        CARD_IDS.add(id);
        assertEquals("COURSE_NOTE", db.queryForObject("SELECT source_kind FROM pf_learning_card WHERE id=?", String.class, id));
        assertEquals(true, cards.detail(ownerA, id).get("is_due"));
        for (int days : List.of(-1, 0, 1)) {
            String other = String.valueOf(cards.create(ownerA, vid, 1, seg, null, "手写笔记").get("card_id"));
            CARD_IDS.add(other);
            db.update("UPDATE pf_learning_card SET next_review_at=DATE_ADD(NOW(3),INTERVAL ? DAY) WHERE id=?", days, other);
            assertEquals(days <= 0, cards.detail(ownerA, other).get("is_due"));
        }
        assertEquals(4, cards.list(ownerA).size());
        var due = mvc.perform(get("/api/v1/learning-cards").requestAttr("pf_user_id", ownerA).param("dueOnly", "true"))
                .andExpect(status().isOk()).andReturn().getResponse();
        var rows = MAPPER.readTree(due.getContentAsByteArray());
        assertEquals(3, rows.size());
        assertEquals(id, rows.get(0).path("card_id").asText());
        for (var row : rows) assertEquals(true, row.path("is_due").booleanValue());
        assertEquals(1, db.queryForObject("SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics "
                + "WHERE table_schema=DATABASE() AND table_name='pf_learning_card' AND index_name='idx_pf_learning_card_owner_due'",
                Integer.class));
    }
}
