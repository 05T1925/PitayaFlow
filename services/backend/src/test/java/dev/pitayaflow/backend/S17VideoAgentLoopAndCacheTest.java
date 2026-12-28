package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.multimodal.TemporalVideoContext;
import dev.pitayaflow.backend.multimodal.TemporalVideoContextService;
import dev.pitayaflow.backend.visual.VideoVisualPipelineService;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** S17 contracts for isolation, provenance, bounded routing and versioned cache keys. */
class S17VideoAgentLoopAndCacheTest {
    @Test
    void autoRouteCoversFourRolesAndRejectsUnknownMode() {
        AnalysisModeRouter router = new AnalysisModeRouter();
        assertEquals("STUDY", router.route("请生成复习题和考点", "AUTO").mode().name());
        assertEquals("AUDIT", router.route("核查这段内容有没有矛盾", "AUTO").mode().name());
        assertEquals("CREATOR", router.route("分析节奏和完播率", "AUTO").mode().name());
        assertEquals("GENERAL", router.route("概括视频", "AUTO").mode().name());
        assertThrows(ApiError.class, () -> router.route("目标", "UNKNOWN"));
    }

    @Test
    void manualNarrationIsNotAsrAndCoverageNamesEverySourceCount() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(anyString(), eq("video-1"))).thenReturn(List.of(
                Map.of("owner_id", 7L, "source_version", 2L, "evidence_revision", 3L,
                        "duration_ms", 60_000L, "status", "PUBLISHED")));
        when(db.queryForList(anyString(), eq("video-1"), eq(2L)))
                .thenReturn(List.of(
                        Map.of("id", 1L, "start_ms", 0L, "end_ms", 1_000L,
                                "source_type", "NARRATION", "text_content", "手工讲解",
                                "origin", "SYNTHETIC_SCRIPT", "thumbnail_object_key", ""),
                        Map.of("id", 2L, "start_ms", 1_000L, "end_ms", 2_000L,
                                "source_type", "NARRATION", "text_content", "真实转写",
                                "origin", "ASR", "thumbnail_object_key", "")));
        TemporalVideoContext context = new TemporalVideoContextService(db).assembleContext("video-1", 9L);
        assertEquals("MANUAL_NARRATION", context.units().getFirst().sourceKind());
        assertEquals(1, context.coverage().get("manual_narration_count"));
        assertEquals(1, context.coverage().get("asr_segment_count"));
    }

    @Test
    void versionedKeysPreventOldCommentAndDanmuLoadsFromRefillingCurrentData() {
        CommunityReadCache cache = new CommunityReadCache(null, null, null);
        assertEquals("pf:comments:v2:video-1:cr4:latest", cache.commentKey("video-1", 4L, "latest"));
        assertEquals("pf:danmu:win:v1:video-1:v2:r9:100:12:20",
                cache.danmuWindowKey("video-1", 2L, 9L, 100L, 12L, 20));
        assertFalse(cache.danmuListKey("video-1", 2L, 9L, 20).contains("cr4"));
    }

    @Test
    void candidateFrameKeepsTimestampWhenThumbnailIsReused() {
        VideoVisualPipelineService.CandidateFrame frame =
                new VideoVisualPipelineService.CandidateFrame(-1, 30_000L, Path.of("frame.jpg"), true);
        assertTrue(frame.dedupReusedVisual());
        assertEquals(30_000L, frame.timestampMs());
    }

    @Test
    void routeReasonFallsBackToGeneralForUnmatchedAutoGoal() {
        AnalysisModeRouter.RouteDecision route = new AnalysisModeRouter().route("普通总结", "AUTO");
        assertEquals("GENERAL", route.mode().name());
        assertEquals("DEFAULT", route.matchedBy());
    }
}
