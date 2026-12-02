package com.ekyc.api.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The API's CORS configuration.
 *
 * <p><strong>Why this property name and not a Spring built-in.</strong> The worker already
 * declares {@code ekyc.cors.allowed-origins}, and both deployables read the same environment
 * variable names across the whole platform. Reusing the name keeps one convention: a value set
 * for the worker is set for the API too, and there is no second spelling to remember.
 *
 * <p>Spring's servlet stack has no {@code server.cors} equivalent — CORS in a servlet
 * application is configured through a {@code CorsConfigurationSource} bean, which is what
 * {@link CorsConfigurationConfig} builds from this.
 *
 * <p><strong>What the value means.</strong> A comma-separated list of allowed origins. The
 * sandbox sets {@code "*"}, which permits any origin; the prod profile reads it from
 * {@code EKYC_CORS_ALLOWED_ORIGINS} with no default, so a production deploy cannot start
 * without it.
 */
@ConfigurationProperties(prefix = "ekyc.cors")
public class ApiCorsProperties {

    /**
     * The allowed origins, comma-separated. {@code "*"} permits any origin and is a SANDBOX
     * value only.
     */
    private String allowedOrigins = "";

    public String getAllowedOrigins() {
        return allowedOrigins;
    }

    public void setAllowedOrigins(String allowedOrigins) {
        this.allowedOrigins = allowedOrigins;
    }

    /**
     * Returns the origins as a list, with blanks discarded.
     *
     * <p>A single {@code "*"} is returned as a one-element list rather than being split into
     * a list of one — {@link CorsConfigurationConfig} treats it specially, because
     * {@code setAllowedOrigins} refuses {@code "*"} when credentials are enabled, and the
     * wildcard has to go through {@code addAllowedOriginPattern} instead.
     */
    public java.util.List<String> originList() {
        if (allowedOrigins == null || allowedOrigins.isBlank()) {
            return java.util.List.of();
        }
        return java.util.Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .toList();
    }
}
