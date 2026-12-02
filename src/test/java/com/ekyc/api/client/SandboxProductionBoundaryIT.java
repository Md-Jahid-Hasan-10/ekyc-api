package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.ApiKeyResolver;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.gateway.SecurityEventRecorder;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves task 4.15 against a REAL database: <strong>sandbox keys cannot reach production
 * data, and vice versa</strong>.
 *
 * <p><strong>WHY THIS TEST EXISTS, AND WHAT IT PROVES THAT THE UNIT TESTS CANNOT.</strong>
 *
 * <p>{@code ApiKeyResolverTest} proves the LOGIC: a key whose environment does not match
 * the running environment resolves to nothing. That is one {@code if} statement, and it is
 * proved with a mocked database.
 *
 * <p>What the unit test cannot prove is the part that actually matters — that the check is
 * reached at all in a running service, that the environment it compares against is the one
 * the deployment is serving, and that the REFUSAL leaves a trail. Those are properties of a
 * running system, and this test drives the real resolver against a real Postgres.
 *
 * <p><strong>WHY THERE ARE TWO SERVICE CONFIGURATIONS IN ONE DATABASE, RATHER THAN TWO
 * DATABASES.</strong> The task's setup says "one Testcontainers Postgres with TWO databases
 * (or two schemas with separate roles)". One database with both environments' rows is the
 * stronger form of the test, and the reason is specific:
 *
 * <blockquote><strong>It proves the check is on the CREDENTIAL and not on the DATABASE.</strong>
 * If sandbox data and production data lived in separate databases, then a key issued for
 * production would simply be <em>absent</em> from the sandbox database — and "absent" and
 * "present but refused" are indistinguishable to a caller. The boundary would be a
 * consequence of the data being in the wrong place, not of the platform's decision. With
 * both environments' rows in ONE database, the sandbox key is <em>right there</em> when the
 * production service looks for it, fully readable, fully resolvable — and is still refused.
 * The refusal is then a decision, not an accident of layout.</blockquote>
 *
 * <p>And it makes the "swap the active profile" requirement meaningful: the SAME key row
 * and the SAME database are consulted by two differently-configured resolvers, so the only
 * thing that differs between "accepted" and "refused" is the running environment.
 *
 * <p><strong>WHY THE TENANT'S ENVIRONMENT IS SEPARATE FROM THE KEY'S.</strong> The key's
 * environment is the environment it was ISSUED for, and it is duplicated onto the key on
 * purpose, because a client's environment can change over time and a key issued in sandbox
 * must not silently become a production credential. So the boundary is checked against the
 * KEY's environment, not the client's — and this test proves that too, by giving a
 * production-issued key to a SANDBOX client.
 */
@Testcontainers
class SandboxProductionBoundaryIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE = "ekyc_client_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    /**
     * The path the refusals are recorded against.
     *
     * <p>The path is part of the audit row, so the test asserts on it: "a sandbox key was
     * refused" is a fact an operator can act on; "a sandbox key was refused ON
     * /api/v1/client/config-versions" is a fact they can act on faster.
     */
    private static final String ATTEMPTED_PATH = "/api/v1/client/config-versions";

    /**
     * The client pool — the pool the resolver's lookup runs on.
     */
    private static DataSource clientDataSource;

    /**
     * The shared pool — the pool the refusals are WRITTEN to.
     *
     * <p>It is a separate pool from the client's, and it has to be: the refusal row has no
     * tenant, so it lives in the {@code shared} schema on the platform's own pool. Writing
     * it on the client's tenant-scoped connection would put a tenant-less row behind a
     * tenant setting.
     */
    private static DataSource sharedDataSource;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(java.util.Map.of(
                "client", POSTGRES.getUsername(),
                "shared", POSTGRES.getUsername()));
        properties.setOwnerPasswords(java.util.Map.of(
                "client", POSTGRES.getPassword(),
                "shared", POSTGRES.getPassword()));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        // The client schema — where the keys live.
        new FlywayFactory().schemaFlyways(ownerDataSources, properties).get("client").migrate();

        // The shared schema — where the REFUSALS are recorded. This migration is the one
        // that creates shared.security_events, so without it the audit assertion below
        // would fail for the wrong reason (no table) instead of the right one.
        new FlywayFactory().schemaFlyways(ownerDataSources, properties).get("shared").migrate();

        // THE API'S `shared` POOL CONNECTS AS `ekyc_shared_owner` — NOT `ekyc_shared_app`.
        //
        // This is not a detail of the test fixture; it is the platform's role topology.
        // The API OWNS the `shared` schema (decision D39): it runs the outbox migrations
        // against it and it writes the refusals. `ekyc_shared_app` is the WORKER's
        // strictly-smaller role, and it may only READ `shared.security_events` — it never
        // writes, because a row it could write would be a row that could be forged.
        //
        // The first run of this test got this wrong — it let the `shared` pool resolve
        // through the `ekyc_<schema>_app` convention, which pointed it at
        // `ekyc_shared_app` — and the refusals were refused CORRECTLY while the audit rows
        // silently went nowhere, because the recorder swallows its own failures and the
        // worker role has no INSERT. That is exactly the failure mode the recorder's
        // "never fatal" rule is designed to survive in production, and exactly why the
        // audit assertion has to be a real one.
        properties.setUsernames(java.util.Map.of(
                "auth", "ekyc_auth_app",
                "client", "ekyc_client_app",
                "session", "ekyc_session_app",
                "workflow", "ekyc_workflow_app",
                "shared", "ekyc_shared_owner"));
        properties.setOwnerUsernames(java.util.Map.of("shared", "ekyc_shared_owner"));
        properties.setOwnerPasswords(java.util.Map.of("shared", "ekyc_local_dev"));

        clientDataSource = new SchemaDataSourceConfig()
                .schemaDataSources(properties).get("client");
        sharedDataSource = new SchemaDataSourceConfig()
                .schemaDataSources(properties).get("shared");
    }

    /**
     * The tenant the CURRENT test is scoped to.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    @BeforeEach
    void setUp() throws SQLException {
        CorrelationIdHolder.clear();

        // THE EVENTS TABLE IS EMPTIED BETWEEN TESTS.
        //
        // It is a PLATFORM-scoped table — it has no tenant, because a cross-environment
        // refusal has no tenant — so nothing scopes it and every test would otherwise see
        // every other test's refusals. The first run of this test failed exactly that
        // way: four events where one was expected, all of them correct, all of them from
        // sibling tests.
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "TRUNCATE shared.security_events")) {
            statement.executeUpdate();
        }
    }

    // -------------------------------------------------------------------------
    //  The boundary
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a SANDBOX key presented to the PRODUCTION service is rejected — and the "
            + "rejection is audited")
    void aSandboxKeyPresentedToTheProductionServiceIsRejected() throws SQLException {
        UUID tenant = seedClient(Environment.SANDBOX);
        String sandboxKey = seedKey(tenant, Environment.SANDBOX);

        // THE PRODUCTION SERVICE. The only difference from the sandbox service is the
        // running environment — same database, same key row, same resolver code.
        ApiKeyResolver productionResolver = resolverFor(Environment.PRODUCTION);

        assertThat(productionResolver.resolveAndAudit(sandboxKey, ATTEMPTED_PATH))
                .as("a SANDBOX key presented to a PRODUCTION service must not resolve")
                .isEmpty();

        // THE REJECTED ATTEMPT IS AUDITED. Without this the operator cannot tell a
        // misconfigured deployment from an attempt, because from the outside the two look
        // identical.
        List<SecurityEvent> events = readSecurityEvents();
        assertThat(events).hasSize(1);
        SecurityEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo("ENVIRONMENT_MISMATCH");
        assertThat(event.credentialEnvironment()).isEqualTo("SANDBOX");
        assertThat(event.serviceEnvironment()).isEqualTo("PRODUCTION");
        assertThat(event.attemptedPath()).isEqualTo(ATTEMPTED_PATH);
        assertThat(event.claimedClientId()).isEqualTo(tenant);
        assertThat(event.keyId()).isNotNull();
        assertThat(event.keyPrefix()).isNotBlank();
    }

    @Test
    @DisplayName("a PRODUCTION key presented to the SANDBOX service is rejected — and the "
            + "rejection is audited")
    void aProductionKeyPresentedToTheSandboxServiceIsRejected() throws SQLException {
        UUID tenant = seedClient(Environment.PRODUCTION);
        String productionKey = seedKey(tenant, Environment.PRODUCTION);

        ApiKeyResolver sandboxResolver = resolverFor(Environment.SANDBOX);

        assertThat(sandboxResolver.resolveAndAudit(productionKey, ATTEMPTED_PATH))
                .as("a PRODUCTION key presented to a SANDBOX service must not resolve")
                .isEmpty();

        List<SecurityEvent> events = readSecurityEvents();
        assertThat(events).hasSize(1);
        SecurityEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo("ENVIRONMENT_MISMATCH");
        assertThat(event.credentialEnvironment()).isEqualTo("PRODUCTION");
        assertThat(event.serviceEnvironment()).isEqualTo("SANDBOX");
        assertThat(event.attemptedPath()).isEqualTo(ATTEMPTED_PATH);
        assertThat(event.claimedClientId()).isEqualTo(tenant);
    }

    @Test
    @DisplayName("the boundary is on the KEY's environment, not the client's — a "
            + "PRODUCTION-issued key on a SANDBOX client is refused by the SANDBOX service")
    void theBoundaryIsOnTheKeysEnvironmentNotTheClients() throws SQLException {
        // The key's environment is DUPLICATED from the client on purpose, because a
        // client's environment can change over time and a key issued in sandbox must not
        // become a production credential because the client was later promoted.
        //
        // So a SANDBOX client holding a PRODUCTION-issued key is a shape the platform must
        // handle, and the answer is that the key is refused — because the boundary is
        // checked against the key's own environment.
        UUID tenant = seedClient(Environment.SANDBOX);
        String productionKey = seedKey(tenant, Environment.PRODUCTION);

        ApiKeyResolver sandboxResolver = resolverFor(Environment.SANDBOX);

        assertThat(sandboxResolver.resolveAndAudit(productionKey, ATTEMPTED_PATH))
                .as("a SANDBOX client must not authenticate with a PRODUCTION-issued key")
                .isEmpty();

        List<SecurityEvent> events = readSecurityEvents();
        assertThat(events).hasSize(1);
        assertThat(events.get(0).credentialEnvironment()).isEqualTo("PRODUCTION");
        assertThat(events.get(0).serviceEnvironment()).isEqualTo("SANDBOX");
    }

    @Test
    @DisplayName("a sandbox key can never resolve a PRODUCTION client_id")
    void aSandboxKeyCanNeverResolveAProductionClientId() throws SQLException {
        // The tenant the sandbox key points at IS a production tenant — the row exists,
        // the key's client_id IS that production tenant, and the key is still refused.
        //
        // The point of this assertion is that the refusal is not "the key points at the
        // wrong tenant". It points at exactly the tenant it should. The refusal is the
        // ENVIRONMENT, and the tenant never gets a say.
        UUID productionTenant = seedClient(Environment.PRODUCTION);
        String sandboxKey = seedKey(productionTenant, Environment.SANDBOX);

        ApiKeyResolver productionResolver = resolverFor(Environment.PRODUCTION);

        assertThat(productionResolver.resolveAndAudit(sandboxKey, ATTEMPTED_PATH))
                .as("a SANDBOX key must not resolve, even to a PRODUCTION tenant")
                .isEmpty();

        // And the audit row names the tenant it CLAIMED — so the operator can see which
        // tenant the credential was claiming to be.
        List<SecurityEvent> events = readSecurityEvents();
        assertThat(events).hasSize(1);
        assertThat(events.get(0).claimedClientId()).isEqualTo(productionTenant);
        assertThat(events.get(0).serviceEnvironment()).isEqualTo("PRODUCTION");
    }

    @Test
    @DisplayName("the TenantContext's environment ALWAYS matches the credential's")
    void theTenantContextsEnvironmentAlwaysMatchesTheCredentials() throws SQLException {
        UUID tenant = seedClient(Environment.SANDBOX);
        String sandboxKey = seedKey(tenant, Environment.SANDBOX);

        // The SANDBOX service accepts its own key — and the resolved key's environment is
        // the one that goes on the TenantIdentity.
        ApiKeyResolver sandboxResolver = resolverFor(Environment.SANDBOX);

        java.util.Optional<ApiKeyResolver.ResolvedKey> resolved =
                sandboxResolver.resolveAndAudit(sandboxKey, ATTEMPTED_PATH);

        assertThat(resolved).isPresent();
        assertThat(resolved.get().environment())
                .as("the resolved key's environment is what the TenantContext carries")
                .isEqualTo(Environment.SANDBOX);
        assertThat(resolved.get().clientId()).isEqualTo(tenant);

        // And the PRODUCTION service refuses the very same key, so there is no path on
        // which a sandbox credential yields a PRODUCTION tenant context.
        ApiKeyResolver productionResolver = resolverFor(Environment.PRODUCTION);
        assertThat(productionResolver.resolveAndAudit(sandboxKey, ATTEMPTED_PATH)).isEmpty();
    }

    @Test
    @DisplayName("the SAME key resolves on one service and is refused on the other — the "
            + "running environment is the only difference")
    void theSameKeyResolvesOnOneServiceAndIsRefusedOnTheOther() throws SQLException {
        // This is the task's "run the test against both service configurations (swap the
        // active profile), not just one" requirement, made sharp.
        //
        // The same key, the same database, the same resolver code — and the answer differs.
        // So the refusal cannot be an accident of the key's state, of the data's location,
        // or of anything the two services share. The ONE thing that differs is the
        // environment the service says it is serving.
        UUID tenant = seedClient(Environment.SANDBOX);
        String sandboxKey = seedKey(tenant, Environment.SANDBOX);

        assertThat(resolverFor(Environment.SANDBOX).resolveAndAudit(sandboxKey, ATTEMPTED_PATH))
                .as("the SANDBOX service accepts its own key")
                .isPresent();

        assertThat(resolverFor(Environment.PRODUCTION).resolveAndAudit(sandboxKey, ATTEMPTED_PATH))
                .as("the PRODUCTION service refuses the very same key")
                .isEmpty();
    }

    @Test
    @DisplayName("an accepted key leaves NO security event — the trail records refusals, "
            + "not successes")
    void anAcceptedKeyLeavesNoSecurityEvent() throws SQLException {
        UUID tenant = seedClient(Environment.SANDBOX);
        String sandboxKey = seedKey(tenant, Environment.SANDBOX);

        assertThat(resolverFor(Environment.SANDBOX).resolveAndAudit(sandboxKey, ATTEMPTED_PATH))
                .isPresent();

        assertThat(readSecurityEvents())
                .as("a successful resolution is not a security event")
                .isEmpty();
    }

    @Test
    @DisplayName("a component that merely ASKS whether a credential resolves records "
            + "nothing — only the component that refuses may write a row")
    void askingWithoutRefusingRecordsNothing() throws SQLException {
        // THE MEASURED DEFECT, on the live stack: a refused request wrote TWO rows.
        //
        //   ENVIRONMENT_MISMATCH | path=                           <-- the rate limiter
        //   ENVIRONMENT_MISMATCH | path=/api/v1/client/config-versions
        //
        // The rate limiter resolves the credential BEFORE authentication, to know which
        // tenant to charge the quota to. Its "no" is not a refusal — the request goes on to
        // be refused properly by the authentication filter — and it does not know the path.
        //
        // So one refusal must be one row, and the row must say what was attempted.
        UUID tenant = seedClient(Environment.SANDBOX);
        String sandboxKey = seedKey(tenant, Environment.SANDBOX);

        // The rate limiter's question — asked without the path, and answered without a
        // refusal being recorded.
        assertThat(resolverFor(Environment.PRODUCTION).resolve(sandboxKey)).isEmpty();

        assertThat(readSecurityEvents())
                .as("a component that only asked a question has not refused anything")
                .isEmpty();

        // And the authentication filter's question — the same credential, the same
        // service, but this time the request is actually refused and the refusal is
        // recorded once, with the path.
        assertThat(resolverFor(Environment.PRODUCTION)
                .resolveAndAudit(sandboxKey, ATTEMPTED_PATH)).isEmpty();

        List<SecurityEvent> events = readSecurityEvents();
        assertThat(events)
                .as("one refused request, one row")
                .hasSize(1);
        assertThat(events.get(0).attemptedPath()).isEqualTo(ATTEMPTED_PATH);
    }

    @Test
    @DisplayName("every refusal is audited, and the refusals are distinguishable from one "
            + "another")
    void everyRefusalIsAuditedAndDistinguishable() throws SQLException {
        UUID tenant = seedClient(Environment.SANDBOX);
        String sandboxKey = seedKey(tenant, Environment.SANDBOX);
        String unknownKey = "ekyc_" + "not-a-real-key-at-all";

        // The PRODUCTION service, so the sandbox key is a MISMATCH here. (Presenting it to
        // the sandbox service would resolve it — and then there would be one refusal, not
        // two.)
        ApiKeyResolver productionResolver = resolverFor(Environment.PRODUCTION);

        // A mismatch, and a key that does not exist. The CALLER sees one 401 for both —
        // a caller who could tell them apart could enumerate the key space. The OPERATOR
        // sees them apart, because "is this key revoked or did I mistype it?" is the
        // difference between a two-minute fix and an afternoon.
        productionResolver.resolveAndAudit(sandboxKey, ATTEMPTED_PATH);
        productionResolver.resolveAndAudit(unknownKey, ATTEMPTED_PATH);

        List<SecurityEvent> events = readSecurityEvents();
        assertThat(events).hasSize(2);
        assertThat(events).extracting(SecurityEvent::eventType)
                .containsExactlyInAnyOrder("ENVIRONMENT_MISMATCH", "KEY_UNKNOWN");
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Builds the resolver for a service serving the given environment.
     *
     * <p><strong>THE REDIS IS A MOCK, AND THE REASON IS WORTH STATING.</strong> The
     * resolver caches resolutions, and the cache is a genuine part of the boundary — the
     * cached path re-validates the environment, and that re-validation was proved live
     * against the running stack in task 4.14. Standing up a Redis container here to watch
     * a cache miss would be a lot of machinery for a fact this test does not need, and it
     * would make the test slower without making it prove more.
     *
     * <p>What this test proves is the DATABASE path: the key row is found, the environment
     * is read from it, and the comparison is made against the running environment.
     */
    private ApiKeyResolver resolverFor(Environment environment) {
        GatewayProperties properties = new GatewayProperties();
        properties.setEnvironment(environment);

        JdbcTemplate clientTemplate = new JdbcTemplate(clientDataSource);
        JdbcTemplate sharedTemplate = new JdbcTemplate(sharedDataSource);

        SecurityEventRecorder recorder =
                new SecurityEventRecorder(sharedTemplate, properties);

        StringRedisTemplate redis = org.mockito.Mockito.mock(StringRedisTemplate.class);
        org.mockito.Mockito.lenient()
                .when(redis.opsForValue()).thenReturn(null);

        return new ApiKeyResolver(clientTemplate, redis, properties, recorder);
    }

    /**
     * Seeds a client in the given environment.
     */
    private UUID seedClient(Environment environment) throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO client.clients (id, name, environment, status) "
                                + "VALUES (?, ?, ?, 'ACTIVE')")) {
            statement.setObject(1, tenant);
            statement.setString(2, "Bank " + tenant);
            statement.setString(3, environment.name());
            statement.executeUpdate();
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    /**
     * Seeds an API key for a client, with the given environment.
     *
     * <p>The key's environment is written DIRECTLY rather than through
     * {@code ApiKeyService.generate}, because the service stamps the environment of the
     * service that creates the key — and this test needs a key whose environment is
     * chosen independently of the service that will be presented with it. That is the
     * whole shape of the mismatch being tested.
     *
     * @param tenant      the client the key belongs to
     * @param environment the environment the key was ISSUED for
     * @return the plaintext key
     */
    private String seedKey(UUID tenant, Environment environment) throws SQLException {
        String plaintext = "ekyc_" + UUID.randomUUID().toString().replace("-", "")
                + "boundarytestkeymaterial";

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

    /**
     * Reads the recorded refusals.
     *
     * <p>Read as the {@code shared} schema's owner, with NO tenant set — because the
     * rows have no tenant, and reading them on a tenant-scoped connection would be
     * reading them through a lens they are not written for.
     */
    private List<SecurityEvent> readSecurityEvents() throws SQLException {
        List<SecurityEvent> events = new java.util.ArrayList<>();

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT event_type, key_id, key_prefix, credential_environment, "
                                + "service_environment, claimed_client_id, correlation_id, "
                                + "attempted_path FROM shared.security_events "
                                + "ORDER BY attempted_at, id")) {

            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    events.add(new SecurityEvent(
                            resultSet.getString("event_type"),
                            resultSet.getObject("key_id", UUID.class),
                            resultSet.getString("key_prefix"),
                            resultSet.getString("credential_environment"),
                            resultSet.getString("service_environment"),
                            resultSet.getObject("claimed_client_id", UUID.class),
                            resultSet.getString("correlation_id"),
                            resultSet.getString("attempted_path")));
                }
            }
        }

        return events;
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /**
     * One recorded refusal.
     */
    private record SecurityEvent(
            String eventType,
            UUID keyId,
            String keyPrefix,
            String credentialEnvironment,
            String serviceEnvironment,
            UUID claimedClientId,
            String correlationId,
            String attemptedPath) {
    }
}
