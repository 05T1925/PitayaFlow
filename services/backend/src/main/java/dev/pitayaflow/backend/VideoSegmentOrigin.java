package dev.pitayaflow.backend;

import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.lang.Nullable;

/** Preserve the source across segment, search and citation views. Never infer ASR from a modality. */
public final class VideoSegmentOrigin {
    public static final Set<String> IMPORTED_CAPTION_ORIGINS = Set.of(
            "PUBLISHER_ASR", "COMMUNITY_SUB", "AUTHOR_FILE", "LOCAL_ASR");
    public static final Set<String> QUOTABLE_NARRATION_ORIGINS = Set.of(
            "ASR", "PUBLISHER_ASR", "COMMUNITY_SUB", "AUTHOR_FILE", "LOCAL_ASR",
            "MANUAL", "SYNTHETIC", "SYNTHETIC_SCRIPT");
    private static final Set<String> QUOTABLE_VISUAL_ORIGINS = Set.of(
            "OCR", "MANUAL", "SYNTHETIC", "SYNTHETIC_SCRIPT");

    /** 在排序和分页之前筛选，取值仅来自上面的固定集合。 */
    public static final String QUOTABLE_SQL = "((source_type='NARRATION' AND origin IN "
            + sqlValues(QUOTABLE_NARRATION_ORIGINS) + ") OR (source_type='VISUAL' AND origin IN "
            + sqlValues(QUOTABLE_VISUAL_ORIGINS) + "))";

    private static String sqlValues(Set<String> values) {
        return values.stream().sorted().collect(Collectors.joining("','", "('", "')"));
    }

    private VideoSegmentOrigin() {}

    public static String wire(String origin) {
        String normalized = normalize(origin);
        return "SYNTHETIC".equals(normalized) ? "SYNTHETIC_SCRIPT" : normalized;
    }

    public static boolean canQuote(String sourceType, String origin) {
        return switch (normalize(sourceType)) {
            case "NARRATION" -> QUOTABLE_NARRATION_ORIGINS.contains(wire(origin));
            case "VISUAL" -> QUOTABLE_VISUAL_ORIGINS.contains(wire(origin));
            default -> false;
        };
    }

    public static boolean isImportedCaption(String origin) {
        return IMPORTED_CAPTION_ORIGINS.contains(wire(origin));
    }

    public static String defaultTimePrecision(String origin) {
        if (isImportedCaption(origin)) return "IMPORTED_CUE";
        return switch (wire(origin)) {
            case "ASR" -> "UTTERANCE";
            case "OCR", "KEYFRAME" -> "KEYFRAME";
            case "MANUAL" -> "MANUAL";
            case "SYNTHETIC_SCRIPT" -> "SYNTHETIC";
            default -> "UNKNOWN";
        };
    }

    public static String resolveTimePrecision(String origin, @Nullable String storedPrecision) {
        return storedPrecision == null || storedPrecision.isBlank()
                ? defaultTimePrecision(origin)
                : storedPrecision.trim();
    }

    public static String temporalKind(String sourceType, String origin) {
        String type = normalize(sourceType);
        String normalizedOrigin = wire(origin);
        if ("NARRATION".equals(type)) {
            if ("ASR".equals(normalizedOrigin) || "MACHINE".equals(normalizedOrigin)) return "ASR";
            if (IMPORTED_CAPTION_ORIGINS.contains(normalizedOrigin)) return normalizedOrigin;
            if ("MANUAL".equals(normalizedOrigin) || "SYNTHETIC_SCRIPT".equals(normalizedOrigin)) {
                return "MANUAL_NARRATION";
            }
        }
        if ("VISUAL".equals(type) && "OCR".equals(normalizedOrigin)) return "OCR";
        if ("VISUAL".equals(type) && "KEYFRAME".equals(normalizedOrigin)) return "VISUAL_KEYFRAME";
        return "UNKNOWN";
    }

    /** Maps a stored segment to the source type accepted by deterministic evidence verification. */
    public static String evidenceSourceType(String sourceType, String origin) {
        return canQuote(sourceType, origin) ? wire(origin) : "UNKNOWN";
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? "UNKNOWN" : value.trim().toUpperCase(Locale.ROOT);
    }
}
