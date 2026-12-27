package dev.pitayaflow.backend;

import dev.pitayaflow.backend.observability.PitayaMetrics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Binds a bounded request_id into SLF4J MDC, echoes X-Request-Id for trace correlation,
 * and emits structured slow-request telemetry (>300ms) with Micrometer counters.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
final class RequestMdcFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(RequestMdcFilter.class);
    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("^[A-Za-z0-9_.-]{4,64}$");
    private static final long SLOW_REQUEST_THRESHOLD_MS = 300L;

    @Nullable
    private final PitayaMetrics metrics;

    @Autowired
    RequestMdcFilter(@Nullable PitayaMetrics metrics) {
        this.metrics = metrics;
    }

    RequestMdcFilter() {
        this(null);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String incoming = req.getHeader("X-Request-Id");
        String requestId = (incoming != null && SAFE_REQUEST_ID.matcher(incoming.trim()).matches())
                ? incoming.trim()
                : UUID.randomUUID().toString();
        MDC.put("request_id", requestId);
        res.setHeader("X-Request-Id", requestId);
        long startNanos = System.nanoTime();
        try {
            chain.doFilter(req, res);
        } finally {
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            if (elapsedMs > SLOW_REQUEST_THRESHOLD_MS) {
                log.warn("slow_http_request method={} uri={} status={} duration_ms={}",
                        req.getMethod(), req.getRequestURI(), res.getStatus(), elapsedMs);
                if (metrics != null) {
                    metrics.recordSlowRequest(req.getMethod());
                }
            }
            MDC.remove("request_id");
            MDC.remove("task_id");
            MDC.remove("attempt_id");
        }
    }
}
