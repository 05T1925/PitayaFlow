package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.assistant.CompanionAssistantController;
import dev.pitayaflow.backend.assistant.CompanionAssistantService;
import dev.pitayaflow.backend.assistant.CompanionAssistantService.ChatRequest;
import dev.pitayaflow.backend.assistant.CourseComparisonService;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class S28LearningInteractionStorageTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FIRST = "Redis 故障切换由哨兵协调。";
    private static final String NEXT = "仅在单机时，写入保护采用本地策略。";
    private static JdbcTemplate db;
    private final String left = UUID.randomUUID().toString();
    private final String right = UUID.randomUUID().toString();
    private long owner;
    private CourseComparisonService comparisons;
    private CompanionAssistantService assistant;

    @BeforeAll
    static void migrate() {
        String url = System.getenv("PF_DB_URL");
        assertNotNull(url);
        var source = new DriverManagerDataSource(url, "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
    }

    @BeforeEach
    void createCourses() {
        String username = "s28_" + left.substring(0, 12);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", username, "s28-test-only");
        owner = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, username);
        for (String video : List.of(left, right)) {
            db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,"
                            + "source_version,status,rights_confirmed_at) VALUES(?,?,?,?,?,1,240000,1,'PUBLISHED',NOW(3))",
                    video, owner, "s28/" + video, video.equals(left) ? "Redis 入门" : "Redis 集群", "b".repeat(64));
            segment(video, 15000, "INTERACTION", "DANMU", "故障切换 哨兵投票 写入保护 观众猜测");
            segment(video, 20000, "INTERACTION", "INTERACTION", "故障切换 哨兵投票 写入保护 评论猜测");
            segment(video, 27000, "VISUAL", "OCR_FAILED", "故障切换 哨兵投票 写入保护 识别失败");
        }
        segment(left, 7000, "NARRATION", "PUBLISHER_ASR", FIRST);
        segment(left, 33000, "NARRATION", "AUTHOR_FILE", NEXT);
        segment(left, 70000, "VISUAL", "OCR", "哨兵投票决定执行者。");
        segment(right, 8000, "NARRATION", "AUTHOR_FILE", "Redis 故障切换时应检查副本状态。");
        segment(right, 32000, "VISUAL", "OCR", "仅在集群时，写入保护需要考虑分区。");
        segment(right, 66000, "NARRATION", "LOCAL_ASR", "复制积压缓冲区用于部分同步。");
        comparisons = new CourseComparisonService(db);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        var retrieval = new HybridRetrievalService(db, new AnalysisModeRouter(), null, null, null);
        assistant = new CompanionAssistantService(JSON, db, retrieval, null, null, null, null, null, null, null,
                null, null, "", "", "", 5000, 100, 120, tx);
    }

    private static void segment(String video, long start, String type, String origin, String text) {
        db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,origin,time_precision,text_content) "
                        + "VALUES(?,1,?,?,?,?,?,?)", video, start, start + 3000, type, origin,
                VideoSegmentOrigin.defaultTimePrecision(origin), text);
    }

    @AfterEach
    void cleanup() {
        if (assistant != null) assistant.shutdown();
        db.update("DELETE FROM pf_companion_session WHERE owner_id=?", owner);
        db.update("DELETE FROM pf_video_segment WHERE video_id IN (?,?)", left, right);
        db.update("DELETE FROM pf_public_video WHERE id IN (?,?)", left, right);
        db.update("DELETE FROM pf_user WHERE id=?", owner);
    }

    @Test
    void explicitComparisonExposesOnlyDirectQuotesAndIdentifiesGaps() {
        var controller = new CompanionAssistantController(assistant, comparisons);
        var request = new MockHttpServletRequest();
        request.setAttribute("pf_user_id", owner);
        var input = new CompanionAssistantController.CompareCoursesBody(left, right, "Redis 故障切换", 1L, 1L);
        var both = controller.compareCourses(input, request);
        assertEquals("BOTH_GROUNDED", both.comparison_status());
        assertTrue(both.comparable());
        assertFalse(both.has_condition_difference());
        assertEquals(1, both.left().citations().size());
        assertEquals(1, both.right().citations().size());
        assertEquals(FIRST, both.left().citations().getFirst().quote());
        assertEquals("PUBLISHER_ASR", both.left().citations().getFirst().origin());
        assertEquals("AUTHOR_FILE", both.right().citations().getFirst().origin());
        assertEquals("IMPORTED_CUE", both.right().citations().getFirst().time_precision());
        var gap = compare("哨兵投票");
        assertEquals("RIGHT_EVIDENCE_GAP", gap.comparison_status());
        assertFalse(gap.comparable());
        assertTrue(gap.right().evidence_gap());
        assertTrue(gap.disclaimer().contains("右侧课程未检索到该主题原文"));
        assertTrue(gap.right().citations().isEmpty());
        assertEquals(1, gap.left().citations().size());
        assertEquals("OCR", gap.left().citations().getFirst().origin());
        assertEquals("LEFT_EVIDENCE_GAP", compare("复制积压缓冲区").comparison_status());
        assertEquals("BOTH_EVIDENCE_GAP", compare("观众猜测").comparison_status());
        var contrast = compare("写入保护");
        assertTrue(contrast.has_condition_difference());
        assertEquals(List.of("仅在单机时"), contrast.condition_contrast().left());
        assertEquals(List.of("仅在集群时"), contrast.condition_contrast().right());
        assertEquals("KEYFRAME", contrast.right().citations().getFirst().time_precision());
    }

    private CourseComparisonService.Comparison compare(String topic) {
        return comparisons.compareCourses(owner, left, right, topic, null, null);
    }

    @Test
    void jsonEndpointsBindSessionIdentityAndPlaybackTimestamp() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new CompanionAssistantController(assistant, comparisons)).build();
        var input = new CompanionAssistantController.CompareCoursesBody(left, right, "故障切换", 1L, 1L);
        String json = JSON.writeValueAsString(input);
        String path = "/api/v1/companion/compare-courses";
        mvc.perform(post(path).contentType("application/json").content(json)).andExpect(status().isUnauthorized());
        var response = mvc.perform(post(path).requestAttr("pf_user_id", owner).contentType("application/json").content(json))
                .andExpect(status().isOk()).andReturn().getResponse();
        var result = JSON.readTree(response.getContentAsByteArray());
        assertEquals(left, result.at("/left/video_id").asText());
        assertEquals(right, result.at("/right/video_id").asText());
        assertEquals(FIRST, result.at("/left/citations/0/quote").asText());
        String playback = JSON.createObjectNode().put("video_id", left).put("source_version", 1L)
                .put("message", "next minute").put("playback_ms", 10000L).put("persist", false).toString();
        var turn = mvc.perform(post("/api/v1/companion/chat").requestAttr("pf_user_id", owner)
                .contentType("application/json").content(playback)).andExpect(status().isOk()).andReturn().getResponse();
        assertEquals(NEXT, JSON.readTree(turn.getContentAsByteArray()).required("reply").asText());
    }

    @Test
    void eachSideRequiresLivePublicationAndMatchingVersion() {
        assertEquals(404, assertThrows(ApiError.class, () -> comparisons.compareCourses(owner, left,
                UUID.randomUUID().toString(), "故障切换", null, null)).getStatusCode().value());
        db.update("UPDATE pf_public_video SET status='WITHDRAWN' WHERE id=?", right);
        assertEquals(404, assertThrows(ApiError.class, () -> compare("故障切换")).getStatusCode().value());
        db.update("UPDATE pf_public_video SET status='PUBLISHED',source_version=2 WHERE id=?", right);
        ApiError error = assertThrows(ApiError.class, () -> comparisons.compareCourses(owner, left, right, "故障切换", 1L, 1L));
        assertEquals(409, error.getStatusCode().value());
        assertEquals("VIDEO_VERSION_CHANGED", error.getReason());
        assertEquals("RIGHT_EVIDENCE_GAP", compare("故障切换").comparison_status());
        db.update("UPDATE pf_public_video SET status='DRAFT' WHERE id=?", left);
        assertEquals(404, assertThrows(ApiError.class, () -> compare("故障切换")).getStatusCode().value());
    }

    @Test
    void changesCommittedAfterRetrievalAreCaughtByFinalRead() {
        comparisons = afterRetrieval(() -> db.update("UPDATE pf_public_video SET evidence_revision=evidence_revision+1 WHERE id=?", left));
        var revision = assertThrows(ApiError.class, () -> compare("故障切换"));
        assertEquals(409, revision.getStatusCode().value());
        assertEquals("SOURCE_REVISION_CHANGED", revision.getReason());
        comparisons = afterRetrieval(() -> db.update("UPDATE pf_public_video SET status='WITHDRAWN' WHERE id=?", right));
        assertEquals(404, assertThrows(ApiError.class, () -> compare("故障切换")).getStatusCode().value());
    }

    // 在第二侧结果集关闭时用独立连接提交变更，固定读取与复核之间的竞态。
    private CourseComparisonService afterRetrieval(Runnable change) {
        return new CourseComparisonService(new JdbcTemplate(db.getDataSource()) {
            @Override
            public <T> Stream<T> queryForStream(String sql, RowMapper<T> mapper, Object... args) {
                Stream<T> result = super.queryForStream(sql, mapper, args);
                return right.equals(args[0]) ? result.onClose(change) : result;
            }
        });
    }

    private String openSession() {
        var answer = assistant.chat(owner, new ChatRequest("故障切换", left, 1L, null, 0L, List.of(), null, true));
        JsonNode refs = JSON.valueToTree(answer.get("citations"));
        assertEquals(1, refs.size());
        assertEquals(FIRST, refs.get(0).required("text").asText());
        assertNotNull(answer.get("session_id"));
        return (String) answer.get("session_id");
    }

    private JsonNode follow(String session, String message) {
        return JSON.valueToTree(assistant.chat(owner, new ChatRequest(message, null, null, null, 0L, List.of(), session, true)));
    }

    @Test
    void exactRepeatThenFreshWindowThenVersionRejection() {
        String session = openSession();
        var repeated = follow(session, "刚才原话是什么？");
        assertTrue(repeated.at("/focus_resolution/reused_prior_evidence").asBoolean());
        assertEquals(FIRST, repeated.required("reply").asText());
        assertEquals("PUBLISHER_ASR", repeated.at("/citations/0/origin").asText());
        var shifted = follow(session, "后面一分钟呢");
        assertEquals("SHIFT_WINDOW", shifted.at("/focus_resolution/action").asText());
        assertEquals("[10000,70000]", shifted.at("/focus_resolution/target_window_ms").toString());
        assertFalse(shifted.at("/focus_resolution/reused_prior_evidence").asBoolean());
        assertEquals("COURSE_WINDOW_SQL", shifted.required("retrieval_mode").asText());
        assertEquals("故障切换", shifted.required("resolved_query").asText());
        assertEquals(1, shifted.required("citations").size());
        assertEquals("AUTHOR_FILE", shifted.at("/citations/0/origin").asText());
        assertEquals(NEXT, shifted.required("reply").asText());
        assertEquals(NEXT, follow(session, "repeat the quote").required("reply").asText());
        db.update("UPDATE pf_public_video SET source_version=2 WHERE id=?", left);
        assertRejected(follow(session, "复述一下原文"), "VERSION_CHANGED");
        assertRejected(follow(session, "后两分钟讲了什么"), "VERSION_CHANGED");
    }

    @Test
    void fixedWindowSelectionSwitchAndUntrustedPriorEvidence() {
        var selection = new ChatRequest("接下来一分钟", left, 1L, null, 0L, List.of(), null, false, 0L, 10000L, null);
        JsonNode shifted = JSON.valueToTree(assistant.chat(owner, selection));
        assertTrue(shifted.at("/focus_resolution/prefill_new_focus_window").asBoolean());
        assertEquals(NEXT, shifted.required("reply").asText());
        String session = openSession();
        JsonNode change = follow(session, "看看隔壁那个 Redis 课");
        assertRejected(change, "SCOPE_SHIFTED");
        assertFalse(change.has("session_id"));
        assertTrue(change.required("clarification_options").valueStream().anyMatch(c -> right.equals(c.path("video_id").asText())));
        assertFalse(change.required("clarification_options").valueStream().anyMatch(c -> left.equals(c.path("video_id").asText())));
        var otherCourse = new ChatRequest("刚才原话是什么", right, 1L, null, null, List.of(), session, false);
        assertRejected(JSON.valueToTree(assistant.chat(owner, otherCourse)), "SCOPE_SHIFTED");
        var withPrivateMemory = "UPDATE pf_companion_message SET memory_refs_json=? WHERE session_id=? AND turn_seq=2";
        db.update(withPrivateMemory, "[{}]", session);
        assertRejected(follow(session, "repeat the quote"), "PRIOR_EVIDENCE_UNAVAILABLE");
        db.update(withPrivateMemory, "[]", session);
        var outside = new ChatRequest("原句怎么说的", left, 1L, null, null, List.of(), session, false, 10000L, 70000L, null);
        assertRejected(JSON.valueToTree(assistant.chat(owner, outside)), "SCOPE_SHIFTED");
        var back = new ChatRequest("前一分钟呢", left, 1L, null, null, List.of(), session, false, 70000L, 90000L, null);
        JsonNode previous = JSON.valueToTree(assistant.chat(owner, back));
        assertEquals("[10000,70000]", previous.at("/focus_resolution/target_window_ms").toString());
        assertEquals(NEXT, previous.required("reply").asText());
        var stale = new ChatRequest("刚才原话是什么", left, 1L, null, null, List.of(), session, false, null, null, 5L);
        assertRejected(JSON.valueToTree(assistant.chat(owner, stale)), "TURN_OUT_OF_ORDER");
        assertRejected(JSON.valueToTree(assistant.chat(owner + 1, stale)), "OWNER_MISMATCH");
        db.update("UPDATE pf_video_segment SET text_content='内容已修改' WHERE video_id=? AND start_ms=7000", left);
        assertRejected(follow(session, "原句怎么说的"), "PRIOR_EVIDENCE_UNAVAILABLE");
        db.update("UPDATE pf_public_video SET evidence_revision=evidence_revision+1 WHERE id=?", left);
        assertRejected(follow(session, "刚才原话是什么"), "REVISION_CHANGED");
        db.update("UPDATE pf_public_video SET status='WITHDRAWN' WHERE id=?", left);
        assertRejected(follow(session, "后面一分钟呢"), "VIDEO_WITHDRAWN");
    }

    @Test
    void privateOriginFromServerBindingCannotBeDroppedByTheClient() {
        String session = openSession();
        String marker = UUID.randomUUID().toString();
        db.update("UPDATE pf_companion_session SET media_id=?,summary_text=? WHERE id=?", marker, "合成练习摘要", session);
        var blocked = follow(session, "刚才原话是什么");
        assertRejected(blocked, "PRIVACY_ISOLATED");
        var handoff = follow(session, "去公开课补习一下这道题的缓存一致性。合成练习编号 42");
        assertRejected(handoff, "PRIVACY_ISOLATED");
        assertTrue(handoff.at("/focus_resolution/privacy_isolated").asBoolean());
        assertEquals("缓存一致性", handoff.required("resolved_query").asText());
        assertEquals("缓存一致性", handoff.at("/clarification_options/0/prompt").asText());
        assertFalse(handoff.toString().contains(marker));
        assertFalse(handoff.toString().contains("合成练习"));
        assertFalse(handoff.has("session_id"));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM pf_companion_message WHERE session_id=?", Integer.class, session));
    }

    private static void assertRejected(JsonNode result, String reason) {
        assertEquals(reason, result.at("/focus_resolution/reason_code").asText());
        assertFalse(result.required("followup_reused").asBoolean());
        assertTrue(result.required("citations").isEmpty());
        assertFalse(result.toString().contains(FIRST));
    }
}
