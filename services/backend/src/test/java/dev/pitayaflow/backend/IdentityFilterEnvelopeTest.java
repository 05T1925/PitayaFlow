package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** PF-LV-M1 A5 (M5): an anonymous /api/v1 request gets the C4 envelope from the filter, not the container error page. */
class IdentityFilterEnvelopeTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    static final ErrorCodes CODES=new ErrorCodes(MAPPER,Path.of("../../packages/contracts/error-codes.json"));

    @Test void m5AnonymousMediaListIs401WithTheEnvelope() throws Exception {
        IdentityService identity=mock(IdentityService.class);
        when(identity.resolve(null)).thenThrow(ApiError.unauthorized());
        var filter=new IdentityFilter(identity,CODES,MAPPER);
        var request=new MockHttpServletRequest("GET","/api/v1/media");var response=new MockHttpServletResponse();
        FilterChain chain=mock(FilterChain.class);
        filter.doFilter(request,response,chain);
        verify(chain,never()).doFilter(any(),any());
        assertEquals(401,response.getStatus());
        assertNull(response.getErrorMessage(),"no container error page (sendError) was used");
        assertTrue(response.getContentType().startsWith("application/json"),response.getContentType());
        JsonNode body=MAPPER.readTree(response.getContentAsByteArray());
        assertEquals(List.of("status","code","message"),List.copyOf(iterable(body)));
        assertEquals(401,body.path("status").asInt());
        assertEquals("UNAUTHORIZED",body.path("code").asText());
        assertEquals(CODES.message("UNAUTHORIZED"),body.path("message").asText());
        assertFalse(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8).contains("login required"),"the English reason is not echoed");
    }

    @Test void theApplicationUsesTheEnvelopeConstructor() throws Exception {
        var constructor=IdentityFilter.class.getDeclaredConstructor(IdentityService.class,ErrorCodes.class,ObjectMapper.class);
        assertTrue(constructor.isAnnotationPresent(Autowired.class),"Spring must build the filter with the error table");
    }

    @Test void publicPathsStillPassThrough() throws Exception {
        var filter=new IdentityFilter(mock(IdentityService.class),CODES,MAPPER);
        for(String path:List.of("/api/v1/login","/actuator/health","/")) {
            var chain=mock(FilterChain.class);var response=new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("GET",path),response,chain);
            verify(chain).doFilter(any(),any());
            assertEquals(200,response.getStatus(),path);
        }
    }

    @Test void optionsPreflightPassesThroughWithoutAuth() throws Exception {
        IdentityService identity=mock(IdentityService.class);
        var filter=new IdentityFilter(identity,CODES,MAPPER);
        var request=new MockHttpServletRequest("OPTIONS","/api/v1/community/feed");
        var response=new MockHttpServletResponse();
        var chain=mock(FilterChain.class);
        filter.doFilter(request,response,chain);
        verify(chain).doFilter(request,response);
        verify(identity,never()).resolve(any());
    }

    @Test void publicCommunityReadRoutesSupportOptionalAuthAndRejectInvalidTokens() throws Exception {
        IdentityService identity=mock(IdentityService.class);
        when(identity.resolve("Bearer good-token")).thenReturn(42L);
        when(identity.resolve("Bearer bad-token")).thenThrow(ApiError.unauthorized());
        when(identity.resolve(null)).thenThrow(ApiError.unauthorized());
        var filter=new IdentityFilter(identity,CODES,MAPPER);

        // Anonymous GET to all 5 public community read routes passes with pf_user_id == null.
        for(String path:List.of(
                "/api/v1/community/channels",
                "/api/v1/community/feed",
                "/api/v1/community/users/42/space",
                "/api/v1/community/videos/vid-1/comments",
                "/api/v1/community/videos/vid-1/danmu/stream")) {
            var req=new MockHttpServletRequest("GET",path);
            var res=new MockHttpServletResponse();
            var chain=mock(FilterChain.class);
            filter.doFilter(req,res,chain);
            verify(chain).doFilter(req,res);
            assertNull(req.getAttribute("pf_user_id"),path);
        }

        // Valid Authorization header on public community GET attaches pf_user_id.
        var authedReq=new MockHttpServletRequest("GET","/api/v1/community/feed");
        authedReq.addHeader("Authorization","Bearer good-token");
        var authedRes=new MockHttpServletResponse();
        var authedChain=mock(FilterChain.class);
        filter.doFilter(authedReq,authedRes,authedChain);
        verify(authedChain).doFilter(authedReq,authedRes);
        assertEquals(42L,authedReq.getAttribute("pf_user_id"));

        // Invalid Authorization header on public community GET returns 401 JSON envelope.
        var badReq=new MockHttpServletRequest("GET","/api/v1/community/feed");
        badReq.addHeader("Authorization","Bearer bad-token");
        var badRes=new MockHttpServletResponse();
        var badChain=mock(FilterChain.class);
        filter.doFilter(badReq,badRes,badChain);
        verify(badChain,never()).doFilter(any(),any());
        assertEquals(401,badRes.getStatus());
        JsonNode badBody=MAPPER.readTree(badRes.getContentAsByteArray());
        assertEquals("UNAUTHORIZED",badBody.path("code").asText());

        // Write route (POST comment) still requires auth.
        var postReq=new MockHttpServletRequest("POST","/api/v1/community/videos/vid-1/comments");
        var postRes=new MockHttpServletResponse();
        var postChain=mock(FilterChain.class);
        filter.doFilter(postReq,postRes,postChain);
        verify(postChain,never()).doFilter(any(),any());
        assertEquals(401,postRes.getStatus());
    }

    @Test void publicVideoPrefixesAllowAnonymousReadsAndOptionalBearer() throws Exception {
        IdentityService identity = mock(IdentityService.class);
        when(identity.resolve("Bearer good-token")).thenReturn(42L);
        var filter = new IdentityFilter(identity, CODES, MAPPER);
        for (String path : List.of(
                "/api/v1/videos", "/api/v1/videos/video-1", "/api/v1/videos/video-1/playback",
                "/api/v1/videos/video-1/segments", "/api/v1/videos/video-1/captions",
                "/api/v1/videos/video-1/captions/page", "/api/v1/videos/video-1/captions.vtt",
                "/api/v1/videos/video-1/captions.srt", "/api/v1/videos/video-1/danmu",
                "/api/v1/videos/video-1/danmu/window", "/api/v1/videos/video-1/danmu/search",
                "/api/v1/videos/video-1/danmu/density", "/api/v1/videos/video-1/danmu/stream",
                "/api/v1/videos/video-1/cover", "/api/v1/videos/video-1/keyframes/12/image",
                "/api/v1/public/videos", "/api/v1/public/videos/video-1",
                "/api/v1/public/videos/video-1/playback")) {
            var request = new MockHttpServletRequest("GET", path);
            var response = new MockHttpServletResponse();
            var chain = mock(FilterChain.class);
            filter.doFilter(request, response, chain);
            verify(chain).doFilter(request, response);
            assertNull(request.getAttribute("pf_user_id"), path);
        }

        var authenticated = new MockHttpServletRequest("GET", "/api/v1/public/videos/video-1/playback");
        authenticated.addHeader("Authorization", "Bearer good-token");
        var authenticatedResponse = new MockHttpServletResponse();
        var authenticatedChain = mock(FilterChain.class);
        filter.doFilter(authenticated, authenticatedResponse, authenticatedChain);
        verify(authenticatedChain).doFilter(authenticated, authenticatedResponse);
        assertEquals(42L, authenticated.getAttribute("pf_user_id"));
    }

    @Test void prometheusLoopbackRequiresBearerWhenForwarded() throws Exception {
        IdentityService identity = mock(IdentityService.class);
        when(identity.resolve("Bearer admin-token")).thenReturn(7L);
        doNothing().when(identity).requireAdmin(7L);
        when(identity.resolve(null)).thenThrow(ApiError.unauthorized());
        var filter = new IdentityFilter(identity, CODES, MAPPER);

        var direct = new MockHttpServletRequest("GET", "/actuator/prometheus");
        direct.setRemoteAddr("127.0.0.1");
        var directResponse = new MockHttpServletResponse();
        var directChain = mock(FilterChain.class);
        filter.doFilter(direct, directResponse, directChain);
        verify(directChain).doFilter(direct, directResponse);

        var forwarded = new MockHttpServletRequest("GET", "/actuator/prometheus");
        forwarded.setRemoteAddr("127.0.0.1");
        forwarded.addHeader("X-Forwarded-For", "203.0.113.5");
        var forwardedResponse = new MockHttpServletResponse();
        var forwardedChain = mock(FilterChain.class);
        filter.doFilter(forwarded, forwardedResponse, forwardedChain);
        verify(forwardedChain, never()).doFilter(any(), any());
        assertEquals(401, forwardedResponse.getStatus());

        var admin = new MockHttpServletRequest("GET", "/actuator/prometheus");
        admin.setRemoteAddr("127.0.0.1");
        admin.addHeader("X-Real-IP", "203.0.113.6");
        admin.addHeader("Authorization", "Bearer admin-token");
        var adminResponse = new MockHttpServletResponse();
        var adminChain = mock(FilterChain.class);
        filter.doFilter(admin, adminResponse, adminChain);
        verify(adminChain).doFilter(admin, adminResponse);
        verify(identity).requireAdmin(7L);
    }

    @Test void spaHistoryRoutesForwardToIndexAndUnknownPathsReturn404() throws Exception {
        var filter=new IdentityFilter(mock(IdentityService.class),CODES,MAPPER);
        for(String spaPath:List.of("/login","/videos","/community","/workbench","/workbench/m-123","/creator","/space/42","/runs/att-9")) {
            var req=new MockHttpServletRequest("GET",spaPath);
            var res=new MockHttpServletResponse();
            var chain=mock(FilterChain.class);
            filter.doFilter(req,res,chain);
            verify(chain,never()).doFilter(any(),any());
            assertEquals("/index.html",res.getForwardedUrl(),spaPath);
        }
        for(String unknown:List.of("/other","/workbench.js","/unknown/deep")) {
            var req=new MockHttpServletRequest("GET",unknown);
            var res=new MockHttpServletResponse();
            var chain=mock(FilterChain.class);
            filter.doFilter(req,res,chain);
            verify(chain,never()).doFilter(any(),any());
            assertEquals(404,res.getStatus(),unknown);
            assertNull(res.getForwardedUrl(),unknown);
        }
    }

    @Test void corsConfigRequiresExtensionAllowlistUnlessWildcardIsExplicit() {
        var cors=new CorsConfig("https://study.pitayaflow.dev").buildCorsConfiguration();
        assertNotNull(cors.checkOrigin("http://localhost:5173"));
        assertNotNull(cors.checkOrigin("http://127.0.0.1:18080"));
        assertNull(cors.checkOrigin("chrome-extension://abcdefghijklmnopabcdefghijklmnop"));
        assertNotNull(cors.checkOrigin("https://study.pitayaflow.dev"));
        assertNull(cors.checkOrigin("https://evil.example.com"));
        assertTrue(cors.getAllowedMethods().containsAll(List.of("GET","POST","PUT","DELETE","OPTIONS")));
        assertTrue(cors.getAllowedHeaders().containsAll(List.of("Authorization","Content-Type","Idempotency-Key")));

        var allowlisted = new CorsConfig("", "abcdefghijklmnopabcdefghijklmnop").buildCorsConfiguration();
        assertNotNull(allowlisted.checkOrigin("chrome-extension://abcdefghijklmnopabcdefghijklmnop"));
        assertNull(allowlisted.checkOrigin("chrome-extension://zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"));

        var wildcard = new CorsConfig("", "", true).buildCorsConfiguration();
        assertNotNull(wildcard.checkOrigin("chrome-extension://unknown-extension-id"));
    }

    private static List<String> iterable(JsonNode node){var names=new java.util.ArrayList<String>();node.fieldNames().forEachRemaining(names::add);return names;}
}
