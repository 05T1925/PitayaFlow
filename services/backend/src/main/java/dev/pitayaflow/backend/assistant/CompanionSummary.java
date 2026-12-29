package dev.pitayaflow.backend.assistant;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Only complete, contiguous pairs advance the checkpoint. Read the bounded excerpts from
 * durable turns each time so a truncated previous summary cannot lose the original topic. */
final class CompanionSummary {
    private static final int EARLY = 2;
    private static final int RECENT = 5;
    static final String SAFE_CONTENT = "CASE WHEN role='user' OR (memory_refs_json='[]' "
            + "AND intent NOT IN ('MEMORY_RECALL','INTERVIEW_COACH','WEAKNESS_TO_COURSE','LEARNING_CARDS',"
            + "'CREATOR_INSIGHTS','COMPARE_VIDEOS') AND generation_mode<>'MODEL_SYNTHESIS') "
            + "THEN content ELSE '该轮涉及个人资料或生成内容，需重新核实' END AS content";

    private CompanionSummary() {}

    record Pair(int round, String question, String answer) {}
    record Checkpoint(String text, int through) {}

    static List<Pair> contiguous(List<Map<String, Object>> rows, int through) {
        if (through < 0 || through % 2 != 0) return List.of();
        List<Pair> result = new ArrayList<>();
        for (int i = 0; i + 1 < rows.size(); i += 2) {
            Map<String, Object> q = rows.get(i);
            Map<String, Object> a = rows.get(i + 1);
            int seq = through + i + 1;
            if (!valid(q, seq, "user") || !valid(a, seq + 1, "assistant")) break;
            result.add(new Pair((seq + 1) / 2, (String) q.get("content"), (String) a.get("content")));
        }
        return List.copyOf(result);
    }

    private static boolean valid(Map<String, Object> row, int seq, String role) {
        return role.equals(row.get("role")) && row.get("turn_seq") instanceof Number n && n.intValue() == seq
                && row.get("content") instanceof String text && !text.isBlank();
    }

    /** The retained pairs are selected by ordinal, never by parsing user-controlled delimiters. */
    static Optional<Checkpoint> summarize(List<Map<String, Object>> rows, int through) {
        int rounds = through / 2;
        if (rounds < 1 || through % 2 != 0) return Optional.empty();
        int head = Math.min(EARLY, rounds);
        int tail = Math.min(RECENT, rounds - head);
        if (rows.size() != 2 * (head + tail)) return Optional.empty();
        List<Pair> first = contiguous(rows.subList(0, head * 2), 0);
        List<Pair> last = contiguous(rows.subList(head * 2, rows.size()), through - tail * 2);
        if (first.size() != head || last.size() != tail) return Optional.empty();
        StringBuilder text = new StringBuilder("早期对话摘录（截至第 ").append(rounds).append(" 轮）");
        append(text, first);
        if (head + tail < rounds) text.append(" …中间 ").append(rounds - head - tail).append(" 轮已省略… ");
        append(text, last);
        return Optional.of(new Checkpoint(text.toString(), through));
    }

    private static void append(StringBuilder text, List<Pair> pairs) {
        for (Pair pair : pairs) {
            text.append("[").append(pair.round()).append("] 问「").append(clip(pair.question(), 36))
                    .append("」→ 答「").append(clip(pair.answer(), 48)).append("」 ");
        }
    }

    private static String clip(String text, int limit) {
        if (text.length() <= limit) return text;
        int end = Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit;
        return text.substring(0, end) + "…";
    }
}
