package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.community.CommunityController;
import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import dev.pitayaflow.backend.watch.CommentWatchService;
import java.util.Map;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;

final class S22ContractTest {
    @Test
    void reconnectCursorAndEventIdAreVersionBound() {
        CommunityController.DanmuCursor cursor = CommunityController.parseCursor("v3:12000:42");
        assertEquals(3L, cursor.version());
        assertEquals(12000L, cursor.playbackMs());
        assertEquals(42L, cursor.danmuId());
        assertNull(CommunityController.parseCursor("v2:bad:42"));
        assertEquals("v3:12000:42", DanmuRoomBroadcaster.eventId(Map.of(
                "source_version", 3L, "playback_ms", 12000L, "danmu_id", 42L)));
    }

    @Test
    void commentRevisionKeySeparatesRootCountGenerations() {
        CommunityReadCache cache = new CommunityReadCache(null, null, null);
        assertEquals("pf:comments:v2:video:v1:cr7:root-count",
                cache.commentRootCountKey("video", 1L, 7L));
        assertEquals("pf:comments:v2:video:v2:cr7:root-count",
                cache.commentRootCountKey("video", 2L, 7L));
        assertEquals("pf:comments:v2:video:v1:cr8:active-count",
                cache.commentActiveCountKey("video", 1L, 8L));
    }

    @Test
    void feedbackCountLayersShareOneSnapshotContract() {
        Map<String, Integer> counts = Map.of(
                "raw_danmu_count", 10, "eligible_danmu_count", 8, "selected_danmu_count", 5,
                "raw_comment_count", 6, "eligible_comment_count", 4, "selected_comment_count", 3);
        Map<String, Object> report = new LinkedHashMap<>();
        CommentWatchService.applyFeedbackCountViews(report, counts);
        assertEquals(Map.of("danmu", 10, "comment", 6), report.get("raw_counts"));
        assertEquals(Map.of("danmu", 8, "comment", 4), report.get("filtered_counts"));
        assertEquals(Map.of("danmu", 5, "comment", 3), report.get("selected_counts"));
    }
}
