package dev.pitayaflow.backend.interview;

import com.fasterxml.jackson.databind.JsonNode;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/** Track B follow-up coach with guarded personal-memory background and deterministic fallback. */
@Service
public final class ReviewFollowUpCoachService {
    public static final String AI_LABEL = "AI_SUGGESTION";
    public static final String DISCLAIMER = "AI 诊断建议仅供参考，不代表客观事实或录音评分";
    private static final int MAX_MEMORY_BYTES = 1024;
    @Nullable private final ReviewFollowUpModelGateway model;
    @Nullable private final PersonalMemoryService personalMemory;

    public ReviewFollowUpCoachService() { this(null, null); }

    public ReviewFollowUpCoachService(@Nullable ReviewFollowUpModelGateway model) { this(model, null); }

    @Autowired
    public ReviewFollowUpCoachService(
            @Nullable ReviewFollowUpModelGateway model,
            @Nullable PersonalMemoryService personalMemory) {
        this.model = model;
        this.personalMemory = personalMemory;
    }

    public Map<String, Object> coach(JsonNode question, String answer, List<Map<String, Object>> history) {
        return coach(0L, question, answer, history);
    }

    public Map<String, Object> coach(long ownerId, JsonNode question, String answer, List<Map<String, Object>> history) {
        int turn = Math.min(4, history == null ? 0 : history.size()) + 1;
        List<PersonalMemoryService.RecalledMemory> memories = List.of();
        if (personalMemory != null && ownerId > 0) {
            StringBuilder queryBuilder = new StringBuilder();
            if (question != null) {
                question.path("question_refs").forEach(ref -> {
                    String txt = ref.path("text").asText("");
                    if (!txt.isBlank()) {
                        queryBuilder.append(txt).append(' ');
                    }
                });
                question.path("gaps").forEach(gap -> {
                    String g = gap.asText("");
                    if (!g.isBlank()) {
                        queryBuilder.append(g).append(' ');
                    }
                });
                if (queryBuilder.isEmpty()) {
                    queryBuilder.append(question.path("id").asText("")).append(' ');
                }
            }
            if (answer != null && !answer.isBlank()) {
                queryBuilder.append(answer);
            }
            memories = personalMemory.recallActiveByQuery(ownerId, queryBuilder.toString().trim(), MAX_MEMORY_BYTES);
        }
        if (model != null) {
            Map<String, Object> generated = model.generate(ownerId, question, answer, history, memories);
            if (!generated.isEmpty()) {
                generated = new LinkedHashMap<>(generated);
                generated.put("ai_label", AI_LABEL);
                generated.put("disclaimer", DISCLAIMER);
                generated.put("turn_index", turn);
                generated.put("answer_length", answer == null ? 0 : answer.length());
                generated.put("personal_memory_count", memories.size());
                return generated;
            }
        }
        List<String> gaps = new ArrayList<>();
        if (question != null) question.path("gaps").forEach(item -> gaps.add(item.asText()));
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
        result.put("personal_memory_count", memories.size());
        return result;
    }
}
