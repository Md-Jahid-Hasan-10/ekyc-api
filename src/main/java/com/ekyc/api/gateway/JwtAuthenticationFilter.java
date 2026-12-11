package com.ekyc.api.gateway;

import com.ekyc.api.common.CredentialKind;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.envelope.Environment;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.Key;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates two kinds of token, and keeps them apart.
 *
 * <p><strong>THERE ARE TWO CREDENTIAL TYPES, AND THEY ARE NOT INTERCHANGEABLE.</strong>
 *
 * <ol>
 *   <li><strong>The staff JWT</strong> — issued by the auth module (task 4.12). Carries
 *       {@code sub}, {@code email}, {@code roles}, {@code clientId} and {@code tokenVersion}.
 *       Used for {@code /dashboard/v1/**}. It is a JWT: signed, self-describing, expiring.</li>
 *   <li><strong>The customer session token</strong> — issued at session creation (task 8.1).
 *       Bound to a session. Used for {@code /verify/v1/**}. It is an OPAQUE random value, not a
 *       JWT — the session row IS its authority, and it dies when the session does.</li>
 * </ol>
 *
 * <p><strong>WHY THEY MUST NOT BE INTERCHANGEABLE.</strong> They authenticate DIFFERENT THINGS.
 * A staff JWT says "this is a bank employee, acting with the bank's authority". A session
 * token says "this is the customer, mid-journey". If either were accepted on the other's
 * routes, a customer could reach the dashboard and a bank employee could be bound to a
 * customer's session — and the tenant context would be wrong in both cases, which means the
 * RLS policy would evaluate against the wrong tenant.
 *
 * <p>So a staff JWT presented to {@code /verify/v1/**} is rejected, and a session token
 * presented to {@code /dashboard/v1/**} is rejected. The rejection is not "the token is
 * invalid" — it is "this token is the wrong KIND of token", and the two produce the same
 * 401 either way, because the caller learns nothing about which check failed.
 *
 * <p><strong>WHY THE SESSION TOKEN IS NOT A JWT.</strong> A JWT's authority is its signature
 * and its expiry — it says nothing about the state of the thing it names. A session token's
 * authority is the session's STATE. A customer who completes their journey must have their
 * token stop working IMMEDIATELY, not in fifteen minutes. An opaque token whose session row
 * is checked on every use gives exactly that: the session's status is the authority, and the
 * row is read fresh each time.
 *
 * <p><strong>WHY THE TOKEN VERSION IS CHECKED.</strong> Because a password change or a
 * deactivation must invalidate every outstanding token <em>immediately</em>, not when they
 * happen to expire. The JWT's signature is valid for its whole life; the token version is
 * what makes it stop being valid when the user behind it changes. The comparison is against
 * the STORED user — a claim checked against nothing checks nothing.
 *
 * <p><strong>WHY EVERY FAILURE IS THE SAME 401.</strong> As with the API key filter: a caller
 * who can distinguish "expired" from "wrong signature" from "revoked user" from "session
 * already complete" can enumerate. The reason goes to the log; the caller gets one answer.
 */
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);

    /**
     * The claim carrying the user's identifier.
     */
    public static final String CLAIM_SUBJECT = "sub";

    /**
     * The claim carrying the user's email.
     */
    public static final String CLAIM_EMAIL = "email";

    /**
     * The claim carrying the user's roles.
     */
    public static final String CLAIM_ROLES = "roles";

    /**
     * The claim carrying the tenant.
     */
    public static final String CLAIM_CLIENT_ID = "clientId";

    /**
     * The claim carrying the user's token version.
     */
    public static final String CLAIM_TOKEN_VERSION = "tokenVersion";

    /**
     * The header the customer session token arrives in.
     *
     * <p>A DIFFERENT header from the staff JWT's {@code Authorization}. The two are different
     * kinds of credential, and putting them in different headers makes the kind obvious from
     * the request alone — which is what lets the filter refuse the wrong one with a clear
     * reason instead of parsing and hoping.
     */
    public static final String SESSION_TOKEN_HEADER = "X-Session-Token";

    /**
     * The paths under {@code /verify/v1/} that do NOT need a session token.
     *
     * <p><strong>THE RESUME ENDPOINT IS THE ONE PLACE ON THE HOSTED FLOW WHERE THE
     * CALLER HAS NO CREDENTIAL YET.</strong> Every other {@code /verify/v1/**} route is
     * reached by a customer who has already exchanged a handoff code and holds a session
     * token. The resume endpoint is the opposite: it is how a customer who has LOST or
     * NEVER HAD that token gets one back.
     *
     * <p>So the resume route is exempt — and ONLY the resume route. The exemption is an
     * EXACT PREFIX LIST, not a wildcard, for the same reason
     * {@link ApiKeyAuthenticationFilter#EXEMPT_PATH_PREFIXES} is one: a prefix that
     * matched the whole {@code /verify/v1/} namespace would exempt every customer route
     * on the platform, and the session token would become optional across the hosted
     * flow. A test asserts the list holds exactly one entry.
     *
     * <p><strong>THE EXEMPTION DOES NOT MAKE THE ENDPOINT UNSAFE — THE CREDENTIAL IS IN
     * THE REQUEST BODY.</strong> The resume route accepts a resume TOKEN (a 256-bit
     * single-use secret) or a phone number plus a six-digit code. Neither is a platform
     * credential; both are the specific credential for this one operation. The endpoint's
     * own guards are what make it safe: the token is single-use and session-bound, the
     * code has an attempt budget, and the response says nothing about whether the phone
     * is known (scenario #22).
     *
     * <p><strong>AND THE ENDPOINT IS THE TIGHTEST RATE-LIMITED IN THE SYSTEM.</strong> The
     * rate limiter treats it as an enumeration surface and gives it ten requests per
     * minute per IP. See {@link RateLimitFilter}.
     */
    static final List<String> VERIFY_EXEMPT_PATH_PREFIXES = List.of(
            "/verify/v1/resume");

    private final JwtProperties jwtProperties;

    private final GatewayProperties gatewayProperties;

    private final JdbcTemplate authJdbcTemplate;

    private final JdbcTemplate sessionJdbcTemplate;

    private final SessionTokenResolver sessionTokenResolver;

    /**
     * The clock the expiry check reads.
     *
     * <p><strong>A CLOCK, NOT {@code Instant.now()}, BECAUSE "EXPIRED" IS A FACT ABOUT
     * TIME AND A TEST HAS TO BE ABLE TO PLACE IT.</strong> The check is
     * {@code expiresAt <= now}, and the boundary is the interesting case: a session whose
     * expiry is exactly now is expired, because the window has closed. A test that asserts
     * "an hour ago is expired" proves only that an hour ago is expired; a test that asserts
     * "exactly now is expired" and "one second from now is not" pins the boundary.
     */
    private final Clock clock;

    public JwtAuthenticationFilter(JwtProperties jwtProperties, GatewayProperties gatewayProperties,
            @org.springframework.beans.factory.annotation.Qualifier("authJdbcTemplate")
            JdbcTemplate authJdbcTemplate,
            @org.springframework.beans.factory.annotation.Qualifier("sessionJdbcTemplate")
            JdbcTemplate sessionJdbcTemplate,
            SessionTokenResolver sessionTokenResolver) {
        this(jwtProperties, gatewayProperties, authJdbcTemplate, sessionJdbcTemplate,
                sessionTokenResolver, Clock.systemUTC());
    }

    /**
     * The filter with an explicit clock.
     *
     * @param jwtProperties        the JWT configuration
     * @param gatewayProperties    the gateway configuration
     * @param authJdbcTemplate     the auth pool
     * @param sessionJdbcTemplate  the session pool
     * @param sessionTokenResolver the token resolver
     * @param clock                the clock the expiry check reads
     */
    public JwtAuthenticationFilter(JwtProperties jwtProperties, GatewayProperties gatewayProperties,
            @org.springframework.beans.factory.annotation.Qualifier("authJdbcTemplate")
            JdbcTemplate authJdbcTemplate,
            @org.springframework.beans.factory.annotation.Qualifier("sessionJdbcTemplate")
            JdbcTemplate sessionJdbcTemplate,
            SessionTokenResolver sessionTokenResolver,
            Clock clock) {
        this.jwtProperties = jwtProperties;
        this.gatewayProperties = gatewayProperties;
        this.authJdbcTemplate = authJdbcTemplate;
        this.sessionJdbcTemplate = sessionJdbcTemplate;
        this.sessionTokenResolver = sessionTokenResolver;
        this.clock = clock;
    }

    /**
     * Whether the session's own window has closed.
     *
     * <p><strong>THE COMPARISON IS {@code <=}, AND THE BOUNDARY BELONGS TO THE EXPIRY.</strong>
     * A session whose {@code expires_at} is exactly now has no time left — the window is
     * closed, not "about to close". So the expiry is not after now, and the session is
     * expired.
     *
     * <p><strong>A SESSION WITH NO EXPIRY IS NOT EXPIRED.</strong> The column is NOT NULL, so
     * this is a defensive branch rather than a live one — but a null expiry must not be read
     * as "expired", because a session whose expiry could not be read would lock every
     * customer out of their own journey. The failure direction here is the one that keeps
     * the customer in, and the status check above is what keeps dead sessions out.
     *
     * @param session the resolved session
     * @param now     the current instant
     * @return true if the session's window has closed
     */
    static boolean isExpired(SessionTokenResolver.ResolvedSession session, Instant now) {
        if (session == null || session.expiresAt() == null) {
            return false;
        }
        return !session.expiresAt().isAfter(now);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String path = request.getRequestURI();
        boolean isDashboard = path != null && path.startsWith("/dashboard/v1/");
        boolean isVerify = path != null && path.startsWith("/verify/v1/");

        if (isDashboard) {
            authenticateStaff(request, response, filterChain);
            return;
        }

        if (isVerify) {
            // THE RESUME ROUTE IS EXEMPT. A customer who has lost their session token has
            // no credential to present, and this endpoint is how they get one back. See
            // VERIFY_EXEMPT_PATH_PREFIXES.
            if (isVerifyExempt(path)) {
                authenticateResume(request, response, filterChain);
                return;
            }
            authenticateCustomer(request, response, filterChain, path);
            return;
        }

        filterChain.doFilter(request, response);
    }

    /**
     * Authenticates a request to the resume route.
     *
     * <p><strong>THE ROUTE IS THE PLATFORM'S ONE CUSTOMER-FACING ENDPOINT THAT DOES NOT
     * DEMAND A CREDENTIAL, AND IT STILL REFUSES THE WRONG KIND OF ONE.</strong>
     *
     * <p>The exemption is not "anything goes". It is:
     *
     * <ul>
     *   <li><strong>No credential at all</strong> — allowed through, unauthenticated.
     *       This is the normal case: the customer has a phone number and nothing else.</li>
     *   <li><strong>A live session token</strong> — allowed through, and AUTHENTICATED. A
     *       customer who still holds their token may present it; there is no reason to
     *       refuse it, and the resume route ignores it.</li>
     *   <li><strong>A dead session token</strong> — allowed through, UNAUTHENTICATED. This
     *       is the case the route exists for: the customer's token stopped working and
     *       they are here to get a new one. Refusing them with a 401 would be answering a
     *       question they did not ask — and the resume route's own answer ("that link is
     *       not valid") is the useful one.</li>
     *   <li><strong>A staff JWT</strong> — REFUSED with a 401. A bank employee's JWT is
     *       not a customer's credential, and a customer route that honoured one would
     *       break the interchangeability this filter exists to prevent.</li>
     * </ul>
     *
     * <p><strong>THE ROUTE IS TIGHTLY RATE-LIMITED, WHICH IS THE OTHER HALF OF THE
     * SAFETY.</strong> Ten requests a minute per IP. See {@link RateLimitFilter}.
     */
    private void authenticateResume(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        // A STAFF JWT IS REFUSED, AND THIS CHECK COMES FIRST.
        //
        // The order matters. A caller who presents ONLY a staff JWT has no session token,
        // so a check that looked for the session token first would classify them as "no
        // credential at all" and let them through. The exemption is for callers who have
        // no CREDENTIAL — it is not a route on which a bank employee's JWT is honoured.
        String authorization = request.getHeader(jwtProperties.getBearerHeader());
        if (authorization != null && authorization.startsWith(jwtProperties.getBearerPrefix())) {
            log.info("A staff JWT was presented to the resume route");
            writeUnauthorized(response);
            return;
        }

        String presented = request.getHeader(SESSION_TOKEN_HEADER);

        if (presented == null || presented.isBlank()) {
            // No session token. This is the ordinary case for this route, and the route
            // carries its own credential in its body.
            filterChain.doFilter(request, response);
            return;
        }

        Optional<SessionTokenResolver.ResolvedSession> resolved =
                sessionTokenResolver.resolve(presented);

        if (resolved.isEmpty()) {
            // An unknown token. The route does not need one, so the request continues
            // unauthenticated. The resume route's own answer is the useful one.
            log.info("An unresolvable session token was presented to the resume route");
            filterChain.doFilter(request, response);
            return;
        }

        SessionTokenResolver.ResolvedSession session = resolved.get();

        if (!"IN_PROGRESS".equals(session.status())) {
            // The session is over. The token is dead — and the customer is here precisely
            // because it is. The route does not need a live token, so it continues
            // unauthenticated, and the resume flow decides what to do.
            log.info("A session token for a {} session was presented to the resume route",
                    session.status());
            filterChain.doFilter(request, response);
            return;
        }

        // AN EXPIRED SESSION IS NOT A LIVE ONE ON THIS ROUTE EITHER.
        //
        // The route continues unauthenticated for a dead session — it decides for itself
        // what to answer. But an EXPIRED session is not dead, it is out of time, and the
        // resume flow must not be handed a session whose window has closed: it would
        // re-open a journey the platform had already given up on.
        //
        // So the token is not authenticated here either, and the route's own logic decides
        // — which is the same shape as the status branch above, and for the same reason.
        if (isExpired(session, clock.instant())) {
            log.info("A session token for a session that expired at {} was presented to "
                    + "the resume route", session.expiresAt());
            filterChain.doFilter(request, response);
            return;
        }

        Environment environment = gatewayProperties.getEnvironment();
        if (session.environment() != null && session.environment() != environment) {
            log.info("A session token was issued for {} but this service serves {}",
                    session.environment(), environment);
            writeUnauthorized(response);
            return;
        }

        // A LIVE session token. Authenticate it, so the tenant is on the request.
        TenantIdentity identity = new TenantIdentity(session.clientId(), environment);

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(identity, null,
                        List.of(CredentialKind.SESSION_TOKEN.asAuthority()));
        authentication.setDetails(session.sessionId());
        SecurityContextHolder.getContext().setAuthentication(authentication);

        try {
            filterChain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /**
     * Whether a path under {@code /verify/v1/} is exempt from the session token.
     *
     * <p><strong>THE MATCH IS A PREFIX, AND THE LIST IS EXACTLY ONE ENTRY.</strong> A
     * prefix that matched the whole namespace would exempt every customer route on the
     * platform. A test asserts the list's size, so a future edit that widens it fails.
     *
     * @param path the request path
     * @return true if the path needs no session token
     */
    static boolean isVerifyExempt(String path) {
        if (path == null) {
            return false;
        }
        for (String prefix : VERIFY_EXEMPT_PATH_PREFIXES) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    //  Staff JWT — /dashboard/v1/**
    // -------------------------------------------------------------------------

    /**
     * Authenticates a staff JWT.
     */
    private void authenticateStaff(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String presented = request.getHeader(jwtProperties.getBearerHeader());

        if (presented == null || !presented.startsWith(jwtProperties.getBearerPrefix())) {
            // No staff credential. On the dashboard this is a 401; the session token is
            // deliberately NOT accepted here — a customer token on a staff route is the
            // interchangeability this filter exists to prevent.
            writeUnauthorized(response);
            return;
        }

        String token = presented.substring(jwtProperties.getBearerPrefix().length()).trim();

        Optional<Claims> claims = parseAndVerify(token);
        if (claims.isEmpty()) {
            writeUnauthorized(response);
            return;
        }

        Claims jwt = claims.get();

        UUID clientId = readUuid(jwt, CLAIM_CLIENT_ID);
        Integer tokenVersion = readInteger(jwt, CLAIM_TOKEN_VERSION);
        String subject = jwt.getSubject();

        if (clientId == null || tokenVersion == null || subject == null) {
            log.info("Staff JWT is missing a required claim");
            writeUnauthorized(response);
            return;
        }

        UUID userId;
        try {
            userId = UUID.fromString(subject);
        } catch (IllegalArgumentException exception) {
            log.info("Staff JWT has a malformed subject");
            writeUnauthorized(response);
            return;
        }

        Optional<StoredUser> stored = readStoredUser(userId, clientId);
        if (stored.isEmpty()) {
            log.info("Staff JWT names a user that does not exist");
            writeUnauthorized(response);
            return;
        }

        StoredUser user = stored.get();

        if (!"ACTIVE".equals(user.status())) {
            log.info("Staff JWT names a DEACTIVATED user");
            writeUnauthorized(response);
            return;
        }

        // THE TOKEN VERSION CHECK. The signature said the token was issued for version N;
        // the stored user says the current version is M. If they differ, the password
        // changed or the user was deactivated after the token was minted, and every
        // outstanding token for that user must stop working now.
        if (user.tokenVersion() != tokenVersion) {
            log.info("Staff JWT token version {} does not match the stored version {}",
                    tokenVersion, user.tokenVersion());
            writeUnauthorized(response);
            return;
        }

        Environment environment = gatewayProperties.getEnvironment();
        if (user.environment() != null && user.environment() != environment) {
            log.info("Staff JWT was issued for {} but this service serves {}",
                    user.environment(), environment);
            writeUnauthorized(response);
            return;
        }

        TenantIdentity identity = new TenantIdentity(clientId, environment);

        // THE AUTHORITY RECORDS WHICH CREDENTIAL THIS IS — a named person, not a machine.
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(identity, null,
                        List.of(CredentialKind.STAFF_USER.asAuthority()));
        authentication.setDetails(userId);
        SecurityContextHolder.getContext().setAuthentication(authentication);

        try {
            filterChain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    // -------------------------------------------------------------------------
    //  Customer session token — /verify/v1/**
    // -------------------------------------------------------------------------

    /**
     * Authenticates a customer session token.
     */
    private void authenticateCustomer(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain, String path) throws ServletException, IOException {

        String presented = request.getHeader(SESSION_TOKEN_HEADER);

        if (presented == null || presented.isBlank()) {
            // A staff JWT is deliberately NOT accepted here. The two are not
            // interchangeable, and a bank employee's JWT is not a customer's session.
            writeUnauthorized(response);
            return;
        }

        Optional<SessionTokenResolver.ResolvedSession> resolved =
                sessionTokenResolver.resolve(presented);

        if (resolved.isEmpty()) {
            writeUnauthorized(response);
            return;
        }

        SessionTokenResolver.ResolvedSession session = resolved.get();

        // THE SESSION STATUS IS THE AUTHORITY. A session that has completed, been
        // abandoned or expired has a dead token — immediately, not at the token's own
        // expiry. This is scenario #5.
        //
        // BUT A SUBMITTED SESSION IS NOT DEAD — IT IS FINISHED, AND THE CUSTOMER IS
        // ENTITLED TO SEE HOW IT ENDED.
        //
        // The status check below refuses a token whose session has left IN_PROGRESS,
        // because a customer must not be able to act on a journey the bank has taken
        // over. That is right for EVERY endpoint that CHANGES something: the steps, and
        // the submit. It is wrong for the ONE endpoint that only READS.
        //
        // The web reads the session back after the customer submits — that refetch is
        // how the thank-you page learns the application's status. With the strict rule,
        // the refetch 401s, the client concludes the session is gone, and it renders the
        // RESUME panel — so a customer who had just submitted was shown "Continue your
        // verification" instead of the thank-you. The application was fine; the customer
        // was told otherwise.
        //
        // So the rule is split by what the request DOES. A session that has been
        // SUBMITTED keeps its authority to READ its own final state, and loses its
        // authority to ACT — the step and submit endpoints carry their own guards for
        // that (a submitted application answers 422, and the gateway lets the request
        // through to reach them). A session that has ABANDONED or FAILED keeps nothing:
        // there is no state to read that would mean anything to the customer.
        if (!"IN_PROGRESS".equals(session.status())) {
            if (isSubmittedStatus(session.status()) && isReadOnlySessionRead(request, path)) {
                log.info("A session token for a {} session was presented to read the "
                        + "session's own state — allowed, because a customer must be able "
                        + "to see how their submitted application ended.", session.status());
                authenticateSubmittedRead(request, response, filterChain, session);
                return;
            }

            log.info("Session token presented for a session whose status is {}",
                    session.status());
            writeUnauthorized(response);
            return;
        }

        // AND THE SESSION'S OWN EXPIRY IS A SEPARATE AUTHORITY.
        //
        // The status vocabulary has NO `EXPIRED` value — PRD §13.2's unified enum does not
        // carry one, and a session that simply runs out of time is still `IN_PROGRESS` in
        // the row. So the status check above cannot catch expiry, and without this check
        // an expired session's token keeps working for as long as the row is left alone.
        //
        // The two checks are separate because they are separate facts: the STATUS says the
        // journey is over (the customer finished, or abandoned it, or it failed), and the
        // EXPIRY says the window closed (the customer ran out of time). A session can be
        // live and expired at the same time, and a session can be finished and unexpired.
        //
        // Scenario #5 names all three — "a REUSED, EXPIRED, or COMPLETED session token is
        // refused" — and the expiry is the one that was missing.
        if (isExpired(session, clock.instant())) {
            log.info("Session token presented for a session that expired at {}",
                    session.expiresAt());
            writeUnauthorized(response);
            return;
        }

        Environment environment = gatewayProperties.getEnvironment();
        if (session.environment() != null && session.environment() != environment) {
            log.info("Session token was issued for {} but this service serves {}",
                    session.environment(), environment);
            writeUnauthorized(response);
            return;
        }

        TenantIdentity identity = new TenantIdentity(session.clientId(), environment);

        // THE AUTHORITY RECORDS WHICH CREDENTIAL THIS IS — the customer, on their own
        // session. Not a staff user and not a machine.
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(identity, null,
                        List.of(CredentialKind.SESSION_TOKEN.asAuthority()));
        authentication.setDetails(session.sessionId());
        SecurityContextHolder.getContext().setAuthentication(authentication);

        try {
            filterChain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /**
     * Whether a session's status means the bank is holding the customer's application.
     *
     * <p><strong>THESE ARE THE FOUR DECIDED STATES, AND THE LIST IS THE SAME ONE THE
     * RESUME MODULE USES.</strong> {@code PENDING_MAKER} and {@code PENDING_CHECKER} are
     * the bank's review queues; {@code ACCEPTED} and {@code REJECTED} are the verdicts.
     * A session in any of them has been submitted, and the customer is entitled to read
     * how it ended.
     *
     * <p>{@code ABANDONED} and {@code FAILED} are deliberately NOT here. An abandoned
     * session is a journey the customer walked away from, and a failed one is a journey
     * that broke — neither has an application, and neither has an outcome to report.
     *
     * @param status the session's status
     * @return true if the session has been submitted
     */
    static boolean isSubmittedStatus(String status) {
        return "PENDING_MAKER".equals(status)
                || "PENDING_CHECKER".equals(status)
                || "ACCEPTED".equals(status)
                || "REJECTED".equals(status);
    }

    /**
     * Whether a request is the read-only "what is my session's state" call.
     *
     * <p><strong>THE MATCH IS EXACT, AND IT IS THE ONE ENDPOINT THAT ONLY READS.</strong>
     * {@code GET /verify/v1/session} returns the journey's progress and the session's
     * status. It changes nothing. It is the call the web makes after the customer
     * submits, and it is the call the customer makes when they come back to look at
     * where they got to.
     *
     * <p><strong>THE METHOD MATTERS, AND IT IS NOT AN ACCIDENT.</strong> A prefix match
     * would have exempted the step and submit endpoints as well, which is exactly the
     * authority the submitted session must NOT keep. The path AND the method must both
     * be right, so a submitted session can read its own state and can do nothing else.
     *
     * @param request the request
     * @param path    the request path
     * @return true if this is the read-only session read
     */
    static boolean isReadOnlySessionRead(HttpServletRequest request, String path) {
        if (path == null || !"/verify/v1/session".equals(path)) {
            return false;
        }
        return "GET".equalsIgnoreCase(request.getMethod());
    }

    /**
     * Authenticates a submitted session's read of its own state.
     *
     * <p><strong>THE SAME AUTHORITY, SO THE DOWNSTREAM CODE SEES NO DIFFERENCE.</strong>
     * The endpoint reads the session by the identity in the security context, exactly as
     * it does for a live session. The only difference is that this session may not act —
     * and that is enforced where it belongs, by the step and submit endpoints' own
     * guards, which answer 422 for a submitted application.
     *
     * @param request  the request
     * @param response the response
     * @param filterChain the chain
     * @param session  the resolved session
     * @throws ServletException on a servlet error
     * @throws IOException on an I/O error
     */
    private void authenticateSubmittedRead(HttpServletRequest request,
            HttpServletResponse response, FilterChain filterChain,
            SessionTokenResolver.ResolvedSession session)
            throws ServletException, IOException {

        Environment environment = gatewayProperties.getEnvironment();

        if (session.environment() != null && session.environment() != environment) {
            log.info("Session token was issued for {} but this service serves {}",
                    session.environment(), environment);
            writeUnauthorized(response);
            return;
        }

        TenantIdentity identity = new TenantIdentity(session.clientId(), environment);

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(identity, null,
                        List.of(CredentialKind.SESSION_TOKEN.asAuthority()));
        authentication.setDetails(session.sessionId());
        SecurityContextHolder.getContext().setAuthentication(authentication);

        try {
            filterChain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Parses and verifies a staff JWT.
     *
     * <p><strong>THE SIGNATURE, THE EXPIRY AND THE ISSUER ARE ALL VERIFIED, AND jjwt DOES
     * IT.</strong> That is the reason for using a library rather than a hand-rolled parser: a
     * hand-rolled one has to get all three right at once, and a mistake in any one of them is
     * a security defect that no test of the happy path will catch.
     *
     * <p>jjwt also refuses a token whose {@code alg} header is {@code none} — the classic JWT
     * bypass — and refuses a token whose algorithm does not match the key's.
     *
     * @return the claims, or empty if the token is not acceptable
     */
    private Optional<Claims> parseAndVerify(String token) {
        if (!jwtProperties.hasSecret()) {
            // Fail CLOSED. Without a signing key nothing can be verified, and a filter
            // that allows unverifiable tokens is a filter that allows everything.
            log.error("No JWT signing secret is configured; refusing every staff token");
            return Optional.empty();
        }

        try {
            // THE ALGORITHM IS PINNED TO HS256.
            //
            // `Keys.hmacShaKeyFor(byte[])` picks the algorithm from the secret's LENGTH —
            // 256 bits gives HS256, 384 gives HS384, 512 gives HS512. So the algorithm
            // would depend on the length of a string nobody thinks of as an algorithm
            // selector, and a longer secret would silently upgrade it.
            //
            // The issuer service (com.ekyc.api.auth.JwtService) pins HS256 the same way,
            // so the two agree: the key is bound to the algorithm, not chosen by it.
            SecretKey key = JwtSigningKey.forSecret(jwtProperties.getSecret());

            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .requireIssuer(jwtProperties.getIssuer())
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();

            return Optional.of(claims);
        } catch (JwtException | IllegalArgumentException exception) {
            log.info("Staff JWT rejected: {}", exception.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Reads the stored user — the record the token version is checked against.
     *
     * <p><strong>THE LOOKUP IS A CALL TO THE SECURITY DEFINER FUNCTION, NOT A QUERY ON
     * THE TABLE.</strong> The lookup runs BEFORE the tenant is established — the staff JWT
     * is what names the tenant on the dashboard route, and there is no API key there to
     * set {@code app.client_id} — so the table's RLS policy matches no rows and every
     * staff login is refused as "names a user that does not exist".
     *
     * <p>This is the same measured failure as the API key lookup, and the reasoning for
     * SECURITY DEFINER rather than a BYPASSRLS role is in {@code client/V2__create_api_keys.sql}.
     *
     * <p>The lookup is by id AND client_id, so a token claiming a tenant the user does not
     * belong to finds nothing.
     */
    private Optional<StoredUser> readStoredUser(UUID userId, UUID clientId) {
        String sql = """
                SELECT id, client_id, status, token_version
                FROM auth.resolve_staff_user(?, ?)
                """;

        List<StoredUser> rows = authJdbcTemplate.query(sql,
                (resultSet, rowNum) -> new StoredUser(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getString("status"),
                        resultSet.getInt("token_version")),
                userId, clientId);

        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private static UUID readUuid(Claims claims, String name) {
        Object value = claims.get(name);
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(String.valueOf(value));
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static Integer readInteger(Claims claims, String name) {
        Object value = claims.get(name);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.valueOf(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    /**
     * Writes the 401.
     *
     * <p>The same envelope, the same code and the same message as every other refusal. The
     * reason is in the log.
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

    /**
     * The stored user, as the token check needs it.
     *
     * @param id           the user's identifier
     * @param clientId     the tenant the user belongs to
     * @param status       ACTIVE or DEACTIVATED
     * @param tokenVersion the user's current token version
     */
    private record StoredUser(UUID id, UUID clientId, String status, int tokenVersion,
            Environment environment) {

        /**
         * The four-argument constructor used by the row mapper; the environment is not
         * carried on this table and is filled in by the caller.
         */
        private StoredUser(UUID id, UUID clientId, String status, int tokenVersion) {
            this(id, clientId, status, tokenVersion, null);
        }
    }
}
