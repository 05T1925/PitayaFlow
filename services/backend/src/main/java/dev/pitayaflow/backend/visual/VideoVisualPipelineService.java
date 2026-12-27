package dev.pitayaflow.backend.visual;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.MediaService;
import dev.pitayaflow.backend.ObjectStore;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Multimodal video visual keyframe & OCR pipeline:
 * extracts candidate scene-cut keyframes via {@link VideoFrameExtractor},
 * deduplicates consecutive slide/code frames via 64-bit perceptual dHash,
 * runs pluggable OCR extraction (or records deterministic visual chapter anchors when OCR is off),
 * and writes searchable/citable VISUAL units into {@code pf_video_segment}.
 */
@Service
public final class VideoVisualPipelineService {
    public static final String STAGE_VISUAL_OCR = "VISUAL_OCR";
    private static final int MAX_TEXT_CHARS = 600;
    private static final int DEFAULT_DEDUP_HAMMING = 6;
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
    @Nullable
    private final ObjectStore objectStore;
    @Nullable
    private final VideoFrameExtractor frameExtractor;
    @Nullable
    private final PitayaMetrics metrics;

    @Autowired
    public VideoVisualPipelineService(
            JdbcTemplate db,
            VisualOcrProvider ocrProvider,
            @Nullable PipelineCheckpointStore checkpoints,
            @Nullable ObjectStore objectStore,
            @Nullable VideoFrameExtractor frameExtractor,
            @Nullable PitayaMetrics metrics) {
        this.db = db;
        this.ocrProvider = ocrProvider;
        this.checkpoints = checkpoints;
        this.objectStore = objectStore;
        this.frameExtractor = frameExtractor;
        this.metrics = metrics;
    }

    /** Backwards-compatible constructor used by unit/integration tests without live FFmpeg/ObjectStore. */
    public VideoVisualPipelineService(
            JdbcTemplate db,
            VisualOcrProvider ocrProvider,
            @Nullable PipelineCheckpointStore checkpoints) {
        this(db, ocrProvider, checkpoints, null, null, null);
    }

    /**
     * End-to-end owner-triggered keyframe extraction & 64-bit dHash deduplication for a public video.
     * Streams the video object from MinIO to a bounded temp directory, extracts scene-cut frames,
     * deduplicates near-identical slides, runs OCR when configured (or persists visual anchor
     * markers for chapter timeline navigation), and cleans up all temp files.
     */
    public Map<String, Object> extractAndIndexVideo(
            long ownerId,
            String videoId,
            @Nullable Long requestedVersion,
            int maxFrames) throws Exception {
        if (objectStore == null || frameExtractor == null) {
            throw new IllegalStateException("visual extractor dependencies unavailable");
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, owner_id, object_key, duration_ms, source_version, status "
                        + "FROM pf_public_video WHERE id = ? AND owner_id = ? AND status <> 'WITHDRAWN'",
                videoId, ownerId);
        if (rows.size() != 1) {
            throw ApiError.missing();
        }
        Map<String, Object> row = rows.getFirst();
        long currentVersion = ((Number) row.get("source_version")).longValue();
        if (requestedVersion != null && requestedVersion != currentVersion) {
            throw ApiError.conflict("video source version changed");
        }
        String objectKey = String.valueOf(row.get("object_key"));
        long durationMs = Math.max(1_000L, ((Number) row.get("duration_ms")).longValue());

        Path workDir = Files.createTempDirectory("pf-visual-");
        try {
            Path videoFile = workDir.resolve("source.mp4");
            Path framesDir = workDir.resolve("frames");
            objectStore.copyTo(objectKey, videoFile, MediaService.MAX_CHUNKED_UPLOAD_BYTES);
            List<CandidateFrame> rawFrames = frameExtractor.extractKeyframes(videoFile, framesDir, durationMs, maxFrames);
            String jobId = "vis-" + UUID.randomUUID().toString().substring(0, 28);
            PipelineSummary summary = indexFramesInternal(
                    jobId, videoId, currentVersion, durationMs, rawFrames, DEFAULT_DEDUP_HAMMING, true);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("video_id", videoId);
            out.put("source_version", currentVersion);
            out.put("ocr_configured", ocrProvider.isConfigured());
            out.put("frames_scanned", summary.totalFramesScanned());
            out.put("frames_kept_after_dhash", summary.deduplicatedFramesKept());
            out.put("dedup_ratio", summary.totalFramesScanned() > 0
                    ? Math.round((1.0 - (summary.deduplicatedFramesKept() * 1.0 / summary.totalFramesScanned())) * 1000.0) / 1000.0
                    : 0.0);
            out.put("visual_units_persisted", summary.visualUnitsPersisted());
            return out;
        } finally {
            cleanupDir(workDir);
        }
    }

    /** Public read-only list of extracted VISUAL keyframe units for a published video. */
    public Map<String, Object> listKeyframes(String videoId, @Nullable Long requestedVersion) {
        List<Map<String, Object>> vrows = db.queryForList(
                "SELECT source_version FROM pf_public_video WHERE id = ? AND status = 'PUBLISHED'",
                videoId);
        if (vrows.size() != 1) {
            throw ApiError.missing();
        }
        long currentVersion = ((Number) vrows.getFirst().get("source_version")).longValue();
        if (requestedVersion != null && requestedVersion != currentVersion) {
            throw ApiError.missing();
        }
        List<Map<String, Object>> items = db.queryForList(
                "SELECT id AS segment_id, start_ms, end_ms, origin, unit_key, text_content AS summary "
                        + "FROM pf_video_segment "
                        + "WHERE video_id = ? AND source_version = ? AND source_type = 'VISUAL' "
                        + "ORDER BY start_ms ASC, id ASC LIMIT 120",
                videoId, currentVersion);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("video_id", videoId);
        out.put("source_version", currentVersion);
        out.put("count", items.size());
        out.put("items", items);
        return out;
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
        return indexFramesInternal(jobId, videoId, sourceVersion, videoDurationMs, rawFrames, dedupHammingThreshold, false);
    }

    private PipelineSummary indexFramesInternal(
            String jobId,
            String videoId,
            long sourceVersion,
            long videoDurationMs,
            List<CandidateFrame> rawFrames,
            int dedupHammingThreshold,
            boolean persistKeyframeAnchorsWithoutOcr) throws Exception {
        if (rawFrames == null || rawFrames.isEmpty()) {
            return new PipelineSummary(0, 0, 0, 0);
        }
        if (!ocrProvider.isConfigured() && !persistKeyframeAnchorsWithoutOcr) {
            return new PipelineSummary(rawFrames.size(), 0, 0, 0);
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
            String extracted;
            if (ocrProvider.isConfigured()) {
                PipelineCheckpointStore.ChunkCheckpoint existing = completed.get(kept.frame().index());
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
            } else {
                long sec = startMs / 1000L;
                extracted = String.format(Locale.ROOT,
                        "[画面切换关键帧 #%d @ %02d:%02d] 感知指纹 dHash=%016x（未配置外部 OCR 端点，已保留时间轴视觉锚点）",
                        i + 1, sec / 60, sec % 60, kept.dhash());
            }
            if (!extracted.isBlank()) {
                units.add(new VisualUnit(
                        kept.frame().index(), startMs, endMs, kept.dhash(), extracted, sha256(extracted)));
            }
        }

        // 3. Replace previous OCR/KEYFRAME units for (videoId, sourceVersion) cleanly and clear checkpoints.
        String originLabel = ocrProvider.isConfigured() ? "OCR" : "KEYFRAME";
        db.update(
                "DELETE FROM pf_video_segment WHERE video_id = ? AND source_version = ? AND source_type = 'VISUAL' AND origin IN ('OCR', 'KEYFRAME')",
                videoId, sourceVersion);
        if (!units.isEmpty()) {
            db.batchUpdate(
                    "INSERT INTO pf_video_segment("
                            + "video_id, source_version, start_ms, end_ms, source_type, text_content, "
                            + "origin, time_precision, unit_key, job_id, text_sha256) "
                            + "VALUES(?, ?, ?, ?, 'VISUAL', ?, ?, 'KEYFRAME', ?, ?, ?)",
                    units,
                    100,
                    (ps, unit) -> {
                        ps.setString(1, videoId);
                        ps.setLong(2, sourceVersion);
                        ps.setLong(3, unit.startMs());
                        ps.setLong(4, unit.endMs());
                        ps.setString(5, unit.text());
                        ps.setString(6, originLabel);
                        ps.setString(7, "ocr-" + unit.frameIndex() + "-" + unit.startMs());
                        ps.setString(8, jobId);
                        ps.setString(9, unit.textSha256());
                    });
        }
        if (checkpoints != null) {
            checkpoints.clear(jobId, STAGE_VISUAL_OCR);
        }
        if (metrics != null) {
            metrics.recordVisualFrames(ordered.size(), unique.size(), units.size());
        }
        log.info("video_visual_pipeline_done video_id={} scanned={} kept={} reused={} persisted={}",
                videoId, ordered.size(), unique.size(), reused, units.size());
        return new PipelineSummary(ordered.size(), unique.size(), reused, units.size());
    }

    private static void cleanupDir(Path dir) {
        try (var paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (Exception ignored) {
            // Best-effort temp cleanup.
        }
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
