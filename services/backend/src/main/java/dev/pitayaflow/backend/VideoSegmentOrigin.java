package dev.pitayaflow.backend;

/** Preserve the source across segment, search and citation views. Never infer ASR from a modality. */
public final class VideoSegmentOrigin {
    private VideoSegmentOrigin() {}

    public static String wire(String origin) {
        return switch (origin) {
            case null -> "UNKNOWN";
            case "SYNTHETIC" -> "SYNTHETIC_SCRIPT";
            default -> origin;
        };
    }

    static boolean canQuote(String type, String origin) {
        return switch (wire(origin)) {
            case "ASR", "PUBLISHER_ASR", "COMMUNITY_SUB", "AUTHOR_FILE", "LOCAL_ASR" -> "NARRATION".equals(type);
            case "OCR" -> "VISUAL".equals(type);
            case "MANUAL", "SYNTHETIC_SCRIPT" -> "NARRATION".equals(type) || "VISUAL".equals(type);
            default -> false;
        };
    }
}
