package com.ekyc.api.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;

/**
 * The security chain, as it stands at task 4.3.
 *
 * <p><strong>WHY THIS EXISTS, AND WHY IT IS SMALL.</strong> The API depends on
 * {@code spring-boot-starter-security}, and with no chain of its own Spring Boot installs its
 * DEFAULT one: form login, HTTP Basic, a generated password printed at startup
 * ({@code "Using generated security password: ..."}), and CSRF enabled. The measured effect
 * was that <strong>every actuator endpoint except {@code /actuator/health} returned
 * 401</strong> — including {@code /actuator/prometheus}, which Prometheus scrapes with no
 * credentials at all (ekyc-platform-infra/prometheus/prometheus.yml targets
 * {@code api:8080/actuator/prometheus}).
 *
 * <p>So the API was invisible to monitoring: the scrape failed, no metrics were collected,
 * and the dashboard showed an empty graph rather than an error.
 *
 * <p><strong>WHY ONLY THE ACTUATOR PATHS ARE PERMITTED.</strong> The API's own endpoints do
 * not exist yet. Tasks 4.5, 4.6 and 4.8 add the API-key filter, the JWT filter and the
 * error envelope, and 4.4 assembles them. <strong>Everything else is denied</strong> — so
 * nothing can be reached that has not been deliberately opened, and the default generated
 * password no longer exists as an accidental way in.
 *
 * <p><strong>WHY THIS DOES NOT PRE-EMPT TASK 4.4.</strong> 4.4 owns the servlet FILTER
 * chain — the correlation ID, the tenant interceptor, the rate limiter, the authentication
 * filters — and it registers them through {@code FilterRegistrationBean} and the MVC
 * configurer. This chain is a different registry entirely: it decides which HTTP requests
 * are permitted to reach the application at all. The two compose, and 4.4 extends this
 * rather than replacing it.
 *
 * <p><strong>WHY CSRF IS DISABLED.</strong> CSRF protects a browser session that authenticates
 * by cookie. This API authenticates by API key or bearer token, never by cookie — a
 * cross-site request cannot make the browser attach a header the attacker's page does not
 * know. Leaving CSRF on would break every POST from the hosted customer flow for no
 * protection. (If a cookie is ever introduced, this must change — and the change should be
 * a decision, not an oversight.)
 */
@Configuration
@EnableWebSecurity
public class ActuatorSecurityConfig {

    /**
     * The actuator paths that are open.
     *
     * <p>These four and nothing else. {@code env}, {@code configprops}, {@code heapdump} and
     * {@code threads} are NOT in this list — they are not even in the actuator's exposure
     * list, so they do not exist as endpoints at all. The security layer is a second line of
     * defence, not the first.
     */
    private static final String[] PUBLIC_ACTUATOR_PATHS = new String[] {
        "/actuator/health",
        "/actuator/health/**",
        "/actuator/info",
        "/actuator/prometheus",
        "/actuator/metrics"
    };

    @Bean
    public SecurityFilterChain actuatorSecurityFilterChain(HttpSecurity http) throws Exception {
        http
                // No cookies are used for authentication, so there is no cookie for a
                // cross-site request to ride on. See the class javadoc.
                .csrf(csrf -> csrf.disable())
                // Form login and HTTP Basic are Boot's defaults and neither is used here.
                // The generated password in particular is an accident waiting to happen —
                // it is printed in the startup log and changes on every restart.
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(PUBLIC_ACTUATOR_PATHS).permitAll()
                        // Everything else is denied. Tasks 4.4–4.8 open the API's own paths
                        // deliberately, one at a time.
                        .anyRequest().denyAll())
                // The API serves JSON, not HTML. Without this the browser's own content
                // negotiation can trigger a redirect to a login page, which turns a 401
                // into a 302 and hides the real status from the caller.
                .exceptionHandling(Customizer.withDefaults());

        return http.build();
    }
}
