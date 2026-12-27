package dev.pitayaflow.backend.visual;

import java.nio.file.Path;
import java.util.Optional;

/** Pluggable OCR / vision-language text extractor for deduplicated video keyframes (PPT/code screens). */
public interface VisualOcrProvider {
    boolean isConfigured();

    Optional<String> extractText(Path frameImage, long timestampMs) throws Exception;
}
