package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * S21 real-stack integration test (MySQL 8.4 + MinIO) verifying Flyway V58 schema & covering index,
 * 1,000-cue WebVTT draft batch import + replacement, keyset cursor pagination with zero overlap/drop,
 * streaming VTT/SRT export completeness, and incremental danmu count + explicit reconciliation.
 */
@EnabledIfEnvironmentVariable(named = "PF_MEDIA_INTEGRATION", matches = "1")
final class S21LongCaptionRealStackTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void oneThousandCueCorpusIsOrderedAndBoundarySafe() throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        String minioEndpoint = System.getenv("PF_MINIO_ENDPOINT");
        Assumptions.assumeTrue(
                dbUrl != null && !dbUrl.isBlank() && minioEndpoint != null && !minioEndpoint.isBlank(),
                "PF_DB_URL and PF_MINIO_ENDPOINT are required for S21 real-stack test");

        var dataSource = new DriverManagerDataSource(
                dbUrl,
                System.getenv().getOrDefault("PF_DB_USER", "pf_s1"),
                System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(dataSource).load().migrate();
        JdbcTemplate db = new JdbcTemplate(dataSource);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        ObjectStore objectStore = new ObjectStore(
                minioEndpoint,
                System.getenv().getOrDefault("PF_MINIO_ACCESS_KEY", "pitayaflow"),
                System.getenv().getOrDefault("PF_MINIO_SECRET_KEY", "pitayaflow-local-minio"),
                System.getenv().getOrDefault("PF_MINIO_BUCKET", "pf-s1-private"));

        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String username = "s21_" + suffix;
        String videoId = UUID.randomUUID().toString();
        Path probeDir = Files.createTempDirectory("pf-s21-probe-");
        PublicVideoService videos = null;

        try {
            // 1. Verify Flyway V58 DDL: caption_lang column & covering index
            Integer langCol = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'pf_video_segment' AND COLUMN_NAME = 'caption_lang'",
                    Integer.class);
            assertEquals(1, langCol, "V58 must add caption_lang to pf_video_segment");

            Integer coveringIndex = db.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'pf_video_segment' AND INDEX_NAME = 'idx_video_segment_caption_window'",
                    Integer.class);
            assertTrue(coveringIndex != null && coveringIndex >= 5,
                    "V58 must add composite index idx_video_segment_caption_window");

            // 2. Seed a 60-minute draft video and batch-import 1,000 WebVTT cues
            db.update("INSERT INTO pf_user(username,password_hash,display_name,role,token_epoch,memory_enabled) "
                    + "VALUES(?,'pw-init','S21 Author','USER',1,1)", username);
            long owner = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, username);
            db.update("INSERT INTO pf_public_video(id,owner_id,title,status,source_version,object_key,content_sha256,"
                            + "size_bytes,duration_ms,rights_confirmed_at) VALUES(?,?,?,'DRAFT',1,?,?,1024,3600000,NOW(3))",
                    videoId, owner, "S21 60 分钟长片字幕真栈测试", "public-video/" + videoId + "/1", "c".repeat(64));
            db.update("INSERT INTO pf_video_stats(video_id,play_total,danmu_count,danmu_revision) VALUES(?,0,0,0)",
                    videoId);

            videos = new PublicVideoService(
                    db, objectStore, new Probe(MAPPER, "ffprobe", 5),
                    new ProbeTempFiles(probeDir.toString()), tx, CoverFrames.disabled());
            VideoLearningService learning = new VideoLearningService(db, videos, tx);

            StringBuilder vtt = new StringBuilder("WEBVTT\n\n");
            for (int i = 0; i < 1_000; i++) {
                long startMs = i * 3_500L;
                long endMs = startMs + 3_000L;
                vtt.append(formatVttTime(startMs)).append(" --> ").append(formatVttTime(endMs))
                        .append('\n').append("S21 caption cue ").append(i).append("\n\n");
            }
            var parsed = WebVttParser.parse(vtt.toString());
            assertEquals(1_000, parsed.cues().size());
            assertEquals(0, parsed.rejected());

            Map<String, Object> firstImport = learning.importCaptions(
                    videoId, owner, 1L, "PUBLISHER_ASR", "en", "vtt", vtt.toString());
            assertEquals(1_000, firstImport.get("imported"));
            assertEquals(0, firstImport.get("replaced"));
            assertEquals(0, firstImport.get("rejected"));

            Map<String, Object> secondImport = learning.importCaptions(
                    videoId, owner, 1L, "PUBLISHER_ASR", "en", "vtt", vtt.toString());
            assertEquals(1_000, secondImport.get("imported"));
            assertEquals(1_000, secondImport.get("replaced"));

            // 3. Publish and paginate all 1,000 cues with keyset cursor (5 pages x 200)
            db.update("UPDATE pf_public_video SET status='PUBLISHED' WHERE id=?", videoId);
            Long afterStartMs = null;
            Long afterId = null;
            List<Long> seenIds = new ArrayList<>();
            long prevStart = -1L;
            int pages = 0;
            while (true) {
                Map<String, Object> page = learning.captionsPage(videoId, null, null, null, afterStartMs, afterId, 200);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
                for (Map<String, Object> item : items) {
                    long segId = ((Number) item.get("segment_id")).longValue();
                    long start = ((Number) item.get("start_ms")).longValue();
                    assertTrue(start >= prevStart, "keyset page must remain monotonic by start_ms");
                    prevStart = start;
                    seenIds.add(segId);
                }
                pages++;
                if (!Boolean.TRUE.equals(page.get("has_more"))) {
                    break;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> next = (Map<String, Object>) page.get("next_cursor");
                afterStartMs = ((Number) next.get("afterStartMs")).longValue();
                afterId = ((Number) next.get("afterId")).longValue();
            }
            Set<Long> uniqueIds = new HashSet<>(seenIds);
            assertEquals(5, pages);
            assertEquals(1_000, seenIds.size());
            assertEquals(1_000, uniqueIds.size(), "zero duplicate cues across keyset pages");

            // 4. Verify streaming VTT and SRT export cover first and last cues cleanly
            String exportedVtt = learning.captionsVtt(videoId);
            String exportedSrt = learning.captionsSrt(videoId);
            assertTrue(exportedVtt.startsWith("WEBVTT\n\n"));
            assertTrue(exportedVtt.contains("S21 caption cue 0"));
            assertTrue(exportedVtt.contains("S21 caption cue 999"));
            assertTrue(exportedSrt.contains("00:58:16,500 --> 00:58:19,500"));
            assertTrue(exportedSrt.contains("S21 caption cue 999"));

            // 5. Verify incremental danmu counter + explicit reconciliation
            db.update("UPDATE pf_video_stats SET danmu_count=77 WHERE video_id=?", videoId);
            learning.sendDanmu(videoId, owner, 1L, 12_000L, "长片首条真栈弹幕", UUID.randomUUID().toString());
            assertEquals(78L, db.queryForObject(
                    "SELECT danmu_count FROM pf_video_stats WHERE video_id=?", Long.class, videoId));
            learning.reconcileDanmuCount(videoId);
            assertEquals(1L, db.queryForObject(
                    "SELECT danmu_count FROM pf_video_stats WHERE video_id=?", Long.class, videoId));
            assertFalse(exportedVtt.contains("长片首条真栈弹幕"), "danmu must never leak into captions");
        } finally {
            if (videos != null) {
                videos.stopHeartbeats();
            }
            db.update("DELETE FROM pf_video_danmu_rate WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_danmu WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_daily_stats WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_stats WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_segment WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
            db.update("DELETE FROM pf_user WHERE username=?", username);
            try (var walk = Files.walk(probeDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static String formatVttTime(long millis) {
        long hours = millis / 3_600_000L;
        long minutes = (millis / 60_000L) % 60;
        long seconds = (millis / 1_000L) % 60;
        long fraction = millis % 1_000L;
        return String.format("%02d:%02d:%02d.%03d", hours, minutes, seconds, fraction);
    }
}
