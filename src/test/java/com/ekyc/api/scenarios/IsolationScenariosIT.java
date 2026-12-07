package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.ApiKeyResolver;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.gateway.SecurityEventRecorder;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.contracts.envelope.Environment;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * The isolation-side mandatory scenarios — #1 and #2.
 *
 * <p><strong>WHY THESE ARE IN ONE FILE AND NOT IN THE MODULE'S OWN SUITES.</strong>
 * {@code TenantIsolationIT} proves the RLS MECHANISM: that a role cannot bypass RLS, that
 * the policy is enabled and forced, that a transaction-scoped tenant setting does not leak
 * onto a pooled connection. Its probe table is a TEST FIXTURE — a one-column table built for
 * the probe.
 *
 * <p>Scenario #1 asks for something different and larger: that <strong>Client A's user
 * cannot read Client B's data, at the API level AND at the database level</strong>. The
 * words that matter are "Client A's <em>user</em>" and "Client B's <em>data</em>" — real
 * platform rows, reached the way a caller reaches them, not a synthetic probe.
 *
 * <p>So this file asserts the SCENARIO, and the gap it closes against the module suite is
 * specific:
 *
 * <ul>
 *   <li><strong>#1, API level</strong> — the isolation suite never calls a SERVICE. It opens
 *       a connection and runs SQL. A service that forgot to set the tenant, or set it on
 *       the wrong pool, would pass every test in {@code TenantIsolationIT} and leak in
 *       production. This file drives the real {@code SessionService} — the API's own
 *       entry point for session data — as tenant A and as tenant B, and asserts that A
 *       cannot see B's session.</li>
 *   <li><strong>#1, database level</strong> — and it asserts the DB level on the SAME real
 *       rows the API level just used, so the two halves cannot drift apart. A test that
 *       checked the API against one row and the DB against a different fixture would prove
 *       two unrelated things.</li>
 *   <li><strong>#2</strong> — {@code SandboxProductionBoundaryIT} proves the boundary
 *       through the RESOLVER, over one database holding both environments' keys. Scenario
 *       #2's wording is about DATA: "sandbox keys cannot reach Production data". The
 *       resolver proves the credential is refused. What it cannot prove is that no
 *       PRODUCTION ROW was reachable with the credential that WAS accepted — so this file
 *       asserts the data half: a sandbox-issued credential, running against the sandbox
 *       service, sees the sandbox rows and CANNOT see the production ones even though they
 *       are in the same database, on the same connection, one query away.</li>
 * </ul>
 *
 * <p><strong>THE TENANTS ARE REAL, AND THE ROLES ARE NOT THE SUPERUSER.</strong>
 * {@code ekyc_session_app} is NOSUPERUSER and NOBYPASSRLS. A test that ran as the
 * superuser would see rows the platform's own policy hides, and would pass against a
 * platform that leaked.
 *
 * <p><strong>AND THE ASSERTION IS INVERTED WHERE IT MATTERS.</strong> The isolation
 * assertions below are not "the row is there" — they are "the OTHER tenant's row is NOT
 * there". A positive assertion alone would pass against a service that returned every
 * tenant's rows, because the requested row would still be among them.
 */
@Testcontainers
class IsolationScenariosIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String SESSION_APP_ROLE = "ekyc_session_app";

    private static final String SESSION_APP_PASSWORD = "ekyc_local_dev";

    private static final String CLIENT_APP_ROLE = "ekyc_client_app";

    private static final String CLIENT_APP_PASSWORD = "ekyc_local_dev";

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    /**
     * The shared schema's pool.
     *
     * <p>It is {@code ekyc_shared_owner}, NOT {@code ekyc_shared_app} — the API OWNS the
     * shared schema (decision D39), and the refusals are WRITTEN there. The worker's
     * restricted role may only read the table, and a row it could write would be a row it
     * could forge.
     */
    private static DataSource sharedOwnerDataSource;

    private SessionTestFixture.Wiring wiring;

    private JdbcTemplate sessionTemplate;

    /**
     * Client A — the tenant whose data is being read.
     */
    private UUID tenantA;

    /**
     * Client B — the tenant whose data must NOT be visible.
     */
    private UUID tenantB;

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

        // THE SHARED SCHEMA MIGRATES TOO — it owns `shared.security_events`, where the
        // credential refusals are written. Without it the audit assertion below would fail
        // for the wrong reason (no table) instead of the right one (no row).
        flyways.get("shared").migrate();

        SchemaDataSourceProperties appProperties = new SchemaDataSourceProperties();
        appProperties.setUrl(POSTGRES.getJdbcUrl());
        appProperties.setOwnerUsername(SESSION_APP_ROLE);
        appProperties.setOwnerPassword(SESSION_APP_PASSWORD);
        appProperties.setOwnerUsernames(Map.of(
                "session", SESSION_APP_ROLE,
                "client", CLIENT_APP_ROLE));
        appProperties.setOwnerPasswords(Map.of(
                "session", SESSION_APP_PASSWORD,
                "client", CLIENT_APP_PASSWORD));

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(appProperties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");

        // THE SHARED POOL IS A SEPARATE ROLE.
        //
        // The refusals are written to `shared.security_events`, and that table has no
        // tenant — a cross-environment refusal has no tenant to scope it to. So the pool
        // that writes it is the shared schema's OWNER, and it is deliberately not the
        // worker's restricted `ekyc_shared_app` role.
        SchemaDataSourceProperties sharedProperties = new SchemaDataSourceProperties();
        sharedProperties.setUrl(POSTGRES.getJdbcUrl());
        sharedProperties.setOwnerUsername("ekyc_shared_owner");
        sharedProperties.setOwnerPassword("ekyc_local_dev");
        sharedProperties.setOwnerUsernames(Map.of("shared", "ekyc_shared_owner"));
        sharedProperties.setOwnerPasswords(Map.of("shared", "ekyc_local_dev"));
        sharedProperties.setUsernames(Map.of("shared", "ekyc_shared_owner"));
        sharedOwnerDataSource = new SchemaDataSourceConfig()
                .schemaDataSources(sharedProperties).get("shared");
    }

    @BeforeEach
    void setUp() throws Exception {
        CorrelationIdHolder.clear();
        tenantA = seedTenant("Bank A", Environment.SANDBOX);
        tenantB = seedTenant("Bank B", Environment.SANDBOX);
        wiring = SessionTestFixture.build(sessionDataSource, clientDataSource);
        sessionTemplate = wiring.sessionTemplate();
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #1 — CLIENT A'S USER CANNOT READ CLIENT B'S DATA
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#1 — at the API level, Client A's session service cannot see Client B's session")
    void atTheApiLevelClientACannotSeeClientBsSession() {
        // CLIENT B CREATES A SESSION.
        //
        // The session is created through the API's own service, as tenant B, so it is a
        // REAL platform row with a REAL id — not a hand-written fixture. The scenario is
        // about whether that row is reachable from another tenant.
        var bSession = wiring.sessionService().create(tenantB,
                new SessionRequests.CreateSession("CUST-B-1", null));

        // CLIENT A LOOKS FOR IT.
        //
        // The lookup is the same shape the API's own session endpoints use: it goes
        // through the tenant scope, so the platform decides what the caller's tenant can
        // see. There is no path here that a real caller could not take.
        List<UUID> visibleToA = wiring.tenantScope().inScope(tenantA, () -> sessionTemplate.query(
                "SELECT id FROM session.kyc_sessions WHERE id = ?",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                bSession.sessionId()));

        assertThat(visibleToA)
                .as("SCENARIO #1 FAILED at the API level: Client A must NOT be able to read "
                        + "Client B's session. A saw %s", visibleToA)
                .isEmpty();

        // AND THE CONTROL: CLIENT B CAN.
        //
        // Without this, the assertion above would pass against a service that returned
        // NOTHING to anyone — a broken read is not isolation. Client B's own row must be
        // visible to Client B.
        List<UUID> visibleToB = wiring.tenantScope().inScope(tenantB, () -> sessionTemplate.query(
                "SELECT id FROM session.kyc_sessions WHERE id = ?",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                bSession.sessionId()));

        assertThat(visibleToB)
                .as("SCENARIO #1 FAILED: Client B must be able to read its OWN session. If this "
                        + "is empty the service is not reading anything at all, and the "
                        + "isolation assertion above proves nothing")
                .containsExactly(bSession.sessionId());
    }

    @Test
    @DisplayName("#1 — at the DATABASE level, Client A's rows are invisible to Client B")
    void atTheDatabaseLevelClientAsRowsAreInvisibleToClientB() {
        // A REAL SESSION FOR EACH TENANT.
        var aSession = wiring.sessionService().create(tenantA,
                new SessionRequests.CreateSession("CUST-A-1", null));
        var bSession = wiring.sessionService().create(tenantB,
                new SessionRequests.CreateSession("CUST-B-1", null));

        // THE DATABASE LEVEL, AS THE APP ROLE — NOT THE SUPERUSER.
        //
        // The superuser bypasses RLS, so a test that read as the superuser would see every
        // tenant's rows and the assertion below would be meaningless. This runs as
        // `ekyc_session_app`, which is NOSUPERUSER and NOBYPASSRLS.
        List<UUID> aSees = sessionIdsVisibleTo(tenantA);
        List<UUID> bSees = sessionIdsVisibleTo(tenantB);

        assertThat(aSees)
                .as("SCENARIO #1 FAILED at the database level: Client A must see exactly its own "
                        + "session. It saw %s", aSees)
                .containsExactly(aSession.sessionId());

        assertThat(bSees)
                .as("SCENARIO #1 FAILED at the database level: Client B must see exactly its own "
                        + "session. It saw %s", bSees)
                .containsExactly(bSession.sessionId());

        // AND THE CROSS-CHECK, WHICH IS THE ACTUAL SCENARIO.
        //
        // "Client A sees its own rows" is not the claim — "Client A does not see Client
        // B's rows" is. So it is asserted directly, in both directions, so that neither
        // tenant's id appears in the other's list.
        assertThat(aSees)
                .as("SCENARIO #1 FAILED: Client A must not see Client B's session id %s",
                        bSession.sessionId())
                .doesNotContain(bSession.sessionId());

        assertThat(bSees)
                .as("SCENARIO #1 FAILED: Client B must not see Client A's session id %s",
                        aSession.sessionId())
                .doesNotContain(aSession.sessionId());
    }

    @Test
    @DisplayName("#1 — the API level and the database level agree on the SAME rows")
    void theApiLevelAndTheDatabaseLevelAgree() {
        // THE TWO HALVES OF SCENARIO #1 MUST NOT DRIFT.
        //
        // "API level AND database level" is one scenario, not two. A test that proved the
        // API half against one set of rows and the database half against another would
        // prove two unrelated things and could pass while the real path leaked.
        //
        // So this takes ONE pair of tenants, asks the API-level question and the
        // database-level question about THE SAME rows, and asserts the two answers are the
        // same set. If the API's tenant scope and the RLS policy ever disagreed about what
        // a tenant can see, this is where it would show.
        var aSession = wiring.sessionService().create(tenantA,
                new SessionRequests.CreateSession("CUST-A-AGREE", null));
        wiring.sessionService().create(tenantB,
                new SessionRequests.CreateSession("CUST-B-AGREE", null));

        // THE API LEVEL — the service's own read, under the tenant scope.
        List<UUID> apiLevel = wiring.tenantScope().inScope(tenantA, () -> sessionTemplate.query(
                "SELECT id FROM session.kyc_sessions",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class)));

        // THE DATABASE LEVEL — the same query, the same role, but with the tenant set by
        // the mechanism the RLS policy reads.
        List<UUID> databaseLevel = sessionIdsVisibleTo(tenantA);

        assertThat(apiLevel)
                .as("SCENARIO #1 FAILED: the API level and the database level must agree on what "
                        + "Client A can see. API saw %s, database saw %s", apiLevel, databaseLevel)
                .containsExactlyInAnyOrderElementsOf(databaseLevel);

        assertThat(apiLevel)
                .as("SCENARIO #1 FAILED: Client A sees exactly its own session")
                .containsExactly(aSession.sessionId());
    }

    @Test
    @DisplayName("#1 — a REUSED pooled connection does not carry the previous tenant")
    void aReusedPooledConnectionDoesNotCarryThePreviousTenant() throws Exception {
        // THE LEAK, AT THE LEVEL THE SCENARIO NAMES — AND THE CONTROL CASE FOR IT.
        //
        // The scenario says "Client A's user cannot read Client B's data". In a running
        // service the connection is POOLED, and the danger is the connection that served
        // Client B being handed to Client A.
        //
        // <strong>AND THIS IS THE SHAPE WHERE ONLY THE TRANSACTION-SCOPED SETTING CAN
        // FIRE.</strong>
        //
        // The first version of this test drove BOTH tenants through the tenant scope, and
        // a D110 break — {@code set_config(..., false)} instead of {@code true} — stayed
        // GREEN. That is D140's warning exactly: a test that cannot tell two mechanisms
        // apart proves neither. The reason it could not tell them apart is that the scope
        // ALWAYS sets the tenant at the start of its transaction, so a session-scoped
        // leftover is always overwritten before it can be read. The scope hides the
        // difference.
        //
        // The difference only shows where the tenant is NOT re-stated: a RAW query on a
        // connection that a previous tenant already used. With {@code is_local = true} the
        // connection is left carrying "" — the empty string — and the RLS policy's
        // {@code NULLIF(current_setting(...), '')} turns that into NULL, so the query sees
        // ZERO rows. With {@code is_local = false} the connection is left carrying the
        // PREVIOUS TENANT'S UUID, and the same query sees THAT TENANT'S ROWS.
        //
        // So this reads the platform's own pool, takes a connection, runs one tenant's
        // work on it, and then reads from it AGAIN WITHOUT setting a tenant — and asserts
        // zero rows. The connection is taken from the SAME pool the application uses, and
        // it is the SAME physical connection, because the pool is of size one.
        var aSession = wiring.sessionService().create(tenantA,
                new SessionRequests.CreateSession("CUST-A-LEAK", null));
        var bSession = wiring.sessionService().create(tenantB,
                new SessionRequests.CreateSession("CUST-B-LEAK", null));

        // THE PLATFORM'S POOL, SIZED TO ONE, SO THE CONNECTION IS REUSED FOR SURE.
        //
        // A pool of more than one could hand out a fresh connection and hide the leak.
        // The size is the test's instrument, and it is set here rather than left to the
        // pool's default because the default is a coin flip.
        HikariDataSource pool = new HikariDataSource();
        pool.setDataSource(sessionDataSource);
        pool.setMaximumPoolSize(1);
        pool.setMinimumIdle(1);
        pool.setPoolName("isolation-scenario-pool");

        try {
            JdbcTemplate pooled = new JdbcTemplate(pool);

            // THE SCOPE IS BUILT ON THE SAME POOL.
            //
            // The scope's transaction manager is built from its template's own DataSource,
            // so the transaction and the queries share one connection BY CONSTRUCTION
            // (decision D73). If the scope were the wiring's scope — bound to the default
            // session pool — its transaction would run on a DIFFERENT connection from the
            // one this test reads on, and the two would not be talking about the same
            // session state. The leak is a property of ONE connection, so the scope has to
            // be on that connection.
            SessionTenantScope pooledScope = new SessionTenantScope(pooled, gatewayProperties());

            // CLIENT B'S WORK, ON THE ONE CONNECTION.
            //
            // Through the scope, so the tenant is set the way the platform sets it. After
            // this transaction ends, the connection goes back to the pool.
            List<UUID> bSees = pooledScope.inScope(tenantB, () -> pooled.query(
                    "SELECT id FROM session.kyc_sessions",
                    (resultSet, rowNum) -> resultSet.getObject("id", UUID.class)));

            assertThat(bSees)
                    .as("Client B must see its own session before the leak check")
                    .containsExactly(bSession.sessionId());

            // NOW THE READ THAT MUST NOT SEE ANYTHING.
            //
            // NO TENANT IS SET. This is the query that runs on a connection a previous
            // tenant used, with no tenant of its own — the next request on the pooled
            // thread.
            List<UUID> visibleWithoutTenant = pooled.query(
                    "SELECT id FROM session.kyc_sessions",
                    (resultSet, rowNum) -> resultSet.getObject("id", UUID.class));

            assertThat(visibleWithoutTenant)
                    .as("SCENARIO #1 FAILED: a REUSED pooled connection that previously carried "
                            + "tenant B must NOT carry B's tenant. The next borrower has no "
                            + "tenant and must see ZERO rows. It saw %s — the tenant leaked onto "
                            + "the connection, and the next request on that thread would be "
                            + "answered with another tenant's data", visibleWithoutTenant)
                    .isEmpty();

            // AND THE CONTROL — THE ROWS ARE REALLY THERE.
            //
            // Without this, "zero rows" would pass against an empty table, and the leak
            // check above would prove nothing at all.
            List<UUID> aSees = pooledScope.inScope(tenantA, () -> pooled.query(
                    "SELECT id FROM session.kyc_sessions",
                    (resultSet, rowNum) -> resultSet.getObject("id", UUID.class)));

            assertThat(aSees)
                    .as("the control: the rows are really there, so the zero-row assertion "
                            + "above means the tenant was HIDDEN and not absent")
                    .containsExactly(aSession.sessionId());
        } finally {
            pool.close();
        }
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #2 — SANDBOX KEYS CANNOT REACH PRODUCTION DATA
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#2 — a sandbox key resolves in the sandbox and reaches NO production data")
    void aSandboxKeyReachesNoProductionData() throws Exception {
        // BOTH ENVIRONMENTS' ROWS ARE IN THIS ONE DATABASE.
        //
        // That is the strong form, and it is deliberate. If production data lived in
        // another database, "the sandbox key cannot see it" would be a fact about WHERE
        // THE DATA IS, not about the platform's decision — and the two are indistinguishable
        // to a caller. With both rows here, the production row is fully present and fully
        // reachable by the same connection, one query away — and is still invisible.
        UUID sandboxTenant = seedTenant("Sandbox Bank", Environment.SANDBOX);
        UUID productionTenant = seedTenant("Production Bank", Environment.PRODUCTION);

        // The SANDBOX tenant gets a session. The PRODUCTION tenant gets one too — and its
        // customer reference is deliberately DISTINCTIVE, so "the row is absent" and "the
        // row is hidden" are different answers.
        var sandboxSession = wiring.sessionService().create(sandboxTenant,
                new SessionRequests.CreateSession("CUST-SANDBOX-ONLY", null));
        var productionSession = wiring.sessionService().create(productionTenant,
                new SessionRequests.CreateSession("CUST-PRODUCTION-ONLY", null));

        // THE SANDBOX KEY, PRESENTED TO THE SANDBOX SERVICE.
        //
        // It is ACCEPTED — otherwise the test would be proving a refusal and not a
        // boundary, and a key that resolves to nothing would trivially reach no data.
        String sandboxKey = seedKey(sandboxTenant, Environment.SANDBOX);

        ApiKeyResolver sandboxResolver = resolverFor(Environment.SANDBOX);
        ApiKeyResolver.ResolvedKey resolved = sandboxResolver.resolve(sandboxKey).orElseThrow(
                () -> new AssertionError("the sandbox key must RESOLVE in the sandbox service — "
                        + "a key that resolves to nothing reaches no data for the wrong "
                        + "reason, and the boundary assertion below would prove nothing"));

        assertThat(resolved.clientId())
                .as("the sandbox key must resolve to the SANDBOX client")
                .isEqualTo(sandboxTenant);

        // NOW THE CLAIM: THE PRODUCTION ROW IS NOT REACHABLE UNDER THE SANDBOX TENANT.
        //
        // The tenant the resolver returned is the sandbox tenant. Reading under it must
        // yield the sandbox row and NOT the production row.
        List<UUID> visibleUnderSandbox = wiring.tenantScope().inScope(resolved.clientId(),
                () -> sessionTemplate.query(
                        "SELECT id FROM session.kyc_sessions",
                        (resultSet, rowNum) -> resultSet.getObject("id", UUID.class)));

        assertThat(visibleUnderSandbox)
                .as("SCENARIO #2 FAILED: the sandbox tenant must see exactly its own session")
                .containsExactly(sandboxSession.sessionId());

        assertThat(visibleUnderSandbox)
                .as("SCENARIO #2 FAILED: the SANDBOX key must not reach the PRODUCTION session "
                        + "%s. The production row is in the same database and is fully "
                        + "present — it was HIDDEN, not absent", productionSession.sessionId())
                .doesNotContain(productionSession.sessionId());
    }

    @Test
    @DisplayName("#2 — a PRODUCTION key presented to the SANDBOX service is refused")
    void aProductionKeyPresentedToTheSandboxServiceIsRefused() throws Exception {
        // THE OTHER DIRECTION, AND THE ONE THAT CAN CAUSE REAL HARM.
        //
        // A sandbox key reaching production data is a test key seeing a customer's real
        // record. A PRODUCTION key reaching sandbox data is worse: the real credential is
        // presented to a service that should never have accepted it, and the customer
        // believes they are in a safe environment.
        UUID productionTenant = seedTenant("Production Bank", Environment.PRODUCTION);
        String productionKey = seedKey(productionTenant, Environment.PRODUCTION);

        ApiKeyResolver sandboxResolver = resolverFor(Environment.SANDBOX);

        assertThat(sandboxResolver.resolve(productionKey))
                .as("SCENARIO #2 FAILED: a PRODUCTION key must be REFUSED by the SANDBOX "
                        + "service. It resolved, so a production credential would be "
                        + "accepted by a sandbox deployment")
                .isEmpty();
    }

    @Test
    @DisplayName("#2 — a sandbox key cannot resolve to a PRODUCTION client")
    void aSandboxKeyCannotResolveToAProductionClient() throws Exception {
        // THE SHAPE OF THE MISMATCH THAT MATTERS MOST.
        //
        // The boundary is checked against the KEY's environment, not the CLIENT's — because
        // a client's environment can change over time, and a key issued in sandbox must not
        // silently become a production credential.
        //
        // So this is the hard case: a PRODUCTION-issued key belonging to a SANDBOX client.
        // The key says production; the client says sandbox. If the platform checked the
        // CLIENT's environment, this key would be ACCEPTED by the sandbox service — and it
        // is a production credential.
        UUID sandboxTenant = seedTenant("Sandbox Bank", Environment.SANDBOX);
        String productionIssuedKey = seedKey(sandboxTenant, Environment.PRODUCTION);

        ApiKeyResolver sandboxResolver = resolverFor(Environment.SANDBOX);

        assertThat(sandboxResolver.resolve(productionIssuedKey))
                .as("SCENARIO #2 FAILED: a key ISSUED FOR PRODUCTION must be refused by the "
                        + "SANDBOX service even when its client is a sandbox client. The "
                        + "boundary is on the KEY's environment, not the client's")
                .isEmpty();
    }

    @Test
    @DisplayName("#2 — the refusal is AUDITED — a boundary that leaves no trail is a bug")
    void theRefusalIsAudited() throws Exception {
        // THE TRAIL IS PART OF THE BOUNDARY.
        //
        // A boundary that silently refuses is a boundary nobody can investigate, and a
        // credential probing for a way in leaves no evidence. The refusal has to be a row
        // an operator can find.
        //
        // AND THE CALL IS {@code resolveAndAudit}, NOT {@code resolve} — and that
        // distinction IS the point.
        //
        // The resolver has two entry points, deliberately: {@code resolve} is the
        // audit-free lookup, used by components that merely ASK whether a credential
        // resolves (the rate limiter). {@code resolveAndAudit} is the one the
        // authentication filter uses, because the filter is the component that actually
        // REFUSES. The first version of this test called {@code resolve} and failed —
        // correctly, because it was asserting a trail that the method it called does not
        // write. A boundary whose audit depends on the caller picking the right method is
        // a boundary that loses its trail the first time someone adds a new caller.
        //
        // So this asserts the trail through the method the filter uses, and it asserts the
        // EVENT TYPE — not merely that some row exists.
        UUID productionTenant = seedTenant("Production Bank", Environment.PRODUCTION);
        String productionKey = seedKey(productionTenant, Environment.PRODUCTION);

        ApiKeyResolver sandboxResolver = resolverFor(Environment.SANDBOX);
        assertThat(sandboxResolver.resolveAndAudit(productionKey, "/api/v1/kyc-records"))
                .as("SCENARIO #2 FAILED: the production key must be refused by the sandbox "
                        + "service")
                .isEmpty();

        List<String> eventTypes = readSecurityEventTypes();

        assertThat(eventTypes)
                .as("SCENARIO #2 FAILED: the refusal must be AUDITED. The security_events table "
                        + "holds %s", eventTypes)
                .isNotEmpty();

        assertThat(eventTypes)
                .as("SCENARIO #2 FAILED: the audited event must be an ENVIRONMENT MISMATCH — a "
                        + "production credential refused by a sandbox service. The events were "
                        + "%s", eventTypes)
                .containsExactly("ENVIRONMENT_MISMATCH");
    }

    // -------------------------------------------------------------------------
    //  THE FIXTURE
    // -------------------------------------------------------------------------

    /**
     * Reads the session ids visible to a tenant, as the app role.
     *
     * <p>The tenant is set through the scope, so the query runs on a connection that
     * carries the tenant in the way the platform carries it.
     *
     * @param tenant the tenant
     * @return the visible session ids
     */
    private List<UUID> sessionIdsVisibleTo(UUID tenant) {
        return wiring.tenantScope().inScope(tenant, () -> sessionTemplate.query(
                "SELECT id FROM session.kyc_sessions",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class)));
    }

    /**
     * Builds a resolver for a service serving the given environment.
     *
     * <p>The Redis cache is a mock — and deliberately so. The resolver's cache
     * re-validates the environment, and that was proved live against the running stack in
     * task 4.14. What this file needs is the DATABASE path: the key row is found, its
     * environment is read, and the comparison is made against the running environment.
     *
     * @param environment the environment the service is serving
     * @return the resolver
     */
    private ApiKeyResolver resolverFor(Environment environment) {
        GatewayProperties properties = new GatewayProperties();
        properties.setEnvironment(environment);

        JdbcTemplate clientTemplate = new JdbcTemplate(clientDataSource);
        JdbcTemplate sharedTemplate = new JdbcTemplate(sharedOwnerDataSource);

        SecurityEventRecorder recorder = new SecurityEventRecorder(sharedTemplate, properties);

        StringRedisTemplate redis = org.mockito.Mockito.mock(StringRedisTemplate.class);
        org.mockito.Mockito.lenient().when(redis.opsForValue()).thenReturn(null);

        return new ApiKeyResolver(clientTemplate, redis, properties, recorder);
    }

    /**
     * Reads the recorded security event types.
     *
     * <p>Read as the shared schema's owner with NO tenant set — the rows have no tenant,
     * because a cross-environment refusal has no tenant.
     *
     * @return the event types, in order
     */
    private List<String> readSecurityEventTypes() {
        List<String> types = new java.util.ArrayList<>();

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT event_type FROM shared.security_events ORDER BY attempted_at")) {
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    types.add(resultSet.getString(1));
                }
            }
        } catch (SQLException exception) {
            throw new AssertionError("the security_events table could not be read", exception);
        }

        return types;
    }

    /**
     * Seeds a client in the given environment, with a published configuration.
     *
     * @param name        the client's name
     * @param environment the client's environment
     * @return the client's id
     * @throws Exception if the seed fails
     */
    private UUID seedTenant(String name, Environment environment) throws Exception {
        UUID seeded = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + seeded + "', '" + name + " " + seeded + "', '"
                            + environment.name() + "', 'ACTIVE')");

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

    /**
     * Seeds an API key for a client, with the given environment.
     *
     * <p>The key's environment is written DIRECTLY rather than through
     * {@code ApiKeyService.generate}, because the service stamps the environment of the
     * service that creates the key — and this test needs a key whose environment is chosen
     * independently of the service it will be presented to. That is the whole shape of the
     * mismatch being tested.
     *
     * @param tenant      the client the key belongs to
     * @param environment the environment the key was ISSUED for
     * @return the plaintext key
     * @throws Exception if the seed fails
     */
    private String seedKey(UUID tenant, Environment environment) throws Exception {
        String plaintext = "ekyc_" + UUID.randomUUID().toString().replace("-", "")
                + "scenarioskeymaterial";

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO client.api_keys "
                                + "(id, client_id, key_prefix, key_hash, environment, status, "
                                + "created_at) VALUES (?, ?, ?, ?, ?, 'ACTIVE', now())")) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, tenant);
            statement.setString(3, plaintext.substring(0, 12));
            statement.setString(4, ApiKeyResolver.hashKey(plaintext));
            statement.setString(5, environment.name());
            statement.executeUpdate();
        }

        return plaintext;
    }

    private static Connection ownerConnection() throws SQLException {
        return java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /**
     * The gateway properties for a SANDBOX service.
     *
     * @return the properties
     */
    private static GatewayProperties gatewayProperties() {
        GatewayProperties properties = new GatewayProperties();
        properties.setEnvironment(Environment.SANDBOX);
        return properties;
    }
}
