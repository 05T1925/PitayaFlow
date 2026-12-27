package dev.pitayaflow.backend.multimodal;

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
            String ocrText) {}
}
