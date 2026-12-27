package dev.pitayaflow.backend.credentials;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Authenticated write-only REST API for per-user BYOK provider credentials.
 * Plaintext secrets are never returned in any endpoint response.
 */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/credentials")
public final class UserCredentialController {
    public record UpsertCredentialRequest(
            @JsonAlias({"provider_id", "providerId"}) String providerId,
            @JsonAlias({"base_url", "baseUrl"}) @Nullable String baseUrl,
            @JsonAlias({"model_name", "modelName"}) @Nullable String modelName,
            @JsonAlias({"api_key", "apiKey"}) String apiKey) {}

    private final UserCredentialService credentials;

    public UserCredentialController(UserCredentialService credentials) {
        this.credentials = credentials;
    }

    private static long owner(HttpServletRequest req) {
        Object value = req.getAttribute("pf_user_id");
        if (!(value instanceof Number id)) {
            throw ApiError.unauthorized();
        }
        return id.longValue();
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest req) {
        return credentials.listMasked(owner(req));
    }

    @PutMapping("/{slotScope}")
    public Map<String, Object> upsert(
            @PathVariable String slotScope,
            @RequestBody UpsertCredentialRequest input,
            HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return credentials.upsert(
                owner(req),
                slotScope,
                input.providerId(),
                input.baseUrl(),
                input.modelName(),
                input.apiKey());
    }

    @DeleteMapping("/{slotScope}")
    public Map<String, Object> revoke(@PathVariable String slotScope, HttpServletRequest req) {
        return credentials.revoke(owner(req), slotScope);
    }
}
