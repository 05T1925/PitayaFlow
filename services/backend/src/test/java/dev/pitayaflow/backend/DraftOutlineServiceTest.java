package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import dev.pitayaflow.backend.interview.DraftOutlineService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DraftOutlineServiceTest {
    @Test void prelabelsQuestionsAndBuildsContiguousGroups() {
        var service = new DraftOutlineService();
        var preview = service.preview(List.of(
                Map.of("id", "q1", "text", "请介绍你的方案？", "speaker_id", "0", "role", "UNKNOWN"),
                Map.of("id", "a1", "text", "我先补监控。", "speaker_id", "1", "role", "UNKNOWN")));
        assertEquals("INTERVIEWER", preview.segments().getFirst().get("suggested_role"));
        assertEquals("AUTO_PRELABEL", preview.segments().getFirst().get("confidence_label"));
        assertEquals(List.of("q1"), preview.groups().getFirst().get("question_ids"));
        assertEquals(List.of("a1"), preview.groups().getFirst().get("answer_ids"));
    }

    @Test void preservesConsecutiveInterviewerSegmentsDeepgramSpeakersAndLeadingUnknown() {
        var service = new DraftOutlineService();
        var preview = service.preview(List.of(
                Map.of("id", "u0", "text", "开场确认声音", "role", "UNKNOWN"),
                Map.of("id", "q1a", "text", "先聊聊背景", "speaker_id", "spk_0", "role", "UNKNOWN"),
                Map.of("id", "q1b", "text", "你在缓存热点上怎么处理的？", "speaker_id", "speaker_0", "role", "UNKNOWN"),
                Map.of("id", "a1", "text", "我们做了局部多级缓存。", "speaker_id", "spk_1", "role", "UNKNOWN"),
                Map.of("id", "q2", "text", "压测数据怎么验证？", "speaker_id", "spk_0", "role", "UNKNOWN"),
                Map.of("id", "a2", "text", "用 k6 测了 P95。", "speaker_id", "spk_1", "role", "UNKNOWN")));
        assertEquals("UNKNOWN", preview.segments().get(0).get("suggested_role"));
        assertEquals("INTERVIEWER", preview.segments().get(1).get("suggested_role"));
        assertEquals("INTERVIEWER", preview.segments().get(2).get("suggested_role"));
        assertEquals("ME", preview.segments().get(3).get("suggested_role"));
        assertEquals(2, preview.groups().size());
        assertEquals(List.of("u0", "q1a", "q1b"), preview.groups().get(0).get("question_ids"));
        assertEquals(List.of("a1"), preview.groups().get(0).get("answer_ids"));
        assertEquals(List.of("q2"), preview.groups().get(1).get("question_ids"));
        assertEquals(List.of("a2"), preview.groups().get(1).get("answer_ids"));
    }
}
