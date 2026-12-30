package dev.pitayaflow.backend.multimodal;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/** Deterministic time-aligned evidence units assembled for one published video version. */
public record TemporalVideoContext(List<Unit> units, Map<String, Object> coverage) {
    public record Unit(
            String unitId,
            long startMs,
            long endMs,
            String sourceKind,
            String text,
            String thumbnailUrl,
            String ocrText,
            @JsonProperty("asr_segment_id") @JsonInclude(JsonInclude.Include.NON_NULL)
            String asrSegmentId,
            @JsonProperty("ocr_segment_id") @JsonInclude(JsonInclude.Include.NON_NULL)
            String ocrSegmentId,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            String origin,
            @JsonProperty("time_precision") @JsonInclude(JsonInclude.Include.NON_NULL)
            String timePrecision) {
        public Unit(
                String unitId,
                long startMs,
                long endMs,
                String sourceKind,
                String text,
                String thumbnailUrl,
                String ocrText,
                String asrSegmentId,
                String ocrSegmentId) {
            this(unitId, startMs, endMs, sourceKind, text, thumbnailUrl, ocrText,
                    asrSegmentId, ocrSegmentId, null, null);
        }

        public Unit(
                String unitId,
                long startMs,
                long endMs,
                String sourceKind,
                String text,
                String thumbnailUrl,
                String ocrText) {
            this(unitId, startMs, endMs, sourceKind, text, thumbnailUrl, ocrText,
                    sourceKind != null && sourceKind.contains("ASR") ? unitId : null,
                    "OCR".equals(sourceKind) ? unitId : null, null, null);
        }
    }
}
