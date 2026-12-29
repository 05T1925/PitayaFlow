package dev.pitayaflow.backend.multimodal;

import dev.pitayaflow.backend.multimodal.TemporalVideoContext.Unit;
import dev.pitayaflow.backend.retrieval.LexicalTokenizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Local, deterministic evidence selection. All rounds operate on the same authorized snapshot. */
final class VideoEvidenceSelection {
    private VideoEvidenceSelection() {}

    static List<Unit> rank(String goal, List<Unit> units) {
        List<String> terms = LexicalTokenizer.extractBigramsAndTerms(goal, 32);
        if (terms.isEmpty()) return List.copyOf(units);
        record Hit(Unit unit, long score) {}
        List<Hit> hits = new ArrayList<>();
        for (Unit unit : units) {
            String text = unit.text().toLowerCase(Locale.ROOT);
            hits.add(new Hit(unit, terms.stream().filter(text::contains).count()));
        }
        hits.sort(Comparator.comparingLong(Hit::score).reversed().thenComparingLong(hit -> hit.unit().startMs()));
        return hits.stream().map(Hit::unit).toList();
    }

    static double coverage(String goal, List<Unit> selected) {
        List<String> terms = LexicalTokenizer.extractBigramsAndTerms(goal, 32);
        if (terms.isEmpty()) return goal.isBlank() ? 1.0 : 0.0;
        Set<String> matched = new LinkedHashSet<>();
        for (Unit unit : selected) {
            String text = unit.text().toLowerCase(Locale.ROOT);
            terms.stream().filter(text::contains).forEach(matched::add);
        }
        return (double) matched.size() / terms.size();
    }

    /** Start small, then expand into unsampled windows. Keep previous evidence so the critic's
     * denominator and the final report refer to the same cumulative set of quotes. */
    static List<Unit> expand(List<Unit> ranked, List<Unit> selected, List<Map<String, Object>> windows) {
        LinkedHashSet<Unit> result = new LinkedHashSet<>(selected);
        int limit = selected.isEmpty() ? 4 : selected.size() + 2;
        if (!windows.isEmpty()) {
            for (Unit unit : ranked) {
                if (result.size() == limit) break;
                for (Map<String, Object> window : windows) {
                    if (window.get("start_ms") instanceof Number start && window.get("end_ms") instanceof Number end
                            && unit.startMs() < end.longValue() && start.longValue() < unit.endMs()) {
                        result.add(unit);
                        break;
                    }
                }
            }
        }
        for (Unit unit : ranked) {
            if (result.size() == limit) break;
            result.add(unit);
        }
        return List.copyOf(result);
    }

    /** Pick representatives from across the whole timeline, including the last chapter. */
    static List<Unit> chapters(List<Unit> ranked) {
        List<Unit> timeline = ranked.stream().sorted(Comparator.comparingLong(Unit::startMs)).toList();
        if (timeline.size() <= 8) return timeline;
        List<Unit> chapters = new ArrayList<>();
        for (int i = 0; i < 8; i++) chapters.add(timeline.get((int) (i * (timeline.size() - 1L) / 7)));
        return List.copyOf(chapters);
    }
}
