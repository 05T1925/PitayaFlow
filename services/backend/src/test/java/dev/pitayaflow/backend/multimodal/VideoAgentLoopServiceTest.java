package dev.pitayaflow.backend.multimodal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

class VideoAgentLoopServiceTest {
    @Test
    void markFailedRetriesAndExposesPersistenceFailure() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        RuntimeException first = new RuntimeException("first database failure");
        RuntimeException second = new RuntimeException("second database failure");
        when(db.update(anyString(), anyString())).thenThrow(first).thenThrow(second);
        VideoAgentLoopService service = new VideoAgentLoopService(
                db, mock(TransactionTemplate.class), new ObjectMapper(), mock(AnalysisModeRouter.class),
                mock(TemporalVideoContextService.class), mock(VideoModeReportService.class),
                mock(EvidenceVerificationService.class));
        RuntimeException original = new RuntimeException("analysis failed");

        Method markFailed = VideoAgentLoopService.class.getDeclaredMethod(
                "markFailed", String.class, String.class, RuntimeException.class);
        markFailed.setAccessible(true);
        markFailed.invoke(service, "run-1", "video-1", original);

        verify(db, org.mockito.Mockito.times(2)).update(anyString(), anyString());
        assertEquals(1L, service.markFailedPersistenceFailures());
        assertSame(second, original.getSuppressed()[0]);
    }
}
