package dev.pitayaflow.backend.memory;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** User-only host endpoints for managing version-guarded personal long-term memory. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/memory")
public final class PersonalMemoryController {
    public record CreateOrUpgradeRequest(
            String category,
            @JsonAlias({"fact_key", "factKey"}) String factKey,
            String content,
            @JsonAlias({"source_kind", "sourceKind"}) String sourceKind,
            @JsonAlias({"source_ref", "sourceRef"}) String sourceRef,
            @org.springframework.lang.Nullable String priority,
            @JsonAlias({"expires_at", "expiresAt"}) @org.springframework.lang.Nullable String expiresAt) {
        public CreateOrUpgradeRequest(String category, String factKey, String content, String sourceKind, String sourceRef) {
            this(category, factKey, content, sourceKind, sourceRef, null, null);
        }
    }

    public record UpdateRequest(String content, String category) {}

    public record MemorySettingsRequest(@JsonAlias({"memory_enabled", "memoryEnabled"}) boolean memoryEnabled) {}

    private final PersonalMemoryService memory;

    public PersonalMemoryController(PersonalMemoryService memory) {
        this.memory = memory;
    }

    private static long owner(HttpServletRequest req) {
        Object value = req.getAttribute("pf_user_id");
        if (!(value instanceof Long id)) {
            throw ApiError.unauthorized();
        }
        return id;
    }

    @GetMapping
    public Map<String, Object> list(
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String status,
            @RequestParam(name = "cursor_id", required = false) String cursorId,
            @RequestParam(required = false, defaultValue = "50") int limit,
            HttpServletRequest req) {
        long uid = owner(req);
        if (status != null || cursorId != null || limit != 50) {
            Map<String, Object> page = memory.listPaged(uid, status, category, cursorId, limit);
            page.put("memory_enabled", memory.isMemoryEnabled(uid));
            page.put("count", ((List<?>) page.getOrDefault("items", List.of())).size());
            return page;
        }
        List<Map<String, Object>> items = memory.list(uid, category);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("count", items.size());
        body.put("memory_enabled", memory.isMemoryEnabled(uid));
        body.put("items", items);
        return body;
    }

    @GetMapping("/settings")
    public Map<String, Object> settings(HttpServletRequest req) {
        return memory.getMemorySettings(owner(req));
    }

    @org.springframework.web.bind.annotation.PatchMapping("/settings")
    public Map<String, Object> updateSettings(@RequestBody MemorySettingsRequest input, HttpServletRequest req) {
        if (input == null) throw ApiError.bad("request body is required");
        return memory.updateMemorySettings(owner(req), input.memoryEnabled());
    }

    @GetMapping("/suggestions/from-weakness")
    public Map<String, Object> suggestionsFromWeakness(HttpServletRequest req) {
        return memory.suggestionsFromWeakness(owner(req));
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> upsert(
            @RequestBody CreateOrUpgradeRequest input,
            HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        Map<String, Object> saved = memory.upsert(
                owner(req), input.category(), input.factKey(), input.content(), input.sourceKind(), input.sourceRef(),
                input.priority(), input.expiresAt());
        HttpStatus status = Boolean.TRUE.equals(saved.get("created")) ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(saved);
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(
            @PathVariable String id,
            @RequestBody UpdateRequest input,
            HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return memory.update(owner(req), id, input.content(), input.category());
    }

    @PostMapping("/{id}/pause")
    public Map<String, Object> pause(@PathVariable String id, HttpServletRequest req) {
        return memory.pause(owner(req), id);
    }

    @PostMapping("/{id}/resume")
    public Map<String, Object> resume(@PathVariable String id, HttpServletRequest req) {
        return memory.resume(owner(req), id);
    }

    public record ConflictCheckRequest(
            String category,
            @JsonAlias({"fact_key", "factKey"}) String factKey,
            String content) {}

    @GetMapping("/{id}/audit")
    public Map<String, Object> audit(@PathVariable String id, HttpServletRequest req) {
        return memory.auditHistory(owner(req), id);
    }

    @PostMapping("/check-conflict")
    public Map<String, Object> checkConflict(@RequestBody ConflictCheckRequest input, HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return memory.checkConflicts(owner(req), input.category(), input.factKey(), input.content());
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> revoke(@PathVariable String id, HttpServletRequest req) {
        return memory.revoke(owner(req), id);
    }
}
