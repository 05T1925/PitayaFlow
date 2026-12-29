package dev.pitayaflow.backend.watch;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Selects representative audience feedback without silently pretending it is a full read. */
public final class FeedbackBudgetSelector {
    public static final String DIRECT_READ = "DIRECT_READ";
    public static final String REPRESENTATIVE_CLUSTERED = "REPRESENTATIVE_CLUSTERED";
    public static final int DEFAULT_DIRECT_READ_BUDGET_CHARS = 24_000;

    public record Selection(
            String mode,
            List<Map<String, Object>> comments,
            List<Map<String, Object>> danmu,
            Map<String, Integer> counts,
            Map<String, Integer> excludedReasons,
            int estimatedChars) {}

    private final int directReadBudgetChars;

    public FeedbackBudgetSelector() {
        this(DEFAULT_DIRECT_READ_BUDGET_CHARS);
    }

    public FeedbackBudgetSelector(int directReadBudgetChars) {
        if (directReadBudgetChars < 1) throw new IllegalArgumentException("budget must be positive");
        this.directReadBudgetChars = directReadBudgetChars;
    }

    public Selection select(List<Map<String, Object>> rawComments, List<Map<String, Object>> rawDanmu) {
        return select(rawComments, rawDanmu, -1L);
    }

    public Selection select(List<Map<String, Object>> rawComments, List<Map<String, Object>> rawDanmu, long creatorId) {
        List<Map<String, Object>> comments = rawComments == null ? List.of() : List.copyOf(rawComments);
        List<Map<String, Object>> danmu = rawDanmu == null ? List.of() : List.copyOf(rawDanmu);
        Map<String, Integer> excluded = new LinkedHashMap<>();
        List<Map<String, Object>> eligibleComments = eligible(comments, creatorId, "author_id", "body", excluded);
        List<Map<String, Object>> eligibleDanmu = eligible(danmu, creatorId, "sender_id", "text_content", excluded);
        int rawChars = chars(eligibleComments, "body") + chars(eligibleDanmu, "text_content");
        String mode = rawChars <= directReadBudgetChars ? DIRECT_READ : REPRESENTATIVE_CLUSTERED;
        int commentBudget = directReadBudgetChars - Math.min(directReadBudgetChars / 2, chars(eligibleDanmu, "text_content"));
        List<Map<String, Object>> selectedComments = mode.equals(DIRECT_READ)
                ? eligibleComments : representativeThreads(eligibleComments, commentBudget);
        List<Map<String, Object>> selectedDanmu = mode.equals(DIRECT_READ)
                ? eligibleDanmu : representative(eligibleDanmu, "text_content", directReadBudgetChars - chars(selectedComments, "body"));
        if (mode.equals(REPRESENTATIVE_CLUSTERED)) {
            int removed = Math.max(0, eligibleComments.size() - selectedComments.size());
            removed += Math.max(0, eligibleDanmu.size() - selectedDanmu.size());
            if (removed > 0) excluded.merge("budget_trimmed", removed, Integer::sum);
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("raw_comment_count", comments.size());
        counts.put("raw_danmu_count", danmu.size());
        counts.put("eligible_comment_count", eligibleComments.size());
        counts.put("eligible_danmu_count", eligibleDanmu.size());
        counts.put("selected_comment_count", selectedComments.size());
        counts.put("selected_danmu_count", selectedDanmu.size());
        return new Selection(mode, selectedComments, selectedDanmu, counts, excluded,
                chars(selectedComments, "body") + chars(selectedDanmu, "text_content"));
    }

    private static List<Map<String, Object>> eligible(
            List<Map<String, Object>> rows, long creatorId, String authorKey, String textKey, Map<String, Integer> excluded) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            long author = number(row.get(authorKey));
            String status = String.valueOf(row.getOrDefault("status", "ACTIVE"));
            if (author == creatorId && creatorId > 0) {
                excluded.merge("author_excluded", 1, Integer::sum);
                continue;
            }
            if (!"ACTIVE".equalsIgnoreCase(status)) {
                excluded.merge("hidden_or_deleted", 1, Integer::sum);
                continue;
            }
            String text = String.valueOf(row.getOrDefault(textKey, ""));
            if (row.get(textKey) == null || text.isBlank()) {
                excluded.merge("empty", 1, Integer::sum);
                continue;
            }
            result.add(row);
        }
        return result;
    }

    /** Under pressure, retain a representative root before quoting any of its replies. */
    private static List<Map<String, Object>> representativeThreads(List<Map<String, Object>> rows, int budget) {
        var roots = rows.stream().filter(row -> row.get("parent_id") == null).toList();
        var selected = new ArrayList<>(representative(roots, "body", budget));
        int remaining = budget - chars(selected, "body");
        if (remaining == 0 || selected.isEmpty()) return selected;
        Set<Object> selectedIds = new LinkedHashSet<>();
        for (var root : selected) selectedIds.add(root.get("id"));
        var replies = rows.stream().filter(row -> row.get("parent_id") != null && selectedIds.contains(row.get("root_id"))).toList();
        selected.addAll(representative(replies, "body", remaining));
        return selected;
    }

    private static List<Map<String, Object>> representative(List<Map<String, Object>> rows, String textKey, int budget) {
        if (rows.isEmpty() || budget <= 0) return List.of();
        List<Map<String, Object>> sorted = new ArrayList<>(rows);
        sorted.sort(Comparator.comparingInt((Map<String, Object> row) -> score(row, textKey)).reversed()
                .thenComparing(row -> String.valueOf(row.getOrDefault("created_at", "")))
                .thenComparing(row -> String.valueOf(row.getOrDefault("id", ""))));
        List<Map<String, Object>> selected = new ArrayList<>();
        Set<String> buckets = new LinkedHashSet<>();
        int used = 0;
        for (Map<String, Object> row : sorted) {
            int size = String.valueOf(row.getOrDefault(textKey, "")).length();
            String bucket = bucket(row, textKey);
            if ((!buckets.contains(bucket) || selected.size() < 4) && used + size <= budget) {
                buckets.add(bucket);
                selected.add(row);
                used += size;
            }
        }
        return selected;
    }

    private static String bucket(Map<String, Object> row, String textKey) {
        String text = String.valueOf(row.getOrDefault(textKey, ""));
        if (text.contains("报错") || text.contains("错误") || text.contains("异常")) return "错误与排查";
        if (text.contains("怎么") || text.contains("如何") || text.contains("步骤")) return "方法与步骤";
        if (text.contains("为什么") || text.contains("为何") || text.contains("原因")) return "原理与原因";
        if (row.containsKey("playback_ms")) return "time:" + (number(row.get("playback_ms")) / 60_000L);
        return "其他";
    }

    private static int score(Map<String, Object> row, String textKey) {
        int interaction = (int) Math.min(10_000L, number(row.getOrDefault("like_count", row.getOrDefault("likes", 0))));
        int length = Math.min(500, String.valueOf(row.getOrDefault(textKey, "")).length());
        return interaction * 2 + length;
    }

    private static int chars(List<Map<String, Object>> rows, String key) {
        return rows.stream().mapToInt(row -> String.valueOf(row.getOrDefault(key, "")).length()).sum();
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }
}
