package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.lang.Nullable;

/** Optional [start, end) evidence scope of a QA thread, never supplied by the model. */
record VideoQaFocus(long startMs, long endMs) {
    static final int MAX_UNITS = 512;
    static final int MAX_DURATION_MS = 300_000;

    VideoQaFocus {
        if (startMs < 0 || endMs <= startMs || endMs - startMs > MAX_DURATION_MS) {
            throw ApiError.bad("SOURCE_RANGE_INVALID");
        }
    }

    @Nullable static VideoQaFocus parse(@Nullable JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isObject() || value.size() != 2) throw ApiError.bad("SOURCE_RANGE_INVALID");
        return new VideoQaFocus(millis(value.path("startMs")), millis(value.path("endMs")));
    }

    private static long millis(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong()) throw ApiError.bad("SOURCE_RANGE_INVALID");
        return value.longValue();
    }

    @Nullable static VideoQaFocus stored(Map<String, Object> row) {
        Object from = row.get("focus_start_ms"), to = row.get("focus_end_ms");
        if (from == null && to == null) return null;
        if (from instanceof Number start && to instanceof Number end) {
            return new VideoQaFocus(start.longValue(), end.longValue());
        }
        throw new IllegalStateException("incomplete QA focus");
    }

    /** Visual end_ms can extend to the next frame. Only the observed timestamp is evidence. */
    boolean overlaps(String sourceType, long start, long end) {
        return start < endMs && (start >= startMs || ("NARRATION".equals(sourceType) && end > startMs));
    }

    private record Hit(long id, int score) {}

    /**
     * Rank the bounded interval before applying the ordinary neighbour policy. For an open-ended
     * first read (e.g. "summarise here") without a lexical hit, spread the same budget across
     * the interval. Sampling is context only, never reported as a literal match.
     */
    static VideoQaService.Window window(List<Map<String, Object>> units, String text, boolean firstRead,
                                        int topHits, int neighbours) {
        var literals = VideoSearchService.literalTokens(text);
        var terms = new LinkedHashSet<>(VideoSearchService.questionGrams(text));
        terms.addAll(literals);
        var matches = new ArrayList<Hit>();
        for (var unit : units) {
            String sentence = VideoSearchService.normalize((String) unit.get("text"));
            if (!literals.stream().allMatch(sentence::contains)) continue;
            int score = 0;
            for (String term : terms) {
                if (sentence.contains(term)) score++;
            }
            if (score > 0) matches.add(new Hit(id(unit), score));
        }
        if (!matches.isEmpty() || !firstRead || units.isEmpty()) {
            var ranked = matches.stream().sorted(Comparator.comparingInt(Hit::score).reversed())
                    .limit(topHits).map(Hit::id).toList();
            return VideoQaService.window(units, ranked, topHits, neighbours);
        }
        var anchors = new ArrayList<Long>();
        int size = Math.min(units.size(), topHits);
        for (int index = 0; index < size; index++) {
            int at = size == 1 ? units.size() / 2 : index * (units.size() - 1) / (size - 1);
            anchors.add(id(units.get(at)));
        }
        var sample = VideoQaService.window(units, anchors, topHits, neighbours);
        return new VideoQaService.Window(sample.units(), List.of());
    }

    private static long id(Map<String, Object> unit) {
        return VideoQaDraft.segmentId((String) unit.get("id")).orElseThrow();
    }
}
