package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.assistant.CompanionAssistantService;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.interview.InterviewAnalyticsService;
import dev.pitayaflow.backend.interview.ReviewFollowUpCoachService;
import dev.pitayaflow.backend.interview.ReviewFollowUpModelGateway;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.notes.ChapterPlanner;
import dev.pitayaflow.backend.notes.CourseNotesModelGateway;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

final class S9AiAndAnalyticsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void courseNotesL1RejectsContradictionsAcrossMultiUnitCitationsSelfTestAndMistakes() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String modelReply = MAPPER.writeValueAsString(Map.of(
                "title", "缓存与熔断",
                "key_points", List.of(
                        Map.of("text", "系统采用 Redis 缓存热点，命中率稳定 99.9%", "unit_ids", List.of("u1", "u2")),
                        Map.of("text", "商品热点放在 Redis 缓存中，命中率约 92%", "unit_ids", List.of("u1"))),
                "self_test", List.of(
                        Map.of("question", "缓存命中率是多少？", "answer", "稳定达到 99.9%", "unit_ids", List.of("u1"))),
                "mistakes", List.of(
                        Map.of("text", "缓存命中率达到 99.9% 且从不回源", "unit_ids", List.of("u1", "u2")))));
        byte[] envelope = MAPPER.writeValueAsBytes(Map.of(
                "model", "deepseek-flash",
                "choices", List.of(Map.of("message", Map.of("content", modelReply)))));
        server.createContext("/v1/chat/completions", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, envelope.length);
            ex.getResponseBody().write(envelope);
            ex.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OutboundUrlGuard guard = new OutboundUrlGuard(true);
            OutboundHttpGateway outbound = new OutboundHttpGateway(guard);
            EvidenceVerificationService verifier = new EvidenceVerificationService();
            CourseNotesModelGateway gateway = new CourseNotesModelGateway(
                    MAPPER, null, guard, null,
                    true, "http://127.0.0.1:" + port, "test-key", "deepseek-flash", 5000L, outbound, verifier);
            ChapterPlanner.PlannedChapter chapter = new ChapterPlanner.PlannedChapter(1, 0, 12000, List.of(
                    new ChapterPlanner.NarrationUnit(1L, 0L, 6000L, "ASR", "商品详情热点放在 Redis 缓存，命中率约 92%，失效时回源主库。", "sha1"),
                    new ChapterPlanner.NarrationUnit(2L, 6000L, 12000L, "ASR", "下游超时触发熔断降级。", "sha2")),
                    "digest-1");

            CourseNotesModelGateway.ChapterResult result = gateway.generate(1L, "高并发课程", chapter, null);
            assertTrue(result.generated());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> kps = (List<Map<String, Object>>) result.payload().get("key_points");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> selfTests = (List<Map<String, Object>>) result.payload().get("self_test");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> mistakes = (List<Map<String, Object>>) result.payload().get("mistakes");
            // Multi-unit contradictory key_point, contradictory self_test, and contradictory mistake are ALL filtered!
            assertEquals(1, kps.size(), "Multi-unit numeric contradiction must be dropped by L1");
            assertEquals(0, selfTests.size(), "Contradictory self_test answer must be dropped by L1");
            assertEquals(0, mistakes.size(), "Contradictory mistake item must be dropped by L1");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void followUpCoachQueriesMemoryWithQuestionTextAndPlacesHistoryBeforeAnswerForPrefixCache() throws Exception {
        PersonalMemoryService memory = mock(PersonalMemoryService.class);
        when(memory.recallActiveByQuery(anyLong(), anyString(), anyInt())).thenReturn(List.of());
        ReviewFollowUpCoachService coach = new ReviewFollowUpCoachService(null, memory);
        JsonNode question = MAPPER.readTree("""
                {"id":"q1","question_refs":[{"text":"你们怎么解决 Redis 热点大 key 阻塞？"}],"gaps":["缺少本地缓存一致性指标"]}
                """);
        coach.coach(7L, question, "我们加了多级缓存", List.of());
        ArgumentCaptor<String> queryCaptor = ArgumentCaptor.forClass(String.class);
        verify(memory).recallActiveByQuery(eq(7L), queryCaptor.capture(), anyInt());
        assertTrue(queryCaptor.getValue().contains("Redis 热点大 key"));
        assertTrue(queryCaptor.getValue().contains("缺少本地缓存一致性指标"));

        // Verify prompt ordering in ReviewFollowUpModelGateway puts dialogue_history BEFORE candidate_answer.
        var buildPrompt = ReviewFollowUpModelGateway.class.getDeclaredMethod(
                "buildPrompt", JsonNode.class, String.class, List.class, List.class);
        buildPrompt.setAccessible(true);
        ReviewFollowUpModelGateway gw = new ReviewFollowUpModelGateway(
                MAPPER, new OutboundUrlGuard(true), null, false, "", "", "", 5000L, null, null);
        String prompt = (String) buildPrompt.invoke(
                gw, question, "我的最新回答", List.of(Map.of("turn", 1, "answer", "第一轮")), List.of());
        assertTrue(prompt.indexOf("<dialogue_history>") < prompt.indexOf("<candidate_answer>"),
                "Stable dialogue_history must precede dynamic candidate_answer for KV Prefix Cache hits");
    }

    @Test
    void speechFlowAndWeaknessRadarComputeAccurateDeterministicMetrics() throws Exception {
        JsonNode segments = MAPPER.readTree("""
                [
                  {"id":"s1","startMs":0,"endMs":5000,"role":"INTERVIEWER","text":"请介绍一下你的缓存架构。"},
                  {"id":"s2","startMs":9000,"endMs":24000,"role":"ME","text":"嗯，然后我们用了 Redis 集群做热点缓存，就是命中率 92%，其实还加了本地缓存兜底。"},
                  {"id":"s3","startMs":28500,"endMs":35000,"role":"ME","text":"呃，失效的时候会通过单飞锁防止缓存击穿。"}
                ]
                """);
        Map<String, Object> flow = InterviewAnalyticsService.computeSpeechFlow(segments);
        assertEquals(21_500L, flow.get("candidate_ms"));
        assertEquals(5_000L, flow.get("interviewer_ms"));
        assertEquals(2, flow.get("long_pause_count"));
        assertEquals(4_500L, flow.get("max_pause_ms"));
        assertTrue(((Number) flow.get("filler_count")).intValue() >= 4);
        assertNotNull(flow.get("chars_per_minute"));
        assertTrue(((Number) flow.get("candidate_talk_ratio")).doubleValue() > 0.7);

        JdbcTemplate db = mock(JdbcTemplate.class);
        String reviewJson = MAPPER.writeValueAsString(Map.of("questions", List.of(
                Map.of("id", "q1", "status", "answered", "gaps", List.of("缺少压测 P99 指标")),
                Map.of("id", "q2", "status", "no_answer", "gaps", List.of("缺少压测 P99 指标", "未说明降级方案")))));
        when(db.queryForList(contains("FROM pf_job j"), eq(9L))).thenReturn(List.of(
                Map.of("media_id", "m1", "filename", "round1.wav", "task_id", "t1",
                        "result_json", reviewJson, "created_at", "2026-12-27T10:00:00Z")));
        InterviewAnalyticsService analytics = new InterviewAnalyticsService(db, MAPPER);
        Map<String, Object> radar = analytics.weaknessRadar(9L);
        assertEquals(1, radar.get("session_count"));
        assertEquals(2, radar.get("total_questions"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> weaknesses = (List<Map<String, Object>>) radar.get("top_weaknesses");
        assertEquals("缺少压测 P99 指标", weaknesses.getFirst().get("gap"));
        assertEquals(2, weaknesses.getFirst().get("occurrences"));
    }

    @Test
    void companionAssistantResolvesReferentialFollowUpsAndSynthesizesGroundedReplies() throws Exception {
        String resolved = CompanionAssistantService.resolveReferentialQuery(
                "这一段为什么会阻塞？",
                List.of(Map.of("role", "user", "content", "讲讲 Java 21 虚拟线程 pinning")));
        assertTrue(resolved.contains("Java 21 虚拟线程 pinning"));
        assertTrue(resolved.contains("这一段为什么会阻塞"));

        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForList(contains("JOIN pf_transcript_segment"), eq("m-priv"), eq(5L))).thenReturn(List.of(
                Map.of("segment_id", "seg-1", "start_ms", 1000L, "end_ms", 5000L,
                        "content_version", 3L, "current_revision", 7L,
                        "text_content", "synchronized 会触发虚拟线程 carrier thread pinning")));
        when(db.queryForList(contains("LEFT JOIN pf_transcript_source"), eq("m-priv"), eq(5L))).thenReturn(
                List.of(Map.of("content_version", 3L, "current_revision", 7L)));
        CompanionAssistantService companion = new CompanionAssistantService(
                MAPPER, db, null, null, null, null, null, null, "", "", "", 5000);
        Map<String, Object> reply = companion.chat(5L, new CompanionAssistantService.ChatRequest(
                "这一段为什么会 pinning？", null, null, "m-priv", 1200L,
                List.of(Map.of("role", "user", "content", "Java 21 虚拟线程"))));
        assertEquals("EVIDENCE_GROUNDED_FALLBACK", reply.get("generation_mode"));
        assertEquals(true, reply.get("reference_resolved"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cites = (List<Map<String, Object>>) reply.get("citations");
        assertFalse(cites.isEmpty());
        assertTrue(String.valueOf(cites.getFirst().get("text")).contains("pinning"));
        assertEquals("m-priv", cites.getFirst().get("media_id"));
        assertEquals(3L, cites.getFirst().get("media_version"));
        assertEquals(7L, cites.getFirst().get("transcript_revision"));
        assertFalse(cites.getFirst().containsKey("video_id"));
    }
}
