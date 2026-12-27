package dev.pitayaflow.backend.interview;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

/** Deterministic speaker pre-label and contiguous question/answer outline proposal. */
@Service
public final class DraftOutlineService {
    public record Preview(List<Map<String, Object>> segments, List<Map<String, Object>> groups) {}

    public Preview preview(List<Map<String, Object>> input) {
        List<Map<String, Object>> segments = new ArrayList<>();
        for (Map<String, Object> source : input) {
            Map<String, Object> item = new LinkedHashMap<>(source);
            String role = suggestRole(source);
            item.put("suggested_role", role);
            item.put("auto_suggested", true);
            item.put("confidence_label", "AUTO_PRELABEL");
            segments.add(item);
        }
        List<Map<String, Object>> groups = new ArrayList<>();
        Map<String, Object> current = null;
        for (Map<String, Object> segment : segments) {
            String role = String.valueOf(segment.get("suggested_role"));
            String id = String.valueOf(segment.get("id"));
            if ("INTERVIEWER".equals(role)) {
                if (current != null && !((List<?>) current.get("answer_ids")).isEmpty()) {
                    groups.add(current);
                    current = null;
                }
                if (current == null) current = group(groups.size() + 1);
                ((List<String>) current.get("question_ids")).add(id);
            } else if ("ME".equals(role)) {
                if (current != null) ((List<String>) current.get("answer_ids")).add(id);
            } else {
                if (current == null) {
                    current = group(groups.size() + 1);
                    ((List<String>) current.get("question_ids")).add(id);
                } else if (((List<?>) current.get("answer_ids")).isEmpty()) {
                    ((List<String>) current.get("question_ids")).add(id);
                } else {
                    ((List<String>) current.get("answer_ids")).add(id);
                }
            }
        }
        if (current != null) groups.add(current);
        return new Preview(List.copyOf(segments), List.copyOf(groups));
    }

    private static Map<String, Object> group(int index) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", "draft-q-" + index);
        value.put("parent_id", null);
        value.put("question_ids", new ArrayList<String>());
        value.put("answer_ids", new ArrayList<String>());
        return value;
    }

    public static String suggestRole(Map<String, Object> segment) {
        Object explicit = segment.get("role");
        if ("INTERVIEWER".equals(explicit) || "ME".equals(explicit)) return String.valueOf(explicit);
        String text = String.valueOf(segment.getOrDefault("text", "")).trim();
        if (text.endsWith("？") || text.endsWith("?") || text.matches(".*(请介绍|如何|为什么|谈谈|能否|是否|请说).*")) {
            return "INTERVIEWER";
        }
        Object speaker = segment.get("speaker_id");
        if (speaker != null && String.valueOf(speaker).matches("(?i)(0|spk[_-]?0|speaker[_-]?0|interviewer|host|a)")) return "INTERVIEWER";
        if (speaker != null) return "ME";
        return "UNKNOWN";
    }
}
