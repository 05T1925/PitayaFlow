package dev.pitayaflow.backend.visual;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.MediaProcessGuard;
import dev.pitayaflow.backend.MediaService;
import dev.pitayaflow.backend.ObjectStore;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Multimodal video visual keyframe & OCR pipeline:
 * extracts candidate scene-cut keyframes via {@link VideoFrameExtractor} with real PTS timestamps,
 * deduplicates consecutive slide/code frames via 64-bit perceptual dHash,
 * persists deduplicated JPEG thumbnails to {@link ObjectStore} with {@link ArtifactCleanupService}
 * pending-write registration and atomic DB replacement, runs pluggable OCR when configured,
 * and exposes controlled thumbnail retrieval with strong ETag caching.
 */
@Service
public final class VideoVisualPipelineService {
    public static final String STAGE_VISUAL_OCR = "VISUAL_OCR";
    private static final int MAX_TEXT_CHARS = 600;
    private static final int DEFAULT_DEDUP_HAMMING = 6;
    private static final int MAX_THUMBNAIL_BYTES = 2 * 1024 * 1024;
    private static final Logger log = LoggerFactory.getLogger(VideoVisualPipelineService.class);

    public record CandidateFrame(int index, long timestampMs, Path imagePath, boolean dedupReusedVisual) {
        public CandidateFrame(int index, long timestampMs, Path imagePath) {
            this(index, timestampMs, imagePath, false);
        }
    }

    public record VisualUnit(
            int frameIndex,
            long startMs,
            long endMs,
            long dhash64,
            String text,
            String textSha256,
            @Nullable String unitKey,
            @Nullable String thumbnailObjectKey,
            String origin) {
        public VisualUnit(int frameIndex, long startMs, long endMs, long dhash64, String text, String textSha256,
                @Nullable String unitKey, @Nullable String thumbnailObjectKey) {
            this(frameIndex, startMs, endMs, dhash64, text, textSha256, unitKey, thumbnailObjectKey, "OCR");
        }
        public VisualUnit(int frameIndex, long startMs, long endMs, long dhash64, String text, String textSha256) {
            this(frameIndex, startMs, endMs, dhash64, text, textSha256,
                    "ocr-" + frameIndex + "-" + startMs, null, "OCR");
        }
    }

    public record PipelineSummary(
            int totalFramesScanned,
            int deduplicatedFramesKept,
            int checkpointsReused,
            int visualUnitsPersisted,
            long actualMaxStaticGapMs,
            List<Map<String, Object>> unsampledGaps,
            int realFrames,
            int syntheticFillFrames,
            long actualMaxRealGapMs,
            long tailGapMs) {
        public PipelineSummary(int totalFramesScanned, int deduplicatedFramesKept, int checkpointsReused,
                int visualUnitsPersisted) {
            this(totalFramesScanned, deduplicatedFramesKept, checkpointsReused, visualUnitsPersisted,
                    0L, List.of(), totalFramesScanned, 0, 0L, 0L);
        }
        public PipelineSummary(int totalFramesScanned, int deduplicatedFramesKept, int checkpointsReused,
                int visualUnitsPersisted, long actualMaxStaticGapMs, List<Map<String, Object>> unsampledGaps) {
            this(totalFramesScanned, deduplicatedFramesKept, checkpointsReused, visualUnitsPersisted,
                    actualMaxStaticGapMs, unsampledGaps, totalFramesScanned, 0,
                    actualMaxStaticGapMs, 0L);
        }
    }

    public record KeyframeThumbnail(String etag, byte[] jpegBytes) {}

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
    private final long maxStaticGapMs;
    @Nullable
    private final TransactionTemplate transaction;
    @Nullable
    private final ArtifactCleanupService artifactCleanup;
    @Nullable
    private final MediaProcessGuard processGuard;

    @Autowired
    public VideoVisualPipelineService(
            JdbcTemplate db,
            VisualOcrProvider ocrProvider,
            @Nullable PipelineCheckpointStore checkpoints,
            @Nullable ObjectStore objectStore,
            @Nullable VideoFrameExtractor frameExtractor,
            @Nullable PitayaMetrics metrics,
            @Nullable TransactionTemplate transaction,
            @Nullable ArtifactCleanupService artifactCleanup,
            @Nullable MediaProcessGuard processGuard,
            @Value("${pf.visual.max-static-gap-ms:30000}") long maxStaticGapMs) {
        this.db = db;
        this.ocrProvider = ocrProvider;
        this.checkpoints = checkpoints;
        this.objectStore = objectStore;
        this.frameExtractor = frameExtractor;
        this.metrics = metrics;
        this.transaction = transaction;
        this.artifactCleanup = artifactCleanup;
        this.processGuard = processGuard;
        this.maxStaticGapMs = Math.max(1L, maxStaticGapMs);
    }

    /** Backwards-compatible 9-arg constructor (defaults maxStaticGapMs to 30s). */
    public VideoVisualPipelineService(
            JdbcTemplate db,
            VisualOcrProvider ocrProvider,
            @Nullable PipelineCheckpointStore checkpoints,
            @Nullable ObjectStore objectStore,
            @Nullable VideoFrameExtractor frameExtractor,
            @Nullable PitayaMetrics metrics,
            @Nullable TransactionTemplate transaction,
            @Nullable ArtifactCleanupService artifactCleanup,
            @Nullable MediaProcessGuard processGuard) {
        this(db, ocrProvider, checkpoints, objectStore, frameExtractor, metrics, transaction, artifactCleanup,
                processGuard, 30_000L);
    }

    /** Backwards-compatible 6-arg constructor. */
    public VideoVisualPipelineService(
            JdbcTemplate db,
            VisualOcrProvider ocrProvider,
            @Nullable PipelineCheckpointStore checkpoints,
            @Nullable ObjectStore objectStore,
            @Nullable VideoFrameExtractor frameExtractor,
            @Nullable PitayaMetrics metrics) {
        this(db, ocrProvider, checkpoints, objectStore, frameExtractor, metrics, null, null, null, 30_000L);
    }

    /** Backwards-compatible 3-arg constructor used by unit/integration tests without live FFmpeg/ObjectStore. */
    public VideoVisualPipelineService(
            JdbcTemplate db,
            VisualOcrProvider ocrProvider,
            @Nullable PipelineCheckpointStore checkpoints) {
        this(db, ocrProvider, checkpoints, null, null, null, null, null, null, 30_000L);
    }

    public VideoVisualPipelineService(
            JdbcTemplate db, VisualOcrProvider ocrProvider, @Nullable PipelineCheckpointStore checkpoints,
            long maxStaticGapMs) {
        this(db, ocrProvider, checkpoints, null, null, null, null, null, null, maxStaticGapMs);
    }

    public Map<String, Object> extractAndIndexVideo(
            long ownerId,
            String videoId,
            @Nullable Long requestedVersion,
            int maxFrames) throws Exception {
        if (objectStore == null || frameExtractor == null) {
            throw new IllegalStateException("visual extractor dependencies unavailable");
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, owner_id, object_key, duration_ms, source_version, status, media_kind "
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
        if (!"MP4".equals(row.get("media_kind"))) throw ApiError.bad("unsupported media");
        String objectKey = String.valueOf(row.get("object_key"));
        long durationMs = Math.max(1L, ((Number) row.get("duration_ms")).longValue());

        MediaProcessGuard.CheckedSupplier<Map<String, Object>> task = () -> {
            Path workDir = Files.createTempDirectory("pf-visual-");
            try {
                Path videoFile = workDir.resolve("source.mp4");
                Path framesDir = workDir.resolve("frames");
                objectStore.copyTo(objectKey, videoFile, MediaService.MAX_CHUNKED_UPLOAD_BYTES);
                VideoFrameExtractor.ExtractionResult extraction = frameExtractor.extractKeyframesDetailed(
                        videoFile, framesDir, durationMs, maxFrames, ocrProvider.isConfigured(), maxStaticGapMs);
                List<CandidateFrame> rawFrames = extraction.frames();
                String jobId = UUID.nameUUIDFromBytes(
                        ("vis:" + videoId + ":v" + currentVersion).getBytes(StandardCharsets.UTF_8)).toString();
                // An expired task with no valid JPEG leaves existing evidence untouched.
                PipelineSummary summary = rawFrames.isEmpty() && "PARTIAL".equals(extraction.samplingStatus())
                        ? summarize(0, 0, 0, 0, List.of(), List.of(), durationMs)
                        : indexFramesInternal(
                        ownerId, jobId, videoId, currentVersion, durationMs, rawFrames,
                        DEFAULT_DEDUP_HAMMING, true, true);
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
                out.put("actual_max_static_gap_ms", summary.actualMaxStaticGapMs());
                out.put("real_frames", summary.realFrames());
                out.put("synthetic_fill_frames", summary.syntheticFillFrames());
                out.put("actual_max_real_gap_ms", summary.actualMaxRealGapMs());
                out.put("tail_gap_ms", summary.tailGapMs());
                out.put("candidate_budget", extraction.candidateBudget());
                out.put("sampling_status", extraction.samplingStatus());
                if (extraction.partialReason() != null) out.put("partial_reason", extraction.partialReason());
                out.put("unsampled_gaps", summary.unsampledGaps());
                return out;
            } finally {
                cleanupDir(workDir);
            }
        };
        if (processGuard != null) {
            return processGuard.withVisualIndexSingleFlight(videoId, currentVersion, task);
        }
        return task.get();
    }

    /** Public read-only list of extracted VISUAL keyframe units for a published video, including thumbnail URLs. */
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
        List<Map<String, Object>> rawItems = db.queryForList(
                "SELECT id AS segment_id, start_ms, end_ms, origin, unit_key, text_content AS summary, thumbnail_object_key "
                        + "FROM pf_video_segment "
                        + "WHERE video_id = ? AND source_version = ? AND source_type = 'VISUAL' "
                        + "ORDER BY start_ms ASC, id ASC LIMIT 120",
                videoId, currentVersion);
        List<Map<String, Object>> items = new ArrayList<>(rawItems.size());
        for (Map<String, Object> row : rawItems) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("segment_id", row.get("segment_id"));
            item.put("start_ms", row.get("start_ms"));
            item.put("end_ms", row.get("end_ms"));
            item.put("origin", row.get("origin"));
            String unitKey = row.get("unit_key") == null ? "" : String.valueOf(row.get("unit_key"));
            item.put("unit_key", unitKey);
            item.put("summary", row.get("summary"));
            Object thumbKey = row.get("thumbnail_object_key");
            if (thumbKey != null && !String.valueOf(thumbKey).isBlank() && !unitKey.isBlank()) {
                item.put("thumbnail_url", "/api/v1/videos/" + videoId + "/keyframes/" + unitKey
                        + "/image?sourceVersion=" + currentVersion);
            } else {
                item.put("thumbnail_url", null);
            }
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("video_id", videoId);
        out.put("source_version", currentVersion);
        out.put("count", items.size());
        out.put("items", items);
        return out;
    }

    /**
     * Loads a version-bound persisted keyframe JPEG thumbnail for a PUBLISHED video.
     * Fails closed with 404 for withdrawn, draft, stale-version, or nonexistent units.
     */
    public KeyframeThumbnail loadPublishedKeyframeThumbnail(
            String videoId,
            String unitId,
            @Nullable Long requestedVersion) {
        if (objectStore == null || unitId == null || unitId.isBlank() || unitId.length() > 96) {
            throw ApiError.missing();
        }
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
        List<Map<String, Object>> rows;
        if (unitId.chars().allMatch(Character::isDigit)) {
            long segId;
            try {
                segId = Long.parseLong(unitId);
            } catch (NumberFormatException ex) {
                throw ApiError.missing();
            }
            rows = db.queryForList(
                    "SELECT thumbnail_object_key, text_sha256 FROM pf_video_segment "
                            + "WHERE video_id = ? AND source_version = ? AND source_type = 'VISUAL' AND id = ? LIMIT 1",
                    videoId, currentVersion, segId);
        } else {
            rows = db.queryForList(
                    "SELECT thumbnail_object_key, text_sha256 FROM pf_video_segment "
                            + "WHERE video_id = ? AND source_version = ? AND source_type = 'VISUAL' AND unit_key = ? LIMIT 1",
                    videoId, currentVersion, unitId.trim());
        }
        if (rows.size() != 1) {
            throw ApiError.missing();
        }
        Object rawKey = rows.getFirst().get("thumbnail_object_key");
        if (rawKey == null || String.valueOf(rawKey).isBlank()) {
            throw ApiError.missing();
        }
        String key = String.valueOf(rawKey);
        String etag = thumbnailEtag(videoId, currentVersion, key);
        try {
            byte[] bytes = objectStore.getBytes(key, MAX_THUMBNAIL_BYTES);
            return new KeyframeThumbnail(etag, bytes);
        } catch (Exception ex) {
            throw ApiError.missing();
        }
    }

    /**
     * Resolves the strong ETag for a published keyframe without downloading object bytes, enabling
     * zero-storage-I/O {@code 304 Not Modified} responses on conditional requests.
     */
    public Optional<String> resolvePublishedKeyframeEtag(
            String videoId,
            String unitId,
            @Nullable Long requestedVersion) {
        if (unitId == null || unitId.isBlank() || unitId.length() > 96) {
            return Optional.empty();
        }
        List<Map<String, Object>> vrows = db.queryForList(
                "SELECT source_version FROM pf_public_video WHERE id = ? AND status = 'PUBLISHED'",
                videoId);
        if (vrows.size() != 1) {
            return Optional.empty();
        }
        long currentVersion = ((Number) vrows.getFirst().get("source_version")).longValue();
        if (requestedVersion != null && requestedVersion != currentVersion) {
            return Optional.empty();
        }
        List<Map<String, Object>> rows;
        if (unitId.chars().allMatch(Character::isDigit)) {
            long parsedId;
            try {
                parsedId = Long.parseLong(unitId);
            } catch (NumberFormatException ignored) {
                return Optional.empty();
            }
            rows = db.queryForList(
                    "SELECT thumbnail_object_key, text_sha256 FROM pf_video_segment "
                            + "WHERE video_id = ? AND source_version = ? AND source_type = 'VISUAL' AND id = ? LIMIT 1",
                    videoId, currentVersion, parsedId);
        } else {
            rows = db.queryForList(
                    "SELECT thumbnail_object_key, text_sha256 FROM pf_video_segment "
                            + "WHERE video_id = ? AND source_version = ? AND source_type = 'VISUAL' AND unit_key = ? LIMIT 1",
                    videoId, currentVersion, unitId.trim());
        }
        if (rows.size() != 1 || rows.getFirst().get("thumbnail_object_key") == null
                || String.valueOf(rows.getFirst().get("thumbnail_object_key")).isBlank()) {
            return Optional.empty();
        }
        return Optional.of(thumbnailEtag(videoId, currentVersion, String.valueOf(rows.getFirst().get("thumbnail_object_key"))));
    }

    private static String thumbnailEtag(String videoId, long version, String key) {
        // OCR text may be identical (or absent) on different images. Every persisted object now has an immutable key.
        return "\"pf-kf-" + videoId + "-v" + version + "-" + sha256(key).substring(0, 16) + "\"";
    }

    public PipelineSummary indexFrames(
            String jobId,
            String videoId,
            long sourceVersion,
            long videoDurationMs,
            List<CandidateFrame> rawFrames,
            int dedupHammingThreshold) throws Exception {
        return indexFramesInternal(0L, jobId, videoId, sourceVersion, videoDurationMs, rawFrames,
                dedupHammingThreshold, false, false);
    }

    private PipelineSummary indexFramesInternal(
            long ownerId,
            String jobId,
            String videoId,
            long sourceVersion,
            long videoDurationMs,
            List<CandidateFrame> rawFrames,
            int dedupHammingThreshold,
            boolean persistKeyframeAnchorsWithoutOcr,
            boolean persistThumbnails) throws Exception {
        if (rawFrames == null || rawFrames.isEmpty()) {
            if (persistThumbnails) throw ApiError.conflict("no frames extracted");
            return summarize(0, 0, 0, 0, List.of(), List.of(), videoDurationMs);
        }
        if (!ocrProvider.isConfigured() && !persistKeyframeAnchorsWithoutOcr) {
            return summarize(rawFrames.size(), 0, 0, 0, rawFrames, rawFrames, videoDurationMs);
        }
        List<CandidateFrame> ordered = new ArrayList<>(rawFrames);
        ordered.sort(Comparator.comparingLong(CandidateFrame::timestampMs).thenComparingInt(CandidateFrame::index));

        record KeptFrame(CandidateFrame frame, long dhash) {}
        List<KeptFrame> unique = new ArrayList<>();
        // Sliding window of recent 8 unique frame hashes suppresses A-B-A-B slide/speaker oscillation duplicates.
        java.util.ArrayDeque<Long> recentHashes = new java.util.ArrayDeque<>(8);
        for (CandidateFrame frame : ordered) {
            // A copied still at an interpolated timestamp is not a newly observed frame.
            if (frame.dedupReusedVisual()) continue;
            if (frame.imagePath() == null || !Files.isRegularFile(frame.imagePath())) {
                continue;
            }
            BufferedImage img = ImageIO.read(frame.imagePath().toFile());
            if (img == null) {
                continue;
            }
            long hash;
            try {
                hash = PerceptualHash.dhash64(img);
            } finally {
                img.flush();
            }
            boolean duplicate = false;
            for (Long seen : recentHashes) {
                if (PerceptualHash.isNearDuplicate(seen, hash, dedupHammingThreshold)) {
                    duplicate = true;
                    break;
                }
            }
            long previousTimestamp = unique.isEmpty() ? 0L : unique.getLast().frame().timestampMs();
            boolean gapAnchor = !unique.isEmpty() && frame.timestampMs() - previousTimestamp >= maxStaticGapMs;
            if (duplicate && !gapAnchor) {
                continue;
            }
            unique.add(new KeptFrame(frame, hash));
            if (recentHashes.size() >= 8) {
                recentHashes.removeFirst();
            }
            recentHashes.addLast(hash);
        }

        Map<Integer, PipelineCheckpointStore.ChunkCheckpoint> completed =
                checkpoints == null ? Map.of() : checkpoints.loadCompleted(jobId, STAGE_VISUAL_OCR);
        int reused = 0;
        record IndexedFrame(KeptFrame kept, long startMs, long endMs, String text, String origin) {}
        List<IndexedFrame> indexed = new ArrayList<>();
        List<VisualUnit> units = new ArrayList<>();
        List<String> pendingWriteIds = new ArrayList<>();
        Map<String, String> thumbnailsByDigest = new LinkedHashMap<>();
        String batchKey = UUID.randomUUID().toString();

        for (int i = 0; i < unique.size(); i++) {
            KeptFrame kept = unique.get(i);
            long startMs = Math.max(0L, kept.frame().timestampMs());
            long endMs = (i + 1 < unique.size())
                    ? Math.max(startMs + 1000L, unique.get(i + 1).frame().timestampMs())
                    : Math.max(startMs + 1000L, videoDurationMs);
            if (startMs >= videoDurationMs) continue;
            endMs = Math.min(endMs, videoDurationMs);
            String extracted;
            String origin;
            if (ocrProvider.isConfigured()) {
                PipelineCheckpointStore.ChunkCheckpoint existing = completed.get(kept.frame().index());
                if (existing != null && existing.startMs() == startMs && existing.unitsJson() != null && !existing.unitsJson().isBlank()) {
                    extracted = existing.unitsJson();
                    origin = "OCR";
                    reused++;
                } else {
                    Optional<String> ocrText;
                    boolean failed = false;
                    try {
                        ocrText = ocrProvider.extractText(kept.frame().imagePath(), startMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw interrupted;
                    } catch (Exception ocrFailure) {
                        log.warn("video_visual_ocr_failed video_id={} frame={} type={}",
                                videoId, kept.frame().index(), ocrFailure.getClass().getSimpleName());
                        ocrText = Optional.empty();
                        failed = true;
                    }
                    extracted = ocrText.map(VideoVisualPipelineService::normalizeOcrText).orElse("");
                    origin = failed ? "OCR_FAILED" : extracted.isBlank() ? "OCR_EMPTY" : "OCR";
                    if (checkpoints != null && !failed && !extracted.isBlank()) {
                        checkpoints.saveCompleted(jobId, STAGE_VISUAL_OCR, kept.frame().index(), startMs, endMs, extracted);
                    }
                }
            } else {
                extracted = "";
                origin = "KEYFRAME";
            }
            indexed.add(new IndexedFrame(kept, startMs, endMs, extracted, origin));
        }

        // Finish provider work before starting the storage leases for this batch.
        for (IndexedFrame item : indexed) {
            KeptFrame kept = item.kept();
            long startMs = item.startMs(), endMs = item.endMs();
            String extracted = item.text(), origin = item.origin();
            String unitKey = "ocr-" + kept.frame().index() + "-" + startMs;
            // Only exact JPEG matches within this immutable batch share the same pending write.
            // OCR and timestamps still belong to the actual frame, never a perceptual-hash guess.
            String digest = persistThumbnails && objectStore != null ? imageDigest(kept.frame().imagePath()) : null;
            String thumbKey = thumbnailsByDigest.get(digest);
            if (digest != null && thumbKey == null) {
                String candidateKey = "public-video/" + videoId + "/keyframes/v" + sourceVersion + "/" + batchKey + "/" + unitKey + ".jpg";
                String pendingId = null;
                if (artifactCleanup != null && ownerId > 0L) {
                    pendingId = artifactCleanup.registerPendingWrite(
                            ownerId, "VIDEO_KEYFRAME", videoId, "MINIO", candidateKey, 300);
                }
                try {
                    objectStore.put(candidateKey, kept.frame().imagePath());
                    thumbKey = candidateKey;
                    thumbnailsByDigest.put(digest, candidateKey);
                    if (pendingId != null) {
                        pendingWriteIds.add(pendingId);
                    }
                } catch (Exception ex) {
                    log.warn("keyframe_thumb_upload_failed video_id={} unit_key={} type={}",
                            videoId, unitKey, ex.getClass().getSimpleName());
                }
            }
            units.add(new VisualUnit(
                    kept.frame().index(), startMs, endMs, kept.dhash(),
                    extracted, sha256(extracted), unitKey, thumbKey, origin));
        }

        if (units.isEmpty() && persistThumbnails) {
            throw ApiError.conflict("no valid frames to index");
        }
        Set<String> newThumbKeys = new HashSet<>(thumbnailsByDigest.values());
        Runnable persistAction = () -> {
            // Source replacement and withdrawal share the same lock. Stale extraction may not retire new thumbnails.
            if (ownerId > 0L && db.queryForList("SELECT id FROM pf_public_video WHERE id=? AND owner_id=? "
                    + "AND source_version=? AND status IN ('DRAFT','PUBLISHED') FOR UPDATE",
                    videoId, ownerId, sourceVersion).size() != 1) {
                throw ApiError.conflict("video source version changed");
            }
            // The sweeper takes the same locks. If it has already claimed any object, keep
            // the previous evidence intact rather than publishing a dangling thumbnail.
            if (!pendingWriteIds.isEmpty()) {
                String placeholders = String.join(",", java.util.Collections.nCopies(pendingWriteIds.size(), "?"));
                List<String> live = db.queryForList(
                        "SELECT id FROM pf_artifact_write WHERE id IN (" + placeholders + ") "
                        + "AND subject_kind='VIDEO_KEYFRAME' AND status='PENDING' AND expires_at>NOW(3) FOR UPDATE",
                        String.class, pendingWriteIds.toArray());
                if (live.size() != pendingWriteIds.size()) throw ApiError.conflict("keyframe write lease expired");
            }
            List<String> oldThumbKeys = db.queryForList(
                    "SELECT DISTINCT thumbnail_object_key FROM pf_video_segment "
                            + "WHERE video_id = ? AND source_version = ? AND source_type = 'VISUAL' "
                            + "AND origin IN ('OCR', 'KEYFRAME', 'OCR_FAILED', 'OCR_EMPTY') AND thumbnail_object_key IS NOT NULL",
                    String.class, videoId, sourceVersion);
            db.update(
                    "DELETE FROM pf_video_segment WHERE video_id = ? AND source_version = ? AND source_type = 'VISUAL' AND origin IN ('OCR', 'KEYFRAME', 'OCR_FAILED', 'OCR_EMPTY')",
                    videoId, sourceVersion);
            if (!units.isEmpty()) {
                if (persistThumbnails) {
                    db.batchUpdate(
                            "INSERT INTO pf_video_segment("
                                    + "video_id, source_version, start_ms, end_ms, source_type, text_content, "
                                    + "origin, time_precision, unit_key, job_id, text_sha256, thumbnail_object_key) "
                                    + "VALUES(?, ?, ?, ?, 'VISUAL', ?, ?, 'KEYFRAME', ?, ?, ?, ?)",
                            units,
                            100,
                            (ps, unit) -> {
                                ps.setString(1, videoId);
                                ps.setLong(2, sourceVersion);
                                ps.setLong(3, unit.startMs());
                                ps.setLong(4, unit.endMs());
                                ps.setString(5, unit.text());
                                ps.setString(6, unit.origin());
                                ps.setString(7, unit.unitKey());
                                ps.setString(8, jobId);
                                ps.setString(9, unit.textSha256());
                                ps.setString(10, unit.thumbnailObjectKey());
                            });
                } else {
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
                                ps.setString(6, unit.origin());
                                ps.setString(7, unit.unitKey());
                                ps.setString(8, jobId);
                                ps.setString(9, unit.textSha256());
                            });
                }
            }
            if (artifactCleanup != null) {
                for (String pendingId : pendingWriteIds) {
                    artifactCleanup.commitWrite(pendingId);
                }
                for (String oldKey : oldThumbKeys) {
                    if (oldKey != null && !oldKey.isBlank() && !newThumbKeys.contains(oldKey)) {
                        artifactCleanup.enqueueCleanup("VIDEO_KEYFRAME", videoId, "MINIO", oldKey);
                    }
                }
            }
            db.update("UPDATE pf_public_video SET evidence_revision=evidence_revision+1,updated_at=updated_at "
                    + "WHERE id=? AND source_version=?", videoId, sourceVersion);
        };

        if (transaction != null) {
            transaction.executeWithoutResult(status -> persistAction.run());
        } else {
            persistAction.run();
        }

        if (checkpoints != null) {
            checkpoints.clear(jobId, STAGE_VISUAL_OCR);
        }
        if (metrics != null) {
            metrics.recordVisualFrames(ordered.size(), unique.size(), units.size());
        }
        log.info("video_visual_pipeline_done video_id={} scanned={} kept={} reused={} persisted={} thumbs={}",
                videoId, ordered.size(), unique.size(), reused, units.size(), newThumbKeys.size());
        return summarize(ordered.size(), unique.size(), reused, units.size(), rawFrames,
                indexed.stream().map(item -> item.kept().frame()).toList(), videoDurationMs);
    }

    private PipelineSummary summarize(
            int scanned, int kept, int reused, int persisted, List<CandidateFrame> rawFrames,
            List<CandidateFrame> persistedFrames, long durationMs) {
        FrameCoverage real = FrameCoverage.measure(rawFrames, durationMs, maxStaticGapMs);
        // Keep the legacy field measured after deduplication; expose decoded coverage additively.
        FrameCoverage legacy = FrameCoverage.measure(persistedFrames, durationMs, maxStaticGapMs);
        return new PipelineSummary(scanned, kept, reused, persisted, legacy.actualMaxRealGapMs(),
                legacy.unsampledGaps(), real.realFrames(), real.syntheticFillFrames(),
                real.actualMaxRealGapMs(), real.tailGapMs());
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

    private static String imageDigest(Path image) throws IOException {
        try (var in = new DigestInputStream(Files.newInputStream(image), MessageDigest.getInstance("SHA-256"))) {
            in.transferTo(OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(in.getMessageDigest().digest());
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Required digest algorithm unavailable", unavailable);
        }
    }

    private static String sha256(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Required digest algorithm unavailable", unavailable);
        }
    }
}
