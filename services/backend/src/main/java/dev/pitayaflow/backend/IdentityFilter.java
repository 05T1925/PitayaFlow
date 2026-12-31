package dev.pitayaflow.backend;

// Bearer session authentication filter; binds verified pf_user_id onto private routes.

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
final class IdentityFilter extends OncePerRequestFilter {
    private static final Set<String> SPA_EXACT_ROUTES = Set.of(
            "/login", "/videos", "/community", "/workbench", "/creator", "/assistant", "/traces", "/cards", "/favorites", "/history");
    private static final Pattern SPA_DEEP_ROUTE = Pattern.compile("^/(workbench|watch|space|runs|traces)/[^./]+$");
    private static final Pattern PUBLIC_PLAYBACK = Pattern.compile("^/api/v1/(?:public/)?videos/[^/]+/(?:play|playback)$");
    private static final Pattern PUBLIC_COMMUNITY_GET = Pattern.compile(
            "^/api/v1/(?:search(?:/(?:suggest|trending))?"
            + "|community/(?:channels|feed|trending|series(?:/[^/]+)?|users/[^/]+/space"
            + "|videos/[^/]+/(?:comments|related|series|presence|danmu/(?:stream|density)))"
            + "|(?:public/)?videos(?:/(?!mine$)[^/]+)?"
            + "|(?:public/)?videos/[^/]+/(?:play|playback|segments|captions(?:/page)?|captions[.](?:vtt|srt)"
            + "|danmu(?:/(?:window|search|density|stream))?|cover|keyframes(?:/[^/]+/image)?))$");

    private final IdentityService identity;
    private final ErrorCodes codes;
    private final ObjectMapper mapper;

    @Autowired
    IdentityFilter(IdentityService identity, ErrorCodes codes, ObjectMapper mapper) {
        this.identity = identity;
        this.codes = codes;
        this.mapper = mapper;
    }

    /** Status-only seam for unit tests that predate the envelope (VideoQaAccessTest); the application uses the one above. */
    IdentityFilter(IdentityService identity) { this(identity, null, null); }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        if ("OPTIONS".equalsIgnoreCase(req.getMethod())) {
            chain.doFilter(req, res);
            return;
        }
        String path = req.getRequestURI();
        if (path.startsWith("/internal/agent/")) {
            if (!isLoopbackAddress(req.getRemoteAddr())) {
                refuse(res, ApiError.forbidden("FORBIDDEN"));
                return;
            }
            chain.doFilter(req, res);
            return;
        }
        if (path.equals("/actuator/prometheus")) {
            if (isLoopbackAddress(req.getRemoteAddr()) && !hasForwardedHeaders(req)) {
                chain.doFilter(req, res);
                return;
            }
            try {
                long uid = identity.resolve(req.getHeader("Authorization"));
                identity.requireAdmin(uid);
                chain.doFilter(req, res);
            } catch (ApiError e) {
                refuse(res, e);
            } catch (org.springframework.dao.DataAccessException e) {
                refuse(res, ApiError.serviceUnavailable("SERVICE_UNAVAILABLE"));
            }
            return;
        }
        if (path.equals("/") || path.equals("/index.html") || path.equals("/media-auth-sw.js") || path.startsWith("/assets/")
                || path.equals("/actuator/health") || path.equals("/actuator/health/liveness")
                || path.equals("/actuator/health/readiness") || path.equals("/api/v1/login")
                || path.equals("/api/v1/bootstrap")
                || ("GET".equalsIgnoreCase(req.getMethod()) && path.equals("/api/v1/auth/config"))
                || ("POST".equalsIgnoreCase(req.getMethod()) && path.equals("/api/v1/auth/register"))) {
            chain.doFilter(req, res);
            return;
        }
        if (!path.startsWith("/api/v1/")) {
            if ("GET".equalsIgnoreCase(req.getMethod()) && isSpaHistoryPath(path)) {
                req.getRequestDispatcher("/index.html").forward(req, res);
                return;
            }
            res.sendError(404);
            return;
        }
        if (isOptionalAuthCommunityRead(req.getMethod(), path)) {
            String authorization = req.getHeader("Authorization");
            if (authorization == null) {
                chain.doFilter(req, res);
                return;
            }
            try {
                req.setAttribute("pf_user_id", identity.resolve(authorization));
                chain.doFilter(req, res);
            } catch (ApiError e) {
                refuse(res, e);
            } catch (org.springframework.dao.DataAccessException e) {
                refuse(res, ApiError.serviceUnavailable("SERVICE_UNAVAILABLE"));
            }
            return;
        }
        try {
            req.setAttribute("pf_user_id", identity.resolve(req.getHeader("Authorization")));
            chain.doFilter(req, res);
        } catch (ApiError e) {
            refuse(res, e);
        } catch (org.springframework.dao.DataAccessException e) {
            refuse(res, ApiError.serviceUnavailable("SERVICE_UNAVAILABLE"));
        }
    }

    static boolean isLoopbackAddress(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) return false;
        String clean = remoteAddr.trim();
        return "127.0.0.1".equals(clean) || "::1".equals(clean) || "0:0:0:0:0:0:0:1".equals(clean);
    }

    private static boolean hasForwardedHeaders(HttpServletRequest req) {
        return hasHeader(req, "X-Forwarded-For")
                || hasHeader(req, "Forwarded")
                || hasHeader(req, "X-Real-IP");
    }

    private static boolean hasHeader(HttpServletRequest req, String name) {
        var values = req.getHeaders(name);
        if (values == null) return false;
        while (values.hasMoreElements()) {
            if (!values.nextElement().isBlank()) return true;
        }
        return false;
    }

    static boolean isOptionalAuthCommunityRead(String method, String path) {
        if (path == null) return false;
        if ("HEAD".equalsIgnoreCase(method)) return PUBLIC_PLAYBACK.matcher(path).matches();
        return "GET".equalsIgnoreCase(method) && PUBLIC_COMMUNITY_GET.matcher(path).matches();
    }

    static boolean isSpaHistoryPath(String path) {
        if (path == null || path.isEmpty() || path.contains(".")) {
            return false;
        }
        if (path.startsWith("/api/") || path.startsWith("/internal/")
                || path.startsWith("/actuator/") || path.startsWith("/assets/")) {
            return false;
        }
        String normalized = path.length() > 1 && path.endsWith("/")
                ? path.substring(0, path.length() - 1)
                : path;
        return SPA_EXACT_ROUTES.contains(normalized) || SPA_DEEP_ROUTE.matcher(normalized).matches();
    }

    /**
     * PF-LV-M1 A5: the filter runs before the dispatcher, so the error advice never sees this refusal.
     * Write the same {status, code, message} envelope directly instead of the container's error page.
     */
    private void refuse(HttpServletResponse res, ApiError e) throws IOException {
        int status = e.getStatusCode().value();
        if (codes == null) { res.sendError(status); return; }
        byte[] body = mapper.writeValueAsBytes(ErrorEnvelopeAdvice.body(status, codes.resolve(status, e.getReason())));
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        res.setCharacterEncoding(StandardCharsets.UTF_8.name());
        res.setContentLength(body.length);
        res.getOutputStream().write(body);
    }
}
