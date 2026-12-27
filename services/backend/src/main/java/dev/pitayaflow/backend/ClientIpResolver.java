package dev.pitayaflow.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * Resolves the caller's real IP address safely behind optional trusted reverse proxies.
 *
 * <p>When {@code trustForwardedHeaders} is enabled, selects the rightmost untrusted hop in
 * {@code X-Forwarded-For} (based on {@code trustedProxyHops}) instead of the client-spoofable
 * leftmost entry, preventing rate-limit bypass via forged {@code X-Forwarded-For} headers.
 */
@Component
public final class ClientIpResolver {
    private final boolean trustForwardedHeaders;
    private final int trustedProxyHops;

    @Autowired
    public ClientIpResolver(
            @Value("${pf.auth.trust-forwarded-headers:false}") boolean trustForwardedHeaders,
            @Value("${pf.auth.trusted-proxy-hops:1}") int trustedProxyHops) {
        this.trustForwardedHeaders = trustForwardedHeaders;
        this.trustedProxyHops = Math.max(1, trustedProxyHops);
    }

    public String resolve(@Nullable HttpServletRequest request) {
        if (request == null) return "local";
        if (trustForwardedHeaders) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                String[] parts = forwarded.split(",");
                java.util.List<String> hops = new java.util.ArrayList<>(parts.length);
                for (String part : parts) {
                    String trimmed = part.trim();
                    if (!trimmed.isEmpty()) hops.add(trimmed);
                }
                if (!hops.isEmpty()) {
                    // Rightmost entries are appended by trusted proxies; pick the entry immediately before them.
                    int clientIndex = Math.max(0, hops.size() - trustedProxyHops);
                    return hops.get(clientIndex);
                }
            }
            String real = request.getHeader("X-Real-IP");
            if (real != null && !real.isBlank()) return real.trim();
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "local" : remote.trim();
    }
}
