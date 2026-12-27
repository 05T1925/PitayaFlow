package dev.pitayaflow.backend.visual;

import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Multimodal video visual keyframe & OCR pipeline:
 * deduplicates consecutive slide/code frames via 64-bit perceptual dHash,
 * runs pluggable OCR extraction with durable per-frame checkpointing,
 * and writes searchable/citable VISUAL units into {@code pf_video_segment}.
 */
@Service
public final class VideoVisualPipelineService {
    public static final String STAGE_VISUAL_OCR = "VISUAL_OCR";
    private static final int MAX_TEXT_CHARS = 600;
    private static final Logger log = LoggerFactory.getLogger(VideoVisualPipelineService.class);

    public record CandidateFrame(int index, long timestampMs, Path imagePath) {}

    public record VisualUnit(
            int frameIndex,
            long startMs,
            long endMs,
            long dhash64,
            String text,
            String textSha256) {}

    public record PipelineSummary(
            int totalFramesScanned,
            int deduplicatedFramesKept,
            int checkpointsReused,
            int visualUnitsPersisted) {}

    private final JdbcTemplate db;
    private final VisualOcrProvider ocrProvider;
    @Nullable
    private final PipelineCheckpointStore checkpoints;

    @Autowired
    public VideoVisualPipelineService(
            JdbcTemplate db,
            VisualOcrProvider ocrProvider,
            @Nullable PipelineCheckpointStore checkpoints) {
        this.db = db;
        this.ocrProvider = ocrProvider;
        this.checkpoints = checkpoints;
    }

    /**
     * Deduplicates ordered keyframes by 64-bit perceptual dHash, runs OCR on surviving unique frames
     * (reusing completed checkpoints when resuming a crashed job), and persists VISUAL units into
     * {@code pf_video_segment}.
     */
    public PipelineSummary indexFrames(
            String jobId,
            String videoId,
            long sourceVersion,
            long videoDurationMs,
            List<CandidateFrame> rawFrames,
            int dedupHammingThreshold) throws Exception {
        if (rawFrames == null || rawFrames.isEmpty() || !ocrProvider.isConfigured()) {
            return new PipelineSummary(rawFrames == null ? 0 : rawFrames.size(), 0, 0, 0);
        }
        List<CandidateFrame> ordered = new ArrayList<>(rawFrames);
        ordered.sort(Comparator.comparingLong(CandidateFrame::timestampMs).thenComparingInt(CandidateFrame::index));

        // 1. Perceptual dHash deduplication to skip static slide duplicates before paying OCR cost.
        record KeptFrame(CandidateFrame frame, long dhash) {}
        List<KeptFrame> unique = new ArrayList<>();
        Long previousHash = null;
        for (CandidateFrame frame : ordered) {
            if (frame.imagePath() == null || !Files.isRegularFile(frame.imagePath())) {
                continue;
            }
            BufferedImage img = ImageIO.read(frame.imagePath().toFile());
            if (img == null) {
                continue;
            }
            long hash = PerceptualHash.dhash64(img);
            if (previousHash != null && PerceptualHash.isNearDuplicate(previousHash, hash, dedupHammingThreshold)) {
                continue;
            }
            unique.add(new KeptFrame(frame, hash));
            previousHash = hash;
        }

        // 2. Load any completed OCR checkpoints for crash-resumable extraction.
        Map<Integer, PipelineCheckpointStore.ChunkCheckpoint> completed =
                checkpoints == null ? Map.of() : checkpoints.loadCompleted(jobId, STAGE_VISUAL_OCR);
        int reused = 0;
        List<VisualUnit> units = new ArrayList<>();
        for (int i = 0; i < unique.size(); i++) {
            KeptFrame kept = unique.get(i);
            long startMs = Math.max(0L, kept.frame().timestampMs());
            long endMs = (i + 1 < unique.size())
                    ? Math.max(startMs + 1000L, unique.get(i + 1).frame().timestampMs())
                    : Math.max(startMs + 1000L, videoDurationMs);
            PipelineCheckpointStore.ChunkCheckpoint existing = completed.get(kept.frame().index());
            String extracted;
            if (existing != null && existing.unitsJson() != null) {
                extracted = existing.unitsJson();
                reused++;
            } else {
                Optional<String> ocrText = ocrProvider.extractText(kept.frame().imagePath(), startMs);
                extracted = ocrText.map(VideoVisualPipelineService::normalizeOcrText).orElse("");
                if (checkpoints != null) {
                    checkpoints.saveCompleted(jobId, STAGE_VISUAL_OCR, kept.frame().index(), startMs, endMs, extracted);
                }
            }
            if (!extracted.isBlank()) {
                units.add(new VisualUnit(
                        kept.frame().index(), startMs, endMs, kept.dhash(), extracted, sha256(extracted)));
            }
        }

        // 3. Replace previous OCR units for (videoId, sourceVersion) cleanly and clear checkpoints.
        db.update(
                "DELETE FROM pf_video_segment WHERE video_id = ? AND source_version = ? AND source_type = 'VISUAL' AND origin = 'OCR'",
                videoId, sourceVersion);
        for (VisualUnit unit : units) {
            String unitKey = "ocr-" + unit.frameIndex() + "-" + unit.startMs();
            db.update(
                    "INSERT INTO pf_video_segment("
                            + "video_id, source_version, start_ms, end_ms, source_type, text_content, "
                            + "origin, time_precision, unit_key, job_id, text_sha256) "
                            + "VALUES(?, ?, ?, ?, 'VISUAL', ?, 'OCR', 'KEYFRAME', ?, ?, ?)",
                    videoId, sourceVersion, unit.startMs(), unit.endMs(), unit.text(), unitKey, jobId, unit.textSha256());
        }
        if (checkpoints != null) {
            checkpoints.clear(jobId, STAGE_VISUAL_OCR);
        }
        log.info("video_visual_pipeline_done video_id={} scanned={} kept={} reused={} persisted={}",
                videoId, ordered.size(), unique.size(), reused, units.size());
        return new PipelineSummary(ordered.size(), unique.size(), reused, units.size());
    }

    private static String normalizeOcrText(String raw) {
        if (raw == null) {
            return "";
        }
        String collapsed = raw.replaceAll("[\\p{Cntrl}&&[^\n\t]]", " ").replaceAll("\\s+", " ").strip();
        return collapsed.length() <= MAX_TEXT_CHARS ? collapsed : collapsed.substring(0, MAX_TEXT_CHARS);
    }

    private static String sha256(String value) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
