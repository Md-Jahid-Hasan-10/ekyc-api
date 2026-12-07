package com.ekyc.api.gateway;

import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * The per-tenant {@code frame-ancestors} directive, on the response that serves the flow.
 *
 * <p><strong>WHAT THIS PROTECTS AGAINST.</strong> Clickjacking. A bank embeds the hosted
 * verification flow in its own portal, and the customer is asked to click a button — "continue
 * to the document check" — that is visually part of the bank's page. An attacker who can frame
 * the flow can put an invisible layer over that button and capture the click. The bank never
 * sees it and the customer never notices.
 *
 * <p>The defence is the CSP {@code frame-ancestors} directive: it tells the browser which
 * origins MAY frame this response. Everyone else is refused by the browser itself, so the
 * attack never gets to run — not by the API detecting it, but by the browser refusing to
 * render the frame.
 *
 * <p><strong>WHY THE API SETS IT AND NOT THE BROWSER APPLICATION.</strong> The header has to
 * be on the response that serves the flow, and that response comes from the API. A
 * client-side implementation — a meta tag in the bank's page, or a header the browser app sets
 * on its own responses — cannot protect the API's responses at all. The customer's browser
 * talks to the API; the bank's portal is a different origin. A CSP set by the bank's page
 * constrains what the BANK's page may embed, not what may embed the flow, and the attacker
 * does not use the bank's page.
 *
 * <p><strong>THE HARD RULE: NEVER FALL BACK TO {@code '*'}.</strong> This is hand-off H3.
 *
 * <ul>
 *   <li>A tenant with configured origins gets EXACTLY those origins.</li>
 *   <li>A tenant with NO configured origins gets <strong>no {@code frame-ancestors}
 *       directive at all</strong> — which blocks framing entirely, because a CSP with no
 *       {@code frame-ancestors} directive does not restrict framing, and the
 *       {@code default-src 'self'} fallback then applies to it: {@code 'self'} is the
 *       origin serving the response, so a different origin cannot frame it.</li>
 *   <li>The string {@code '*'} NEVER appears in the directive.</li>
 * </ul>
 *
 * <p>The tempting middle ground — "no origins configured, so allow everyone" — is exactly
 * backwards. An empty allow-list means nobody, and the safe reading of a missing setting is
 * the restrictive one. The same reasoning as the compliance floors in the client schema
 * (D66): a tenant that has not configured something behaves like a tenant that configured it
 * most strictly.
 *
 * <p><strong>WHY {@code 'self'} IS ALWAYS INCLUDED.</strong> The flow is served by the
 * platform's own origin, and the platform frames itself in parts of its own UI. A tenant's
 * allow-list names the origins that may frame the flow from OUTSIDE; {@code 'self'} is the
 * platform's own origin and is always permitted.
 *
 * <p><strong>WHY NO {@code 'unsafe-inline'} AND NO {@code 'unsafe-eval'}.</strong> They
 * defeat the point of the CSP they would appear in: {@code 'unsafe-inline'} allows inline
 * script, which is most of what a content-injection attack needs, and {@code 'unsafe-eval'}
 * allows {@code eval()}, which is most of what a DOM-based injection attack needs. Neither
 * appears anywhere in this class, and a test asserts it.
 *
 * <p><strong>WHY THE ORIGINS ARE VALIDATED BEFORE THEY ARE EMITTED.</strong> The origins
 * come from the tenant's own configuration, and a configuration is not automatically a policy.
 * A tenant who could put a newline or a semicolon in an origin could inject their own CSP
 * directives — adding {@code script-src 'unsafe-inline'} to a header the API wrote. So each
 * origin is checked against a strict shape, and an origin that does not match is DROPPED, not
 * escaped. A dropped origin means the tenant's own portal cannot frame the flow — a visible,
 * fixable mistake — rather than a header the browser will parse as something else.
 */
public class FrameAncestorsInterceptor implements HandlerInterceptor {

    /**
     * The header this interceptor sets.
     */
    public static final String CSP_HEADER = "Content-Security-Policy";

    /**
     * The origin the platform serves the flow from. Always permitted.
     */
    public static final String SELF = "'self'";

    /**
     * The fixed part of the policy.
     *
     * <p>{@code default-src 'self'} is the fallback for every directive that is not named
     * explicitly — and that includes {@code frame-ancestors} when the tenant has no
     * configured origins, which is what makes "no directive" mean "blocked" rather than
     * "unrestricted".
     *
     * <p>{@code object-src 'none'} because a plugin object is never needed here and is a
     * classic embedding vector.
     *
     * <p>{@code base-uri 'self'} because a {@code <base>} tag an attacker controls rewrites
     * every relative URL on the page — including the form's action — and that is a way to
     * steal what the customer types without any script at all.
     */
    /**
     * The policy for a request whose tenant has no configured origins — and the policy a
     * tenant with exactly one configured origin also gets.
     *
     * <p><strong>PACKAGE-PRIVATE, NOT PRIVATE, AND THAT IS DELIBERATE (D148).</strong>
     * {@link ContentSecurityPolicyFilter} writes the same three directives as its strict
     * default, and the two must not drift: the filter's value is what a response carries
     * when no tenant was established, and the interceptor's is what it carries when the
     * tenant turned out to have no origins. A change to one that did not change the other
     * would mean the same request gets two different policies depending on whether the
     * security chain refused it.
     *
     * <p>So the two are asserted equal by a test, in the same package, and that is why the
     * constant is visible here.
     */
    static final String BASE_POLICY = "default-src 'self'; object-src 'none'; base-uri 'self'";

    /**
     * The origins this tenant is allowed to frame the flow from.
     */
    private final FrameOriginResolver frameOriginResolver;

    /**
     * @param frameOriginResolver resolves the tenant's configured frame origins
     */
    public FrameAncestorsInterceptor(FrameOriginResolver frameOriginResolver) {
        this.frameOriginResolver = frameOriginResolver;
    }

    /**
     * {@inheritDoc}
     *
     * <p><strong>THIS RUNS IN {@code preHandle}, NOT IN {@code postHandle}, AND THE
     * REASON IS THE RESPONSE IS ALREADY COMMITTED BY THE TIME {@code postHandle} RUNS.</strong>
     *
     * <p>It was written in {@code postHandle} first — the reasoning being that a handler may
     * set its own headers, and a CSP written before the handler ran could be overwritten by
     * it. The measured result was that the header was NEVER SET AT ALL.
     *
     * <p>Spring MVC's {@code DispatcherServlet.doDispatch} runs these in this order:
     *
     * <pre>
     *   mappedHandler.applyPreHandle(processedRequest, response);   // &lt;- preHandle
     *   mv = ha.handle(processedRequest, response, mappedHandler.getHandler());
     *   mappedHandler.applyPostHandle(processedRequest, response, mv); // &lt;- postHandle
     * </pre>
     *
     * <p>And {@code ha.handle} is where a {@code @RestController}'s return value is written
     * to the response by the message converter — which COMMITS the response. The measured
     * state in {@code postHandle} was {@code response.isCommitted() == true}, and a
     * {@code setHeader} on a committed response is silently ignored: the header the
     * interceptor wrote was simply not on the wire.
     *
     * <p>The unit test passed throughout, because it called {@code postHandle} on a
     * {@code MockHttpServletResponse} that nothing had committed. The integration test
     * caught it, because a real response is committed.
     *
     * <p><strong>WHY {@code preHandle} IS THE RIGHT PLACE ANYWAY.</strong> The concern that
     * motivated {@code postHandle} — a handler overwriting the CSP — is unfounded in the
     * other direction: a handler CANNOT overwrite the header, because by the time it runs
     * the header is already set and a later {@code setHeader} on the same name replaces it.
     * So the choice is between "the header is definitely on the response" (preHandle) and
     * "the header might be on the response" (postHandle). The first is the only one that
     * works.
     *
     * <p><strong>THE OTHER REASON {@code preHandle} IS RIGHT.</strong> It runs before the
     * handler, so the header is on the response even when the handler FAILS — and a
     * response produced by the exception handler is exactly the response an attacker would
     * try to frame.
     *
     * <p><strong>BUT {@code preHandle} HAS A FLOOR, AND IT IS NOT THE DISPATCHER'S FLOOR
     * (D148).</strong> {@code preHandle} runs <em>inside</em> the dispatcher, so a request
     * the Spring Security chain refuses <strong>never reaches it</strong> — and the responses
     * an attacker most wants to frame (the 401, the 403) are exactly the ones with no
     * policy at all. The task 10.6 scan measured that: the CSP was present on every 200 and
     * absent from every 401 and every 404.
     *
     * <p>So {@link ContentSecurityPolicyFilter} writes the strict policy on the way
     * <em>in</em>, at a servlet level, and covers every response the service produces. This
     * interceptor still runs, and on a request that reaches the dispatcher it replaces the
     * strict policy with the tenant-specific one — which is the right order, because the
     * strict policy is the safe default and the tenant-specific one is a relaxation granted
     * only to a request that has already proved which tenant it belongs to.
     */
    @Override
    public boolean preHandle(jakarta.servlet.http.HttpServletRequest request,
            jakarta.servlet.http.HttpServletResponse response, Object handler) {

        UUID resolved = currentClientId();
        response.setHeader(CSP_HEADER, buildPolicy(resolved));

        // Always continue. The interceptor observes the request; it never refuses it. The
        // filters decide who may make the call at all.
        return true;
    }

    /**
     * Builds the policy for a tenant.
     *
     * <p>Package-private and static so the tests can exercise the policy construction
     * directly, without a servlet container and without a database — the policy is the
     * thing the task's "done when" is about, and it should be testable on its own.
     *
     * @param clientId the tenant, or null when the request carried no tenant
     * @param origins  the tenant's configured origins; may be null or empty
     * @return the header value
     */
    static String buildPolicy(UUID clientId, List<String> origins) {
        List<String> sources = new ArrayList<>();
        sources.add(SELF);

        if (origins != null) {
            for (String origin : origins) {
                String valid = validateOrigin(origin);
                if (valid != null) {
                    sources.add(valid);
                }
            }
        }

        // No configured origins means NO frame-ancestors directive, which — with the
        // default-src 'self' above — blocks framing by any other origin.
        //
        // It is NOT '*'. It is not "the first one". It is not a default origin.
        if (sources.size() == 1) {
            return BASE_POLICY;
        }

        return BASE_POLICY + "; frame-ancestors " + String.join(" ", sources);
    }

    /**
     * Builds the policy for the tenant on the current request.
     *
     * @param clientId the tenant, or null when the request carried no tenant
     * @return the header value
     */
    private String buildPolicy(UUID clientId) {
        if (clientId == null) {
            // No tenant on this request. The policy is the strictest one, and the tenant's
            // origins are NOT looked up — there is no tenant to look them up for, and
            // inventing one would be a way to leak another tenant's configuration.
            return BASE_POLICY;
        }
        return buildPolicy(clientId, frameOriginResolver.resolveFrameOrigins(clientId));
    }

    /**
     * The tenant on the current request, or null.
     *
     * <p>Read from the {@link SecurityContextHolder} FIRST and the request's principal
     * SECOND — the same order as the tenant interceptor (D58), so the two agree about who
     * the caller is. They are the SAME source of truth, and two accessors for one fact is
     * two chances to disagree.
     */
    private UUID currentClientId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null
                && authentication.getPrincipal() instanceof TenantIdentity identity) {
            return identity.clientId();
        }
        return null;
    }

    /**
     * Validates one configured origin, and returns it in the form the header should carry.
     *
     * <p><strong>WHY THIS IS A SHAPE CHECK AND NOT AN ESCAPE.</strong> An origin is a scheme
     * and a host and an optional port. That is a narrow shape, and it is checked here. An
     * origin that fails the check is DROPPED — it is not quoted, not escaped, not sanitised
     * into something that might parse.
     *
     * <p>The reason to drop rather than escape is that the output is a HEADER, and a header is
     * a list of directives separated by semicolons. A tenant who could put a semicolon in an
     * origin could append their own directive — {@code script-src 'unsafe-inline'} — to a
     * header the API wrote. Escaping would have to know the header's grammar perfectly;
     * the shape check does not have to know it at all, because the value it accepts cannot
     * contain a semicolon in the first place.
     *
     * @param origin the configured origin
     * @return the origin if it is well-formed, or null if it is not
     */
    static String validateOrigin(String origin) {
        if (origin == null) {
            return null;
        }
        String trimmed = origin.trim();
        if (trimmed.isEmpty()) {
            return null;
        }

        // The scheme: http or https, nothing else. `data:` and `javascript:` are not
        // origins and must never appear in a frame-ancestors list.
        int schemeEnd = trimmed.indexOf("://");
        if (schemeEnd <= 0) {
            return null;
        }
        String scheme = trimmed.substring(0, schemeEnd).toLowerCase(java.util.Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return null;
        }

        // The rest: a host and an optional port. No path, no query, no fragment, no
        // whitespace, and above all no ';' — which is the character that would end the
        // directive.
        String authority = trimmed.substring(schemeEnd + 3);
        if (authority.isEmpty()) {
            return null;
        }
        for (int i = 0; i < authority.length(); i++) {
            char c = authority.charAt(i);
            if (c == ';' || c == ' ' || c == '\t' || c == '\r' || c == '\n'
                    || c == ',' || c == '\'' || c == '"' || c == '\\' || c == '<'
                    || c == '>' || c == '(' || c == ')') {
                return null;
            }
        }

        // A host is required. `https://` alone, or `https://:8443`, are not origins.
        String hostAndPort = authority;
        int colon = hostAndPort.lastIndexOf(':');
        if (colon >= 0) {
            String port = hostAndPort.substring(colon + 1);
            if (port.isEmpty()) {
                return null;
            }
            for (int i = 0; i < port.length(); i++) {
                if (!Character.isDigit(port.charAt(i))) {
                    return null;
                }
            }
            hostAndPort = hostAndPort.substring(0, colon);
        }
        if (hostAndPort.isEmpty()) {
            return null;
        }

        return scheme + "://" + authority;
    }

    /**
     * Resolves a tenant's configured frame origins.
     *
     * <p>An interface rather than a direct dependency on {@code JdbcTemplate} so the
     * interceptor can be unit-tested without a database, and so the resolution can be
     * cached without the interceptor knowing about the cache.
     */
    @FunctionalInterface
    public interface FrameOriginResolver {

        /**
         * The origins the tenant is allowed to frame the flow from.
         *
         * @param clientId the tenant
         * @return the origins; never null in a well-behaved implementation, and an empty
         *         list means the tenant has configured none
         */
        List<String> resolveFrameOrigins(UUID clientId);
    }
}
