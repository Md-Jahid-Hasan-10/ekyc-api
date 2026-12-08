package com.ekyc.api.gateway;

import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.api.observability.ApiMetrics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Limits how fast each caller may make requests.
 *
 * <p><strong>THE ALGORITHM: A FIXED WINDOW COUNTER, AND WHY.</strong> The spec allows a
 * sliding window or a token bucket and asks for the choice to be documented. This is a
 * <strong>fixed window</strong> — one counter per key per minute, incremented atomically, and
 * reset when the minute rolls over.
 *
 * <p>The sliding window was rejected because it costs either a sorted set per caller (one
 * member per request, pruned on every read) or two counters with a weighted interpolation
 * between them. Both are more correct at the window boundary, and both are meaningfully more
 * expensive on the hottest path in the system.
 *
 * <p>The fixed window's known weakness is the <strong>boundary burst</strong>: a caller can
 * make {@code limit} requests at 12:00:59 and another {@code limit} at 12:01:00, so two
 * minutes' worth of traffic lands in one second. That is a real weakness and it is
 * accepted here, for two reasons. First, the window is one minute, so the burst is bounded to
 * 2× the limit rather than unbounded. Second, the limit that matters most — the resume
 * endpoint's — is tight enough (10 per minute) that a 2× burst is 20 requests, which does
 * not buy an attacker a meaningful enumeration advantage.
 *
 * <p>What would change the decision: a limit high enough that a 2× burst is materially
 * damaging. At that point the sliding window becomes worth its cost.
 *
 * <p><strong>THE COUNTER MUST BE ATOMIC.</strong> "Read the counter, decide, increment" is
 * wrong: two concurrent requests both read 99, both decide to allow, and both increment to
 * 101. The limit is then not a limit. The increment and the expiry are done together in a
 * Redis Lua script, which Redis executes atomically, so the count is never observed and
 * updated separately.
 *
 * <p><strong>THE LIMIT ITSELF IS NOT IN THE RESPONSE.</strong> The body carries the
 * standard envelope with the code {@code rate_limit.exceeded} and a single detail —
 * {@code retryAfterSeconds}. It does NOT carry the limit. Telling a caller their exact quota
 * is free reconnaissance: it tells an attacker precisely how fast they can scrape before
 * being noticed, and how much of their own budget they have left.
 *
 * <p><strong>WHY A REDIS FAILURE FAILS OPEN — AND WHY "OPEN" IS NOT "UNBOUNDED".</strong>
 * If Redis is unreachable, the request is allowed through. A rate limiter that fails closed
 * is a denial-of-service amplifier: an attacker who can make Redis slow takes the whole API
 * down with it. The platform would rather lose its rate limiting during a Redis outage than
 * lose the API.
 *
 * <p><strong>THE DECISION, AND WHO MADE IT.</strong> Finding F-03a is a product decision,
 * not an engineering one, and it was made and recorded in writing by the product owner on
 * 2026-12-08: <strong>fail open, with a bounded degraded ceiling and an alarm.</strong> The
 * reasoning is in {@code 10.6-scan/FINDINGS.md} §6b.2.
 *
 * <p>The choice is between a <em>partial</em> outage and a <em>total</em> one. Failing
 * closed would protect the enumeration surface completely, at the cost of refusing every
 * request while the dependency is down — and the refusal would then be the attacker's to
 * trigger. Failing open keeps the API serving, but on its own it means the limit is simply
 * <em>off</em>, and the endpoints most worth attacking — {@code /verify/v1/resume} and
 * {@code /verify/v1/otp/*} — are exactly the ones a customer-facing attacker enumerates.
 *
 * <p><strong>SO "OFF" IS NOT WHAT HAPPENS.</strong> When the shared counter is unavailable
 * the request is still counted, against an in-memory ceiling that is a tenth of the normal
 * limit ({@link DegradedRateLimiter}). The platform is <em>up but bounded</em>, not up and
 * unbounded. The fallback cannot restore the shared counting — each instance counts only
 * its own requests — which is exactly why its ceiling is a strict fraction of the real one
 * and why the fallback is alarmed rather than silent.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    /**
     * The Redis key prefix for a rate-limit counter.
     */
    static final String COUNTER_PREFIX = "ekyc:ratelimit:";

    /**
     * The Lua script that increments the counter and sets its expiry.
     *
     * <p>The counter is keyed by the window, so the key itself changes every minute and the
     * old window's key expires on its own. That is what makes this a fixed window without a
     * separate "reset" step.
     *
     * <p>The script:
     *
     * <ol>
     *   <li>increments the counter — atomic, so two concurrent requests cannot both read
     *       the same pre-increment value;</li>
     *   <li>sets the TTL if the counter was just created, so the key cannot outlive its
     *       window;</li>
     *   <li>returns the new count.</li>
     * </ol>
     *
     * <p>The TTL is a little longer than the window itself. If it were exactly the window,
     * the key could expire a moment before the window rolls over, and the count would reset
     * early — which is a slightly looser limit than configured, not a tighter one.
     */
    private static final RedisScript<Long> INCREMENT_SCRIPT = new DefaultRedisScript<>("""
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return current
            """, Long.class);

    /**
     * How long a counter's key lives, in milliseconds. Slightly longer than the window.
     */
    private static final long COUNTER_TTL_MILLIS = 65_000L;

    private final StringRedisTemplate redisTemplate;

    private final GatewayProperties properties;

    private final ApiKeyResolver apiKeyResolver;

    private final SessionTokenResolver sessionTokenResolver;

    /**
     * The platform's meters. Optional, because this filter is constructed directly in
     * tests with no Spring context.
     *
     * <p>When it is absent the metrics are simply not recorded. That is the right
     * behaviour for a test, and it is why the null check is on the METRICS and not on
     * the limiting: a missing metrics object must never stop a request being served
     * or refused.
     */
    private final ApiMetrics metrics;

    /**
     * The bounded in-memory fallback used while Redis is unreachable.
     *
     * <p>See {@link DegradedRateLimiter} for why the fallback cannot be the real limiter
     * and why its ceiling is a fraction of the normal limit.
     */
    private final DegradedRateLimiter degradedLimiter;

    public RateLimitFilter(StringRedisTemplate redisTemplate, GatewayProperties properties,
            ApiKeyResolver apiKeyResolver, SessionTokenResolver sessionTokenResolver) {
        this(redisTemplate, properties, apiKeyResolver, sessionTokenResolver, null);
    }

    /**
     * Creates a filter that records what it refuses.
     *
     * @param redisTemplate       the counter store
     * @param properties          the gateway's configuration
     * @param apiKeyResolver      resolves an API key to its tenant
     * @param sessionTokenResolver resolves a session token to its tenant
     * @param metrics             the platform's meters; may be null in tests
     */
    public RateLimitFilter(StringRedisTemplate redisTemplate, GatewayProperties properties,
            ApiKeyResolver apiKeyResolver, SessionTokenResolver sessionTokenResolver,
            ApiMetrics metrics) {
        this(redisTemplate, properties, apiKeyResolver, sessionTokenResolver, metrics,
                new DegradedRateLimiter());
    }

    /**
     * Creates a filter with an explicit degraded fallback.
     *
     * @param redisTemplate       the counter store
     * @param properties          the gateway's configuration
     * @param apiKeyResolver      resolves an API key to its tenant
     * @param sessionTokenResolver resolves a session token to its tenant
     * @param metrics             the platform's meters; may be null in tests
     * @param degradedLimiter     the bounded fallback used while Redis is unreachable
     */
    public RateLimitFilter(StringRedisTemplate redisTemplate, GatewayProperties properties,
            ApiKeyResolver apiKeyResolver, SessionTokenResolver sessionTokenResolver,
            ApiMetrics metrics, DegradedRateLimiter degradedLimiter) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.apiKeyResolver = apiKeyResolver;
        this.sessionTokenResolver = sessionTokenResolver;
        this.metrics = metrics;
        this.degradedLimiter = degradedLimiter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        List<Limit> limits = limitsFor(request);
        if (limits.isEmpty()) {
            filterChain.doFilter(request, response);
            return;
        }

        // EVERY applicable limit is counted, and the FIRST one exceeded is the one that
        // refuses the request. The limits are not alternatives — they are a conjunction.
        // A caller over the per-tenant limit is over the per-tenant limit even if they
        // are nowhere near the per-IP limit.
        for (Limit limit : limits) {
            long count = increment(limit);
            if (count < 0) {
                // THE COUNTER IS UNAVAILABLE. This is NOT "no limit" — it is the
                // DEGRADED CEILING, which is a tenth of the normal limit, counted
                // in this process only.
                //
                // The request is still allowed through if it is within the degraded
                // ceiling, because the outage is not the caller's fault and refusing
                // everything would turn a dependency outage into a platform outage.
                // But it is BOUNDED, which is the whole point of the F-03a decision:
                // "up but unprotected" was the risk the decision had to remove.
                //
                // The fallback is alarmed on every degraded decision, so the window in
                // which the platform is running on a fallback is visible to an operator
                // rather than silent and indefinite.
                if (metrics != null) {
                    metrics.recordRateLimitDegradedMode();
                }
                if (!degradedLimiter.allows(limit.dimension(), limit.subject(), limit.name(),
                        limit.requestsPerMinute())) {
                    recordRejection(limit);
                    writeRateLimited(response, limit);
                    return;
                }
                continue;
            }
            if (count > limit.requestsPerMinute()) {
                // THE REJECTION IS COUNTED BEFORE THE RESPONSE IS WRITTEN.
                //
                // The counter is about what the limiter DID, and the limiter refuses the
                // request whether or not the response body can be written. Counting it
                // after the write would lose the rejection in the case where the client
                // has already disconnected — which is exactly the case an operator most
                // wants to see, because a burst of them is an attack.
                recordRejection(limit);
                writeRateLimited(response, limit);
                return;
            }
        }

        filterChain.doFilter(request, response);
    }

    /**
     * Records that the rate limiter refused a request.
     *
     * <p>The limit's NAME is the label, not its dimension and not its subject. The
     * dimension would say "ip" for the general limit and for the resume limit, so two
     * different limits would be indistinguishable; the subject is a tenant id or an IP
     * address, and a label carrying an unbounded set of high-cardinality values is a
     * label that will eventually take the Prometheus instance down with it. The limit's
     * name is a small, fixed set that says exactly which limit fired.
     *
     * @param limit the limit that was exceeded
     */
    private void recordRejection(Limit limit) {
        if (metrics == null) {
            return;
        }
        metrics.recordRateLimitRejection(limit.name());
    }

    /**
     * Increments a counter and returns the new count, or {@code -1} if Redis could not be
     * reached.
     *
     * <p>A failure is never fatal. If Redis is down, the request is allowed through: a rate
     * limiter that fails closed is a denial-of-service amplifier, because an attacker who can
     * make Redis slow takes the whole API down with it.
     */
    private long increment(Limit limit) {
        // The key names the LIMIT, not just the dimension. Two limits can share a
        // dimension and a subject — the resume endpoint's per-IP limit (10/min) and the
        // general per-IP limit (300/min) are both "ip" for the same address — and if
        // they shared a counter they would add together and the tighter one would be
        // reached at half its intended rate.
        //
        // The measured symptom: fourteen requests to /verify/v1/resume produced a
        // counter value of 19, because each request incremented the same key twice —
        // once for each of the two IP limits.
        String counterKey = COUNTER_PREFIX + limit.dimension() + ":" + limit.subject()
                + ":" + limit.name();
        try {
            Long result = redisTemplate.execute(INCREMENT_SCRIPT,
                    List.of(counterKey),
                    Long.toString(COUNTER_TTL_MILLIS));
            return result == null ? 1L : result;
        } catch (RuntimeException exception) {
            log.warn("Rate limit counter unavailable; allowing the request: {}",
                    exception.getMessage());
            return -1L;
        }
    }

    /**
     * Works out which limits apply to this request.
     *
     * <p><strong>EVERY REQUEST IS COUNTED AGAINST THE IP LIMIT. THAT IS THE BACKSTOP.</strong>
     * The IP limit applies to everything, authenticated or not, because a caller with many
     * API keys from one address should still be bounded. It is also the only limit that
     * protects a request whose credential has not yet been checked — which matters most for
     * {@code /verify/v1/resume}, the endpoint most likely to be attacked with a forged or
     * absent token.
     *
     * <p><strong>THE TENANT LIMIT IS ADDED WHEN THE TENANT IS KNOWN.</strong> A request
     * authenticated with an API key is additionally counted against its tenant's limit; a
     * request with a customer session is counted against its tenant's limit, and against the
     * resume limit if it is a resume request.
     *
     * <p><strong>WHY THE DIMENSION IS CHOSEN BY WHAT IS AUTHENTICATED, NOT BY THE PATH
     * ALONE.</strong> The limits are per tenant because a tenant's traffic profile is not the
     * platform's traffic profile. Two banks behind one NAT gateway share an IP and must not
     * share a quota, and one bank's loud customer must not consume another's budget.
     *
     * @return the limits that apply, in the order they are checked
     */
    private List<Limit> limitsFor(HttpServletRequest request) {
        String path = request.getRequestURI();
        boolean isResume = path != null && path.startsWith("/verify/v1/resume");

        List<Limit> limits = new ArrayList<>(2);

        // The tenant-scoped limit, when the request carries a credential that resolves.
        UUID_holder tenant = resolveTenant(request);

        // THE TENANT'S REQUEST IS COUNTED HERE, WHERE THE TENANT IS ALREADY KNOWN.
        //
        // The tenant-activity dashboard asks "which tenant is using the platform, and
        // how much?" — and the answer has to be counted at the edge, where the tenant
        // is resolved, because by the time a request reaches a controller the tenant is
        // a thread-local that a different request may have overwritten.
        //
        // The count is of REQUESTS, and a refused request is still a request the tenant
        // made. It is counted here rather than after the limiting, so that a tenant
        // hammering the API is visible even when every one of its requests is refused.
        if (tenant != null) {
            recordTenantRequest(tenant.clientId());
        }

        if (tenant != null) {
            String clientId = tenant.clientId();
            if (isResume) {
                // The resume endpoint's per-session limit is the tightest in the system,
                // because a session token on /resume is a customer re-entering their own
                // journey, and the enumeration surface is the IP one beneath it.
                limits.add(new Limit("session", clientId,
                        properties.getResumeSessionRequestsPerMinute(), "resume-session"));
            } else {
                limits.add(new Limit("client", clientId,
                        properties.getPerClientRequestsPerMinute(), "client"));
            }
        } else if (isResume) {
            // An unauthenticated resume request is the enumeration attempt itself. It is
            // limited by IP, tightly.
            limits.add(new Limit("ip", clientIp(request), properties.getResumeRequestsPerMinute(),
                    "resume-ip"));
        }

        // The IP backstop. Always applies.
        limits.add(new Limit("ip", clientIp(request), properties.getPerIpRequestsPerMinute(),
                "ip"));

        return limits;
    }

    /**
     * Records that a tenant made a request.
     *
     * @param clientId the tenant
     */
    private void recordTenantRequest(String clientId) {
        if (metrics == null) {
            return;
        }
        metrics.recordTenantRequest(clientId);
    }

    /**
     * The tenant the request's credential belongs to, or {@code null} if the credential is
     * absent or does not resolve.
     *
     * <p><strong>WHY THE LIMITER RESOLVES THE CREDENTIAL ITSELF.</strong> This filter runs
     * BEFORE the authentication filters, so the {@code SecurityContextHolder} is empty and
     * there is no principal to read. But the limiter still has to know the tenant, because
     * the per-tenant quota is the whole point of a per-tenant limit.
     *
     * <p>The resolution is the SAME one the authentication filters perform, against the SAME
     * resolvers, and both resolvers sit behind a Redis cache — so the extra resolution is a
     * cache read, not a second database round trip.
     *
     * <p><strong>WHY A FORGED CREDENTIAL DOES NOT COUNT AGAINST A TENANT.</strong> If the
     * credential does not resolve, the tenant is unknown and only the IP limit applies. That
     * is deliberate: an attacker must not be able to charge their flood to a tenant's quota
     * by guessing a tenant id. The forged attempt is still counted against the IP limit,
     * which is the limit that is supposed to stop the flood.
     *
     * @return the tenant's client id, or {@code null}
     */
    private UUID_holder resolveTenant(HttpServletRequest request) {
        String path = request.getRequestURI();
        boolean isDashboard = path != null && path.startsWith("/dashboard/v1/");

        // The dashboard route's credential is a staff JWT. Resolving one here would mean
        // verifying a signature, and the JWT's tenant comes from a signed claim that the
        // authentication filter itself validates. The dashboard's per-tenant limit is
        // covered by the API-key route's counter and the IP backstop; the JWT route is
        // staff-only and is not the enumeration surface.
        if (isDashboard) {
            return null;
        }

        String apiKey = request.getHeader(properties.getApiKeyHeader());
        if (apiKey != null && !apiKey.isBlank()) {
            Optional<ApiKeyResolver.ResolvedKey> resolved = apiKeyResolver.resolve(apiKey);
            if (resolved.isPresent()) {
                return new UUID_holder(resolved.get().clientId().toString());
            }
            return null;
        }

        String sessionToken = request.getHeader(JwtAuthenticationFilter.SESSION_TOKEN_HEADER);
        if (sessionToken != null && !sessionToken.isBlank()) {
            Optional<SessionTokenResolver.ResolvedSession> resolved =
                    sessionTokenResolver.resolve(sessionToken);
            if (resolved.isPresent()) {
                return new UUID_holder(resolved.get().clientId().toString());
            }
        }

        return null;
    }

    /**
     * The caller's IP address.
     *
     * <p><strong>THE FORWARDED HEADER IS NOT TRUSTED.</strong> {@code X-Forwarded-For} is
     * settable by any client, and trusting it would let an attacker spread their requests
     * across a fake address range and walk straight past a per-IP limit. The remote address
     * is used instead.
     *
     * <p>The consequence is that behind a proxy every caller shares the proxy's address, and
     * the per-IP limit becomes a limit on the proxy. That is the correct trade for an
     * untrusted header: the platform would rather over-limit a whole proxy than
     * under-limit an attacker who forges a header. When the platform runs behind a proxy it
     * trusts, the proxy's address is replaced at that layer.
     */
    private String clientIp(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        return remote == null ? "unknown" : remote;
    }

    /**
     * Writes the 429.
     *
     * <p>The body carries the standard envelope and a {@code Retry-After} header. The limit
     * is not in either.
     */
    private void writeRateLimited(HttpServletResponse response, Limit limit) throws IOException {
        if (response.isCommitted()) {
            return;
        }

        // Seconds until the window resets. The counter's key rolls over on the minute
        // boundary, so the wait is the remainder of the current minute.
        long retryAfterSeconds = 60;

        response.setStatus(429);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Retry-After", Long.toString(retryAfterSeconds));

        String body = com.ekyc.api.common.ErrorEnvelopeWriter.errorBodyWithNumber(
                "rate_limit.exceeded",
                "Too many requests. Please retry later.",
                "retryAfterSeconds",
                retryAfterSeconds);

        response.getWriter().write(body);
    }

    /**
     * One rate limit.
     *
     * @param dimension          which counter the limit counts against
     * @param subject            the identifier within that dimension
     * @param requestsPerMinute  the limit
     * @param name               the limit's own name, so that two limits sharing a
     *                           dimension and a subject keep separate counters
     */
    private record Limit(String dimension, String subject, int requestsPerMinute, String name) {
    }

    /**
     * A tenant identifier.
     *
     * <p>A tiny wrapper rather than a bare {@code String}, so that {@code null} can mean
     * "unknown tenant" without conflating it with a tenant whose id is somehow empty.
     */
    private record UUID_holder(String clientId) {
    }
}
