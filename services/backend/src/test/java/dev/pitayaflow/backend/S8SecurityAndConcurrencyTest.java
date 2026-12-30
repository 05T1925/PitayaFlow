package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import dev.pitayaflow.backend.resilience.QuotaGuardService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

final class S8SecurityAndConcurrencyTest {

    @Test
    void clientIpResolverSelectsRightmostUntrustedHopAndIgnoresSpoofedLeftmost() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("10.0.0.5");
        req.addHeader("X-Forwarded-For", "1.2.3.4, 203.0.113.9");

        assertEquals("10.0.0.5", new ClientIpResolver(false, 1).resolve(req));
        assertEquals("203.0.113.9", new ClientIpResolver(true, 1).resolve(req));

        MockHttpServletRequest twoHop = new MockHttpServletRequest();
        twoHop.setRemoteAddr("10.0.0.5");
        twoHop.addHeader("X-Forwarded-For", "9.9.9.9, 198.51.100.7, 10.0.0.2");
        assertEquals("198.51.100.7", new ClientIpResolver(true, 2).resolve(twoHop));
    }

    @Test
    void securityHeadersFilterAddsBaselineDefensiveHeaders() throws Exception {
        SecurityHeadersFilter filter = new SecurityHeadersFilter();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/health");
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());

        assertEquals("nosniff", res.getHeader("X-Content-Type-Options"));
        assertEquals("DENY", res.getHeader("X-Frame-Options"));
        assertEquals("strict-origin-when-cross-origin", res.getHeader("Referrer-Policy"));
        assertTrue(res.getHeader("Permissions-Policy").contains("microphone=(self)"));
        assertEquals("same-origin", res.getHeader("Cross-Origin-Opener-Policy"));
        assertEquals("same-site", res.getHeader("Cross-Origin-Resource-Policy"));
    }

    @Test
    void corsConfigExposesPaginationAndRangeHeadersAndRestrictsExtensionIds() {
        CorsConfiguration openExt = new CorsConfig("").buildCorsConfiguration();
        assertTrue(openExt.getAllowedHeaders().contains("Range"));
        assertTrue(openExt.getExposedHeaders().containsAll(
                List.of("X-Has-More", "Content-Range", "Accept-Ranges")));
        assertFalse(openExt.getAllowedOriginPatterns().contains("chrome-extension://*"));

        CorsConfiguration restrictedExt = new CorsConfig(
                "https://app.example.com", "abcdefghijklmnopabcdefghijklmnop").buildCorsConfiguration();
        assertFalse(restrictedExt.getAllowedOriginPatterns().contains("chrome-extension://*"));
        assertTrue(restrictedExt.getAllowedOriginPatterns()
                .contains("chrome-extension://abcdefghijklmnopabcdefghijklmnop"));
        assertTrue(restrictedExt.getAllowedOriginPatterns().contains("https://app.example.com"));
    }

    @Test
    void identityFilterRejectsNonLoopbackInternalAgentAndMapsRedisFailureTo503() throws Exception {
        IdentityService identity = mock(IdentityService.class);
        ObjectMapper mapper = new ObjectMapper();
        IdentityFilter filter = new IdentityFilter(identity, IdentityFilterEnvelopeTest.CODES, mapper);

        MockHttpServletRequest remoteInternal = new MockHttpServletRequest("POST", "/internal/agent/sessions");
        remoteInternal.setRemoteAddr("10.20.30.40");
        MockHttpServletResponse forbiddenRes = new MockHttpServletResponse();
        filter.doFilter(remoteInternal, forbiddenRes, new MockFilterChain());
        assertEquals(403, forbiddenRes.getStatus());

        MockHttpServletRequest localInternal = new MockHttpServletRequest("POST", "/internal/agent/sessions");
        localInternal.setRemoteAddr("127.0.0.1");
        MockHttpServletResponse okRes = new MockHttpServletResponse();
        filter.doFilter(localInternal, okRes, new MockFilterChain());
        assertEquals(200, okRes.getStatus());

        when(identity.resolve(any())).thenThrow(new QueryTimeoutException("redis down"));
        MockHttpServletRequest apiReq = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        apiReq.addHeader("Authorization", "Bearer " + "a".repeat(48));
        MockHttpServletResponse downRes = new MockHttpServletResponse();
        filter.doFilter(apiReq, downRes, new MockFilterChain());
        assertEquals(503, downRes.getStatus());
        assertTrue(downRes.getContentAsString().contains("SERVICE_UNAVAILABLE"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void registerEnforcesIpRateLimitAndPrechecksInviteBeforeHashing() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(IdentityService.registerIpKey("203.0.113.10")))
                .thenReturn(Integer.toString(IdentityService.MAX_REGISTER_ATTEMPTS));

        IdentityService service = new IdentityService(db, redis, "", PasswordCodec::matches, "INVITE");
        ApiError limited = assertThrows(ApiError.class,
                () -> service.register("newuser", "StrongPass1234", "New", "bad", "203.0.113.10"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, limited.getStatusCode());

        when(ops.get(IdentityService.registerIpKey("203.0.113.11"))).thenReturn("0");
        when(db.queryForObject(anyString(), eq(Integer.class), anyString())).thenReturn(0);
        ApiError badInvite = assertThrows(ApiError.class,
                () -> service.register("newuser", "StrongPass1234", "New", "invalid-invite", "203.0.113.11"));
        assertEquals(HttpStatus.FORBIDDEN, badInvite.getStatusCode());
        verify(db, never()).update(anyString(), any(), any(), any());
    }

    @Test
    void quotaGuardMapsRedisFailureToServiceUnavailable() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(eq(QuotaGuardService.RESERVE_SCRIPT),
                org.mockito.ArgumentMatchers.anyList(), any(), any(), any(), any()))
                .thenThrow(new QueryTimeoutException("redis down"));
        QuotaGuardService quota = new QuotaGuardService(redis, 10, 100);
        ApiError err = assertThrows(ApiError.class, () -> quota.reserve(1L, "REVIEW"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, err.getStatusCode());
    }

    @Test
    void danmuBroadcasterEnforcesGlobalSubscriberCapAcrossRooms() {
        DanmuRoomBroadcaster broadcaster = new DanmuRoomBroadcaster(
                10, 2, 60_000L, 10, 100, 10, 10, timeout -> new SseEmitter(timeout), null);
        try {
            SseEmitter e1 = broadcaster.subscribe("video-a", 1L, "127.0.0.1");
            SseEmitter e2 = broadcaster.subscribe("video-b", 2L, "127.0.0.1");
            assertEquals(2, broadcaster.totalSubscriberCount());
            ApiError capped = assertThrows(ApiError.class,
                    () -> broadcaster.subscribe("video-c", 3L, "127.0.0.1"));
            assertEquals(HttpStatus.TOO_MANY_REQUESTS, capped.getStatusCode());
            assertTrue(e1 != null && e2 != null);
            broadcaster.shutdown();
            assertEquals(0, broadcaster.totalSubscriberCount());
        } finally {
            broadcaster.shutdown();
        }
    }
}
