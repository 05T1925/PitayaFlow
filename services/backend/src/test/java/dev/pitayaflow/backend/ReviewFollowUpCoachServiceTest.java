package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.interview.ReviewFollowUpCoachService;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReviewFollowUpCoachServiceTest {
    @Test void deterministicFallbackIsExplicitlyAiLabeled() throws Exception {
        var question = new ObjectMapper().readTree("{\"gaps\":[\"压测口径\"]}");
        var result = new ReviewFollowUpCoachService().coach(question, "先补监控", List.of());
        assertEquals("DETERMINISTIC_COACH", result.get("generation_mode"));
        assertEquals("AI_SUGGESTION", result.get("ai_label"));
        assertEquals("AI 诊断建议仅供参考，不代表客观事实或录音评分", result.get("disclaimer"));
        assertEquals(1, result.get("turn_index"));
    }

    @Test void exportBodyRendersStructuredCoveredPointsAndTrackBDiagnosis() throws Exception {
        var report = new ObjectMapper().readTree("""
                {
                  "report_schema": 8,
                  "source_id": "src-1",
                  "source_revision": 1,
                  "source_sha256": "abc",
                  "outline_revision": 1,
                  "selection_revision": 0,
                  "status_source": "server_rule",
                  "synthetic_model": true,
                  "materials": [],
                  "degradations": [],
                  "practice_input": [],
                  "unassigned_refs": [],
                  "provenance": {"disclosure": "测试披露"},
                  "questions": [{
                    "id": "q-1",
                    "status": "answered",
                    "question_refs": [{"segment_id": "s-q1", "start_ms": 0, "end_ms": 1000, "text": "怎么处理热点？", "role": "INTERVIEWER"}],
                    "answer_refs": [{"segment_id": "s-a1", "start_ms": 1200, "end_ms": 4000, "text": "我们加了本地缓存与限流。", "role": "ME"}],
                    "covered_points": [{"summary": "原回答提及：本地缓存与限流", "segment_id": "s-a1", "quote": "我们加了本地缓存与限流。"}],
                    "gaps": ["缺少定量指标"],
                    "advice": "补齐 QPS 与延迟数据",
                    "reason": "核心机制已覆盖",
                    "quality_diagnosis": {
                      "ai_label": "AI_SUGGESTION",
                      "disclaimer": "AI 诊断建议仅供参考，不代表客观事实或录音评分",
                      "question_intent": "考察高并发热点治理",
                      "relevance_flag": "ON_TOPIC",
                      "technical_risks": ["本地缓存一致性窗口未交代"],
                      "star_gaps": ["Result 缺少线上收益数据"],
                      "diagnostic_tier": "NEEDS_DEPTH"
                    },
                    "practice_card": {
                      "goal": "补定量验证",
                      "evidence_gap": "缺少指标",
                      "next_step": "补充压测结论",
                      "to_verify": ["缓存失效策略"],
                      "follow_up": "命中率下降怎么兜底？",
                      "reference_answer": "待核查",
                      "practice_kind": "evidence"
                    },
                    "revised_answer": "待核查"
                  }]
                }
                """);
        String exported = QuestionReviewService.exportBody("m-1", "t-1", report, false, null);
        assertTrue(exported.contains("已覆盖：原回答提及：本地缓存与限流 [s-a1]；"));
        assertTrue(exported.contains("轨 B AI 诊断建议（非客观事实评分）："));
        assertTrue(exported.contains("考察意图：考察高并发热点治理"));
        assertTrue(exported.contains("诊断分档：NEEDS_DEPTH"));
    }
}
