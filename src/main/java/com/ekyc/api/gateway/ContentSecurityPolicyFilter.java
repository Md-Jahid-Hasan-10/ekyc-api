package com.ekyc.api.gateway;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts the {@code Content-Security-Policy} header on <strong>every</strong> response.
 *
 * <p><strong>WHY THIS EXISTS, AND WHY THE INTERCEPTOR WAS NOT ENOUGH (D148).</strong>
 * The policy is written by {@link FrameAncestorsInterceptor}, in {@code preHandle}. The
 * interceptor's own javadoc explains why {@code preHandle} and not {@code postHandle} was
 * chosen, and the reasoning is right: *"it runs before the handler, so the header is on the
 * response even when the handler FAILS — and a response produced by the exception handler is
 * exactly the response an attacker would try to frame."*
 *
 * <p><strong>BUT THE MEASUREMENT SHOWED A RESPONSE THE INTERCEPTOR NEVER REACHES.</strong> The
 * task 10.6 scan found the CSP <strong>absent</strong> from every response the Spring Security
 * chain refused:
 *
 * <pre>
 *   200 (an MVC handler ran)  ->  Content-Security-Policy: default-src 'self'; ...
 *   401 (the chain refused)   ->  ABSENT
 *   404                       ->  ABSENT
 * </pre>
 *
 * <p>Because {@code preHandle} runs <strong>inside the dispatcher</strong>, and a request the
 * security chain refuses <strong>never reaches the dispatcher</strong>. So the responses an
 * attacker most wants to frame or inject into were the ones with no policy at all.
 *
 * <p><strong>WHY A FILTER AND NOT ANOTHER ADVICE.</strong> An {@code @RestControllerAdvice} has
 * the same problem — it is a dispatcher-level mechanism, and the security chain short-circuits
 * before it. A {@code ResponseHeaderAdvice} would have the same problem for the same reason.
 * A <strong>servlet filter</strong> runs on the way <em>in</em> and its header is set before
 * the response is committed, so it applies to every response the service produces, whatever
 * produced it.
 *
 * <p><strong>AND THE ORDERING IS THE POINT.</strong> This filter is registered at
 * {@code Ordered.HIGHEST_PRECEDENCE + 10} — after the correlation-id filter and before the
 * internal-network filter, the rate limiter and the authentication filters. So the header is
 * on the response whether the request is allowed, refused by the network filter, refused by
 * the rate limiter, or refused by an authentication filter.
 *
 * <p><strong>WHAT IT DOES NOT DO — AND WHY IT IS NOT A REPLACEMENT FOR THE INTERCEPTOR.</strong>
 * This filter writes the <strong>strict default policy</strong> — the same
 * {@code default-src 'self'; object-src 'none'; base-uri 'self'} the interceptor writes when a
 * request carries no tenant. It deliberately does NOT look up the tenant's configured
 * frame origins. The interceptor still runs, and on a request that reaches the dispatcher the
 * interceptor's value <strong>overwrites</strong> this one with the tenant-specific policy.
 *
 * <p>That ordering is correct for a reason worth stating: the strict policy is the safe
 * default, and the tenant-specific one is a relaxation granted only to a request that has
 * <em>already proved</em> which tenant it belongs to. A response that never got that far
 * keeps the strict policy — which is exactly the response that should not be framable by a
 * tenant's own origins.
 */
public class ContentSecurityPolicyFilter extends OncePerRequestFilter {

    /**
     * The strict policy, used when the tenant is not known.
     *
     * <p>The same three directives the interceptor writes for a tenant with no configured
     * origins. Duplicated as a constant rather than shared, because the interceptor's
     * {@code BASE_POLICY} is private and the two must not drift — but they are asserted equal
     * by a test, so a change to one that does not change the other fails the build.
     */
    public static final String STRICT_POLICY = "default-src 'self'; object-src 'none'; base-uri 'self'";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
            HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        // setHeader, not addHeader: a filter that runs twice on the same request must not
        // produce a duplicated header, and the interceptor's value must be able to replace
        // this one rather than sit beside it.
        response.setHeader(FrameAncestorsInterceptor.CSP_HEADER, STRICT_POLICY);

        filterChain.doFilter(request, response);
    }
}
