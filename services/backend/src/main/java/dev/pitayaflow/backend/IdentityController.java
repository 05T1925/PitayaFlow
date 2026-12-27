package dev.pitayaflow.backend;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@RestController
@ConditionalOnProperty(name="pf.role",havingValue="api",matchIfMissing=true)
@RequestMapping("/api/v1")
final class IdentityController {
    private final IdentityService identity;
    private final ClientIpResolver ipResolver;
    @Autowired
    IdentityController(IdentityService identity, ClientIpResolver ipResolver) {
        this.identity = identity;
        this.ipResolver = ipResolver;
    }
    IdentityController(IdentityService identity, boolean trustForwardedHeaders) {
        this(identity, new ClientIpResolver(trustForwardedHeaders, 1));
    }
    IdentityController(IdentityService identity) { this(identity, false); }
    record Credentials(String username, String password) {}
    record Bootstrap(String token, String username, String password) {}
    record Registration(String username, String password, String display_name, String invite_code, String role) {}
    record Invite(int max_uses, String expires_at) {}
    record PasswordChange(String current_password, String new_password) {}
    record RoleUpdate(String role) {}
    @PostMapping("/bootstrap") @ResponseStatus(HttpStatus.CREATED)
    Map<String,String> bootstrap(@RequestBody Bootstrap b) { identity.bootstrap(b.token(), b.username(), b.password()); return Map.of("status", "created"); }
    @PostMapping("/login") Map<String,Object> login(@RequestBody Credentials c, HttpServletRequest request) {
        return identity.login(c.username(), c.password(), ipResolver.resolve(request));
    }
    @GetMapping("/auth/config") Map<String,Object> authConfig() { return identity.config(); }
    @PostMapping("/auth/register") @ResponseStatus(HttpStatus.CREATED)
    Map<String,Object> register(@RequestBody Registration input, HttpServletRequest request) {
        return identity.register(input.username(), input.password(), input.display_name(), input.invite_code(), ipResolver.resolve(request));
    }
    @PostMapping("/auth/password")
    Map<String,Object> changePassword(@RequestBody PasswordChange input, HttpServletRequest request) {
        return identity.changePassword((long) request.getAttribute("pf_user_id"), input.current_password(), input.new_password(), token(request));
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
    @PostMapping("/admin/users/{userId}/disable")
    Map<String,Object> disableUser(@PathVariable long userId, HttpServletRequest request) {
        return identity.disableUser((long) request.getAttribute("pf_user_id"), userId);
    }
    @PostMapping("/admin/users/{userId}/role")
    Map<String,Object> updateRole(@PathVariable long userId, @RequestBody RoleUpdate input, HttpServletRequest request) {
        return identity.updateRole((long) request.getAttribute("pf_user_id"), userId, input == null ? "" : input.role());
    }
    @GetMapping("/admin/users")
    Map<String,Object> listUsers(HttpServletRequest request) {
        return Map.of("items", identity.listUsers((long) request.getAttribute("pf_user_id")));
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
}
