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

    @Test void spaHistoryRoutesForwardToIndexAndUnknownPathsReturn404() throws Exception {
        var filter=new IdentityFilter(mock(IdentityService.class),CODES,MAPPER);
        for(String spaPath:List.of("/login","/library","/videos","/community","/workbench","/creator/watch","/traces","/sessions/m-123","/runs/att-9")) {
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

    @Test void corsConfigAllowsLocalhostExtensionAndConfiguredOrigins() {
        var cors=new CorsConfig("https://study.pitayaflow.dev").buildCorsConfiguration();
        assertNotNull(cors.checkOrigin("http://localhost:5173"));
        assertNotNull(cors.checkOrigin("http://127.0.0.1:18080"));
        assertNotNull(cors.checkOrigin("chrome-extension://abcdefghijklmnopabcdefghijklmnop"));
        assertNotNull(cors.checkOrigin("https://study.pitayaflow.dev"));
        assertNull(cors.checkOrigin("https://evil.example.com"));
        assertTrue(cors.getAllowedMethods().containsAll(List.of("GET","POST","PUT","DELETE","OPTIONS")));
        assertTrue(cors.getAllowedHeaders().containsAll(List.of("Authorization","Content-Type","Idempotency-Key")));
    }

    private static List<String> iterable(JsonNode node){var names=new java.util.ArrayList<String>();node.fieldNames().forEachRemaining(names::add);return names;}
}
