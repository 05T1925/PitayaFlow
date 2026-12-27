package dev.pitayaflow.backend;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * Resolves the caller's real IP address safely behind optional trusted reverse proxies.
 *
 * <p>When {@code trustForwardedHeaders} is enabled AND {@code request.getRemoteAddr()} belongs to
 * one of the configured {@code trustedProxies} CIDR/IP ranges, selects the rightmost untrusted hop
 * in {@code X-Forwarded-For} (based on {@code trustedProxyHops}) instead of the client-spoofable
 * leftmost entry, preventing rate-limit bypass via forged {@code X-Forwarded-For} headers.
 */
@Component
public final class ClientIpResolver {
    public static final String DEFAULT_TRUSTED_PROXIES =
            "127.0.0.1/32,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16";

    private final boolean trustForwardedHeaders;
    private final int trustedProxyHops;
    private final List<CidrMatcher> trustedProxies;

    @Autowired
    public ClientIpResolver(
            @Value("${pf.auth.trust-forwarded-headers:false}") boolean trustForwardedHeaders,
            @Value("${pf.auth.trusted-proxy-hops:1}") int trustedProxyHops,
            @Value("${pf.auth.trusted-proxies:" + DEFAULT_TRUSTED_PROXIES + "}") String trustedProxiesSpec) {
        this.trustForwardedHeaders = trustForwardedHeaders;
        this.trustedProxyHops = Math.max(1, trustedProxyHops);
        this.trustedProxies = parseTrustedProxies(trustedProxiesSpec);
    }

    /** Convenience test seam using default loopback + RFC1918 private proxy ranges. */
    public ClientIpResolver(boolean trustForwardedHeaders, int trustedProxyHops) {
        this(trustForwardedHeaders, trustedProxyHops, DEFAULT_TRUSTED_PROXIES);
    }

    public String resolve(@Nullable HttpServletRequest request) {
        if (request == null) return "local";
        String remote = request.getRemoteAddr();
        String cleanRemote = remote == null || remote.isBlank() ? "local" : remote.trim();
        if (trustForwardedHeaders && isTrustedProxy(cleanRemote)) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                String[] parts = forwarded.split(",");
                List<String> hops = new ArrayList<>(parts.length);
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
        return cleanRemote;
    }

    boolean isTrustedProxy(String remoteAddr) {
        if (trustedProxies.isEmpty()) {
            return false;
        }
        InetAddress candidate = parseIpLiteral(remoteAddr);
        if (candidate == null) {
            return false;
        }
        for (CidrMatcher matcher : trustedProxies) {
            if (matcher.matches(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static List<CidrMatcher> parseTrustedProxies(@Nullable String spec) {
        if (spec == null || spec.isBlank()) {
            return List.of();
        }
        List<CidrMatcher> matchers = new ArrayList<>();
        for (String raw : spec.split(",")) {
            String token = raw.trim();
            if (token.isEmpty()) continue;
            CidrMatcher parsed = CidrMatcher.parse(token);
            if (parsed != null) {
                matchers.add(parsed);
            }
        }
        return List.copyOf(matchers);
    }

    @Nullable
    private static InetAddress parseIpLiteral(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.trim();
        int zone = clean.indexOf('%');
        if (zone > 0) clean = clean.substring(0, zone);
        if (clean.startsWith("[") && clean.endsWith("]")) {
            clean = clean.substring(1, clean.length() - 1);
        }
        // Reject hostnames so we never trigger DNS resolution on untrusted remote strings.
        if (!clean.matches("^[0-9a-fA-F:.]+$")) {
            return null;
        }
        try {
            return InetAddress.getByName(clean);
        } catch (UnknownHostException ignored) {
            return null;
        }
    }

    private record CidrMatcher(byte[] network, int prefixBits) {
        @Nullable
        static CidrMatcher parse(String token) {
            int slash = token.indexOf('/');
            String ipPart = slash >= 0 ? token.substring(0, slash).trim() : token;
            InetAddress addr = parseIpLiteral(ipPart);
            if (addr == null) return null;
            byte[] bytes = addr.getAddress();
            int maxBits = bytes.length * 8;
            int prefix = maxBits;
            if (slash >= 0) {
                try {
                    prefix = Integer.parseInt(token.substring(slash + 1).trim());
                } catch (NumberFormatException ignored) {
                    return null;
                }
                if (prefix < 0 || prefix > maxBits) return null;
            }
            return new CidrMatcher(bytes, prefix);
        }

        boolean matches(InetAddress candidate) {
            byte[] other = candidate.getAddress();
            if (other.length != network.length) return false;
            int fullBytes = prefixBits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (network[i] != other[i]) return false;
            }
            int remainingBits = prefixBits % 8;
            if (remainingBits > 0) {
                int mask = (0xFF << (8 - remainingBits)) & 0xFF;
                return (network[fullBytes] & mask) == (other[fullBytes] & mask);
            }
            return true;
        }
    }
}
