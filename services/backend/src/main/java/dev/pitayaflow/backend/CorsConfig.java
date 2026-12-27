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
    private static final List<String> DEFAULT_ORIGIN_PATTERNS = List.of(
            "http://localhost:*",
            "http://127.0.0.1:*",
            "chrome-extension://*");
    private static final List<String> ALLOWED_METHODS = List.of("GET", "POST", "PUT", "DELETE", "OPTIONS");
    private static final List<String> ALLOWED_HEADERS = List.of(
            "Authorization", "Content-Type", "Idempotency-Key", "Last-Event-ID", "Accept");

    private final String configuredOrigins;

    public CorsConfig(@Value("${pf.cors.allowed-origins:}") String configuredOrigins) {
        this.configuredOrigins = configuredOrigins == null ? "" : configuredOrigins;
    }

    CorsConfiguration buildCorsConfiguration() {
        List<String> patterns = new ArrayList<>(DEFAULT_ORIGIN_PATTERNS);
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
