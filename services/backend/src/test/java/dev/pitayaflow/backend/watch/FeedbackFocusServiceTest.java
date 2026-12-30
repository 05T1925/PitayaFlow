package dev.pitayaflow.backend.watch;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Offline unit and parity tests for {@link FeedbackFocusService} and the creator feedback-focus
 * endpoint on {@link CommentWatchController}.
 */
class FeedbackFocusServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<Map<String, Object>>> LIST_OF_MAPS = new TypeReference<>() {};

    private static JsonNode loadEvalDataset() throws IOException {
        Path path = Path.of("../../evals/watch/feedback-focus-12.json");
        if (!Files.isRegularFile(path)) {
            path = Path.of("evals/watch/feedback-focus-12.json");
        }
        assertTrue(Files.isRegularFile(path), "feedback-focus-12.json must exist at " + path.toAbsolutePath());
        return JSON.readTree(path.toFile());
    }

    @Test
    void timecodeParsingSupportsBracketsMinutesHoursAndRejectsInvalidOrOutOfRange() {
        assertEquals(260_000L, FeedbackFocusService.parseTimecodeMs("[04:20] 这里有误判吗", 900_000L));
        assertEquals(275_000L, FeedbackFocusService.parseTimecodeMs("请看 04:35 处的推导", 900_000L));
        assertEquals(245_000L, FeedbackFocusService.parseTimecodeMs("4:05 参数配置", 900_000L));
        assertEquals(4_360_000L, FeedbackFocusService.parseTimecodeMs("[1:12:40] InstallSnapshot", 5_400_000L));
        assertEquals(3_723_000L, FeedbackFocusService.parseTimecodeMs("01:02:03 附近", 5_400_000L));

        assertNull(FeedbackFocusService.parseTimecodeMs("2:30:00 超过视频总时长", 5_400_000L));
        assertNull(FeedbackFocusService.parseTimecodeMs("12:65 非法秒数", 900_000L));
        assertNull(FeedbackFocusService.parseTimecodeMs("1:75:10 非法分钟", 5_400_000L));
        assertNull(FeedbackFocusService.parseTimecodeMs("监听地址 127.0.0.1:53 正常", 900_000L));
        assertNull(FeedbackFocusService.parseTimecodeMs("没有时间码的普通提问", 900_000L));
        assertNull(FeedbackFocusService.parseTimecodeMs("[01:00]", 0L));

        assertEquals("04:20", FeedbackFocusService.formatClock(260_000L));
        assertEquals("1:12:40", FeedbackFocusService.formatClock(4_360_000L));
    }

    @Test
    @SuppressWarnings("unchecked")
    void lowLikeReplyPullsRootThreadSplitsUnanchoredAndBlocksNonAuthoritativeSegments() {
        List<Map<String, Object>> comments = new ArrayList<>();
        // High-like chatter that fills default budget
        for (int i = 0; i < 8; i++) {
            Map<String, Object> noise = new LinkedHashMap<>();
            noise.put("id", "noise-" + i);
            noise.put("author_id", 2000L + i);
            noise.put("parent_id", null);
            noise.put("root_id", "noise-" + i);
            noise.put("like_count", 300 - i * 10);
            noise.put("status", "ACTIVE");
            noise.put("created_at", "2026-12-20T08:0" + i + ":00Z");
            noise.put("body", "老师讲得太棒了！".repeat(22) + (i % 3 == 0 ? "报错异常排查" : "怎么学习步骤为什么原因"));
            comments.add(noise);
        }
        // Creator self comment containing all query keywords -> MUST be excluded
        comments.add(commentRow("owner-c", 10L, null, "owner-c", 500, "ACTIVE",
                "[05:00] 作者补充：连接池泄漏与 wait_timeout 参数配置"));
        // Root comment without keywords, child reply hits query with timestamp
        comments.add(commentRow("root-1", 3001L, null, "root-1", 2, "ACTIVE",
                "跟着第五分钟实战跑了一遍，楼下补充现象。"));
        comments.add(commentRow("reply-1", 3002L, "root-1", "root-1", 1, "ACTIVE",
                "[05:08] 连接池泄漏导致空闲连接被 wait_timeout 断开怎么保活？"));
        comments.add(commentRow("reply-2", 3003L, "root-1", "root-1", 0, "ACTIVE",
                "同问连接池泄漏排查参数，wait_timeout 设多长合适？"));
        comments.add(commentRow("reply-3", 3004L, "root-1", "root-1", 3, "ACTIVE",
                "插眼等老师回复。"));
        comments.add(commentRow("reply-4", 3005L, "root-1", "root-1", 1, "ACTIVE",
                "顶一下这楼。"));
        // Unanchored plain comment without timestamp
        comments.add(commentRow("unanchored-1", 3006L, null, "unanchored-1", 0, "ACTIVE",
                "数据库连接池泄漏和 wait_timeout 超时报错有没有推荐的检测参数？"));

        List<Map<String, Object>> segments = List.of(
                segmentRow(1L, 300_000L, 320_000L, "INTERACTION", "INTERACTION", "连接池泄漏互动猜想"),
                segmentRow(2L, 301_000L, 321_000L, "INTERACTION", "DANMU", "弹幕：wait_timeout"),
                segmentRow(3L, 302_000L, 322_000L, "VISUAL", "KEYFRAME", "关键帧占位"),
                segmentRow(4L, 303_000L, 323_000L, "VISUAL", "OCR_FAILED", "OCR失败"),
                segmentRow(5L, 304_000L, 324_000L, "VISUAL", "OCR_EMPTY", "OCR空"),
                segmentRow(6L, 298_000L, 325_000L, "NARRATION", "ASR",
                        "五分零八秒这里演示数据库连接池泄漏排查与 wait_timeout 心跳保活设置。"),
                segmentRow(7L, 305_000L, 320_000L, "VISUAL", "OCR",
                        "maxLifetime < wait_timeout 防止服务端先断开连接"));

        Map<String, Map<String, Object>> watchItems = Map.of(
                "reply-1", Map.of(
                        "id", "wi-reply-1",
                        "comment_id", "reply-1",
                        "lane", "NEEDS_REPLY",
                        "primary_reason", "AUDIENCE_QUESTION",
                        "draft_source", "LLM_DRAFT",
                        "status", "PENDING"),
                "unanchored-1", Map.of(
                        "id", "wi-unanchored-1",
                        "comment_id", "unanchored-1",
                        "lane", "NEEDS_REPLY",
                        "primary_reason", "AUDIENCE_QUESTION",
                        "draft_source", "TEMPLATE_FALLBACK",
                        "status", "PENDING"));

        Map<String, Object> result = FeedbackFocusService.selectFocusedFromMaterials(
                "vid-pool", 10L, 2L, 5L, "snap-1", 600_000L,
                "连接池泄漏 wait_timeout", 1600, 10,
                comments, List.of(), segments, watchItems);

        assertEquals(FeedbackFocusService.AUDIENCE_DISCLAIMER, result.get("audience_disclaimer"));
        assertEquals(1600, result.get("budget_chars"));
        assertEquals(400, result.get("focus_budget_chars"));

        List<Map<String, Object>> focusedThreads = (List<Map<String, Object>>) result.get("focused_threads");
        List<Map<String, Object>> unanchored = (List<Map<String, Object>>) result.get("unanchored_comments");
        Map<String, Object> counts = (Map<String, Object>) result.get("counts");

        assertEquals(1, focusedThreads.size());
        assertEquals(1, unanchored.size());
        assertEquals(1, counts.get("missing_timestamp_comments"));
        assertEquals(0.0, counts.get("duplicate_ratio"));
        assertEquals(comments.size(), counts.get("raw_comments"));
        assertEquals(comments.size() - 1, counts.get("eligible_comments"));

        Map<String, Object> thread = focusedThreads.getFirst();
        assertEquals("root-1", thread.get("root_comment_id"));
        assertEquals("reply-1", thread.get("matched_comment_id"));
        assertEquals("REPLY_KEYWORD_MATCH_WITH_ROOT_CONTEXT", thread.get("recall_reason"));
        assertEquals(308_000L, thread.get("time_anchor_ms"));
        assertEquals("05:08", thread.get("timestamp_label"));
        assertEquals("wi-reply-1", thread.get("watch_item_id"));
        assertEquals("NEEDS_REPLY", thread.get("watch_lane"));
        assertEquals("LLM_DRAFT", thread.get("watch_draft_source"));

        List<Map<String, Object>> replies = (List<Map<String, Object>>) thread.get("replies");
        assertTrue(replies.size() <= FeedbackFocusService.MAX_REPLIES_PER_THREAD);
        assertTrue(replies.stream().anyMatch(r -> "reply-1".equals(r.get("comment_id"))));
        assertTrue(replies.stream().anyMatch(r -> "reply-2".equals(r.get("comment_id"))));

        List<Map<String, Object>> threadLinks = (List<Map<String, Object>>) thread.get("segment_links");
        assertFalse(threadLinks.isEmpty());
        for (Map<String, Object> link : threadLinks) {
            long segId = ((Number) link.get("segment_id")).longValue();
            assertTrue(segId == 6L || segId == 7L, "Non-authoritative segment leaked: " + segId);
            assertEquals(FeedbackFocusService.MATCH_TIMELINE_ALIGNED, link.get("match_mode"));
            assertEquals(false, link.get("confirm_required"));
        }

        Map<String, Object> unanchoredEntry = unanchored.getFirst();
        assertEquals("unanchored-1", unanchoredEntry.get("root_comment_id"));
        assertNull(unanchoredEntry.get("time_anchor_ms"));
        assertEquals(FeedbackFocusService.ANCHOR_NONE, unanchoredEntry.get("anchor_source"));
        assertEquals("wi-unanchored-1", unanchoredEntry.get("watch_item_id"));
        List<Map<String, Object>> candidateLinks = (List<Map<String, Object>>) unanchoredEntry.get("segment_links");
        assertFalse(candidateLinks.isEmpty());
        for (Map<String, Object> link : candidateLinks) {
            long segId = ((Number) link.get("segment_id")).longValue();
            assertTrue(segId == 6L || segId == 7L, "Non-authoritative segment leaked: " + segId);
            assertEquals(FeedbackFocusService.MATCH_KEYWORD_CANDIDATE, link.get("match_mode"));
            assertEquals(true, link.get("confirm_required"));
            assertNull(link.get("distance_ms"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void twelveCaseBenchmarkMatchesPythonParityWithFullRecallAndZeroDuplicates() throws IOException {
        JsonNode dataset = loadEvalDataset();
        JsonNode cases = dataset.required("cases");
        assertEquals(12, cases.size());

        int totalExpected = 0;
        int baselineHits = 0;
        int focusedHits = 0;
        int totalRequiredRoots = 0;
        int completeRoots = 0;

        for (JsonNode testCase : cases) {
            String caseId = testCase.required("id").asText();
            long creatorId = testCase.required("creator_id").asLong();
            int budgetChars = testCase.required("budget_chars").asInt();
            int maxItems = testCase.path("max_items").asInt(12);
            List<Map<String, Object>> comments = JSON.convertValue(testCase.required("comments"), LIST_OF_MAPS);
            List<Map<String, Object>> danmu = JSON.convertValue(testCase.required("danmu"), LIST_OF_MAPS);
            List<Map<String, Object>> segments = JSON.convertValue(testCase.required("segments"), LIST_OF_MAPS);
            List<Map<String, Object>> watchList = JSON.convertValue(testCase.path("watch_items"), LIST_OF_MAPS);
            Map<String, Map<String, Object>> watchByComment = new LinkedHashMap<>();
            if (watchList != null) {
                for (Map<String, Object> item : watchList) {
                    if (item.get("comment_id") != null) {
                        watchByComment.put(String.valueOf(item.get("comment_id")), item);
                    }
                }
            }

            FeedbackBudgetSelector.Selection baseSelection =
                    new FeedbackBudgetSelector(budgetChars).select(comments, danmu, creatorId);
            assertEquals(FeedbackBudgetSelector.REPRESENTATIVE_CLUSTERED, baseSelection.mode(),
                    caseId + " must trigger over-budget clustering");
            Set<String> baseIds = new LinkedHashSet<>();
            for (Map<String, Object> row : baseSelection.comments()) {
                baseIds.add(String.valueOf(row.get("id")));
            }

            Map<String, Object> result = FeedbackFocusService.selectFocusedFromMaterials(
                    testCase.required("video_id").asText(),
                    creatorId,
                    testCase.required("source_version").asLong(),
                    testCase.required("feedback_revision").asLong(),
                    testCase.path("snapshot_id").asText(null),
                    testCase.required("duration_ms").asLong(),
                    testCase.required("focus_query").asText(),
                    budgetChars,
                    maxItems,
                    comments,
                    danmu,
                    segments,
                    watchByComment);

            Map<String, Object> counts = (Map<String, Object>) result.get("counts");
            List<Map<String, Object>> focusedThreads = (List<Map<String, Object>>) result.get("focused_threads");
            List<Map<String, Object>> unanchored = (List<Map<String, Object>>) result.get("unanchored_comments");
            List<Map<String, Object>> focusedDanmu = (List<Map<String, Object>>) result.get("focused_danmu");

            Set<String> emittedCommentIds = new LinkedHashSet<>();
            Set<String> emittedRootIds = new LinkedHashSet<>();
            Set<String> anchoredRootIds = new LinkedHashSet<>();
            Set<String> unanchoredRootIds = new LinkedHashSet<>();
            Set<Long> emittedSegmentIds = new LinkedHashSet<>();
            int focusedChars = 0;

            for (Map<String, Object> thread : focusedThreads) {
                String rid = String.valueOf(thread.get("root_comment_id"));
                anchoredRootIds.add(rid);
                emittedRootIds.add(rid);
                emittedCommentIds.add(rid);
                focusedChars += String.valueOf(thread.get("root_body")).length();
                assertNotNull(thread.get("time_anchor_ms"), caseId);
                for (Map<String, Object> rep : (List<Map<String, Object>>) thread.get("replies")) {
                    emittedCommentIds.add(String.valueOf(rep.get("comment_id")));
                    focusedChars += String.valueOf(rep.get("body")).length();
                }
                for (Map<String, Object> link : (List<Map<String, Object>>) thread.get("segment_links")) {
                    assertEquals(FeedbackFocusService.MATCH_TIMELINE_ALIGNED, link.get("match_mode"), caseId);
                    emittedSegmentIds.add(((Number) link.get("segment_id")).longValue());
                }
            }
            for (Map<String, Object> entry : unanchored) {
                String rid = String.valueOf(entry.get("root_comment_id"));
                unanchoredRootIds.add(rid);
                emittedRootIds.add(rid);
                emittedCommentIds.add(rid);
                focusedChars += String.valueOf(entry.get("root_body")).length();
                assertNull(entry.get("time_anchor_ms"), caseId);
                assertEquals(FeedbackFocusService.MATCH_KEYWORD_CANDIDATE, entry.get("match_mode"), caseId);
                for (Map<String, Object> rep : (List<Map<String, Object>>) entry.get("replies")) {
                    emittedCommentIds.add(String.valueOf(rep.get("comment_id")));
                    focusedChars += String.valueOf(rep.get("body")).length();
                }
                for (Map<String, Object> link : (List<Map<String, Object>>) entry.get("segment_links")) {
                    assertEquals(FeedbackFocusService.MATCH_KEYWORD_CANDIDATE, link.get("match_mode"), caseId);
                    emittedSegmentIds.add(((Number) link.get("segment_id")).longValue());
                }
            }
            Set<Long> emittedDanmuIds = new LinkedHashSet<>();
            for (Map<String, Object> d : focusedDanmu) {
                emittedDanmuIds.add(((Number) d.get("danmu_id")).longValue());
                focusedChars += String.valueOf(d.get("text_content")).length();
                for (Map<String, Object> link : (List<Map<String, Object>>) d.get("segment_links")) {
                    assertEquals(FeedbackFocusService.MATCH_TIMELINE_ALIGNED, link.get("match_mode"), caseId);
                    emittedSegmentIds.add(((Number) link.get("segment_id")).longValue());
                }
            }

            // Sub-budget invariant
            int focusBudgetChars = ((Number) result.get("focus_budget_chars")).intValue();
            assertEquals(Math.max(1, budgetChars / 4), focusBudgetChars, caseId);
            assertTrue(focusedChars <= focusBudgetChars, caseId + " exceeded focus sub-budget");

            // Disjointness and count conservation
            for (String rid : anchoredRootIds) {
                assertFalse(unanchoredRootIds.contains(rid), caseId + " duplicate root across sections: " + rid);
            }
            assertEquals(0.0, ((Number) counts.get("duplicate_ratio")).doubleValue(), caseId);
            int rawC = ((Number) counts.get("raw_comments")).intValue();
            int eligC = ((Number) counts.get("eligible_comments")).intValue();
            int selC = ((Number) counts.get("selected_comments")).intValue();
            int focC = ((Number) counts.get("focused_comments")).intValue();
            assertTrue(rawC >= eligC && eligC >= selC && selC >= 0, caseId);
            assertTrue(eligC >= focC && focC == emittedCommentIds.size(), caseId);
            assertEquals(unanchored.size(), ((Number) counts.get("missing_timestamp_comments")).intValue(), caseId);

            // Expected comment recall
            for (JsonNode exp : testCase.required("expected_comment_ids")) {
                String expectedId = exp.asText();
                totalExpected++;
                if (baseIds.contains(expectedId)) {
                    baselineHits++;
                }
                if (emittedCommentIds.contains(expectedId)) {
                    focusedHits++;
                }
                assertTrue(emittedCommentIds.contains(expectedId), caseId + " missed expected comment " + expectedId);
            }
            // Required roots completeness
            for (JsonNode reqRoot : testCase.required("required_root_ids")) {
                String rootId = reqRoot.asText();
                totalRequiredRoots++;
                if (emittedRootIds.contains(rootId)) {
                    completeRoots++;
                }
                assertTrue(emittedRootIds.contains(rootId), caseId + " missed required root " + rootId);
            }
            // Expected unanchored roots
            Set<String> expectedUnanchored = new LinkedHashSet<>();
            for (JsonNode node : testCase.path("expected_unanchored_root_ids")) {
                expectedUnanchored.add(node.asText());
            }
            assertEquals(expectedUnanchored, unanchoredRootIds, caseId + " unanchored mismatch");

            // Expected danmu
            for (JsonNode dNode : testCase.path("expected_danmu_ids")) {
                assertTrue(emittedDanmuIds.contains(dNode.asLong()), caseId + " missed danmu " + dNode.asLong());
            }
            // Forbidden comments & segments
            for (JsonNode fNode : testCase.path("forbidden_comment_ids")) {
                assertFalse(emittedCommentIds.contains(fNode.asText()),
                        caseId + " leaked forbidden comment " + fNode.asText());
            }
            for (JsonNode sNode : testCase.path("forbidden_segment_ids")) {
                assertFalse(emittedSegmentIds.contains(sNode.asLong()),
                        caseId + " leaked forbidden segment " + sNode.asLong());
            }
        }

        double baselineRecall = (double) baselineHits / totalExpected;
        double focusedRecall = (double) focusedHits / totalExpected;
        assertEquals(1.0, focusedRecall, "Java parity focused recall must be 100%");
        assertTrue(focusedRecall > baselineRecall, "Focused recall must significantly exceed baseline");
        assertEquals(totalRequiredRoots, completeRoots, "Root completeness must be 100%");
    }

    @Test
    void serviceValidationSnapshotGuardsWatchAttachmentAndControllerEndpoint() throws Exception {
        JdbcTemplate db = mock(JdbcTemplate.class);
        FeedbackFocusService focusService = new FeedbackFocusService(db, 24_000);

        // Input validation -> 400 WATCH_INPUT_INVALID
        for (String badQuery : List.of("", "   ", "a".repeat(201), "bad\u0000query")) {
            ApiError err = assertThrows(ApiError.class,
                    () -> focusService.focusFeedback(10L, "vid-1", badQuery, null, null));
            assertEquals(HttpStatus.BAD_REQUEST, err.getStatusCode());
            assertEquals("WATCH_INPUT_INVALID", err.getReason());
        }
        ApiError badMax = assertThrows(ApiError.class,
                () -> focusService.focusFeedback(10L, "vid-1", "Redis", null, 0));
        assertEquals(HttpStatus.BAD_REQUEST, badMax.getStatusCode());
        assertEquals("WATCH_INPUT_INVALID", badMax.getReason());

        // Non-owner or missing video -> 404 NOT_FOUND
        when(db.queryForList(contains("FROM pf_public_video"), eq("vid-1"), eq(99L))).thenReturn(List.of());
        assertEquals(HttpStatus.NOT_FOUND,
                assertThrows(ApiError.class, () -> focusService.focusFeedback(99L, "vid-1", "Redis", null, null))
                        .getStatusCode());

        // Owned video setup
        when(db.queryForList(contains("FROM pf_public_video"), eq("vid-1"), eq(10L)))
                .thenReturn(List.of(Map.of(
                        "id", "vid-1",
                        "owner_id", 10L,
                        "title", "Redis 实战",
                        "source_version", 2L,
                        "feedback_revision", 4L,
                        "duration_ms", 600_000L,
                        "status", "PUBLISHED")));

        // Stale or non-READY explicit snapshot -> 409 CONFLICT
        when(db.queryForList(contains("FROM pf_feedback_snapshot WHERE snapshot_id = ?"), eq("snap-stale"), eq("vid-1")))
                .thenReturn(List.of(Map.of(
                        "snapshot_id", "snap-stale",
                        "source_version", 2L,
                        "feedback_revision", 3L,
                        "status", "READY")));
        assertEquals(HttpStatus.CONFLICT,
                assertThrows(ApiError.class, () -> focusService.focusFeedback(10L, "vid-1", "Redis", "snap-stale", 5))
                        .getStatusCode());

        // Missing or cross-video explicit snapshot -> 404 NOT_FOUND
        when(db.queryForList(contains("FROM pf_feedback_snapshot WHERE snapshot_id = ?"), eq("snap-other"), eq("vid-1")))
                .thenReturn(List.of());
        assertEquals(HttpStatus.NOT_FOUND,
                assertThrows(ApiError.class, () -> focusService.focusFeedback(10L, "vid-1", "Redis", "snap-other", 5))
                        .getStatusCode());

        // Ready matching explicit snapshot -> returned in response
        when(db.queryForList(contains("FROM pf_feedback_snapshot WHERE snapshot_id = ?"), eq("snap-ready"), eq("vid-1")))
                .thenReturn(List.of(Map.of(
                        "snapshot_id", "snap-ready",
                        "source_version", 2L,
                        "feedback_revision", 4L,
                        "status", "READY")));

        // No existing snapshot -> snapshot_id is null, still succeeds against live active feedback
        when(db.queryForList(contains("FROM pf_feedback_snapshot WHERE video_id = ?"), eq("vid-1"), eq(2L), eq(4L)))
                .thenReturn(List.of());
        when(db.queryForList(contains("FROM pf_video_comment"), eq("vid-1"), eq(2L)))
                .thenReturn(List.of(commentRow("c-1", 41L, null, "c-1", 1, "ACTIVE",
                        "[02:30] Redis 缓存穿透怎么防？")));
        when(db.queryForList(contains("FROM pf_video_danmu"), eq("vid-1"), eq(2L)))
                .thenReturn(List.of());
        when(db.queryForList(contains("FROM pf_video_segment"), eq("vid-1"), eq(2L)))
                .thenReturn(List.of(segmentRow(101L, 145_000L, 165_000L, "NARRATION", "ASR",
                        "两分半讲 Redis 缓存穿透与布隆过滤器。")));
        when(db.queryForList(contains("FROM pf_comment_watch_item"), any(Object[].class)))
                .thenReturn(List.of(Map.of(
                        "id", "wi-c-1",
                        "comment_id", "c-1",
                        "lane", "NEEDS_REPLY",
                        "primary_reason", "AUDIENCE_QUESTION",
                        "draft_source", "LLM_DRAFT",
                        "status", "PENDING")));

        Map<String, Object> withSnapshot = focusService.focusFeedback(10L, "vid-1", "Redis 缓存穿透", "snap-ready", 5);
        assertEquals("snap-ready", withSnapshot.get("snapshot_id"));

        // Verify legacy single-arg constructor stays compatible and dual-arg constructor serves endpoint
        CommentWatchService watchService = new CommentWatchService(
                db, null, JSON, new CommentWatchFastPath(new CommentWatchGuard()));
        assertNotNull(new CommentWatchController(watchService));
        var mvc = MockMvcBuilders.standaloneSetup(new CommentWatchController(watchService, focusService)).build();

        // Missing auth -> 401
        mvc.perform(post("/api/v1/creator/watch/videos/vid-1/feedback-focus")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"focus_query\":\"Redis 缓存穿透\"}"))
                .andExpect(status().isUnauthorized());

        // Authorized creator -> 200 with contract fields and attached watch metadata
        mvc.perform(post("/api/v1/creator/watch/videos/vid-1/feedback-focus")
                        .requestAttr("pf_user_id", 10L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"focus_query\":\"Redis 缓存穿透\",\"max_items\":5}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.video_id").value("vid-1"))
                .andExpect(jsonPath("$.source_version").value(2))
                .andExpect(jsonPath("$.feedback_revision").value(4))
                .andExpect(jsonPath("$.snapshot_id").value(nullValue()))
                .andExpect(jsonPath("$.budget_chars").value(24000))
                .andExpect(jsonPath("$.focus_budget_chars").value(6000))
                .andExpect(jsonPath("$.audience_disclaimer").value(FeedbackFocusService.AUDIENCE_DISCLAIMER))
                .andExpect(jsonPath("$.counts.focused_comments").value(1))
                .andExpect(jsonPath("$.counts.duplicate_ratio").value(0.0))
                .andExpect(jsonPath("$.focused_threads[0].root_comment_id").value("c-1"))
                .andExpect(jsonPath("$.focused_threads[0].watch_item_id").value("wi-c-1"))
                .andExpect(jsonPath("$.focused_threads[0].watch_lane").value("NEEDS_REPLY"))
                .andExpect(jsonPath("$.focused_threads[0].watch_status").value("PENDING"))
                .andExpect(jsonPath("$.focused_threads[0].segment_links[0].match_mode").value("TIMELINE_ALIGNED"));
    }

    private static Map<String, Object> commentRow(
            String id, long authorId, String parentId, String rootId, int likes, String status, String body) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("author_id", authorId);
        row.put("parent_id", parentId);
        row.put("root_id", rootId);
        row.put("like_count", likes);
        row.put("status", status);
        row.put("created_at", "2026-12-20T09:00:00Z");
        row.put("body", body);
        return row;
    }

    private static Map<String, Object> segmentRow(
            long id, long startMs, long endMs, String sourceType, String origin, String text) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("start_ms", startMs);
        row.put("end_ms", endMs);
        row.put("source_type", sourceType);
        row.put("origin", origin);
        row.put("time_precision", null);
        row.put("text_content", text);
        return row;
    }
}
