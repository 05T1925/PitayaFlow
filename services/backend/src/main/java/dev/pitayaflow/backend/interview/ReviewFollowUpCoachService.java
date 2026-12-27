package dev.pitayaflow.backend.interview;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.lang.Nullable;

/** Deterministic Track B coach fallback. Model adapters can replace the text later. */
@Service
public final class ReviewFollowUpCoachService {
    public static final String AI_LABEL = "AI_SUGGESTION";
    public static final String DISCLAIMER = "AI 诊断建议仅供参考，不代表客观事实或录音评分";
    @Nullable private final ReviewFollowUpModelGateway model;

    public ReviewFollowUpCoachService() { this(null); }

    @org.springframework.beans.factory.annotation.Autowired
    public ReviewFollowUpCoachService(@Nullable ReviewFollowUpModelGateway model) { this.model = model; }

    public Map<String, Object> coach(JsonNode question, String answer, List<Map<String, Object>> history) {
        return coach(0L, question, answer, history);
    }

    public Map<String, Object> coach(long ownerId, JsonNode question, String answer, List<Map<String, Object>> history) {
        int turn = Math.min(4, history == null ? 0 : history.size()) + 1;
        if (model != null) {
            Map<String, Object> generated = model.generate(ownerId, question, answer, history);
            if (!generated.isEmpty()) {
                generated = new LinkedHashMap<>(generated);
                generated.put("ai_label", AI_LABEL);
                generated.put("disclaimer", DISCLAIMER);
                generated.put("turn_index", turn);
                generated.put("answer_length", answer == null ? 0 : answer.length());
                return generated;
            }
        }
        List<String> gaps = new ArrayList<>();
        question.path("gaps").forEach(item -> gaps.add(item.asText()));
        String firstGap = gaps.isEmpty() ? "补充一条可核查的结果或取舍依据" : gaps.getFirst();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("generation_mode", "DETERMINISTIC_COACH");
        result.put("ai_label", AI_LABEL);
        result.put("disclaimer", DISCLAIMER);
        result.put("next_follow_up", "请结合原题和录音中的具体句段，说明" + firstGap + "。");
        result.put("coaching_points", List.of("先回答问题边界", "给出可回听的原话或时间段", "说明限制条件和验证方式"));
        result.put("evidence_warnings", gaps.isEmpty() ? List.of("本轮没有新的录音证据，回答仍需回听核对") : gaps);
        result.put("turn_index", turn);
        result.put("answer_length", answer == null ? 0 : answer.length());
        return result;
    }
}
