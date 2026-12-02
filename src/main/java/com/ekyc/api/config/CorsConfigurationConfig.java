package com.ekyc.api.config;

import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Builds the API's {@link CorsConfigurationSource} from {@link ApiCorsProperties}.
 *
 * <p><strong>WHY THIS EXISTS WHEN THE WORKER HAS NOTHING.</strong> The worker declares
 * {@code ekyc.cors.allowed-origins} and binds it to nothing — it serves no HTTP, so the
 * property is documentation rather than behaviour. The API <em>is</em> a web application: it
 * serves the bank's admin console and the hosted customer flow, and during development those
 * are served from a different origin than the API. So the same property now has a consumer.
 *
 * <p><strong>THE WILDCARD IS HANDLED DIFFERENTLY, AND IT HAS TO BE.</strong>
 * {@link CorsConfiguration#setAllowedOrigins} throws when it is given {@code "*"} and
 * credentials are enabled. The wildcard has to go through
 * {@link CorsConfiguration#addAllowedOriginPattern} instead. Since this class does not enable
 * credentials — the API authenticates with an API key or a bearer token, never a cookie — the
 * distinction is not load-bearing today, but using the pattern form means adding credentials
 * later does not turn the wildcard into a startup failure.
 */
@Configuration
@EnableConfigurationProperties(ApiCorsProperties.class)
public class CorsConfigurationConfig {

    /**
     * The paths the browser is allowed to call cross-origin.
     *
     * <p>The API's three audiences all live under one of these prefixes (task 4.4's route
     * table): the bank-facing API, the hosted customer flow and the admin console.
     */
    private static final String[] ALLOWED_PATHS = new String[] {
        "/api/v1/**",
        "/verify/v1/**",
        "/dashboard/v1/**"
    };

    @Bean
    public UrlBasedCorsConfigurationSource corsConfigurationSource(ApiCorsProperties properties) {
        CorsConfiguration configuration = new CorsConfiguration();

        List<String> origins = properties.originList();
        if (origins.contains("*")) {
            // The wildcard goes through the PATTERN form. setAllowedOrigins refuses "*"
            // outright when credentials are enabled, and this class does not enable
            // credentials — the API authenticates with an API key or a bearer token, never a
            // cookie — so the pattern form is both correct and future-proof.
            configuration.addAllowedOriginPattern("*");
        } else {
            configuration.setAllowedOrigins(origins);
        }

        // The API never authenticates with a cookie, so credentials are off. This is what
        // makes the "*" wildcard legal in the first place.
        configuration.setAllowCredentials(false);
        configuration.addAllowedHeader("*");
        configuration.addAllowedMethod("GET");
        configuration.addAllowedMethod("POST");
        configuration.addAllowedMethod("PUT");
        configuration.addAllowedMethod("PATCH");
        configuration.addAllowedMethod("DELETE");
        configuration.addAllowedMethod("OPTIONS");

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        for (String path : ALLOWED_PATHS) {
            source.registerCorsConfiguration(path, configuration);
        }
        return source;
    }
}
