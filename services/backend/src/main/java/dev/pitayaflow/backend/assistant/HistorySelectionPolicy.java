package dev.pitayaflow.backend.assistant;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Deterministic, bounded history selection for companion turns. */
public final class HistorySelectionPolicy {
    public enum Mode {
        NONE,
        TOPIC,
        EXACT_TURNS
    }

    public record Selection(
            Mode mode,
            List<Map<String, String>> history,
            int skippedHistoryTurns,
            String sessionSummary,
            List<Map<String, String>> contextReferences) {
        public Selection(Mode mode, List<Map<String, String>> history, int skippedHistoryTurns) {
            this(mode, history, skippedHistoryTurns, null, List.of());
        }

        public Selection withContext(String summary, List<Map<String, String>> references) {
            if (mode == Mode.NONE) {
                return new Selection(mode, List.of(), skippedHistoryTurns, null, List.of());
            }
            return new Selection(mode, history, skippedHistoryTurns,
                    summary == null || summary.isBlank() ? null : summary,
                    references == null ? List.of() : List.copyOf(references));
        }
    }

    private static final Pattern EXACT_REFERENCE = Pattern.compile(
            "(刚才|上一条|上面的回答|基于上文|这个结论|那个视频|这段|继续|改写|"
                    + "那昨天|昨天呢|那今天|今天呢|那前天|前天呢|那上周|上周呢|那最近|那这周|那本月|那上月|呢[？?]?$|"
                    + "summarize that|that answer|continue|rewrite|what about yesterday)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TOPIC_REFERENCE = Pattern.compile(
            "(这个|那个|相关|同一|再说|展开|详细|为什么|原理|例子|topic|same|more|why)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EXPLICIT_NEW_SUBJECT = Pattern.compile(
            "(视频\\s*[A-Za-z0-9_-]{6,}|\\b\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}\\b|定义|什么是|全新主题|独立查询|指标|统计)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INDEPENDENT_TECHNICAL_QUESTION = Pattern.compile(
            "(如何|怎么|对比|比较|什么是|定义|how|compare|what is)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DEICTIC_REFERENCE = Pattern.compile(
            "(这个|那个|这段|那条|刚刚|刚才|上一条|上面的|基于上文|继续|展开|详细|same|that|this|continue|rewrite)",
            Pattern.CASE_INSENSITIVE);
    private static final Set<String> STOP_WORDS = Set.of(
            "的", "了", "是", "我", "你", "这", "那个", "一下", "请", "如何", "怎么");

    public HistorySelectionPolicy() {}

    public static Selection select(String message, List<Map<String, String>> rawHistory) {
        List<Map<String, String>> history = rawHistory == null ? List.of() : List.copyOf(rawHistory);
        if (history.isEmpty()) {
            return new Selection(Mode.NONE, List.of(), 0);
        }
        String query = message == null ? "" : message.trim();
        if (EXACT_REFERENCE.matcher(query).find()) {
            List<Map<String, String>> exact = lastPair(history);
            return new Selection(Mode.EXACT_TURNS, exact, Math.max(0, history.size() - exact.size()));
        }
        if (INDEPENDENT_TECHNICAL_QUESTION.matcher(query).find()
                && !DEICTIC_REFERENCE.matcher(query).find()
                && !hasTopicOverlap(query, history)) {
            return new Selection(Mode.NONE, List.of(), history.size());
        }
        if (TOPIC_REFERENCE.matcher(query).find()) {
            List<Map<String, String>> topic = topicTurns(query, history);
            return new Selection(Mode.TOPIC, topic, Math.max(0, history.size() - topic.size()));
        }
        if (EXPLICIT_NEW_SUBJECT.matcher(query).find() || !hasTopicOverlap(query, history)) {
            return new Selection(Mode.NONE, List.of(), history.size());
        }
        List<Map<String, String>> topic = topicTurns(query, history);
        return new Selection(Mode.TOPIC, topic, Math.max(0, history.size() - topic.size()));
    }

    private static List<Map<String, String>> lastPair(List<Map<String, String>> history) {
        int start = Math.max(0, history.size() - 2);
        return List.copyOf(history.subList(start, history.size()));
    }

    private static List<Map<String, String>> topicTurns(String query, List<Map<String, String>> history) {
        List<String> queryTokens = tokens(query);
        List<Map<String, String>> selected = new ArrayList<>();
        for (int i = 0; i < history.size(); i++) {
            Map<String, String> turn = history.get(i);
            if (overlap(queryTokens, tokens(turn.getOrDefault("content", "")))) {
                int start = Math.max(0, i - 1);
                int end = Math.min(history.size(), i + 2);
                for (int j = start; j < end; j++) {
                    if (!selected.contains(history.get(j))) selected.add(history.get(j));
                }
            }
        }
        if (selected.isEmpty()) return lastPair(history);
        return List.copyOf(selected.subList(Math.max(0, selected.size() - 6), selected.size()));
    }

    private static boolean hasTopicOverlap(String query, List<Map<String, String>> history) {
        List<String> queryTokens = tokens(query);
        return history.stream().map(turn -> tokens(turn.getOrDefault("content", "")))
                .anyMatch(tokens -> overlap(queryTokens, tokens));
    }

    private static List<String> tokens(String text) {
        String normalized = text == null ? "" : text.toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        for (String token : normalized.split("[^\\p{L}\\p{N}_-]+")) {
            if (token.length() >= 2 && !STOP_WORDS.contains(token)) result.add(token);
        }
        return result;
    }

    private static boolean overlap(List<String> left, List<String> right) {
        return left.stream().anyMatch(right::contains);
    }
}
