package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Focused source-contract checks for the S18 security, media, caption, and performance changes. */
class S18SecurityMediaAndPerfTest {
    private static final Path ROOT = Path.of("src/main");

    private static String read(String relative) throws Exception {
        return Files.readString(ROOT.resolve(relative), StandardCharsets.UTF_8);
    }

    @Test
    void migrationUsesStrictSchemaChangesAndUploadBinding() throws Exception {
        String sql = Files.readString(Path.of("src/main/resources/db/migration/V52__s18_media_stream_metadata_and_ledger_unit.sql"),
                StandardCharsets.UTF_8);
        assertFalse(sql.contains("IF NOT EXISTS"));
        assertTrue(sql.contains("video_width INT NULL"));
        assertTrue(sql.contains("budget_unit_kind VARCHAR(24) NOT NULL DEFAULT 'TOKEN'"));
        assertTrue(sql.contains("PRIMARY KEY (upload_id, part_index)"));
        assertTrue(sql.contains("idx_pf_comment_video_root_hot"));
    }

    @Test
    void identityAndMemoryPathsContainFailClosedGuards() throws Exception {
        String identity = read("java/dev/pitayaflow/backend/IdentityService.java");
        String memory = read("java/dev/pitayaflow/backend/memory/PersonalMemoryService.java");
        assertTrue(identity.contains("EPOCH_WRITE_SCRIPT"));
        assertTrue(identity.contains("DISABLED:(%d+)"));
        assertTrue(memory.contains("u.memory_enabled=1"));
        assertTrue(memory.contains("expires_at > CURRENT_TIMESTAMP(3)"));
        assertTrue(memory.contains("personal_memory_recall_failed"));
        assertFalse(memory.contains("catch (Exception ignored) {\n            return true"));
    }

    @Test
    void mediaAndCaptionContractsAreVersionBound() throws Exception {
        String probe = read("java/dev/pitayaflow/backend/Probe.java");
        String learning = read("java/dev/pitayaflow/backend/VideoLearningService.java");
        String visual = read("java/dev/pitayaflow/backend/visual/VideoVisualPipelineService.java");
        assertTrue(probe.contains("r_frame_rate"));
        assertTrue(probe.contains("avDurationDiffMs"));
        assertTrue(learning.contains("source_type='NARRATION'"));
        assertTrue(learning.contains(
                "origin IN ('ASR','MANUAL','SYNTHETIC','SYNTHETIC_SCRIPT',"
                        + "'PUBLISHER_ASR','COMMUNITY_SUB','AUTHOR_FILE','LOCAL_ASR')"));
        assertTrue(learning.contains("WEBVTT"));
        assertTrue(visual.contains("origin IN ('OCR', 'KEYFRAME', 'OCR_FAILED', 'OCR_EMPTY')"));
        assertFalse(visual.contains("OCR 未返回文字"));
    }

    @Test
    void concurrencyAndHotPathContractsAvoidKnownScansAndFixedChunkKeys() throws Exception {
        String video = read("java/dev/pitayaflow/backend/PublicVideoService.java");
        String upload = read("java/dev/pitayaflow/backend/upload/ChunkUploadService.java");
        String danmu = read("java/dev/pitayaflow/backend/DanmuMicroBatchService.java");
        String comments = read("java/dev/pitayaflow/backend/community/CommunityService.java");
        assertTrue(video.contains("play_total=play_total+1"));
        int recordPlayStart = video.indexOf("void recordPlay(");
        int reconcileStart = video.indexOf("long reconcilePlayTotal(", recordPlayStart);
        assertTrue(recordPlayStart > 0 && reconcileStart > recordPlayStart);
        assertFalse(video.substring(recordPlayStart, reconcileStart).contains("SUM(play_total)"));
        assertTrue(upload.contains(" + sha256 + "));
        assertTrue(upload.contains("pf_upload_chunk_binding"));
        assertTrue(danmu.contains("db.batchUpdate"));
        assertTrue(danmu.contains("FOR SHARE"));
        assertTrue(comments.contains("c.is_pinned DESC, c.like_count DESC, c.created_at DESC"));
    }

    @Test
    void captionsNotesSearchOutboxAndRecoveryContractsAreVersionAndStateBound() throws Exception {
        String learning = read("java/dev/pitayaflow/backend/VideoLearningService.java");
        String notes = read("java/dev/pitayaflow/backend/notes/CourseNotesService.java");
        String search = read("java/dev/pitayaflow/backend/search/GlobalSearchService.java");
        String outbox = read("java/dev/pitayaflow/backend/OutboxPublisher.java")
                + read("java/dev/pitayaflow/backend/OutboxAdminService.java");
        String recovery = read("java/dev/pitayaflow/backend/WorkerRecoveryScheduler.java");
        assertTrue(learning.contains("captionsVtt"));
        assertTrue(learning.contains("captionsSrt"));
        assertTrue(learning.contains("source_type='NARRATION'"));
        assertTrue(notes.contains("NO_EVIDENCE"));
        assertTrue(notes.contains("evidence_revision"));
        assertTrue(search.contains("revalidatePublishedSearch"));
        assertTrue(search.contains("publicSearchGeneration"));
        assertTrue(outbox.contains("OUTBOX_DEAD_LETTERED"));
        assertTrue(outbox.contains("job_requeued"));
        assertTrue(recovery.contains("getQueue().size()"));
    }
}
