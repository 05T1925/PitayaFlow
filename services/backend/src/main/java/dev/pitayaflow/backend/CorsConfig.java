package dev.pitayaflow.backend;

import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

/**
 * Cross-origin configuration for local web clients, browser extension sidepanels, and optional
 * operator-configured origins. Runs at highest filter precedence so preflight {@code OPTIONS}
 * requests and early filter responses carry consistent CORS headers.
 */
@Configuration
public class CorsConfig {
    private static final List<String> ALLOWED_METHODS = List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
    private static final List<String> ALLOWED_HEADERS = List.of(
            "Authorization", "Content-Type", "Idempotency-Key", "Last-Event-ID", "Accept", "Range", "X-Request-Id");
    private static final List<String> EXPOSED_HEADERS = List.of(
            "X-Has-More", "X-Next-Before-Created-At", "X-Next-Before-Id", "Content-Range", "Accept-Ranges", "X-Request-Id");

    private final String configuredOrigins;
    private final String allowedExtensionIds;
    private final boolean allowWildcardExtension;

    @org.springframework.beans.factory.annotation.Autowired
    public CorsConfig(
            @Value("${pf.cors.allowed-origins:}") String configuredOrigins,
            @Value("${pf.cors.allowed-extension-ids:}") String allowedExtensionIds,
            @Value("${pf.cors.allow-wildcard-extension:false}") boolean allowWildcardExtension) {
        this.configuredOrigins = configuredOrigins == null ? "" : configuredOrigins;
        this.allowedExtensionIds = allowedExtensionIds == null ? "" : allowedExtensionIds;
        this.allowWildcardExtension = allowWildcardExtension;
    }

    public CorsConfig(String configuredOrigins, String allowedExtensionIds) {
        this(configuredOrigins, allowedExtensionIds, false);
    }

    public CorsConfig(String configuredOrigins) {
        this(configuredOrigins, "");
    }

    CorsConfiguration buildCorsConfiguration() {
        List<String> patterns = new ArrayList<>();
        patterns.add("http://localhost:*");
        patterns.add("http://127.0.0.1:*");
        if (allowedExtensionIds.isBlank() && allowWildcardExtension) {
            patterns.add("chrome-extension://*");
        } else if (!allowedExtensionIds.isBlank()) {
            for (String extId : allowedExtensionIds.split(",")) {
                String trimmed = extId.trim();
                if (!trimmed.isEmpty() && trimmed.matches("[a-z0-9]{16,64}")) {
                    patterns.add("chrome-extension://" + trimmed);
                }
            }
        }
        if (!configuredOrigins.isBlank()) {
            for (String entry : configuredOrigins.split(",")) {
                String trimmed = entry.trim();
                if (!trimmed.isEmpty() && !patterns.contains(trimmed)) {
                    patterns.add(trimmed);
                }
            }
        }
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOriginPatterns(patterns);
        config.setAllowedMethods(ALLOWED_METHODS);
        config.setAllowedHeaders(ALLOWED_HEADERS);
        config.setExposedHeaders(EXPOSED_HEADERS);
        config.setAllowCredentials(false);
        config.setMaxAge(3600L);
        return config;
    }

    @Bean
    FilterRegistrationBean<CorsFilter> corsFilterRegistration() {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", buildCorsConfiguration());
        FilterRegistrationBean<CorsFilter> registration = new FilterRegistrationBean<>(new CorsFilter(source));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }
}
