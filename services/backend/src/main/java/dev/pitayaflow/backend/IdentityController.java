package dev.pitayaflow.backend;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@RestController
@ConditionalOnProperty(name="pf.role",havingValue="api",matchIfMissing=true)
@RequestMapping("/api/v1")
final class IdentityController {
    private final IdentityService identity;
    private final boolean trustForwardedHeaders;
    @Autowired
    IdentityController(IdentityService identity,
            @Value("${pf.auth.trust-forwarded-headers:false}") boolean trustForwardedHeaders) {
        this.identity = identity;
        this.trustForwardedHeaders = trustForwardedHeaders;
    }
    IdentityController(IdentityService identity) { this(identity, false); }
    record Credentials(String username, String password) {}
    record Bootstrap(String token, String username, String password) {}
    record Registration(String username, String password, String display_name, String invite_code, String role) {}
    record Invite(int max_uses, String expires_at) {}
    @PostMapping("/bootstrap") @ResponseStatus(HttpStatus.CREATED)
    Map<String,String> bootstrap(@RequestBody Bootstrap b) { identity.bootstrap(b.token(), b.username(), b.password()); return Map.of("status", "created"); }
    @PostMapping("/login") Map<String,Object> login(@RequestBody Credentials c, HttpServletRequest request) {
        return identity.login(c.username(), c.password(), clientIp(request));
    }
    @GetMapping("/auth/config") Map<String,Object> authConfig() { return identity.config(); }
    @PostMapping("/auth/register") @ResponseStatus(HttpStatus.CREATED)
    Map<String,Object> register(@RequestBody Registration input) {
        return identity.register(input.username(), input.password(), input.display_name(), input.invite_code());
    }
    @PostMapping("/auth/logout") Map<String,String> logout(HttpServletRequest request) {
        identity.logout(token(request)); return Map.of("status", "logged_out");
    }
    @PostMapping("/auth/logout-all") Map<String,String> logoutAll(HttpServletRequest request) {
        identity.logoutAll((long) request.getAttribute("pf_user_id"), token(request)); return Map.of("status", "logged_out_all");
    }
    @GetMapping("/auth/me") Map<String,Object> me(HttpServletRequest request) {
        return identity.me((long) request.getAttribute("pf_user_id"));
    }
    @PostMapping("/admin/invites") @ResponseStatus(HttpStatus.CREATED)
    Map<String,Object> invite(@RequestBody Invite input, HttpServletRequest request) {
        Instant expires = null;
        if (input.expires_at() != null && !input.expires_at().isBlank()) {
            try { expires = Instant.parse(input.expires_at().trim()); }
            catch (java.time.format.DateTimeParseException badDate) { throw ApiError.bad("INVALID_EXPIRES_AT"); }
        }
        return identity.createInvite((long) request.getAttribute("pf_user_id"), input.max_uses(), expires);
    }
    @PostMapping("/users") @ResponseStatus(HttpStatus.CREATED)
    Map<String,String> create(@RequestBody Credentials c, HttpServletRequest request) {
        identity.requireAdmin((long) request.getAttribute("pf_user_id")); identity.create(c.username(), c.password(), "USER");
        return Map.of("status", "created");
    }
    private static String token(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        return header != null && header.startsWith("Bearer ") ? header.substring(7).trim() : "";
    }
    private String clientIp(HttpServletRequest request) {
        if (trustForwardedHeaders) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) return forwarded.split(",", 2)[0].trim();
            String real = request.getHeader("X-Real-IP");
            if (real != null && !real.isBlank()) return real.trim();
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "local" : remote.trim();
    }
}
