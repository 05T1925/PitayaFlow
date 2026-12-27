package dev.pitayaflow.backend;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Propagates or generates a sanitized per-request correlation ID in HTTP header {@code X-Request-Id}
 * and SLF4J MDC key {@code request_id}.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
final class RequestIdFilter extends OncePerRequestFilter {
    static final String HEADER = "X-Request-Id";
    static final String MDC_KEY = "request_id";
    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{8,64}$");

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String existing = MDC.get(MDC_KEY);
        if (existing != null && !existing.isBlank()) {
            if (res.getHeader(HEADER) == null) {
                res.setHeader(HEADER, existing);
            }
            chain.doFilter(req, res);
            return;
        }
        String incoming = req.getHeader(HEADER);
        String requestId = sanitizeOrGenerate(incoming);
        MDC.put(MDC_KEY, requestId);
        res.setHeader(HEADER, requestId);
        try {
            chain.doFilter(req, res);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }

    static String sanitizeOrGenerate(String raw) {
        if (raw != null) {
            String trimmed = raw.trim();
            if (SAFE_REQUEST_ID.matcher(trimmed).matches()) {
                return trimmed;
            }
        }
        return UUID.randomUUID().toString();
    }
}
