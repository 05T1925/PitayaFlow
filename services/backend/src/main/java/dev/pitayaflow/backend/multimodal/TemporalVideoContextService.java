package dev.pitayaflow.backend.multimodal;

import dev.pitayaflow.backend.ApiError;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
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
                "SELECT owner_id,source_version,duration_ms,status FROM pf_public_video WHERE id=?", videoId.strip());
        if (videos.size() != 1 || !"PUBLISHED".equals(videos.getFirst().get("status"))) {
            throw ApiError.missing();
        }
        Map<String, Object> video = videos.getFirst();
        long sourceVersion = number(video.get("source_version"));
        long durationMs = number(video.get("duration_ms"));
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id,start_ms,end_ms,source_type,text_content,origin,thumbnail_object_key "
                        + "FROM pf_video_segment WHERE video_id=? AND source_version=? "
                        + "AND source_type IN ('NARRATION','VISUAL') ORDER BY start_ms,id",
                videoId.strip(), sourceVersion);
        List<RawUnit> raw = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            long start = Math.max(0L, number(row.get("start_ms")));
            long end = Math.max(start, number(row.get("end_ms")));
            String sourceType = String.valueOf(row.getOrDefault("source_type", ""));
            String origin = String.valueOf(row.getOrDefault("origin", ""));
            String kind = kind(sourceType, origin);
            if ("UNKNOWN".equals(kind)) {
                continue;
            }
            String text = row.get("text_content") == null ? "" : String.valueOf(row.get("text_content"));
            String thumbnail = row.get("thumbnail_object_key") == null ? null : String.valueOf(row.get("thumbnail_object_key"));
            raw.add(new RawUnit(String.valueOf(row.get("id")), start, end, kind, text, thumbnail));
        }
        raw.sort(Comparator.comparingLong(RawUnit::startMs).thenComparing(RawUnit::unitId));
        List<TemporalVideoContext.Unit> units = mergeOverlaps(raw);
        Map<String, Object> coverage = coverage(videoId.strip(), sourceVersion, durationMs, raw, units);
        return new TemporalVideoContext(List.copyOf(units), Map.copyOf(coverage));
    }

    private Map<String, Object> coverage(String videoId, long sourceVersion, long durationMs,
            List<RawUnit> raw, List<TemporalVideoContext.Unit> units) {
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
            if (unit.startMs() > coveredUntil) missing += unit.startMs() - coveredUntil;
            coveredUntil = Math.max(coveredUntil, unit.endMs());
        }
        if (durationMs > coveredUntil) missing += durationMs - coveredUntil;
        int keyframes = (int) raw.stream().filter(unit -> "KEYFRAME".equals(unit.kind())).count();
        int narration = (int) raw.stream().filter(unit -> "ASR".equals(unit.kind())).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asr_status", asrStatus);
        out.put("ocr_status", ocrStatus);
        out.put("keyframe_count", keyframes);
        out.put("narration_count", narration);
        out.put("missing_windows_ms", missing);
        out.put("evidence_version", sourceVersion);
        out.put("degraded", !"SUCCEEDED".equals(asrStatus) || !"SUCCEEDED".equals(ocrStatus) || missing > 0);
        return out;
    }

    private static List<TemporalVideoContext.Unit> mergeOverlaps(List<RawUnit> raw) {
        Set<String> consumed = new HashSet<>();
        List<TemporalVideoContext.Unit> out = new ArrayList<>();
        for (RawUnit current : raw) {
            if (consumed.contains(current.unitId())) continue;
            if ("ASR".equals(current.kind())) {
                RawUnit overlap = raw.stream()
                        .filter(candidate -> "OCR".equals(candidate.kind()) && overlaps(current, candidate))
                        .findFirst().orElse(null);
                if (overlap != null) {
                    consumed.add(overlap.unitId());
                    out.add(new TemporalVideoContext.Unit(current.unitId(), Math.min(current.startMs(), overlap.startMs()),
                            Math.max(current.endMs(), overlap.endMs()), "ASR+OCR", current.text(), overlap.thumbnail(), overlap.text()));
                    continue;
                }
            }
            out.add(new TemporalVideoContext.Unit(current.unitId(), current.startMs(), current.endMs(), current.kind(),
                    current.text(), current.thumbnail(), "OCR".equals(current.kind()) ? current.text() : ""));
        }
        out.sort(Comparator.comparingLong(TemporalVideoContext.Unit::startMs).thenComparing(TemporalVideoContext.Unit::unitId));
        return out;
    }

    private static boolean overlaps(RawUnit left, RawUnit right) {
        return left.startMs() < right.endMs() && right.startMs() < left.endMs();
    }

    private static String kind(String sourceType, String origin) {
        if ("NARRATION".equals(sourceType) || "ASR".equals(origin)) return "ASR";
        if ("OCR".equals(origin)) return "OCR";
        if ("KEYFRAME".equals(origin) || "VISUAL".equals(sourceType)) return "KEYFRAME";
        return "UNKNOWN";
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private record RawUnit(String unitId, long startMs, long endMs, String kind, String text, String thumbnail) {}
}
