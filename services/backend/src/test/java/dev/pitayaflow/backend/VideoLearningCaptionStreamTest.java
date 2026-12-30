package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class VideoLearningCaptionStreamTest {
    @Test
    void captionExportPagesInOrderWithoutHoldingOneStreamingTransaction() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        PublicVideoService videos = mock(PublicVideoService.class);
        PublicVideoService.Video video = new PublicVideoService.Video(
                "video", 1L, "object", "title", "a".repeat(64), 10L, 100_000L,
                3L, "PUBLISHED", null, null);
        when(videos.visible("video")).thenReturn(video);
        when(db.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(501);
        List<Map<String, Object>> first = captionRows(0, 500);
        List<Map<String, Object>> second = captionRows(500, 1);
        when(db.queryForList(anyString(), any(Object[].class))).thenAnswer(invocation -> {
            return invocation.getArguments().length > 6 ? second : first;
        });
        TransactionTemplate transaction = new TransactionTemplate(mock(PlatformTransactionManager.class));
        VideoLearningService learning = new VideoLearningService(db, videos, transaction);

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        learning.captionsStream("video", true).writeTo(output);
        String rendered = output.toString(StandardCharsets.UTF_8);
        assertTrue(rendered.startsWith("WEBVTT\n\n"));
        assertTrue(rendered.contains("caption-0"));
        assertTrue(rendered.contains("caption-500"));
        assertTrue(rendered.indexOf("caption-0") < rendered.indexOf("caption-500"));
        assertEquals(501, rendered.lines().filter(line -> line.matches("\\d+")).count());
    }

    @Test
    void captionExportRejectsMoreThanTwentyThousandCuesBeforeWriting() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        PublicVideoService videos = mock(PublicVideoService.class);
        PublicVideoService.Video video = new PublicVideoService.Video(
                "video", 1L, "object", "title", "a".repeat(64), 10L, 100_000L,
                3L, "PUBLISHED", null, null);
        when(videos.visible("video")).thenReturn(video);
        when(db.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(20_001);
        TransactionTemplate transaction = new TransactionTemplate(mock(PlatformTransactionManager.class));
        VideoLearningService learning = new VideoLearningService(db, videos, transaction);

        ApiError error = assertThrows(ApiError.class, () -> learning.captionsStream("video", false));
        assertEquals("caption export exceeds 20000 cues", error.getReason());
    }

    private static List<Map<String, Object>> captionRows(int start, int count) {
        List<Map<String, Object>> rows = new ArrayList<>(count);
        for (int index = start; index < start + count; index++) {
            rows.add(Map.of(
                    "id", (long) index + 1,
                    "start_ms", (long) index * 100,
                    "end_ms", (long) index * 100 + 90,
                    "source_type", "NARRATION",
                    "origin", "ASR",
                    "time_precision", "EXACT",
                    "text_content", "caption-" + index));
        }
        return rows;
    }
}
