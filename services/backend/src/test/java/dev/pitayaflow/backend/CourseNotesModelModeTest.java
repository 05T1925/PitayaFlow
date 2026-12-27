package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.credentials.UserCredentialService;
import dev.pitayaflow.backend.notes.ChapterPlanner;
import dev.pitayaflow.backend.notes.CourseNotesModelGateway;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Offline HTTP boundary tests for the controlled course-notes model mode. */
class CourseNotesModelModeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void validModelOutputGetsDatabaseCitationFieldsBackfilled() throws Exception {
        HttpServer server = server("""
                {"title":"模型标题","key_points":[{"text":"归纳内容","unit_ids":["u7"]}],"self_test":[],"mistakes":[]}
                """);
        try {
            var result = gateway(server, true).generate(7, "课程", chapter(), null);
            assertTrue(result.generated());
            var citation = MAPPER.valueToTree(result.payload()).at("/key_points/0/citations/0");
            assertEquals(7, citation.path("segment_id").asInt());
            assertEquals(1234, citation.path("start_ms").asInt());
            assertEquals("数据库原文", citation.path("quote").asText());
        } finally { server.stop(0); }
    }

    @Test
    void foreignCitationRejectsTheWholeChapterAndEmptyReferencesFallback() throws Exception {
        HttpServer server = server("""
                {"title":"x","key_points":[{"text":"ok","unit_ids":["u999"]}],"self_test":[],"mistakes":[]}
                """);
        try {
            var result = gateway(server, true).generate(7, "课程", chapter(), null);
            assertFalse(result.generated());
            assertEquals(CourseNotesModelGateway.REASON_CROSS_CHAPTER, result.fallbackReason());
        } finally { server.stop(0); }
        server = server("""
                {"title":"x","key_points":[{"text":"drop","unit_ids":[]}],"self_test":[],"mistakes":[]}
                """);
        try {
            var result = gateway(server, true).generate(7, "课程", chapter(), null);
            assertFalse(result.generated());
            assertEquals(CourseNotesModelGateway.REASON_EMPTY_POINTS, result.fallbackReason());
        } finally { server.stop(0); }
    }

    @Test
    void disabledModeDoesNotOpenAnHttpConnection() throws Exception {
        HttpServer server = server("{}");
        try {
            var result = gateway(server, false).generate(7, "课程", chapter(), null);
            assertFalse(result.generated());
            assertEquals(CourseNotesModelGateway.REASON_DISABLED, result.fallbackReason());
        } finally { server.stop(0); }
    }

    @Test
    void ssrfBlockedBeforeLedgerAndByokStaysOwnerScoped() throws Exception {
        var ledger = mock(DurableCallLedgerService.class);
        var creds = mock(UserCredentialService.class);
        when(creds.resolveActive(7L, UserCredentialService.SCOPE_LLM_AUXILIARY)).thenReturn(Optional.of(
                new UserCredentialService.ResolvedCredential(7L, UserCredentialService.SCOPE_LLM_AUXILIARY,
                        "custom", "http://127.0.0.1:9999", "own-model", "own-secret", "fp", 1)));
        when(creds.resolveActive(8L, UserCredentialService.SCOPE_LLM_AUXILIARY)).thenReturn(Optional.empty());
        var strictGateway = new CourseNotesModelGateway(MAPPER, creds, new OutboundUrlGuard(false), ledger,
                true, "", "", "", 1_000, null);
        var blocked = strictGateway.generate(7L, "课程", chapter(), null);
        assertFalse(blocked.generated());
        assertEquals(CourseNotesModelGateway.REASON_ENDPOINT_BLOCKED, blocked.fallbackReason());
        verifyNoInteractions(ledger);

        var otherUser = strictGateway.generate(8L, "课程", chapter(), null);
        assertFalse(otherUser.generated());
        assertEquals(CourseNotesModelGateway.REASON_UNCONFIGURED, otherUser.fallbackReason());
    }

    private static CourseNotesModelGateway gateway(HttpServer server, boolean enabled) {
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        return new CourseNotesModelGateway(MAPPER, null, new OutboundUrlGuard(true), enabled,
                base, "test-key", "test-model", 2_000);
    }

    private static ChapterPlanner.PlannedChapter chapter() {
        return new ChapterPlanner.PlannedChapter(1, 0, 5000,
                List.of(new ChapterPlanner.NarrationUnit(7, 1234, 2345, "ASR", "数据库原文", "hash")), "digest");
    }

    private static HttpServer server(String draft) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String body = "{\"choices\":[{\"message\":{\"content\":" + MAPPER.writeValueAsString(draft) + "}}]}";
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        return server;
    }
}
