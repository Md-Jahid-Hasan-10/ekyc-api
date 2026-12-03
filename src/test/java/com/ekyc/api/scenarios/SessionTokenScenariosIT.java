package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.gateway.JwtAuthenticationFilter;
import com.ekyc.api.gateway.JwtProperties;
import com.ekyc.api.gateway.SessionTokenResolver;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import com.ekyc.contracts.envelope.Environment;
import jakarta.servlet.FilterChain;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Scenario #5 — "a reused, expired, or completed session token is refused".
 *
 * <p><strong>THE THREE REFUSALS, AND WHERE EACH ONE ACTUALLY LIVES.</strong> The scenario
 * names three, and they are not three branches of one check:
 *
 * <ul>
 *   <li><strong>REUSED</strong> — the session row carries ONE token hash, and the exchange
 *       REPLACES it. So the token a session was created with is dead the moment the
 *       session is exchanged, and the exchanged token is dead the moment it is replaced.
 *       The refusal lives in the DATABASE: the hash no longer matches, so the resolver
 *       returns nothing.</li>
 *   <li><strong>EXPIRED</strong> — the session's window closes while its status stays
 *       {@code IN_PROGRESS}. PRD §13.2's unified status vocabulary has NO {@code EXPIRED}
 *       value, so the row cannot say "expired" — the refusal lives in the FILTER, which
 *       compares {@code expires_at} against the clock.</li>
 *   <li><strong>COMPLETED</strong> — the session's status moves off {@code IN_PROGRESS}.
 *       The refusal lives in the FILTER's status check.</li>
 * </ul>
 *
 * <p><strong>AND THIS SUITE GOES THROUGH THE GATE, NOT AROUND IT.</strong> An earlier
 * draft of this file asserted against {@code session.resolve_session_token(?)} directly —
 * the raw lookup function. That was the WRONG LAYER, and it failed loudly: the function
 * resolves a session by hash and does not judge whether the session is still usable, so
 * asserting that it "refuses" an expired or completed session was asserting something the
 * function was never asked to do.
 *
 * <p>That failure is worth keeping in the record, because it is exactly the D110 mistake in
 * the opposite direction: a test pointed at a layer that could not fail for the reason it
 * claimed. The filter is the GATE — it is the thing that turns a resolved session into an
 * authenticated request — so the scenario is proved when the gate refuses. And the gate
 * runs against the REAL resolver and the REAL database, because the resolver's contract
 * hands the filter an expiry it must read, and a mocked resolver is how that contract was
 * broken in the first place.
 *
 * <p><strong>TIME IS MOVED BY THE CLOCK, NOT BY THE DATABASE.</strong> A session's expiry
 * is set when the session is created and is never rewritten in production. So the expiry
 * scenario is proved by presenting the token LATER than the window closes — the gate
 * carries a {@link Clock} precisely so a test can place itself in time without rewriting
 * the row. Rewriting {@code expires_at} under a token that has already been resolved
 * would be proving something the platform never does, and it would additionally be
 * masked by the resolver's ten-second cache — a cached expiry is the expiry as of the
 * read, so a rewritten row is invisible until the cache lapses. That cache is GONE now
 * (D138): the session's status is the authority and it is mutable, so it cannot be
 * cached — see {@code SessionTokenResolver}.
 *
 * <p><strong>THE TENANT IS A REAL ONE, AND IT IS NOT THE SUPERUSER.</strong>
 * {@code ekyc_session_app} is NOSUPERUSER and NOBYPASSRLS. A test that ran as the
 * superuser would see rows the platform's own policy hides, and would pass against a
 * platform that leaked.
 *
 * <p><strong>SCENARIO #21 IS NOT HERE, BECAUSE IT IS ALREADY COVERED.</strong>
 * {@code ResumeModuleIT} asserts it twice — the link resume and the OTP resume — and
 * asserts the PINNED STEP ORDER as well as the version id. A second copy of it here would
 * be a duplicate that drifts, and a duplicate that drifts is worse than no duplicate:
 * the acceptance run would then have two tests claiming the same scenario, and they would
 * eventually disagree.
 */
@Testcontainers
class SessionTokenScenariosIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE = "ekyc_session_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private SessionTestFixture.Wiring wiring;

    private JdbcTemplate sessionTemplate;

    private UUID tenant;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "session", POSTGRES.getUsername(),
                "client", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "session", POSTGRES.getPassword(),
                "client", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        FlywayFactory flywayFactory = new FlywayFactory();
        Map<String, Flyway> flyways = flywayFactory.schemaFlyways(ownerDataSources, properties);
        flyways.get("client").migrate();
        flyways.get("session").migrate();

        SchemaDataSourceProperties appProperties = new SchemaDataSourceProperties();
        appProperties.setUrl(POSTGRES.getJdbcUrl());
        appProperties.setOwnerUsername(APP_ROLE);
        appProperties.setOwnerPassword(APP_ROLE_PASSWORD);
        appProperties.setOwnerUsernames(Map.of(
                "session", APP_ROLE,
                "client", APP_ROLE));
        appProperties.setOwnerPasswords(Map.of(
                "session", APP_ROLE_PASSWORD,
                "client", APP_ROLE_PASSWORD));

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(appProperties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");
    }

    @BeforeEach
    void setUp() throws Exception {
        SecurityContextHolder.clearContext();
        tenant = seedTenant();
        wiring = SessionTestFixture.build(sessionDataSource, clientDataSource);
        sessionTemplate = wiring.sessionTemplate();
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #5 — A REUSED, EXPIRED, OR COMPLETED SESSION TOKEN IS REFUSED
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#5 — a session token that has been REPLACED is refused")
    void aReusedSessionTokenIsRefused() {
        SessionResponses.CreatedSession created = createSession("CUST-S5-REUSE");

        // THE FIRST EXCHANGE ISSUES A TOKEN.
        String firstToken = wiring.sessionService().exchange(created.handoffCode()).sessionToken();
        assertThat(resolve(firstToken)).isPresent();

        // THE RESUME PATH REPLACES THE SESSION'S TOKEN. A resume link is issued for the
        // live session and redeemed; the redemption mints a FRESH session token and
        // REPLACES the row's hash. So the token the customer held stops working, and
        // there is never a second live credential for the same session.
        //
        // This is the reuse the scenario names: a token presented again after the session
        // has issued a new one.
        String url = wiring.resumeService().issueLink(tenant, created.sessionId(), "SMS");
        String resumedToken = wiring.resumeService().redeem(tokenFrom(url)).sessionToken();

        assertThat(resumedToken)
                .as("the resumed session must have issued a token of its own")
                .isNotEqualTo(firstToken);

        assertThat(resolve(firstToken))
                .as("the REPLACED token must no longer resolve to any session")
                .isEmpty();
        assertThat(resolve(resumedToken)).isPresent();

        // AND THE GATE REFUSES IT. The lookup finding nothing is not the refusal — the
        // refusal is the 401 the customer gets.
        assertThat(statusFor(firstToken, Instant.now()))
                .as("a REPLACED token must be refused by the gate")
                .isEqualTo(401);
        assertThat(statusFor(resumedToken, Instant.now()))
                .as("the CURRENT token must still work — the refusal must be about the "
                        + "REPLACED token, not about the session")
                .isEqualTo(200);
    }

    @Test
    @DisplayName("#5 — a COMPLETED session's token is refused")
    void aCompletedSessionsTokenIsRefused() {
        SessionResponses.CreatedSession created = createSession("CUST-S5-DONE");
        String token = wiring.sessionService().exchange(created.handoffCode()).sessionToken();

        assertThat(statusFor(token, Instant.now())).isEqualTo(200);

        completeSession(created.sessionId());

        // The token STILL RESOLVES — the row still carries the hash, and the row's status
        // is the whole point. The refusal happens at the gate, which reads the status.
        assertThat(resolve(token))
                .as("a completed session's token still RESOLVES — the session is found. If "
                        + "this were empty the test would be proving the wrong thing")
                .isPresent();
        assertThat(statusOf(created.sessionId())).isEqualTo("ACCEPTED");

        assertThat(statusFor(token, Instant.now()))
                .as("a COMPLETED session's token must be refused by the gate")
                .isEqualTo(401);
    }

    @Test
    @DisplayName("#5 — an EXPIRED session's token is refused — the expiry is enforced")
    void anExpiredSessionsTokenIsRefused() {
        SessionResponses.CreatedSession created = createSession("CUST-S5-EXPIRED");
        String token = wiring.sessionService().exchange(created.handoffCode()).sessionToken();

        // THE WINDOW CLOSES. The status stays IN_PROGRESS — PRD §13.2's unified enum has
        // no EXPIRED value — so only the EXPIRY can refuse this token.
        Instant afterTheWindow = created.expiresAt().plusSeconds(1);

        assertThat(statusFor(token, afterTheWindow))
                .as("an EXPIRED session's token must be refused by the gate")
                .isEqualTo(401);
    }

    @Test
    @DisplayName("#5 — the expiry is refused WHILE THE STATUS STILL SAYS IN_PROGRESS")
    void anExpiredSessionsTokenIsRefusedWhileTheStatusStillSaysInProgress() {
        // THIS IS THE TEST THAT PINS THE DEFECT.
        //
        // The session's status is IN_PROGRESS and its token is the live one, so the only
        // thing that can refuse it is the EXPIRY. If the expiry is not enforced, the
        // token is accepted and this test fails.
        //
        // AND THE STATUS IS ASSERTED FIRST, so a failure cannot be explained by the
        // session having been completed or abandoned instead. Without that assertion the
        // test would pass for the wrong reason — the status check firing — and the
        // expiry would still be unproven.
        SessionResponses.CreatedSession created = createSession("CUST-S5-WINDOW");
        String token = wiring.sessionService().exchange(created.handoffCode()).sessionToken();

        Instant afterTheWindow = created.expiresAt().plusSeconds(1);

        assertThat(statusOf(created.sessionId()))
                .as("the session's status must still be IN_PROGRESS — the status check "
                        + "cannot be what refuses the token")
                .isEqualTo("IN_PROGRESS");
        assertThat(statusFor(token, afterTheWindow))
                .as("an EXPIRED session's token must be refused by the gate")
                .isEqualTo(401);
    }

    @Test
    @DisplayName("#5 — a session token that is NOT expired still works")
    void aLiveSessionTokenStillWorks() {
        // THE CONTROL CASE.
        //
        // The expiry check must refuse an expired session and NOT refuse a live one. A
        // test that only asserted the refusal would pass against a gate that refuses
        // everything, and a gate that refuses everything is a gate that locks every
        // customer out of their own journey.
        SessionResponses.CreatedSession created = createSession("CUST-S5-LIVE");
        String token = wiring.sessionService().exchange(created.handoffCode()).sessionToken();

        assertThat(statusFor(token, Instant.now()))
                .as("a LIVE session's token must be accepted")
                .isEqualTo(200);
    }

    @Test
    @DisplayName("#5 — an expiry that is EXACTLY now has closed the window")
    void anExpiryThatIsExactlyNowHasClosedTheWindow() {
        // THE BOUNDARY.
        //
        // The comparison is `<=`: a session whose expiry is exactly now has no time
        // left. A test that only asserted "an hour ago is expired" would pass against a
        // gate that used `<` and was off by a nanosecond at the boundary — and the
        // boundary is where a customer's last request lands.
        //
        // THE BOUNDARY IS TAKEN FROM THE ROW, NOT FROM THE CREATION RESPONSE.
        //
        // `Instant.now()` has NANOSECOND precision and PostgreSQL's `timestamptz` has
        // MICROSECOND precision — so the value in the creation response is NOT the value in
        // the row, and it can differ by up to half a microsecond. Asserting against the
        // response's value would be asserting against an instant the database never
        // stored, and the assertion would be right or wrong by accident. The row's own
        // value is what the gate compares against, so that is what the boundary is taken
        // from.
        SessionResponses.CreatedSession created = createSession("CUST-S5-BOUNDARY");
        String token = wiring.sessionService().exchange(created.handoffCode()).sessionToken();

        Instant storedExpiry = storedExpiryOf(created.sessionId());

        assertThat(statusFor(token, storedExpiry))
                .as("an expiry of exactly NOW has closed the window")
                .isEqualTo(401);

        // AND THE INSTANT BEFORE IS STILL LIVE, so the boundary is a boundary and not a
        // blanket refusal of everything near it.
        assertThat(statusFor(token, storedExpiry.minusSeconds(1)))
                .as("one second before the expiry the session is still live")
                .isEqualTo(200);
    }

    @Test
    @DisplayName("#5 — a token that names NO session is refused")
    void aTokenThatNamesNoSessionIsRefused() {
        // THE CONTROL FOR THE REUSE CASE.
        //
        // The replaced token is refused because it names no session — the hash is gone.
        // This asserts that half directly, so the reuse test above is not passing for
        // the wrong reason (a gate that refused everything would also refuse it).
        assertThat(resolve("a-token-that-was-never-issued")).isEmpty();
        assertThat(statusFor("a-token-that-was-never-issued", Instant.now())).isEqualTo(401);
    }

    @Test
    @DisplayName("#5 — the handoff code is SINGLE-USE — exchanging it twice is refused")
    void theHandoffCodeIsSingleUse() {
        // THE OTHER HALF OF "REUSED".
        //
        // The handoff code is a single-use credential (PRD §4.2). It is exchanged
        // server-side in the browser, and a code that could be exchanged twice would let
        // two callers hold a live session token for the same journey.
        SessionResponses.CreatedSession created = createSession("CUST-S5-CODE");

        assertThat(wiring.sessionService().exchange(created.handoffCode())).isNotNull();

        assertThatThrownBy(() -> wiring.sessionService().exchange(created.handoffCode()))
                .as("a handoff code exchanged twice must be refused")
                .isInstanceOf(SessionExceptions.InvalidHandoffCode.class);
    }

    // -------------------------------------------------------------------------
    //  THE FIXTURE
    // -------------------------------------------------------------------------

    /**
     * Reads the token out of a resume URL.
     *
     * @param url the resume URL
     * @return the token it carries
     */
    private String tokenFrom(String url) {
        int marker = url.indexOf("token=");
        assertThat(marker)
                .as("the resume URL must carry its token: %s", url)
                .isGreaterThanOrEqualTo(0);
        return url.substring(marker + "token=".length());
    }

    /**
     * The GATE — the real filter, over the real resolver, over the real database.
     *
     * @param token the token the customer presents
     * @param now   the instant the gate believes it is
     * @return the HTTP status the customer receives
     */
    private int statusFor(String token, Instant now) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/verify/v1/status");
        request.addHeader(JwtAuthenticationFilter.SESSION_TOKEN_HEADER, token);

        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> {
        };

        JwtProperties jwtProperties = new JwtProperties();
        jwtProperties.setSecret("dev-jwt-secret-at-least-32-bytes-long");
        jwtProperties.setIssuer("ekyc-api");

        GatewayProperties gatewayProperties = new GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        SessionTokenResolver resolver = new SessionTokenResolver(sessionTemplate,
                gatewayProperties);

        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(jwtProperties,
                gatewayProperties, null, sessionTemplate, resolver, Clock.fixed(now, ZoneOffset.UTC));

        try {
            filter.doFilter(request, response, chain);
        } catch (Exception exception) {
            throw new AssertionError("the gate threw instead of answering", exception);
        } finally {
            SecurityContextHolder.clearContext();
        }

        return response.getStatus();
    }

    /**
     * Resolves a token the way the gateway does — through the SECURITY DEFINER function,
     * because the lookup runs before the tenant is known.
     *
     * @param token the plaintext token
     * @return the resolved session, or empty
     */
    private Optional<SessionTokenResolver.ResolvedSession> resolve(String token) {
        String hash = SessionTokenResolver.hashToken(token);
        List<SessionTokenResolver.ResolvedSession> rows = sessionTemplate.query(
                "SELECT id, client_id, status, expires_at "
                        + "FROM session.resolve_session_token(?)",
                (resultSet, rowNum) -> new SessionTokenResolver.ResolvedSession(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getString("status"),
                        resultSet.getTimestamp("expires_at") == null
                                ? null
                                : resultSet.getTimestamp("expires_at").toInstant()),
                hash);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * Creates a session for the tenant.
     *
     * @param customerReference the customer's reference
     * @return the created session
     */
    private SessionResponses.CreatedSession createSession(String customerReference) {
        return wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession(customerReference, null));
    }

    /**
     * Reads the session's status.
     *
     * <p><strong>THE READ GOES THROUGH THE TENANT SCOPE.</strong> The table's RLS policy
     * matches on {@code app.client_id}, and a bare query on a pooled connection carries
     * no tenant — so the row is invisible and the read fails with "no rows". Reading
     * through the scope is what the platform does, and it is also what makes the
     * assertion meaningful: the row is visible to the role the platform uses.
     *
     * @param sessionId the session
     * @return the status
     */
    private String statusOf(UUID sessionId) {
        return wiring.tenantScope().inScope(tenant, () -> sessionTemplate.queryForObject(
                "SELECT status FROM session.kyc_sessions WHERE id = ?",
                String.class, sessionId));
    }

    /**
     * Marks the session as finished.
     *
     * @param sessionId the session
     */
    private void completeSession(UUID sessionId) {
        wiring.tenantScope().inScope(tenant, () -> sessionTemplate.update(
                "UPDATE session.kyc_sessions SET status = 'ACCEPTED' WHERE id = ?",
                sessionId));
    }

    /**
     * Reads the session's expiry as the DATABASE STORED IT.
     *
     * <p><strong>THE ROW'S VALUE, NOT THE RESPONSE'S VALUE.</strong> PostgreSQL's
     * {@code timestamptz} keeps microseconds; {@code Instant.now()} has nanoseconds. The
     * creation response carries the nanosecond value, the row carries the rounded one, and
     * a boundary assertion has to be made against the value the gate will actually
     * compare.
     *
     * @param sessionId the session
     * @return the stored expiry
     */
    private Instant storedExpiryOf(UUID sessionId) {
        return wiring.tenantScope().inScope(tenant, () -> sessionTemplate.queryForObject(
                "SELECT expires_at FROM session.kyc_sessions WHERE id = ?",
                java.sql.Timestamp.class, sessionId).toInstant());
    }

    /**
     * Seeds a tenant with a published configuration carrying a PHONE_OTP step.
     *
     * <p><strong>THE SEED IS DONE AS THE OWNER, NOT THE APP ROLE.</strong> The tenant row
     * and the configuration are set up by whoever administers the tenant; the session
     * itself is created by the app role. Splitting it this way means the test exercises
     * the platform's own boundary rather than bypassing it.
     *
     * @return the tenant
     * @throws Exception if the seed fails
     */
    private UUID seedTenant() throws Exception {
        UUID seeded = UUID.randomUUID();

        try (Connection connection = POSTGRES.createConnection("");
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + seeded + "', 'Bank " + seeded + "', 'SANDBOX', 'ACTIVE')");

            UUID version = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + version + "', '" + seeded + "', 1, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + seeded + "', '" + version + "', 'PHONE_OTP', true, true, 0, "
                            + "'[]'::jsonb)");
        }

        return seeded;
    }
}
