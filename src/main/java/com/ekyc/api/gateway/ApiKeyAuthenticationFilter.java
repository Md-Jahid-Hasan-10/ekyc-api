package com.ekyc.api.gateway;

import com.ekyc.api.common.CredentialKind;
import com.ekyc.api.common.TenantContext;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.envelope.Environment;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates the bank's server-to-server calls with an API key.
 *
 * <p><strong>WHAT IT DOES.</strong> Reads {@code X-API-Key}, resolves it to a tenant, and puts
 * that tenant on the request — as the Spring Security principal and in the {@link
 * TenantContext}. Everything downstream then runs as that tenant: the RLS policies read the
 * tenant from the database session, and the tenant-scoped queries are qualified by it.
 *
 * <p><strong>WHY THE PRINCIPAL IS A {@link TenantIdentity}.</strong> Because that is what
 * {@code TenantContextInterceptor} reads. The interceptor resolves the tenant from
 * {@code request.getUserPrincipal()}, and the two have to agree on the type — if the filter
 * put something else there, the interceptor would find no tenant, and every tenant-scoped
 * query would silently return zero rows against a policy that works perfectly. The
 * interceptor's javadoc records the shape this defect took at runtime.
 *
 * <p><strong>WHY EVERY FAILURE IS THE SAME 401.</strong> An unknown key, an expired key, a
 * revoked key, a key past its grace window and a key for the wrong environment all produce
 * one answer: "the credentials presented are not valid". A caller that could distinguish
 * "this key was revoked" from "this key does not exist" could enumerate the key space and
 * learn which keys are real. The distinction is kept in the LOG, where the operator needs it
 * and the attacker cannot read it.
 *
 * <p><strong>WHY THE FAILURE IS 401 AND NOT 403.</strong> A 403 says "I know who you are and
 * you may not do this". A 401 says "I do not know who you are". A key that does not resolve
 * is the second — and returning 403 would tell a caller with a perfectly good key that the
 * key was recognised, which is information a caller should only get from a valid credential.
 *
 * <p><strong>WHY IT DOES NOT TOUCH THE TENANT CONTEXT DIRECTLY.</strong> It puts the
 * principal on the request and leaves the {@link TenantContext} to the interceptor. Two places
 * setting the tenant would be two places that could disagree about it.
 *
 * <p><strong>WHY IT CHECKS THE PATH ITSELF, AND WHY THAT USED TO BE THE REGISTRATION'S
 * JOB.</strong> This filter used to be registered as a servlet {@code FilterRegistrationBean}
 * with {@code addUrlPatterns("/api/v1/*")}, and the URL pattern was what kept it off the
 * other routes. It is now registered INSIDE the Spring Security filter chain — for a reason
 * that is the whole story of task 4.9, recorded below — and a filter inside that chain sees
 * EVERY request. So the path check moved from the registration into the filter.
 *
 * <p><strong>THE DEFECT THAT FORCED THE MOVE, AND IT WAS FOUND BY RUNNING THE SERVICE.</strong>
 * A servlet filter registered OUTSIDE the Spring Security chain sets the authentication on
 * the {@code SecurityContextHolder} — and Spring Security 7 then throws it away.
 *
 * <p>The mechanism, from Spring Security's own source. The chain contains a
 * {@code SecurityContextHolderFilter}, which does:
 *
 * <pre>
 *   Supplier&lt;SecurityContext&gt; deferredContext = repository.loadDeferredContext(request);
 *   securityContextHolderStrategy.setDeferredContext(deferredContext);
 * </pre>
 *
 * <p>And {@code ThreadLocalSecurityContextHolderStrategy.setDeferredContext} REPLACES the
 * ThreadLocal's supplier outright:
 *
 * <pre>
 *   public void setDeferredContext(Supplier&lt;SecurityContext&gt; deferredContext) {
 *       contextHolder.set(notNullDeferredContext);   // &lt;-- replaces, not merges
 *   }
 * </pre>
 *
 * <p>So the authentication this filter set — correctly, with the right tenant on it — was
 * replaced by an empty context the moment the security chain began. The measured symptom was
 * that {@code postHandle} saw {@code AnonymousAuthenticationToken} where it expected the
 * tenant's own {@code TenantIdentity}, so the CSP interceptor resolved no tenant and every
 * response carried the strict default policy with no {@code frame-ancestors} directive —
 * the bank's own portal could not frame the hosted flow, and nothing said so.
 *
 * <p><strong>NO REORDERING FIXES THIS.</strong> Putting the security chain AFTER this filter
 * does not help, because {@code setDeferredContext} replaces the supplier whether it runs
 * before or after. The filter has to run INSIDE the chain, after
 * {@code SecurityContextHolderFilter} has installed its context and before
 * {@code AnonymousAuthenticationFilter} decides nobody is logged in.
 */
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthenticationFilter.class);

    /**
     * The path prefix this filter authenticates.
     *
     * <p>The bank's server-to-server API. Matched as a PREFIX and not as a servlet URL
     * pattern, because the filter now sees every request in the chain.
     *
     * <p>Package-private so the route-pattern test can assert that this prefix and the
     * security chain's matcher describe the same routes.
     */
    static final String API_PATH_PREFIX = "/api/v1/";

    /**
     * The paths under {@link #API_PATH_PREFIX} that do NOT need an API key.
     *
     * <p><strong>THE AUTH ENDPOINTS ARE THE ONE PLACE ON THE API WHERE THE CALLER HAS NO
     * CREDENTIAL YET.</strong> The login endpoint is how you GET a credential, so demanding
     * one to reach it is a deadlock: the bank would have to hold a machine credential to
     * obtain a human one.
     *
     * <p>The exemption is an EXACT PREFIX LIST, not a wildcard, and it is deliberately
     * narrow:
     *
     * <ul>
     *   <li>{@code /api/v1/auth/login} — the credential-issuing endpoint</li>
     *   <li>{@code /api/v1/auth/refresh} — exchanges a refresh token for an access token, so
     *       it carries its own credential</li>
     *   <li>{@code /api/v1/auth/logout} — revokes a refresh token, which is its credential</li>
     *   <li>{@code /api/v1/auth/forgot-password} — has to be reachable by a user who cannot
     *       sign in</li>
     *   <li>{@code /api/v1/auth/reset-password} — carries the reset token</li>
     *   <li>{@code /api/v1/auth/accept-invite} — carries the invitation token</li>
     *   <li>{@code /api/v1/sessions/exchange} — exchanges a handoff code for a session
     *       token, so it carries its own credential</li>
     * </ul>
     *
     * <p><strong>EVERY ONE OF THESE PATHS CARRIES ITS OWN CREDENTIAL IN THE REQUEST.</strong>
     * A password, a token, a refresh token, a reset token, an invitation token, a handoff
     * code. There is no path here where the CALLER'S IDENTITY IS AN ADDRESS rather than
     * something they were given — because an address is not a secret. Knowledge of an
     * address is something an attacker can obtain, and a secret is something only the
     * legitimate holder has.
     *
     * <p><strong>AND THE ADDRESS-ONLY TENANT-ADMINISTRATOR SIGN-UP IS NOT HERE ANY MORE.</strong>
     * There used to be an eighth exemption, {@code /api/v1/auth/tenant-signup}, whose
     * credential WAS the address: knowing a pending administrator's email address was
     * enough to create that administrator's account. The platform's own model is that
     * EVERYBODY is invited — the platform invites the tenant administrator, and the tenant
     * administrator invites the makers and the checkers — and the platform console issues
     * the tenant administrator an invitation token and shows it ONCE. So the address-only
     * path was a second, weaker door to an account the invitation token already opens, and
     * it contradicted the console's own instruction that the token is the way in. The
     * tenant administrator now accepts the invitation like everybody else, and this is the
     * one door.
     *
     * <p><strong>NOTHING ELSE UNDER {@code /api/v1/} IS EXEMPT.</strong> Every other path
     * under the prefix still demands an API key, so the change-password endpoint on the
     * DASHBOARD route — which is authenticated by the staff JWT — is unaffected, and no
     * bank-facing endpoint loses its key.
     *
     * <p><strong>THE SESSION-CREATION ROUTE IS NOT EXEMPT.</strong>
     * {@code /api/v1/kyc-sessions} is a BANK-facing endpoint and it demands the bank's API
     * key like any other. Only the EXCHANGE is exempt, because only the exchange is called
     * by the customer — who has no API key and must never have one.
     *
     * <p>A test asserts both halves of this: that every exempted path is one of the seven
     * above, and that a path like {@code /api/v1/kyc-sessions} is still refused without a
     * key.
     */
    static final List<String> EXEMPT_PATH_PREFIXES = List.of(
            "/api/v1/auth/login",
            "/api/v1/auth/refresh",
            "/api/v1/auth/logout",
            "/api/v1/auth/forgot-password",
            "/api/v1/auth/reset-password",
            "/api/v1/auth/accept-invite",
            "/api/v1/sessions/exchange");

    private final ApiKeyResolver resolver;

    private final GatewayProperties properties;

    private final JwtProperties jwtProperties;

    public ApiKeyAuthenticationFilter(ApiKeyResolver resolver, GatewayProperties properties) {
        this(resolver, properties, new JwtProperties());
    }

    public ApiKeyAuthenticationFilter(ApiKeyResolver resolver, GatewayProperties properties,
            JwtProperties jwtProperties) {
        this.resolver = resolver;
        this.properties = properties;
        this.jwtProperties = jwtProperties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        // Not an API route. Pass straight through — the filter is inside the security
        // chain now, so it sees every request, and only the bank's API uses an API key.
        String path = request.getRequestURI();
        if (path == null || !path.startsWith(API_PATH_PREFIX)) {
            filterChain.doFilter(request, response);
            return;
        }

        // The credential-issuing endpoints. The caller has no credential YET — that is what
        // these endpoints are for. See EXEMPT_PATH_PREFIXES for the full reasoning.
        if (isExempt(path)) {
            // BUT A STAFF JWT IS NOT "NO CREDENTIAL" — IT IS THE WRONG CREDENTIAL.
            //
            // Every exempted path is a CUSTOMER'S door: the customer exchanges the code
            // in the link for a session token, and the customer asks to be sent a
            // one-time code. A bank employee's JWT presented to one of these is a
            // credential of the wrong KIND, and the platform's own rule is that the two
            // kinds are not interchangeable — see the class javadoc of
            // {@link JwtAuthenticationFilter}.
            //
            // The customer route makes that rule explicit already: the resume route
            // refuses a staff JWT with a 401, because a customer who has lost their
            // session token is there precisely because they have no credential, and a
            // bank employee's JWT is not that. The exchange route is the same door and
            // was the one place where the rule did not reach — this filter owns
            // {@code /api/v1/**}, so nothing else would ever have checked.
            //
            // The check is on the HEADER'S SHAPE, not on the token's validity: this
            // filter cannot verify a JWT — that is the JWT filter's job, and it does not
            // run here. A bearer header on a customer's door is refused whether or not
            // the token behind it is real, because the rule is about which KIND of
            // credential is being offered.
            if (presentsAStaffJwt(request)) {
                log.info("A staff JWT was presented to the customer route {}", path);
                writeUnauthorized(response);
                return;
            }

            filterChain.doFilter(request, response);
            return;
        }

        String presentedKey = request.getHeader(properties.getApiKeyHeader());

        // THE PATH GOES WITH THE RESOLUTION, SO THE REFUSAL RECORDS WHAT WAS ATTEMPTED.
        //
        // "A sandbox key was refused" is a fact an operator can act on. "A sandbox key
        // was refused ON /api/v1/client/config-versions" is a fact they can act on
        // faster — it says where the key was being used, which is what separates a
        // misconfigured deployment from a probe.
        //
        // THIS IS THE METHOD THAT AUDITS, because this filter is the component that
        // actually REFUSES. The rate limiter resolves the same credential earlier in the
        // chain, but it is only asking which tenant to charge the quota to — its "no" is
        // not a refusal, and recording it would write two rows for one refusal, the first
        // of them with a blank path.
        Optional<ApiKeyResolver.ResolvedKey> resolved =
                resolver.resolveAndAudit(presentedKey, path);

        if (resolved.isEmpty()) {
            // The reason is NOT in the response. The caller learns only that the
            // credentials were not accepted.
            writeUnauthorized(response);
            return;
        }

        ApiKeyResolver.ResolvedKey key = resolved.get();

        TenantIdentity identity = new TenantIdentity(key.clientId(), key.environment());

        // THE AUTHORITY RECORDS WHICH CREDENTIAL THIS IS.
        //
        // The tenant is the same whoever calls, so the principal cannot distinguish a bank
        // server from a person in the bank's console. The audit trail needs the
        // distinction — a publish made by the bank's own server must not be recorded as
        // a person's act — so the kind of credential rides along as an authority.
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(identity, null,
                        java.util.List.of(CredentialKind.API_KEY.asAuthority()));
        authentication.setDetails(key.id());
        SecurityContextHolder.getContext().setAuthentication(authentication);

        try {
            filterChain.doFilter(request, response);
        } finally {
            // The SecurityContext is cleared by Spring Security's own filter at the end of
            // the chain. The TenantContext is cleared by the interceptor's afterCompletion.
            // Neither is cleared here, because this filter may run before the interceptor
            // has ever set them.
            SecurityContextHolder.clearContext();
        }
    }

    /**
     * Whether a path is exempt from the API key.
     *
     * <p><strong>THE MATCH IS A PREFIX, AND THE PREFIXES ARE LONG ENOUGH TO BE
     * SPECIFIC.</strong> Each entry names a complete endpoint path, so the match is
     * effectively exact — but it is a prefix match so that a future sub-route under one of
     * them (say {@code /api/v1/auth/login/step-two}) inherits the exemption rather than
     * silently demanding a key from a flow that cannot have one.
     *
     * <p>The prefixes end in a complete segment, so {@code /api/v1/auth/login-something}
     * does NOT match {@code /api/v1/auth/login}... except that it does, because this is a
     * string prefix. That is why the list is a list of exact endpoints and the test
     * asserts it stays that way — a future edit that adds {@code /api/v1/auth/} to the list
     * would exempt the whole auth namespace, and the test would fail.
     *
     * @param path the request path
     * @return true if the path needs no API key
     */
    static boolean isExempt(String path) {
        if (path == null) {
            return false;
        }
        for (String prefix : EXEMPT_PATH_PREFIXES) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the request is offering a staff JWT.
     *
     * <p><strong>THE HEADER'S SHAPE IS THE QUESTION, NOT THE TOKEN'S VALIDITY.</strong>
     * This filter cannot verify a JWT — that is the JWT filter's job, and the JWT filter
     * does not run on {@code /api/v1/**}. So the question here is only "is a bearer
     * credential being offered on a customer's door", and the answer is yes or no by the
     * header alone. A bearer header with a garbage token behind it is still a bearer
     * credential being offered, and it is refused the same way — because the rule is
     * about which KIND of credential is presented, not about whether it happens to be
     * real.
     *
     * @param request the request
     * @return true if a staff JWT is being offered
     */
    private boolean presentsAStaffJwt(HttpServletRequest request) {
        String authorization = request.getHeader(jwtProperties.getBearerHeader());

        if (authorization == null) {
            return false;
        }

        String prefix = jwtProperties.getBearerPrefix();

        return prefix != null && !prefix.isEmpty()
                && authorization.startsWith(prefix);
    }

    /**
     * Writes the 401.
     *
     * <p>The body is the standard envelope — the same shape every other failure returns —
     * because the bank's integration unwraps one shape. The message says nothing about which
     * check failed.
     */
    private void writeUnauthorized(HttpServletResponse response) throws IOException {
        if (response.isCommitted()) {
            return;
        }

        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");

        String body = com.ekyc.api.common.ErrorEnvelopeWriter.errorBody(
                "auth.invalid_credentials",
                "The credentials presented are not valid.");

        response.getWriter().write(body);
    }
}
