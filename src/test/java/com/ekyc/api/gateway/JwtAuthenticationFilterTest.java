package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.envelope.Environment;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.FilterChain;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Proves the JWT filter accepts the right credential on the right route and refuses
 * everything else.
 *
 * <p><strong>WHY THE TWO CREDENTIAL TYPES ARE NOT INTERCHANGEABLE IS THE POINT OF THIS
 * TEST.</strong> A staff JWT says "this is a bank employee"; a session token says "this is
 * the customer, mid-journey". If either were accepted on the other's routes, the tenant
 * context would be wrong — which means the RLS policy would evaluate against the wrong
 * tenant.
 *
 * <p><strong>WHY EVERY FAILURE IS ONE 401.</strong> A caller who can distinguish "expired"
 * from "wrong signature" from "revoked user" from "session already complete" can enumerate.
 * The reason goes to the log; the caller gets one answer.
 *
 * <p><strong>THE VERIFY-ROUTE TESTS USE {@code /verify/v1/otp/verify}, AND THAT IS NOT
 * COSMETIC.</strong> They used to use {@code /verify/v1/resume} — which was an arbitrary
 * customer route at the time, chosen because nothing was on it. The resume endpoint now
 * EXISTS and has its own rules (task 8.4): it is the one customer route that does not
 * demand a session token, because it is how a customer who has lost theirs gets a new
 * one. So the path stopped being a neutral example, and the tests about "the verify
 * route demands a live session token" now point at a route that actually demands one.
 *
 * <p>The resume route's own rules are asserted separately, in the block below.
 */
@ExtendWith(MockitoExtension.class)
class JwtAuthenticationFilterTest {

    private static final String SECRET = "dev-jwt-secret-at-least-32-bytes-long";

    private static final String ISSUER = "ekyc-api";

    private static final UUID CLIENT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID USER_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final UUID SESSION_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");

    @Mock
    private JdbcTemplate authJdbcTemplate;

    @Mock
    private JdbcTemplate sessionJdbcTemplate;

    @Mock
    private SessionTokenResolver sessionTokenResolver;

    @Mock
    private FilterChain chain;

    private JwtProperties jwtProperties;

    private GatewayProperties gatewayProperties;

    @BeforeEach
    void setUp() {
        jwtProperties = new JwtProperties();
        jwtProperties.setSecret(SECRET);
        jwtProperties.setIssuer(ISSUER);
        gatewayProperties = new GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);
    }

    @AfterEach
    void clearTheThread() {
        SecurityContextHolder.clearContext();
    }

    /**
     * The filter under test.
     */
    private JwtAuthenticationFilter filter() {
        return new JwtAuthenticationFilter(jwtProperties, gatewayProperties, authJdbcTemplate,
                sessionJdbcTemplate, sessionTokenResolver);
    }

    /**
     * The filter under test, with a clock the test controls.
     *
     * @param now the instant the filter believes it is
     * @return the filter
     */
    private JwtAuthenticationFilter filterAt(Instant now) {
        return new JwtAuthenticationFilter(jwtProperties, gatewayProperties, authJdbcTemplate,
                sessionJdbcTemplate, sessionTokenResolver, Clock.fixed(now, ZoneOffset.UTC));
    }

    /**
     * Mints a staff JWT.
     */
    private String staffToken(UUID subject, int tokenVersion) {
        long now = System.currentTimeMillis();
        return Jwts.builder()
                .subject(subject.toString())
                .claim("email", "staff@example.test")
                .claim("roles", List.of("MAKER"))
                .claim("clientId", CLIENT_ID.toString())
                .claim("tokenVersion", tokenVersion)
                .issuer(ISSUER)
                .issuedAt(new Date(now))
                .expiration(new Date(now + 900_000))
                .signWith(key())
                .compact();
    }

    /**
     * The signing key.
     */
    private SecretKey key() {
        return Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Makes the stored-user lookup return an ACTIVE user on version 0.
     *
     * <p>The stub returns a REAL {@code StoredUser}, built through the filter's own
     * row mapper against a mocked {@code ResultSet}. The record is private to the filter,
     * so it cannot be constructed from here — and reaching past the mapper would test a
     * shape the production code never uses.
     */
    private void givenActiveStoredUser() {
        givenStoredUser("ACTIVE", 0);
    }

    /**
     * Makes the stored-user lookup return a user with the given status and version.
     */
    private void givenStoredUser(String status, int tokenVersion) {
        lenient().when(authJdbcTemplate.query(anyString(),
                        any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class)))
                .thenAnswer(invocation -> {
                    org.springframework.jdbc.core.RowMapper<?> mapper = invocation.getArgument(1);
                    java.sql.ResultSet resultSet = mockResultSet(status, tokenVersion);
                    return List.of(mapper.mapRow(resultSet, 0));
                });
    }

    /**
     * A result set holding one user row.
     */
    private java.sql.ResultSet mockResultSet(String status, int tokenVersion) throws Exception {
        java.sql.ResultSet resultSet = org.mockito.Mockito.mock(java.sql.ResultSet.class);
        when(resultSet.getObject("id", UUID.class)).thenReturn(USER_ID);
        when(resultSet.getObject("client_id", UUID.class)).thenReturn(CLIENT_ID);
        when(resultSet.getString("status")).thenReturn(status);
        when(resultSet.getInt("token_version")).thenReturn(tokenVersion);
        return resultSet;
    }

    /**
     * A request to the given path.
     */
    private MockHttpServletRequest request(String path) {
        return new MockHttpServletRequest("GET", path);
    }

    @Test
    @DisplayName("a valid staff JWT on the dashboard authenticates the tenant")
    void aValidStaffJwtAuthenticatesTheTenant() throws Exception {
        givenActiveStoredUser();

        MockHttpServletRequest request = request("/dashboard/v1/sessions");
        request.addHeader("Authorization", "Bearer " + staffToken(USER_ID, 0));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("no credential on the dashboard is a 401")
    void noCredentialOnTheDashboardIsAFourOhOne() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request("/dashboard/v1/sessions"), response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("auth.invalid_credentials");
    }

    @Test
    @DisplayName("an expired JWT is a 401")
    void anExpiredJwtIsAFourOhOne() throws Exception {
        givenActiveStoredUser();

        long now = System.currentTimeMillis();
        String expired = Jwts.builder()
                .subject(USER_ID.toString())
                .claim("clientId", CLIENT_ID.toString())
                .claim("tokenVersion", 0)
                .issuer(ISSUER)
                .issuedAt(new Date(now - 3_600_000))
                .expiration(new Date(now - 1_800_000))
                .signWith(key())
                .compact();

        MockHttpServletRequest request = request("/dashboard/v1/sessions");
        request.addHeader("Authorization", "Bearer " + expired);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("a JWT signed with the wrong secret is a 401")
    void aJwtSignedWithTheWrongSecretIsAFourOhOne() throws Exception {
        givenActiveStoredUser();

        long now = System.currentTimeMillis();
        String wrongSecret = Jwts.builder()
                .subject(USER_ID.toString())
                .claim("clientId", CLIENT_ID.toString())
                .claim("tokenVersion", 0)
                .issuer(ISSUER)
                .issuedAt(new Date(now))
                .expiration(new Date(now + 900_000))
                .signWith(Keys.hmacShaKeyFor(
                        "a-completely-different-secret-key-32b".getBytes(StandardCharsets.UTF_8)))
                .compact();

        MockHttpServletRequest request = request("/dashboard/v1/sessions");
        request.addHeader("Authorization", "Bearer " + wrongSecret);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("a JWT from the wrong issuer is a 401")
    void aJwtFromTheWrongIssuerIsAFourOhOne() throws Exception {
        givenActiveStoredUser();

        long now = System.currentTimeMillis();
        String wrongIssuer = Jwts.builder()
                .subject(USER_ID.toString())
                .claim("clientId", CLIENT_ID.toString())
                .claim("tokenVersion", 0)
                .issuer("someone-else")
                .issuedAt(new Date(now))
                .expiration(new Date(now + 900_000))
                .signWith(key())
                .compact();

        MockHttpServletRequest request = request("/dashboard/v1/sessions");
        request.addHeader("Authorization", "Bearer " + wrongIssuer);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("an alg:none JWT is a 401 — the classic bypass")
    void anAlgNoneJwtIsAFourOhOne() throws Exception {
        givenActiveStoredUser();

        // The classic JWT bypass: a token with no signature, claiming to be valid.
        String algNone = "eyJhbGciOiJub25lIn0."
                + "eyJzdWIiOiIyMjIyMjIyMi0yMjIyLTIyMjItMjIyMi0yMjIyMjIyMjIyMiIsImVtYWlsIjoic3RhZmZAZXhhbXBsZS50ZXN0Iiwicm9sZXMiOlsiTUFLRVIiXSwiY2xpZW50SWQiOiIxMTExMTExMTEtMTExMS0xMTExLTExMTEtMTExMTExMTExMTExIiwidG9rZW5WZXJzaW9uIjowfQ."
                + "c2ln";

        MockHttpServletRequest request = request("/dashboard/v1/sessions");
        request.addHeader("Authorization", "Bearer " + algNone);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("a stale tokenVersion is a 401 — a password change kills outstanding tokens")
    void aStaleTokenVersionIsAFourOhOne() throws Exception {
        givenActiveStoredUser();

        // The stored user's version is 0; the token claims 7.
        MockHttpServletRequest request = request("/dashboard/v1/sessions");
        request.addHeader("Authorization", "Bearer " + staffToken(USER_ID, 7));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("a DEACTIVATED user's JWT is a 401")
    void aDeactivatedUsersJwtIsAFourOhOne() throws Exception {
        givenStoredUser("DEACTIVATED", 0);

        MockHttpServletRequest request = request("/dashboard/v1/sessions");
        request.addHeader("Authorization", "Bearer " + staffToken(USER_ID, 0));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("no configured secret refuses every staff token — fail closed")
    void noConfiguredSecretRefusesEveryStaffToken() throws Exception {
        jwtProperties.setSecret(null);

        MockHttpServletRequest request = request("/dashboard/v1/sessions");
        request.addHeader("Authorization", "Bearer " + staffToken(USER_ID, 0));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("a session token on the dashboard is a 401 — the credentials are not interchangeable")
    void aSessionTokenOnTheDashboardIsAFourOhOne() throws Exception {
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "IN_PROGRESS", null)));

        MockHttpServletRequest request = request("/dashboard/v1/sessions");
        request.addHeader("X-Session-Token", "live-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("a staff JWT on the verify route is a 401 — the credentials are not interchangeable")
    void aStaffJwtOnTheVerifyRouteIsAFourOhOne() throws Exception {
        givenActiveStoredUser();

        MockHttpServletRequest request = request("/verify/v1/otp/verify");
        request.addHeader("Authorization", "Bearer " + staffToken(USER_ID, 0));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("a live session token on the verify route authenticates")
    void aLiveSessionTokenOnTheVerifyRouteAuthenticates() throws Exception {
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "IN_PROGRESS", null)));

        MockHttpServletRequest request = request("/verify/v1/otp/verify");
        request.addHeader("X-Session-Token", "live-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("a COMPLETED session's token is a 401 — the token dies with the session")
    void aCompletedSessionsTokenIsAFourOhOne() throws Exception {
        // This is scenario #5. A customer who finishes their journey must have their token
        // stop working IMMEDIATELY, not when it expires.
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "ACCEPTED", null)));

        MockHttpServletRequest request = request("/verify/v1/otp/verify");
        request.addHeader("X-Session-Token", "done-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("an ABANDONED session's token is a 401")
    void anAbandonedSessionsTokenIsAFourOhOne() throws Exception {
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "ABANDONED", null)));

        MockHttpServletRequest request = request("/verify/v1/otp/verify");
        request.addHeader("X-Session-Token", "abandoned-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    // -------------------------------------------------------------------------
    //  The SUBMITTED session — it may READ its own outcome, and it may do NOTHING else.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a SUBMITTED session may read its own state — the customer must see how it ended")
    void aSubmittedSessionMayReadItsOwnState() throws Exception {
        // THE CUSTOMER HAS SUBMITTED, AND THE WEB READS THE SESSION BACK TO LEARN THE
        // STATUS.
        //
        // That refetch is how the thank-you page learns the application's state. With the
        // strict rule the refetch 401'd, the client concluded the session was gone, and
        // it rendered the RESUME panel — so a customer who had just submitted was shown
        // "Continue your verification" instead of the thank-you.
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "PENDING_MAKER", null)));

        MockHttpServletRequest request = request("/verify/v1/session");
        request.addHeader("X-Session-Token", "submitted-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("every DECIDED status may read its own state")
    void everyDecidedStatusMayReadItsOwnState() throws Exception {
        for (String status : new String[] {
                "PENDING_MAKER", "PENDING_CHECKER", "ACCEPTED", "REJECTED" }) {

            lenient().when(sessionTokenResolver.resolve(anyString()))
                    .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                            SESSION_ID, CLIENT_ID, status, null)));

            MockHttpServletRequest request = request("/verify/v1/session");
            request.addHeader("X-Session-Token", "submitted-session-token");
            MockHttpServletResponse response = new MockHttpServletResponse();

            filter().doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("a %s session must be able to read its own state", status)
                    .isEqualTo(200);
        }
    }

    @Test
    @DisplayName("a SUBMITTED session may NOT act on its journey — the steps are still a 401")
    void aSubmittedSessionMayNotActOnItsJourney() throws Exception {
        // THE CONTROL CASE, AND IT IS THE ONE THAT MATTERS MOST.
        //
        // The relaxation above is a relaxation of the READ. If it had relaxed the WRITE
        // as well, a submitted customer could go back and change the answers on an
        // application the bank is already reviewing — which is the thing scenario #5
        // exists to prevent.
        //
        // So the same submitted session, on a route that CHANGES something, is still
        // refused. The path AND the method both have to be right for the relaxation to
        // apply, and the step endpoint is neither the path nor the method.
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "PENDING_MAKER", null)));

        MockHttpServletRequest request = new MockHttpServletRequest(
                "POST", "/verify/v1/steps/CUSTOMER_INFORMATION");
        request.addHeader("X-Session-Token", "submitted-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("a SUBMITTED session may not SUBMIT again — the submit is still a 401")
    void aSubmittedSessionMayNotSubmitAgain() throws Exception {
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "ACCEPTED", null)));

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/verify/v1/submit");
        request.addHeader("X-Session-Token", "submitted-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("the read-only relaxation does NOT reach a GET on another route")
    void theReadOnlyRelaxationDoesNotReachAnotherRoute() throws Exception {
        // The relaxation is on ONE path. A GET on any other customer route is still
        // refused for a submitted session.
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "PENDING_MAKER", null)));

        MockHttpServletRequest request = request("/verify/v1/otp/verify");
        request.addHeader("X-Session-Token", "submitted-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("an ABANDONED session still may NOT read its own state")
    void anAbandonedSessionStillMayNotReadItsOwnState() throws Exception {
        // THE OTHER HALF OF THE RULE. An abandoned session is a journey the customer
        // walked away from. It has no application and no outcome to report, so there is
        // nothing for a read to be FOR — and the relaxation must not reach it.
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "ABANDONED", null)));

        MockHttpServletRequest request = request("/verify/v1/session");
        request.addHeader("X-Session-Token", "abandoned-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("an EXPIRED session's token is a 401 — scenario #5's third case")
    void anExpiredSessionsTokenIsAFourOhOne() throws Exception {
        // THE THIRD CASE OF SCENARIO #5.
        //
        // "A reused, expired, or completed session token is refused" — and the EXPIRED
        // case is the one that was missing. The status vocabulary has no EXPIRED value
        // (PRD §13.2), so an expired session still reads IN_PROGRESS and the status check
        // cannot catch it. Only the expiry can.
        Instant now = Instant.parse("2026-12-03T10:00:00Z");
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "IN_PROGRESS", now.minusSeconds(1))));

        MockHttpServletRequest request = request("/verify/v1/otp/verify");
        request.addHeader("X-Session-Token", "expired-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filterAt(now).doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("an expiry that is EXACTLY now has closed the window")
    void anExpiryThatIsExactlyNowHasClosedTheWindow() throws Exception {
        // THE BOUNDARY.
        //
        // The comparison is `<=`, so a session whose expiry is exactly now has no time
        // left. A filter that used `<` would be off by an instant at the boundary, and
        // the boundary is where a customer's last request lands.
        Instant now = Instant.parse("2026-12-03T10:00:00Z");
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "IN_PROGRESS", now)));

        MockHttpServletRequest request = request("/verify/v1/otp/verify");
        request.addHeader("X-Session-Token", "boundary-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filterAt(now).doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("a session that has NOT expired still authenticates")
    void aSessionThatHasNotExpiredStillAuthenticates() throws Exception {
        // THE CONTROL CASE.
        //
        // The expiry check must refuse an expired session and NOT refuse a live one. A
        // filter that refused everything would pass every refusal test above and lock
        // every customer out of their own journey.
        Instant now = Instant.parse("2026-12-03T10:00:00Z");
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "IN_PROGRESS", now.plusSeconds(1))));

        MockHttpServletRequest request = request("/verify/v1/otp/verify");
        request.addHeader("X-Session-Token", "live-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filterAt(now).doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("a session with NO expiry is not treated as expired")
    void aSessionWithNoExpiryIsNotTreatedAsExpired() throws Exception {
        // THE DEFENSIVE DIRECTION.
        //
        // The column is NOT NULL, so this branch is not reachable through the database —
        // but a null expiry must not be read as "expired", because a session whose expiry
        // could not be read would lock every customer out. The failure direction here is
        // the one that keeps the customer IN, and the status check is what keeps dead
        // sessions out.
        Instant now = Instant.parse("2026-12-03T10:00:00Z");
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "IN_PROGRESS", null)));

        MockHttpServletRequest request = request("/verify/v1/otp/verify");
        request.addHeader("X-Session-Token", "no-expiry-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filterAt(now).doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("an unknown session token is a 401")
    void anUnknownSessionTokenIsAFourOhOne() throws Exception {
        lenient().when(sessionTokenResolver.resolve(anyString())).thenReturn(Optional.empty());

        MockHttpServletRequest request = request("/verify/v1/otp/verify");
        request.addHeader("X-Session-Token", "no-such-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("every failure produces the SAME 401 body — nothing distinguishes them")
    void everyFailureProducesTheSameBody() throws Exception {
        lenient().when(sessionTokenResolver.resolve(anyString())).thenReturn(Optional.empty());

        MockHttpServletRequest expired = request("/verify/v1/otp/verify");
        expired.addHeader("X-Session-Token", "anything");
        MockHttpServletResponse expiredResponse = new MockHttpServletResponse();
        filter().doFilter(expired, expiredResponse, chain);

        MockHttpServletRequest none = request("/verify/v1/otp/verify");
        MockHttpServletResponse noneResponse = new MockHttpServletResponse();
        filter().doFilter(none, noneResponse, chain);

        // Same status, same code, same message. Only the requestId differs.
        assertThat(expiredResponse.getStatus()).isEqualTo(noneResponse.getStatus());
        assertThat(stripRequestId(expiredResponse.getContentAsString()))
                .isEqualTo(stripRequestId(noneResponse.getContentAsString()));
    }

    // -------------------------------------------------------------------------
    //  The resume route — the exemption, and what it does NOT exempt
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the resume route is reachable with NO credential at all")
    void theResumeRouteIsReachableWithNoCredential() throws Exception {
        // THE ORDINARY CASE. The customer has a phone number and nothing else, and the
        // route is how they get a session token.
        MockHttpServletRequest request = request("/verify/v1/resume");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("a staff JWT on the RESUME route is a 401 — the exemption is not 'anything goes'")
    void aStaffJwtOnTheResumeRouteIsAFourOhOne() throws Exception {
        // THE EXEMPTION IS NOT A BLANKET PASS. A bank employee's JWT is not a customer's
        // credential, and the resume route is a customer route.
        givenActiveStoredUser();

        MockHttpServletRequest request = request("/verify/v1/resume");
        request.addHeader("Authorization", "Bearer " + staffToken(USER_ID, 0));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("a DEAD session token on the resume route is ALLOWED — that is the point")
    void aDeadSessionTokenOnTheResumeRouteIsAllowed() throws Exception {
        // THE CUSTOMER IS HERE BECAUSE THEIR TOKEN DIED. Refusing them with a 401 would
        // answer a question they did not ask; the resume route's own refusal is the
        // useful one.
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "COMPLETED", null)));

        MockHttpServletRequest request = request("/verify/v1/resume");
        request.addHeader("X-Session-Token", "dead-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("an UNKNOWN session token on the resume route is ALLOWED")
    void anUnknownSessionTokenOnTheResumeRouteIsAllowed() throws Exception {
        lenient().when(sessionTokenResolver.resolve(anyString())).thenReturn(Optional.empty());

        MockHttpServletRequest request = request("/verify/v1/resume");
        request.addHeader("X-Session-Token", "no-such-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("a LIVE session token on the resume route is AUTHENTICATED")
    void aLiveSessionTokenOnTheResumeRouteIsAuthenticated() throws Exception {
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        SESSION_ID, CLIENT_ID, "IN_PROGRESS", null)));

        MockHttpServletRequest request = request("/verify/v1/resume");
        request.addHeader("X-Session-Token", "live-session-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        // THE PRINCIPAL IS CAPTURED INSIDE THE CHAIN, because the filter clears the
        // security context in its `finally` — by the time the filter returns, the
        // context is empty and the assertion would see a null.
        java.util.concurrent.atomic.AtomicReference<Object> captured =
                new java.util.concurrent.atomic.AtomicReference<>();

        FilterChain capturingChain = (req, res) -> {
            captured.set(SecurityContextHolder.getContext().getAuthentication().getPrincipal());
        };

        filter().doFilter(request, response, capturingChain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(captured.get()).isInstanceOf(TenantIdentity.class);
        assertThat(((TenantIdentity) captured.get()).clientId()).isEqualTo(CLIENT_ID);
    }

    @Test
    @DisplayName("the exemption list holds EXACTLY the resume route")
    void theExemptionListHoldsExactlyTheResumeRoute() {
        // A prefix that matched the whole /verify/v1/ namespace would exempt every
        // customer route on the platform, and the session token would become optional
        // across the hosted flow. The list's SIZE is the guard.
        assertThat(JwtAuthenticationFilter.VERIFY_EXEMPT_PATH_PREFIXES).hasSize(1);
        assertThat(JwtAuthenticationFilter.VERIFY_EXEMPT_PATH_PREFIXES)
                .containsExactly("/verify/v1/resume");
    }

    @Test
    @DisplayName("the exemption does NOT cover the other verify routes")
    void theExemptionDoesNotCoverTheOtherVerifyRoutes() {
        assertThat(JwtAuthenticationFilter.isVerifyExempt("/verify/v1/otp/verify")).isFalse();
        assertThat(JwtAuthenticationFilter.isVerifyExempt("/verify/v1/otp/phone")).isFalse();
        assertThat(JwtAuthenticationFilter.isVerifyExempt("/verify/v1/sessions")).isFalse();
    }

    /**
     * Removes the requestId from a body, so two bodies can be compared for equality.
     */
    private String stripRequestId(String body) {
        return body.replaceAll("\"requestId\":\"[^\"]*\"", "\"requestId\":\"X\"");
    }

    @Test
    @DisplayName("a route outside the two token routes is not touched by this filter")
    void aRouteOutsideTheTwoTokenRoutesIsNotTouched() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request("/api/v1/thing"), response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
    }
}
