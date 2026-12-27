package dev.pitayaflow.backend.upload;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/imports/url")
public final class LinkImportController {
    public record SubmitRequest(
            @JsonAlias({"source_url", "sourceUrl"}) String url,
            String title,
            @JsonAlias("private_study_confirmed") Boolean privateStudyConfirmed) {}

    private final LinkImportService imports;

    private final boolean enabled;

    public LinkImportController(LinkImportService imports, @Nullable ImportFetcher fetcher) {
        this.imports = imports;
        // Default closed. The API and worker must both have the isolated importer installed.
        this.enabled = fetcher != null && imports.hasAllowedHosts();
    }

    @GetMapping("/capabilities")
    public Map<String, Boolean> capabilities() {
        return Map.of("enabled", enabled);
    }

    private static long owner(HttpServletRequest req) {
        return (long) req.getAttribute("pf_user_id");
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> submit(@RequestBody SubmitRequest input, HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        if (!enabled) throw ApiError.serviceUnavailable(LinkImportWorker.FAILURE_UNCONFIGURED);
        Map<String, Object> result = imports.submit(owner(req), input.url(), input.title(),
                Boolean.TRUE.equals(input.privateStudyConfirmed()));
        HttpStatus status = Boolean.TRUE.equals(result.get("reused")) ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status).body(result);
    }

    @GetMapping
    public List<Map<String, Object>> list(HttpServletRequest req) {
        return imports.list(owner(req));
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable String id, HttpServletRequest req) {
        return imports.get(owner(req), id);
    }

    @PostMapping("/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable String id, HttpServletRequest req) {
        return imports.cancel(owner(req), id);
    }
}
