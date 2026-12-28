package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.pitayaflow.backend.multimodal.TemporalVideoContext;
import dev.pitayaflow.backend.multimodal.TemporalVideoContextService;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/** Focused S15 contracts that do not require a database or external media services. */
class S15MultimodalAndMicroBatchTest {
    @Test
    void cleanupReferenceProbeFailsClosedWhenDatabaseReadFails() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        ArtifactCleanupService service = new ArtifactCleanupService(db);
        Method method = ArtifactCleanupService.class.getDeclaredMethod("countActiveKeyframeReferences", String.class);
        method.setAccessible(true);
        when(db.queryForObject(anyString(), eq(Integer.class), any())).thenThrow(
                new IllegalStateException("database unavailable"));
        InvocationTargetException failure = assertThrows(
                InvocationTargetException.class, () -> method.invoke(service, "video/keyframes/frame.jpg"));
        assertTrue(failure.getCause() instanceof IllegalStateException);
        assertTrue(failure.getCause().getMessage().contains("active keyframe reference check failed"));
    }

    @Test
    void temporalContextCarriesAlignedUnitsAndCoverage() {
        TemporalVideoContext.Unit unit = new TemporalVideoContext.Unit(
                "n-1", 100L, 500L, "ASR+OCR", "正文", "/keyframe/1.jpg", "屏幕文字");
        TemporalVideoContext context = new TemporalVideoContext(
                List.of(unit), Map.of("evidence_version", 3L, "degraded", false));
        assertEquals("ASR+OCR", context.units().getFirst().sourceKind());
        assertEquals(3L, context.coverage().get("evidence_version"));
    }

    @Test
    void temporalContextRejectsInvisibleVideo() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        TemporalVideoContextService service = new TemporalVideoContextService(db);
        assertThrows(ApiError.class, () -> service.assembleContext("video-1", 7L));
    }

    @Test
    void modeSectionNamesStayDistinct() {
        dev.pitayaflow.backend.evidence.AnalysisModeRouter router = new dev.pitayaflow.backend.evidence.AnalysisModeRouter();
        assertEquals("GENERAL", router.route(null, "GENERAL").mode().name());
        assertEquals("STUDY", router.route(null, "STUDY").mode().name());
        assertEquals("AUDIT", router.route(null, "AUDIT").mode().name());
        assertEquals("CREATOR", router.route(null, "CREATOR").mode().name());
    }

    @Test
    void microBatchEnqueueCreatesPendingIdempotentEntry() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(anyString(), eq("video-1")))
                .thenReturn(List.of(Map.of("status", "PUBLISHED", "source_version", 3L, "duration_ms", 10_000L)));
        when(db.queryForObject(anyString(), eq(Integer.class))).thenReturn(0);
        String[] capturedDigest = new String[1];
        when(db.batchUpdate(org.mockito.ArgumentMatchers.contains("INSERT INTO pf_danmu_ingest"),
                org.mockito.ArgumentMatchers.<List<Object[]>>any())).thenAnswer(inv -> {
            List<Object[]> rows = inv.getArgument(1);
            capturedDigest[0] = String.valueOf(rows.getFirst()[4]);
            return new int[] {1};
        });
        when(db.queryForList(org.mockito.ArgumentMatchers.contains("FROM pf_danmu_ingest"), any(Object[].class)))
                .thenAnswer(inv -> capturedDigest[0] == null
                        ? List.of()
                        : List.of(Map.of(
                                "ingest_id", 17L,
                                "client_event_id", "123e4567-e89b-12d3-a456-426614174000",
                                "payload_digest", capturedDigest[0],
                                "status", "PENDING")));
        when(db.queryForObject(anyString(), eq(Long.class))).thenReturn(17L);
        TransactionTemplate transaction = passThroughTransaction();
        DanmuMicroBatchService service = new DanmuMicroBatchService(db, transaction);
        Map<String, Object> result = service.enqueue(
                "video-1", 9L, 3L, 800L, "一个问题？", "123e4567-e89b-12d3-a456-426614174000", null, null);
        assertEquals("PENDING", result.get("status"));
        assertEquals(17L, result.get("ingest_id"));
    }

    @Test
    void feedbackCommentsSplitIntoChineseTopicClusters() throws Exception {
        Method method = CommentWatchService.class.getDeclaredMethod(
                "buildCommentQuestionCluster", List.class, List.class);
        method.setAccessible(true);
        List<Map<String, Object>> rows = List.of(
                Map.of("id", "c-1", "author_id", 1L, "body", "为什么会出现这个错误？"),
                Map.of("id", "c-2", "author_id", 2L, "body", "这个步骤应该怎么操作？"));
        List<Map<String, Object>> clusters = new ArrayList<>();
        method.invoke(null, rows, clusters);
        assertEquals(2, clusters.size());
        assertTrue(clusters.stream().allMatch(cluster -> cluster.get("topic") != null));
    }

    @Test
    void malformedFeedbackJsonReturnsCorruptStatus() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(anyString(), eq("video-1"), eq(9L)))
                .thenReturn(List.of(Map.of("id", "video-1", "owner_id", 9L, "title", "标题",
                        "source_version", 3L, "feedback_revision", 2L, "duration_ms", 1000L,
                        "status", "PUBLISHED")));
        when(db.queryForList(anyString(), eq(9L), eq("video-1"), eq(3L), eq(2L)))
                .thenReturn(List.of(Map.of("id", "report-1", "video_id", "video-1", "author_id", 9L,
                        "source_version", 3L, "total_danmu", 1, "total_comments", 1,
                        "question_clusters_json", "{broken", "summary_markdown", "摘要")));
        CommentWatchService service = new CommentWatchService(
                db, passThroughTransaction(), new ObjectMapper(),
                new CommentWatchFastPath(new CommentWatchGuard()));
        assertEquals("CORRUPT", service.latestFeedbackReport(9L, "video-1").get("status"));
    }

    @SuppressWarnings("unchecked")
    private static TransactionTemplate passThroughTransaction() {
        TransactionTemplate transaction = mock(TransactionTemplate.class);
        when(transaction.execute(any(TransactionCallback.class))).thenAnswer(invocation -> {
            TransactionCallback<Object> callback = invocation.getArgument(0);
            return callback.doInTransaction(null);
        });
        return transaction;
    }
}
