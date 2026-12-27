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
        String secondGap = gaps.size() > 1 ? gaps.get(1) : firstGap;
        int answerLen = answer == null ? 0 : answer.trim().length();
        String memoryHint = memories.isEmpty() ? "" : ("（结合你记录的偏好/目标：" + memories.getFirst().content() + "）");
        String nextFollowUp = switch (turn) {
            case 1 -> "【第 1 轮 · 原话核对】请结合原题与录音句段，先补齐核心缺口：" + firstGap + "。" + memoryHint;
            case 2 -> "【第 2 轮 · 量化与边界】如果面试官继续追问「" + secondGap + "」，请给出具体可验证的量化指标、适用前提或容量边界。";
            case 3 -> "【第 3 轮 · 故障与取舍】假设线上出现高并发抖动或下游超时，你的方案在一致性、延迟与成本之间如何取舍？";
            default -> "【第 " + turn + " 轮 · 结构收口】请用 3 句话按「背景痛点 → 关键方案 → 可量化结果」完成最终复述。";
        };
        List<String> points = new ArrayList<>();
        if (answerLen < 25) {
            points.add("当前回答较短（" + answerLen + " 字），建议按 STAR 补齐具体场景与个人动作");
        } else {
            points.add("先锚定原题问题边界与真实录音片段");
        }
        points.add(turn >= 2 ? "明确量化收益（延迟/吞吐/错误率）或边界条件" : "给出可回听的原话或时间段佐证");
        points.add(memories.isEmpty() ? "说明方案局限性与线上验证方式" : "对齐个人目标记忆：" + memories.getFirst().content());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("generation_mode", "DETERMINISTIC_COACH");
        result.put("ai_label", AI_LABEL);
        result.put("disclaimer", DISCLAIMER);
        result.put("next_follow_up", nextFollowUp);
        result.put("coaching_points", List.copyOf(points));
        result.put("evidence_warnings", gaps.isEmpty() ? List.of("本轮没有新的录音证据，回答仍需回听核对") : gaps);
        result.put("turn_index", turn);
        result.put("answer_length", answerLen);
        result.put("personal_memory_count", memories.size());
        return result;
    }
}
