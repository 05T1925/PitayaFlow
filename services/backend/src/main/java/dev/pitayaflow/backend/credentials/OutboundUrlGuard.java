package dev.pitayaflow.backend.credentials;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Validates the destination both when saving a BYOK route and immediately before using it. */
@Component
public final class OutboundUrlGuard {
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1");
    private static final Set<String> LOCAL_SUFFIXES = Set.of("localhost", "local", "internal");

    @FunctionalInterface
    interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final boolean allowLoopback;
    private final Resolver resolver;

    @Autowired
    public OutboundUrlGuard(@Value("${pf.byok.allow-loopback:false}") boolean allowLoopback) {
        this(allowLoopback, InetAddress::getAllByName);
    }

    OutboundUrlGuard(boolean allowLoopback, Resolver resolver) {
        this.allowLoopback = allowLoopback;
        this.resolver = resolver;
    }

    /** Validated normalized destination paired with the exact IP addresses resolved during validation. */
    public record ResolvedEndpoint(URI uri, String host, int port, List<InetAddress> addresses) {}

    /** Returns the checked URI. Never pass the original, unnormalized input to the HTTP client. */
    public URI validate(URI uri) {
        return validateAndResolve(uri).uri();
    }

    /**
     * Validates the destination and returns the exact resolved IP list so outbound transports can
     * pin the socket connection to a verified address without a second DNS lookup (eliminating
     * DNS rebinding TOCTOU).
     */
    public ResolvedEndpoint validateAndResolve(URI uri) {
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("invalid credential endpoint");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.startsWith("[")) host = host.substring(1, host.length() - 1);
        boolean local = allowLoopback && LOOPBACK.contains(host);
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty() || host.contains("%") || (!local && isLocalName(host))) {
            throw new IllegalArgumentException("forbidden credential host");
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !(local && "http".equals(scheme))) {
            throw new IllegalArgumentException("credential endpoint requires https");
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
            if (addresses.length == 0) throw new IllegalArgumentException("unresolved credential host");
            for (InetAddress address : addresses) {
                if (local ? !isExactLoopback(address) : !isPublic(address)) {
                    throw new IllegalArgumentException("forbidden credential address");
                }
            }
        } catch (UnknownHostException failure) {
            throw new IllegalArgumentException("unresolved credential host", failure);
        }
        int effectivePort = uri.getPort() > 0 ? uri.getPort() : ("https".equals(scheme) ? 443 : 80);
        String authority = host.contains(":") ? "[" + host + "]" : host;
        if (uri.getPort() > 0) authority += ":" + uri.getPort();
        URI normalized = URI.create(scheme + "://" + authority + uri.getRawPath());
        return new ResolvedEndpoint(normalized, host, effectivePort, List.copyOf(Arrays.asList(addresses)));
    }

    private static boolean isLocalName(String host) {
        return LOCAL_SUFFIXES.stream().anyMatch(suffix -> host.equals(suffix) || host.endsWith("." + suffix));
    }

    private static boolean isExactLoopback(InetAddress address) {
        return address.isLoopbackAddress() && (address.getAddress().length == 16 || "127.0.0.1".equals(address.getHostAddress()));
    }

    private static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) return isPublicV4(bytes);
        // getAllByName normally unwraps mapped IPv4, but custom resolvers may return a 16-byte address.
        if (Arrays.equals(bytes, 0, 10, new byte[10], 0, 10) && bytes[10] == -1 && bytes[11] == -1) {
            return isPublicV4(Arrays.copyOfRange(bytes, 12, 16));
        }
        // Only global unicast (2000::/3), excluding special-purpose, transition and documentation ranges.
        int prefix = (bytes[0] & 255) << 8 | (bytes[1] & 255);
        int subnet = (bytes[2] & 255) << 8 | (bytes[3] & 255);
        return prefix >= 0x2000 && prefix < 0x4000 && prefix != 0x2002
                && !(prefix == 0x2001 && (subnet <= 0x01ff || subnet == 0x0db8))
                && !(prefix == 0x3fff && subnet < 0x1000);
    }

    private static boolean isPublicV4(byte[] ip) {
        int a = ip[0] & 255, b = ip[1] & 255, c = ip[2] & 255;
        return switch (a) {
            case 0, 10, 127 -> false;
            case 100 -> b < 64 || b > 127;
            case 169 -> b != 254;
            case 172 -> b < 16 || b > 31;
            case 192 -> b != 168 && !(b == 0 && (c == 0 || c == 2)) && !(b == 88 && c == 99);
            case 198 -> b != 18 && b != 19 && !(b == 51 && c == 100);
            case 203 -> !(b == 0 && c == 113);
            default -> a < 224;
        };
    }
}
