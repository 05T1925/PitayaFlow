package dev.pitayaflow.backend.multimodal;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.VideoSegmentOrigin;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/** Reads narration, OCR and keyframe units and aligns overlapping evidence on one timeline. */
@Service
public final class TemporalVideoContextService {
    private final JdbcTemplate db;

    @Autowired
    public TemporalVideoContextService(JdbcTemplate db) {
        this.db = db;
    }

    public TemporalVideoContext assembleContext(String videoId, @Nullable Long viewerId) {
        if (videoId == null || videoId.isBlank() || videoId.strip().length() > 36) {
            throw ApiError.missing();
        }
        List<Map<String, Object>> videos = db.queryForList(
                "SELECT owner_id,source_version,evidence_revision,duration_ms,status FROM pf_public_video WHERE id=?", videoId.strip());
        if (videos.size() != 1 || !"PUBLISHED".equals(videos.getFirst().get("status"))) {
            throw ApiError.missing();
        }
        Map<String, Object> video = videos.getFirst();
        long sourceVersion = number(video.get("source_version"));
        long evidenceRevision = number(video.get("evidence_revision")) <= 0 ? 1L : number(video.get("evidence_revision"));
        return assembleContext(videoId, viewerId, sourceVersion, evidenceRevision);
    }

    /** Assemble against an already frozen video snapshot. A concurrent revision change fails closed. */
    public TemporalVideoContext assembleContext(
            String videoId, @Nullable Long viewerId, long frozenSourceVersion, long frozenEvidenceRevision) {
        return readContext(videoId, frozenSourceVersion, frozenEvidenceRevision, Layout.TIMELINE);
    }

    /** A report must cite the original segment and its actual interval. Do not collapse overlapping
     * ASR and OCR into a single ID or use a thumbnail as proof of an assertion. */
    TemporalVideoContext evidence(String videoId, long sourceVersion, long evidenceRevision) {
        return readContext(videoId, sourceVersion, evidenceRevision, Layout.SEPARATE_TEXT);
    }

    private enum Layout { TIMELINE, SEPARATE_TEXT }

    private TemporalVideoContext readContext(
            String videoId, long frozenSourceVersion, long frozenEvidenceRevision, Layout layout) {
        if (videoId == null || videoId.isBlank() || videoId.strip().length() > 36
                || frozenSourceVersion < 0 || frozenEvidenceRevision < 1) {
            throw ApiError.missing();
        }
        List<Map<String, Object>> videos = db.queryForList(
                "SELECT owner_id,source_version,evidence_revision,duration_ms,status FROM pf_public_video WHERE id=?", videoId.strip());
        if (videos.size() != 1 || !"PUBLISHED".equals(videos.getFirst().get("status"))) {
            throw ApiError.missing();
        }
        Map<String, Object> video = videos.getFirst();
        if (number(video.get("source_version")) != frozenSourceVersion
                || Math.max(1L, number(video.get("evidence_revision"))) != frozenEvidenceRevision) {
            throw ApiError.conflict("video evidence revision changed during analysis");
        }
        long durationMs = number(video.get("duration_ms"));
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id,start_ms,end_ms,source_type,text_content,origin,thumbnail_object_key,time_precision,unit_key "
                        + "FROM pf_video_segment WHERE video_id=? AND source_version=? "
                        + "AND source_type IN ('NARRATION','VISUAL') ORDER BY start_ms,id",
                videoId.strip(), frozenSourceVersion);
        List<RawUnit> raw = new ArrayList<>(rows.size());
        List<Long> frameTimes = new ArrayList<>();
        int empty = 0, failed = 0;
        for (Map<String, Object> row : rows) {
            long start = Math.max(0L, number(row.get("start_ms")));
            long end = Math.max(start, number(row.get("end_ms")));
            String sourceType = String.valueOf(row.getOrDefault("source_type", ""));
            String origin = VideoSegmentOrigin.wire(row.get("origin") == null ? null : String.valueOf(row.get("origin")));
            String timePrecision = VideoSegmentOrigin.resolveTimePrecision(origin,
                    row.get("time_precision") == null ? null : String.valueOf(row.get("time_precision")));
            // Older pipelines persisted reused stills with a negative frame index, e.g. ocr--1-30000.
            if ("VISUAL".equals(sourceType) && String.valueOf(row.get("unit_key")).startsWith("ocr--")) continue;
            // The visual pipeline writes one row per sampled frame. A failed or textless
            // OCR result is a sample, but cannot serve as evidence of a textual claim.
            if ("VISUAL".equals(sourceType)) {
                if ("KEYFRAME".equals(origin) || ("KEYFRAME".equals(timePrecision)
                        && Set.of("OCR", "OCR_FAILED", "OCR_EMPTY").contains(origin))) {
                    frameTimes.add(start);
                }
                if ("OCR_FAILED".equals(origin)) failed++;
                if ("OCR_EMPTY".equals(origin)) empty++;
            }
            String kind = VideoSegmentOrigin.temporalKind(sourceType, origin);
            if ("UNKNOWN".equals(kind)) {
                continue;
            }
            String text = row.get("text_content") == null ? "" : String.valueOf(row.get("text_content"));
            if ("VISUAL_KEYFRAME".equals(kind)) {
                text = "";
            } else if (text.isBlank()) {
                continue;
            }
            if (layout == Layout.SEPARATE_TEXT && "SYNTHETIC_SCRIPT".equals(origin)) kind = origin;
            String thumbnail = row.get("thumbnail_object_key") == null ? null : String.valueOf(row.get("thumbnail_object_key"));
            raw.add(new RawUnit(String.valueOf(row.get("id")), start, end, kind, text, thumbnail,
                    origin, timePrecision));
        }
        raw.sort(Comparator.comparingLong(RawUnit::startMs).thenComparing(RawUnit::unitId));
        List<TemporalVideoContext.Unit> units = layout == Layout.TIMELINE ? mergeOverlaps(raw) : raw.stream()
                .filter(unit -> !"VISUAL_KEYFRAME".equals(unit.kind()) && !"MACHINE".equals(unit.origin()))
                .map(unit -> new TemporalVideoContext.Unit(unit.unitId(), unit.startMs(), unit.endMs(),
                        unit.kind(), unit.text(), null, "OCR".equals(unit.kind()) ? unit.text() : "",
                        "ASR".equals(unit.kind()) ? unit.unitId() : null,
                        "OCR".equals(unit.kind()) ? unit.unitId() : null, unit.origin(), unit.timePrecision()))
                .toList();
        Map<String, Object> coverage = coverage(videoId.strip(), frozenSourceVersion,
                frozenEvidenceRevision,
                durationMs, raw, units, new Sampling(frameTimes.stream().distinct().sorted().toList(), failed, empty));
        return new TemporalVideoContext(List.copyOf(units), Map.copyOf(coverage));
    }

    private record Sampling(List<Long> timestamps, int failures, int empty) {}

    private Map<String, Object> coverage(String videoId, long sourceVersion, long evidenceRevision, long durationMs,
            List<RawUnit> raw, List<TemporalVideoContext.Unit> units, Sampling sampling) {
        String asrStatus = "MISSING";
        String ocrStatus = "MISSING";
        try {
            List<Map<String, Object>> statuses = db.queryForList(
                    "SELECT modality,status FROM pf_video_unit WHERE video_id=? AND source_version=?",
                    videoId, sourceVersion);
            for (Map<String, Object> row : statuses) {
                String modality = String.valueOf(row.get("modality"));
                String status = String.valueOf(row.get("status"));
                if ("NARRATION".equals(modality)) asrStatus = status;
                if ("OCR".equals(modality) || "VISUAL".equals(modality)) ocrStatus = status;
            }
        } catch (DataAccessException unavailable) {
            asrStatus = raw.stream().anyMatch(unit -> "ASR".equals(unit.kind())) ? "SUCCEEDED" : "MISSING";
            ocrStatus = raw.stream().anyMatch(unit -> "OCR".equals(unit.kind())) ? "SUCCEEDED" : "MISSING";
        }
        long coveredUntil = 0L;
        long missing = 0L;
        for (TemporalVideoContext.Unit unit : units) {
            missing += Math.max(0L, unit.startMs() - coveredUntil);
            coveredUntil = Math.max(coveredUntil, unit.endMs());
        }
        missing += Math.max(0L, durationMs - coveredUntil);
        VisualGapSummary visualGaps = visualGaps(sampling.timestamps(), durationMs);
        int keyframes = sampling.timestamps().size();
        int asr = (int) raw.stream().filter(unit -> "ASR".equals(unit.kind())).count();
        int imported = (int) raw.stream().filter(unit -> VideoSegmentOrigin.isImportedCaption(unit.origin())).count();
        int manual = (int) raw.stream().filter(unit -> "MANUAL_NARRATION".equals(unit.kind())).count();
        int ocr = (int) raw.stream().filter(unit -> "OCR".equals(unit.kind())).count();
        // pf_video_unit is optional for legacy importers. Current frame rows are authoritative.
        if (imported > 0 && "MISSING".equals(asrStatus)) {
            asrStatus = "IMPORTED";
        }
        if (sampling.failures() > 0) {
            ocrStatus = ocr + sampling.empty() > 0 ? "PARTIAL" : "FAILED";
        } else if (ocr > 0) {
            ocrStatus = "SUCCEEDED";
        } else if (sampling.empty() > 0) {
            ocrStatus = "NO_TEXT";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ocr_failed_count", sampling.failures());
        out.put("ocr_empty_count", sampling.empty());
        out.put("asr_status", asrStatus);
        out.put("ocr_status", ocrStatus);
        out.put("keyframe_count", keyframes);
        out.put("narration_count", asr + imported);
        out.put("asr_segment_count", asr);
        out.put("imported_caption_count", imported);
        out.put("manual_narration_count", manual);
        out.put("synthetic_script_count", raw.stream().filter(unit -> "SYNTHETIC_SCRIPT".equals(unit.origin())).count());
        out.put("visual_keyframe_count", keyframes);
        out.put("visual_sampling_status", keyframes == 0 ? "MISSING" : "SAMPLED");
        out.put("ocr_unit_count", ocr);
        out.put("missing_windows_ms", missing);
        out.put("source_version", sourceVersion);
        out.put("evidence_version", evidenceRevision);
        out.put("evidence_revision", evidenceRevision);
        out.put("actual_max_static_gap_ms", visualGaps.actualMaxGapMs());
        out.put("unsampled_gaps", visualGaps.unsampledGaps());
        out.put("degraded", !"SUCCEEDED".equals(asrStatus) || !"SUCCEEDED".equals(ocrStatus) || missing > 0);
        return out;
    }

    private static List<TemporalVideoContext.Unit> mergeOverlaps(List<RawUnit> raw) {
        List<RawUnit> asr = raw.stream().filter(unit -> "ASR".equals(unit.kind())).toList();
        List<RawUnit> ocr = raw.stream().filter(unit -> "OCR".equals(unit.kind()))
                .sorted(Comparator.comparingLong(RawUnit::startMs).thenComparing(RawUnit::unitId)).toList();
        Map<String, RawUnit> matches = new LinkedHashMap<>();
        int ocrIndex = 0;
        for (RawUnit narration : asr) {
            while (ocrIndex < ocr.size() && ocr.get(ocrIndex).endMs() <= narration.startMs()) {
                ocrIndex++;
            }
            if (ocrIndex < ocr.size() && overlaps(narration, ocr.get(ocrIndex))) {
                matches.put(narration.unitId(), ocr.get(ocrIndex));
                ocrIndex++;
            }
        }

        Set<String> consumed = new java.util.HashSet<>();
        List<TemporalVideoContext.Unit> out = new ArrayList<>();
        for (RawUnit current : raw) {
            if (consumed.contains(current.unitId())) continue;
            if ("ASR".equals(current.kind())) {
                RawUnit overlap = matches.get(current.unitId());
                if (overlap != null) {
                    consumed.add(overlap.unitId());
                    out.add(new TemporalVideoContext.Unit(current.unitId(), Math.min(current.startMs(), overlap.startMs()),
                            Math.max(current.endMs(), overlap.endMs()), "ASR+OCR", current.text(), overlap.thumbnail(),
                            overlap.text(), current.unitId(), overlap.unitId(), current.origin(), current.timePrecision()));
                    continue;
                }
            }
            out.add(new TemporalVideoContext.Unit(current.unitId(), current.startMs(), current.endMs(), current.kind(),
                    current.text(), current.thumbnail(), "OCR".equals(current.kind()) ? current.text() : "",
                    "ASR".equals(current.kind()) ? current.unitId() : null,
                    "OCR".equals(current.kind()) ? current.unitId() : null,
                    current.origin(), current.timePrecision()));
        }
        out.sort(Comparator.comparingLong(TemporalVideoContext.Unit::startMs).thenComparing(TemporalVideoContext.Unit::unitId));
        return out;
    }

    private static boolean overlaps(RawUnit left, RawUnit right) {
        return left.startMs() < right.endMs() && right.startMs() < left.endMs();
    }

    private static VisualGapSummary visualGaps(List<Long> visualPts, long durationMs) {
        if (visualPts.isEmpty()) {
            long gap = Math.max(0L, durationMs);
            return new VisualGapSummary(gap, gap > 30_000L
                    ? List.of(Map.of("start_ms", 0L, "end_ms", durationMs, "gap_ms", gap))
                    : List.of());
        }
        long maxGap = 0L;
        List<Map<String, Object>> gaps = new ArrayList<>();
        long previous = 0L;
        for (long pts : visualPts) {
            long gap = Math.max(0L, pts - previous);
            maxGap = Math.max(maxGap, gap);
            if (gap > 30_000L) gaps.add(Map.of("start_ms", previous, "end_ms", pts, "gap_ms", gap));
            previous = pts;
        }
        long tail = Math.max(0L, durationMs - previous);
        maxGap = Math.max(maxGap, tail);
        if (tail > 30_000L) gaps.add(Map.of("start_ms", previous, "end_ms", durationMs, "gap_ms", tail));
        return new VisualGapSummary(maxGap, List.copyOf(gaps));
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private record RawUnit(String unitId, long startMs, long endMs, String kind, String text, String thumbnail,
            String origin, String timePrecision) {}

    private record VisualGapSummary(long actualMaxGapMs, List<Map<String, Object>> unsampledGaps) {}
}
