package com.ekyc.api.gateway;

import com.ekyc.api.common.TenantContextInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * The route table and the filter chain.
 *
 * <p><strong>THE FOUR ROUTES, AND WHAT EACH ONE IS FOR.</strong>
 *
 * <table>
 *   <caption>The route table</caption>
 *   <tr><th>Path</th><th>Audience</th><th>Credential</th></tr>
 *   <tr><td>{@code /api/v1/**}</td><td>The bank's server-to-server API</td>
 *       <td>API key</td></tr>
 *   <tr><td>{@code /verify/v1/**}</td><td>The customer-facing hosted flow</td>
 *       <td>Session token</td></tr>
 *   <tr><td>{@code /dashboard/v1/**}</td><td>The tenant admin console</td>
 *       <td>Staff JWT</td></tr>
 *   <tr><td>{@code /internal/**}</td><td>Internal service-to-service calls</td>
 *       <td>Network position only</td></tr>
 * </table>
 *
 * <p><strong>THE ORDER OF THE FILTERS IS THE POINT OF THIS CLASS.</strong> The task lists six
 * steps, and each one is in that position because of what it depends on:
 *
 * <ol>
 *   <li><strong>CorrelationIdFilter</strong> — first, so that every log line written after it
 *       carries an ID, including the ones written by a filter that REJECTS the request. A
 *       rejected request is exactly the request support wants to trace.</li>
 *   <li><strong>TenantContextInterceptor</strong> — an MVC interceptor, not a filter, and
 *       deliberately so. It has to run INSIDE the dispatcher so that
 *       {@code set_config('app.client_id', ?, true)} is scoped to the transaction that reads
 *       it (trap #3). A servlet filter would set a session-scoped value on a pooled
 *       connection, and the next request on that connection would inherit another tenant's
 *       identity.</li>
 *   <li><strong>RateLimitFilter</strong> — after correlation, BEFORE authentication. Every
 *       attempt is counted, including the ones the authentication filters go on to reject.
 *       The per-IP backstop always applies; the per-tenant quota applies when the
 *       credential resolves.</li>
 *   <li><strong>ApiKeyAuthenticationFilter</strong> — for {@code /api/v1/**}.</li>
 *   <li><strong>JwtAuthenticationFilter</strong> — for {@code /dashboard/v1/**} and
 *       {@code /verify/v1/**}, each with its own credential type.</li>
 * </ol>
 *
 * <p><strong>THE RATE LIMITER COMES BEFORE THE AUTHENTICATION FILTERS, AND BOTH THE
 * REASONING AND THE CODE WERE WRONG ONCE EACH.</strong> The order was changed twice, and
 * both changes were made for good reasons that turned out to be incomplete. The full
 * account is in {@code rateLimitFilterRegistration()}; the short version:
 *
 * <ul>
 *   <li>Originally before the authentication filters, so the IP limit protected
 *       unauthenticated requests. But the limiter then had no principal to read, so the
 *       per-client and per-session limits were dead code.</li>
 *   <li>Moved after them, so the tenant was known. But the authentication filters REJECT
 *       a bad credential and return immediately, so a limiter running after them counted
 *       NO rejected requests at all — and the enumeration surface went entirely
 *       unrated.</li>
 * </ul>
 *
 * <p><strong>THE RESOLUTION IS NEITHER: THE LIMITER RUNS FIRST AND RESOLVES THE
 * CREDENTIAL ITSELF.</strong> It performs the same resolution the authentication filters
 * perform, against the same resolvers, and counts against the tenant's quota when the
 * credential genuinely resolves. So every attempt is counted, the per-tenant quota works,
 * and the per-IP backstop still covers everything — including forged credentials, which
 * count against the IP limit only, so an attacker cannot charge their flood to a tenant
 * they do not own.
 *
 * <p><strong>WHY THE FILTERS ARE {@link FilterRegistrationBean}s AND NOT COMPONENTS.</strong>
 * A {@code @Component} filter is registered by Spring Boot with an order derived from
 * {@code @Order}, and it applies to EVERY request. These filters apply to SPECIFIC PATHS,
 * and the path has to be part of the registration — a filter that cannot see the path cannot
 * know which credential to demand.
 *
 * <p><strong>THE URL PATTERNS ARE SERVLET-SPEC PATTERNS, NOT SPRING'S — AND THIS WAS A REAL
 * DEFECT.</strong> A {@code FilterRegistrationBean}'s URL pattern is a
 * {@code jakarta.servlet.FilterRegistration} pattern, which follows the SERVLET SPEC:
 * {@code /*} is the wildcard that matches any path under a prefix. Spring's Ant-style
 * {@code /**} is not the servlet spec's wildcard, and in a filter registration it is a
 * LITERAL path segment.
 *
 * <p>So the registration {@code addUrlPatterns("/api/v1/**")} matched exactly one URL — the
 * literal path {@code /api/v1/**} — and NOTHING else. The API key filter therefore did not
 * run on {@code /api/v1/thing}, and every unauthenticated request reached the dispatcher
 * and came back as a 500 from the missing controller rather than the 401 the filter should
 * have written.
 *
 * <p>This was found by RUNNING the service and reading the HTTP status codes, not by
 * reading the code. The registration LOOKED right — it used the same {@code /**} constants
 * as the security chain's matchers, which ARE Spring patterns — and the difference between
 * the two syntaxes is invisible unless you know that filter registrations use the other one.
 *
 * <p>So the constants below are in TWO forms, and the names say which is which:
 * {@link #API_PATH} is the Spring form (for {@code requestMatchers}) and
 * {@link #API_FILTER_PATTERN} is the servlet form (for {@code addUrlPatterns}). They must
 * agree, and a test asserts that they do — see {@code GatewayRoutePatternTest}.
 */
@Configuration
@EnableWebSecurity
@EnableConfigurationProperties({GatewayProperties.class, JwtProperties.class})
public class GatewayConfiguration implements WebMvcConfigurer {

    /**
     * The bank's server-to-server API — SPRING pattern.
     *
     * <p>For {@code requestMatchers} in the security chain.
     */
    public static final String API_PATH = "/api/v1/**";

    /**
     * The customer's hosted flow — SPRING pattern.
     */
    public static final String VERIFY_PATH = "/verify/v1/**";

    /**
     * The tenant admin console — SPRING pattern.
     */
    public static final String DASHBOARD_PATH = "/dashboard/v1/**";

    /**
     * The internal service-to-service paths — SPRING pattern.
     */
    public static final String INTERNAL_PATH = "/internal/**";

    /**
     * The bank's server-to-server API — SERVLET pattern.
     *
     * <p>For {@code addUrlPatterns} on a {@code FilterRegistrationBean}. See the class
     * javadoc for why this is a different syntax.
     */
    public static final String API_FILTER_PATTERN = "/api/v1/*";

    /**
     * The customer's hosted flow — SERVLET pattern.
     */
    public static final String VERIFY_FILTER_PATTERN = "/verify/v1/*";

    /**
     * The tenant admin console — SERVLET pattern.
     */
    public static final String DASHBOARD_FILTER_PATTERN = "/dashboard/v1/*";

    /**
     * The internal service-to-service paths — SERVLET pattern.
     */
    public static final String INTERNAL_FILTER_PATTERN = "/internal/*";

    /**
     * The resume endpoint — the enumeration surface.
     *
     * <p>Named here because the rate limiter gives it its own, much tighter limit, and
     * because the reason it is tightest belongs next to the route table rather than buried
     * in the limiter.
     */
    public static final String RESUME_PATH = "/verify/v1/resume";

    /**
     * The CIDR ranges considered internal.
     *
     * <p><strong>WHY THE INTERNAL ROUTE IS RESTRICTED BY NETWORK POSITION AND NOT BY A
     * CREDENTIAL.</strong> The internal endpoints are service-to-service calls — task 9.8
     * reads the client config there. They are not reachable by the bank and not reachable by
     * a customer, so there is no API key or token that should authorise them. The
     * authorisation is that the call came from inside the platform's network.
     *
     * <p><strong>WHY THIS IS A LOOPBACK AND LINK-LOCAL CHECK AND NOT A HEADER.</strong> An
     * {@code X-Internal-Call} header would be a credential anyone could set. The remote
     * address cannot be forged by the caller — it is set by the socket — so it is the one
     * thing that actually establishes where the request came from.
     */
    private static final List<String> INTERNAL_ALLOWED_PREFIXES = List.of(
            "127.",          // IPv4 loopback
            "0:0:0:0:0:0:0:1", // IPv6 loopback
            "::1",           // IPv6 loopback, compressed
            "10.",           // RFC 1918
            "192.168.",      // RFC 1918
            "172.16.", "172.17.", "172.18.", "172.19.",
            "172.20.", "172.21.", "172.22.", "172.23.",
            "172.24.", "172.25.", "172.26.", "172.27.",
            "172.28.", "172.29.", "172.30.", "172.31.", // RFC 1918
            "169.254.");     // link-local

    private final TenantContextInterceptor tenantContextInterceptor;

    private final ApiKeyResolver apiKeyResolver;

    private final SessionTokenResolver sessionTokenResolver;

    private final GatewayProperties gatewayProperties;

    private final JwtProperties jwtProperties;

    private final org.springframework.jdbc.core.JdbcTemplate authJdbcTemplate;

    private final org.springframework.jdbc.core.JdbcTemplate sessionJdbcTemplate;

    private final org.springframework.data.redis.core.StringRedisTemplate redisTemplate;

    private final UrlBasedCorsConfigurationSource corsConfigurationSource;

    public GatewayConfiguration(
            TenantContextInterceptor tenantContextInterceptor,
            ApiKeyResolver apiKeyResolver,
            SessionTokenResolver sessionTokenResolver,
            GatewayProperties gatewayProperties,
            JwtProperties jwtProperties,
            @org.springframework.beans.factory.annotation.Qualifier("authJdbcTemplate")
            org.springframework.jdbc.core.JdbcTemplate authJdbcTemplate,
            @org.springframework.beans.factory.annotation.Qualifier("sessionJdbcTemplate")
            org.springframework.jdbc.core.JdbcTemplate sessionJdbcTemplate,
            org.springframework.data.redis.core.StringRedisTemplate redisTemplate,
            UrlBasedCorsConfigurationSource corsConfigurationSource) {
        this.tenantContextInterceptor = tenantContextInterceptor;
        this.apiKeyResolver = apiKeyResolver;
        this.sessionTokenResolver = sessionTokenResolver;
        this.gatewayProperties = gatewayProperties;
        this.jwtProperties = jwtProperties;
        this.authJdbcTemplate = authJdbcTemplate;
        this.sessionJdbcTemplate = sessionJdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.corsConfigurationSource = corsConfigurationSource;
    }

    // -------------------------------------------------------------------------
    //  The MVC interceptor — the tenant context
    // -------------------------------------------------------------------------

    /**
     * Registers the tenant interceptor.
     *
     * <p><strong>IT IS AN INTERCEPTOR, NOT A FILTER, AND THE ORDER PROVES WHY.</strong> It is
     * registered here, through the MVC configurer, because it has to run inside the
     * dispatcher — after the transaction manager has been asked for a transaction, and before
     * the handler runs. A servlet filter sits outside all of that, and the
     * {@code set_config(..., true)} it issued would have nothing to scope itself to.
     *
     * <p>Its order relative to the other interceptors is irrelevant here — it is the only
     * one — but its position in the chain relative to the FILTERS is what matters, and that
     * is enforced by the servlet filter ordering below.
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(tenantContextInterceptor);
    }

    // -------------------------------------------------------------------------
    //  The security chain — which requests are permitted at all
    // -------------------------------------------------------------------------

    /**
     * The security chain.
     *
     * <p><strong>THIS REPLACES TASK 4.3'S PLACEHOLDER CHAIN, AND THE REPLACEMENT IS
     * EXACTLY WHAT 4.3 SAID IT WOULD BE.</strong> Task 4.3 shipped a chain that permitted
     * only the actuator paths and denied everything else, and its own javadoc said: *"Tasks
     * 4.5, 4.6 and 4.8 add the API-key filter, the JWT filter and the error envelope, and
     * 4.4 assembles them."* So this chain is the assembly.
     *
     * <p>Two chains matching "any request" is a startup failure, not a silent
     * misconfiguration — Spring Security's validator rejects it with
     * {@code UnreachableFilterChainException}, and the measured log line was:
     *
     * <pre>
     *   A filter chain that matches any request ... has already been configured, which
     *   means that this filter chain ... will never get invoked.
     * </pre>
     *
     * <p>So the placeholder was DELETED rather than merged. The actuator rules it carried
     * are reproduced here verbatim — the four public actuator paths, and {@code denyAll}
     * for everything else.
     *
     * <p><strong>THE CHAIN IS OPEN AND THE FILTERS DO THE AUTHENTICATION.</strong> Every
     * application path is {@code permitAll} here, and the credential checks live in the
     * servlet filters. That looks wrong and is not: Spring Security's authorisation rules
     * would need to know which credential each route demands, and the answer differs per
     * route in a way the DSL cannot express — {@code /api/v1/**} wants an API key,
     * {@code /dashboard/v1/**} wants a staff JWT, {@code /verify/v1/**} wants a session
     * token, and {@code /internal/**} wants neither.
     *
     * <p>The filters are the enforcement point, and they are registered by path.
     *
     * <p><strong>WHY CSRF STAYS DISABLED.</strong> The API authenticates with a header, never
     * a cookie. A cross-site request cannot make a browser attach a header the attacker's
     * page does not know.
     */
    @Bean
    public SecurityFilterChain gatewaySecurityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .authorizeHttpRequests(authorize -> authorize
                        // The four public actuator paths — carried over verbatim from task
                        // 4.3's chain. `env`, `configprops`, `heapdump` and `threads` are
                        // NOT in this list — they are not even in the actuator's exposure
                        // list, so they do not exist as endpoints at all.
                        .requestMatchers("/actuator/health", "/actuator/health/**",
                                "/actuator/info", "/actuator/prometheus", "/actuator/metrics")
                        .permitAll()
                        // The application paths. The filters authenticate them; the chain
                        // must not deny them before the filters have run.
                        .requestMatchers(API_PATH, VERIFY_PATH, DASHBOARD_PATH, INTERNAL_PATH)
                        .permitAll()
                        // Anything not named above is denied. An endpoint that has not been
                        // deliberately opened is not reachable.
                        .anyRequest().denyAll())
                .exceptionHandling(exceptionHandling -> exceptionHandling
                        // Spring Security's own 403 for a denied path is a DIFFERENT shape
                        // from the platform's envelope, and the bank's integration unwraps
                        // one shape. So the security entry point is told to answer with the
                        // envelope too.
                        .authenticationEntryPoint((request, response, exception) ->
                                writeSecurityError(response, 401, "auth.invalid_credentials",
                                        "The credentials presented are not valid."))
                        .accessDeniedHandler((request, response, exception) ->
                                writeSecurityError(response, 403, "auth.forbidden",
                                        "You are not allowed to perform this action.")));

        return http.build();
    }

    /**
     * Writes the platform's envelope from inside the security chain.
     *
     * <p>Spring Security's default entry point writes an EMPTY body with a 401, and its
     * default access-denied handler writes an empty body with a 403. The bank's integration
     * unwraps one shape — so an empty body is a broken response, not a missing field.
     *
     * @param status  the HTTP status
     * @param code    the stable machine-readable error code
     * @param message the human-readable message
     */
    private static void writeSecurityError(jakarta.servlet.http.HttpServletResponse response,
            int status, String code, String message) throws java.io.IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("""
                {"data":null,"error":{"code":"%s","message":"%s","details":{}},"requestId":%s}
                """.formatted(code, message,
                com.ekyc.api.common.CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  The servlet filter chain — the order that matters
    // -------------------------------------------------------------------------

    /**
     * The rate limiter.
     *
     * <p><strong>ORDER 3 — BEFORE THE AUTHENTICATION FILTERS, AND THAT IS A CORRECTION TWICE
     * OVER.</strong>
     *
     * <p>The rate limiter was originally registered here, at {@code HIGHEST_PRECEDENCE + 30},
     * before the API key filter (+40) and the JWT filter (+50). It was moved to +60, after
     * both, because a limiter running first saw a null principal and so the per-client and
     * per-session limits never applied.
     *
     * <p>Moving it after the authentication filters was WRONG, and the second measurement
     * proved it. Because the authentication filters REJECT a bad credential and return
     * immediately, a limiter that ran after them never counted a single rejected request.
     * The measured proof, twelve requests to {@code /verify/v1/resume} with no credential:
     *
     * <pre>
     *   req1  -&gt; 401        ...        req12 -&gt; 401
     *   KEYS 'ekyc:ratelimit:*'
     *   (empty)
     * </pre>
     *
     * <p>Every one of the twelve attempts was a potential enumeration probe against the
     * endpoint that exists to be enumerated — and NOT ONE of them was counted. The
     * enumeration surface was entirely unrated.
     *
     * <p><strong>THE RESOLUTION IS TO RESOLVE THE CREDENTIAL IN THE LIMITER, NOT TO RUN
     * LATER.</strong> The limiter now performs the same resolution the authentication
     * filters perform, against the same resolvers, and counts against the tenant's quota
     * when the credential genuinely resolves. A forged credential counts against the IP
     * limit only — an attacker must not be able to charge a flood to a tenant's quota by
     * guessing — but it is ALWAYS counted against the IP limit, which is the limit whose
     * job is to stop the flood.
     *
     * <p>Both resolvers sit behind a Redis cache, so the extra resolution is a cache read
     * rather than a second database round trip.
     *
     * <p>So the limiter runs FIRST — every attempt is counted, including the rejected ones
     * — and it knows the tenant anyway. The per-IP backstop still applies to every request,
     * and the per-tenant quota applies to every request that carries a real credential.
     */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<RateLimitFilter>
            rateLimitFilterRegistration() {
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
                new RateLimitFilter(redisTemplate, gatewayProperties, apiKeyResolver,
                        sessionTokenResolver));
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 30);
        return registration;
    }

    /**
     * The API key filter.
     *
     * <p><strong>ORDER 4 — AND IT IS PATH-BOUND.</strong> The registration's URL pattern is
     * the mechanism that makes this filter apply to the bank's API and nowhere else. A
     * filter that could not see the path could not know which credential to demand.
     */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<ApiKeyAuthenticationFilter>
            apiKeyFilterRegistration() {
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
                new ApiKeyAuthenticationFilter(apiKeyResolver, gatewayProperties));
        registration.addUrlPatterns(API_FILTER_PATTERN);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 40);
        return registration;
    }

    /**
     * The JWT / session-token filter.
     *
     * <p><strong>ORDER 5 — AND IT IS PATH-BOUND TO THE TWO ROUTES THAT USE A TOKEN.</strong>
     *
     * <p>The filter itself decides which credential to demand by looking at the path:
     * {@code /dashboard/v1/**} demands a staff JWT and {@code /verify/v1/**} demands a
     * customer session token. Registering it for both is deliberate — the filter needs to
     * see a staff JWT presented to a verify route in order to REFUSE it, which is
     * requirement #1 of task 4.6.
     */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<JwtAuthenticationFilter>
            jwtFilterRegistration() {
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
                new JwtAuthenticationFilter(jwtProperties, gatewayProperties,
                        authJdbcTemplate, sessionJdbcTemplate, sessionTokenResolver));
        registration.addUrlPatterns(DASHBOARD_FILTER_PATTERN, VERIFY_FILTER_PATTERN);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 50);
        return registration;
    }

    /**
     * The internal-network filter.
     *
     * <p><strong>ORDER 2 — BEFORE EVERYTHING THAT TOUCHES DATA.</strong> The internal routes
     * must not be reachable from outside the platform's network, and the cheapest place to
     * enforce that is before anything has done work.
     */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<InternalNetworkFilter>
            internalNetworkFilterRegistration() {
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
                new InternalNetworkFilter());
        registration.addUrlPatterns(INTERNAL_FILTER_PATTERN);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        return registration;
    }

    /**
     * Whether a remote address is inside the platform's network.
     *
     * <p><strong>THE REMOTE ADDRESS IS THE ONLY TRUSTWORTHY SIGNAL.</strong> A header can be
     * set by anyone; the socket's remote address cannot.
     *
     * @param remoteAddress the caller's address
     * @return true if the address is inside the internal ranges
     */
    static boolean isInternalAddress(String remoteAddress) {
        if (remoteAddress == null || remoteAddress.isBlank()) {
            return false;
        }
        for (String prefix : INTERNAL_ALLOWED_PREFIXES) {
            if (remoteAddress.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Rejects a request to an internal path that came from outside the internal network.
     *
     * <p>A plain servlet filter, because the check needs nothing but the request.
     */
    public static class InternalNetworkFilter extends org.springframework.web.filter.OncePerRequestFilter {

        @Override
        protected void doFilterInternal(HttpServletRequest request,
                jakarta.servlet.http.HttpServletResponse response,
                jakarta.servlet.FilterChain filterChain)
                throws jakarta.servlet.ServletException, java.io.IOException {

            if (isInternalAddress(request.getRemoteAddr())) {
                filterChain.doFilter(request, response);
                return;
            }

            refuse(response);
        }

        /**
         * The internal filter writes the same envelope as the security chain's access-denied
         * handler, because it is the same refusal for the same reason.
         */
        private void refuse(jakarta.servlet.http.HttpServletResponse response)
                throws java.io.IOException {
            GatewayConfiguration.writeSecurityError(response, 403, "auth.forbidden",
                    "You are not allowed to perform this action.");
        }
    }
}
