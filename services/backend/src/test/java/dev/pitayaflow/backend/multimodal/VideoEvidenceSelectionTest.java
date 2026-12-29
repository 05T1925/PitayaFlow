package dev.pitayaflow.backend.multimodal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.multimodal.TemporalVideoContext.Unit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class VideoEvidenceSelectionTest {
    @Test void overlappingBoardAndNarrationRemainIndividuallyCitable() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(contains("FROM pf_public_video"), eq("v"))).thenReturn(List.of(
                Map.of("source_version", 1L, "status", "PUBLISHED", "evidence_revision", 7L, "duration_ms", 1200L)));
        when(db.queryForList(contains("FROM pf_video_segment"), eq("v"), eq(1L))).thenReturn(List.of(
                row(1, "NARRATION", "ASR", "口述讲解"),
                row(2, "VISUAL", "OCR", "板书 MDC"),
                row(3, "VISUAL", "OCR_FAILED", "错误消息"),
                row(4, "INTERACTION", "OCR", "伪装成识别结果的弹幕"),
                row(5, "VISUAL", "KEYFRAME", "关键帧占位")));
        var service = new TemporalVideoContextService(db);
        assertThrows(ApiError.class, () -> service.evidence("v", 1L, 6L));
        TemporalVideoContext evidence = service.evidence("v", 1L, 7L);
        assertEquals(7L, evidence.coverage().get("evidence_revision"));
        assertEquals(2, evidence.units().size());
        assertEquals("ASR", VideoEvidenceSelection.rank("口述讲解", evidence.units()).getFirst().sourceKind());
        Unit board = VideoEvidenceSelection.rank("MDC", evidence.units()).getFirst();
        assertEquals("OCR", board.sourceKind());
        assertEquals(200L, board.startMs());
        assertEquals("2", board.ocrSegmentId());
    }

    private static Map<String, Object> row(int id, String type, String origin, String text) {
        return Map.of("id", id, "start_ms", id * 100L, "end_ms", 1000L,
                "source_type", type, "origin", origin, "text_content", text);
    }

    @Test void gapExpansionAddsPreviouslyUnseenEvidenceAndChaptersSpanTheWholeVideo() {
        List<Unit> all = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            all.add(new Unit("u" + i, i * 100L, i * 100L + 50L, "ASR", "单元" + i, null, ""));
        }
        var first = VideoEvidenceSelection.expand(all, List.of(), List.of());
        assertEquals(4, first.size());
        assertFalse(first.contains(all.getLast()));
        var expanded = VideoEvidenceSelection.expand(all, first, List.of(Map.of("start_ms", 1900, "end_ms", 2000)));
        assertTrue(expanded.containsAll(first));
        assertTrue(expanded.contains(all.getLast()));
        assertEquals(6, expanded.size());
        var chapters = VideoEvidenceSelection.chapters(all);
        assertEquals(8, chapters.size());
        assertEquals(all.getFirst(), chapters.getFirst());
        assertEquals(all.getLast(), chapters.getLast());
    }
}
