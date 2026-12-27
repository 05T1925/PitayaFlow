package dev.pitayaflow.backend.trace;

import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Owner-scoped Trace Studio read endpoints. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/traces")
public final class TraceStudioController {
    private final TraceStudioService traces;

    public TraceStudioController(TraceStudioService traces) {
        this.traces = traces;
    }

    private static long owner(HttpServletRequest req) {
        Object value = req.getAttribute("pf_user_id");
        if (!(value instanceof Long id)) {
            throw ApiError.unauthorized();
        }
        return id;
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest req) {
        List<Map<String, Object>> items = traces.listRecent(owner(req));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("count", items.size());
        body.put("items", items);
        return body;
    }

    @GetMapping("/health")
    public Map<String, Object> health(HttpServletRequest req) {
        return traces.health(owner(req));
    }

    @GetMapping("/analytics")
    public Map<String, Object> analytics(HttpServletRequest req) {
        return traces.analytics(owner(req));
    }

    @GetMapping("/compare")
    public Map<String, Object> compare(
            @org.springframework.web.bind.annotation.RequestParam("a") String attemptA,
            @org.springframework.web.bind.annotation.RequestParam("b") String attemptB,
            HttpServletRequest req) throws Exception {
        return traces.compare(owner(req), attemptA, attemptB);
    }

    @GetMapping("/{attemptId}")
    public Map<String, Object> detail(@PathVariable String attemptId, HttpServletRequest req) throws Exception {
        return traces.getDetail(owner(req), attemptId);
    }
}
