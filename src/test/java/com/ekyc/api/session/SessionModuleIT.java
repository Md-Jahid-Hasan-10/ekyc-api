package com.ekyc.api.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;

/**
 * Proves task 8.1 against a REAL database: a session is created with a bound, single-use,
 * 10-minute handoff code.
 *
 * <p><strong>WHY A REAL DATABASE AND NOT A MOCK.</strong> Three of this task's properties
 * are statements about the DATABASE, and a mocked database cannot assert any of them:
 *
 * <ol>
 *   <li><strong>The code is stored HASHED.</strong> The only way to prove a column holds a
 *       hash is to read the column.</li>
 *   <li><strong>The code is SINGLE-USE.</strong> Single-use is a property of a write — the
 *       redemption clears the hash — and a mock cannot show that the second redemption
 *       writes zero rows.</li>
 *   <li><strong>The code is BOUND to (client, session, environment).</strong> The binding
 *       is a WHERE clause, and the RLS policy is what enforces the client half of it.</li>
 * </ol>
 *
 * <p><strong>WHY THE APP ROLE AND NOT THE SUPERUSER.</strong> {@code ekyc_session_app} is
 * NOSUPERUSER and NOBYPASSRLS. The superuser would see every row regardless of the policy,
 * so testing as the superuser would prove nothing at all.
 */
@Testcontainers
class SessionModuleIT {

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

    /**
     * The tenant the CURRENT test is scoped to.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private SessionService sessionService;

    private FieldEncryptionService encryption;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(java.util.Map.of(
                "session", POSTGRES.getUsername(),
                "client", POSTGRES.getUsername()));
        properties.setOwnerPasswords(java.util.Map.of(
                "session", POSTGRES.getPassword(),
                "client", POSTGRES.getPassword()));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        FlywayFactory factory = new FlywayFactory();
        java.util.Map<String, Flyway> flyways = factory.schemaFlyways(ownerDataSources, properties);
        flyways.get("client").migrate();
        flyways.get("session").migrate();

        java.util.Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(properties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");
    }

    @BeforeEach
    void setUp() {
        com.ekyc.api.gateway.GatewayProperties gatewayProperties =
                new com.ekyc.api.gateway.GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        // ONE JdbcTemplate per pool, and the scope's transaction manager is built from
        // the SESSION pool's own DataSource — so the transaction and the queries share one
        // connection BY CONSTRUCTION (decision D73).
        JdbcTemplate sessionTemplate = new JdbcTemplate(sessionDataSource);
        JdbcTemplate clientTemplate = new JdbcTemplate(clientDataSource);

        SessionTenantScope tenantScope =
                new SessionTenantScope(sessionTemplate, gatewayProperties);

        // The CLIENT pool's own scope, for the configuration-version lookup.
        //
        // The tenant setting has to be on the connection the CLIENT pool hands out, and
        // the session scope applies it to the SESSION pool. Using the session scope for a
        // client-pool query leaves that connection with no tenant, and the RLS policy
        // hides the row — so the lookup returns empty and every session creation fails
        // with "no published configuration version".
        com.ekyc.api.client.ClientTenantScope clientTenantScope =
                new com.ekyc.api.client.ClientTenantScope(clientTemplate, gatewayProperties);

        EncryptionProperties encryptionProperties = new EncryptionProperties();
        encryptionProperties.setMasterKey(Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        encryption = new FieldEncryptionService(encryptionProperties);

        SessionProperties sessionProperties = new SessionProperties();
        sessionProperties.setWebBaseUrl("http://localhost:3000");

        sessionService = new SessionService(sessionTemplate, clientTemplate, tenantScope,
                clientTenantScope, sessionProperties, encryption);
    }

    // -------------------------------------------------------------------------
    //  Session creation
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a session is created with a handoff URL and a code")
    void aSessionIsCreatedWithAHandoffUrlAndACode() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-001", null));

        assertThat(created.sessionId()).isNotNull();
        assertThat(created.handoffCode()).isNotBlank();
        assertThat(created.expiresAt()).isAfter(java.time.Instant.now());

        // The URL POINTS AT THE HOSTED FLOW AND CARRIES THE CODE.
        assertThat(created.handoffUrl())
                .startsWith("http://localhost:3000/flow/")
                .contains(created.sessionId().toString())
                .contains("?code=" + created.handoffCode());
    }

    @Test
    @DisplayName("the session row stores the customer's reference and the status")
    void theSessionRowStoresTheReferenceAndStatus() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-002", null));

        String reference = queryString(
                "SELECT customer_reference FROM session.kyc_sessions WHERE id = '"
                        + created.sessionId() + "'");
        String status = queryString(
                "SELECT status FROM session.kyc_sessions WHERE id = '" + created.sessionId() + "'");

        assertThat(reference).isEqualTo("CUST-002");
        assertThat(status).isEqualTo("IN_PROGRESS");
    }

    @Test
    @DisplayName("the session pins the PUBLISHED configuration version")
    void theSessionPinsThePublishedConfigVersion() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-003", null));

        String pinned = queryString(
                "SELECT config_version_id FROM session.kyc_sessions WHERE id = '"
                        + created.sessionId() + "'");
        String published = queryString(
                "SELECT id FROM client.config_versions WHERE client_id = '" + tenant
                        + "' AND status = 'PUBLISHED'");

        assertThat(pinned).isEqualTo(published);
    }

    @Test
    @DisplayName("a tenant with NO published config version cannot start a journey")
    void aTenantWithNoPublishedConfigCannotStartAJourney() throws SQLException {
        UUID tenant = seedTenantWithoutPublishedConfig();

        assertThatThrownBy(() -> sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-004", null)))
                .isInstanceOf(SessionExceptions.NoPublishedConfigVersion.class)
                .hasMessageContaining("no published configuration version");
    }

    // -------------------------------------------------------------------------
    //  The handoff code — HASHED, BOUND, SINGLE-USE, TEN MINUTES
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the handoff code is stored HASHED, never in plaintext")
    void theHandoffCodeIsStoredHashed() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-005", null));

        String stored = queryString(
                "SELECT handoff_code_hash FROM session.kyc_sessions WHERE id = '"
                        + created.sessionId() + "'");

        assertThat(stored).isNotNull();
        assertThat(stored).isNotEqualTo(created.handoffCode());
        assertThat(stored).isEqualTo(FieldEncryptionService.hash(created.handoffCode()));
    }

    @Test
    @DisplayName("the handoff code expires in TEN MINUTES")
    void theHandoffCodeExpiresInTenMinutes() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-006", null));

        java.time.Instant expiry = queryInstant(
                "SELECT handoff_expires_at FROM session.kyc_sessions WHERE id = '"
                        + created.sessionId() + "'");

        // The window is ten minutes, and the assertion is a RANGE rather than an equality:
        // an exact equality would fail on the microsecond, and a range of a few seconds
        // catches a TTL that is wrong by minutes.
        java.time.Duration window = java.time.Duration.between(java.time.Instant.now(), expiry);
        assertThat(window).isBetween(java.time.Duration.ofSeconds(9 * 60),
                java.time.Duration.ofSeconds(10 * 60 + 5));
    }

    @Test
    @DisplayName("the session token is stored HASHED, never in plaintext")
    void theSessionTokenIsStoredHashed() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-007", null));

        String stored = queryString(
                "SELECT session_token_hash FROM session.kyc_sessions WHERE id = '"
                        + created.sessionId() + "'");

        assertThat(stored).isNotNull();
        assertThat(stored).isNotEqualTo(created.handoffCode());
        // It is a SHA-256 hex digest — 64 hex characters.
        assertThat(stored).hasSize(64).matches("[0-9a-f]{64}");
    }

    // -------------------------------------------------------------------------
    //  The exchange
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the exchange returns a session token and the session")
    void theExchangeReturnsASessionTokenAndTheSession() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-008", null));

        SessionResponses.ExchangedSession exchanged =
                sessionService.exchange(created.handoffCode());

        assertThat(exchanged.sessionToken()).isNotBlank();
        assertThat(exchanged.session().sessionId()).isEqualTo(created.sessionId());
        assertThat(exchanged.session().status()).isEqualTo("IN_PROGRESS");
        assertThat(exchanged.session().customerReference()).isEqualTo("CUST-008");
    }

    @Test
    @DisplayName("the exchange CONSUMES the code — a second attempt is refused")
    void theExchangeConsumesTheCode() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-009", null));

        sessionService.exchange(created.handoffCode());

        // THE SECOND ATTEMPT IS REFUSED. This is the "single-use" half of the task's
        // "bound, single-use, 10-minute handoff code", and it is asserted by RUNNING it
        // rather than by inspecting the schema.
        assertThatThrownBy(() -> sessionService.exchange(created.handoffCode()))
                .isInstanceOf(SessionExceptions.InvalidHandoffCode.class);

        // AND THE HASH IS GONE FROM THE ROW — that is HOW it was consumed.
        String stored = queryString(
                "SELECT coalesce(handoff_code_hash, '') FROM session.kyc_sessions WHERE id = '"
                        + created.sessionId() + "'");
        assertThat(stored).isEmpty();
    }

    @Test
    @DisplayName("an unknown code is refused")
    void anUnknownCodeIsRefused() {
        assertThatThrownBy(() -> sessionService.exchange("this-code-was-never-issued"))
                .isInstanceOf(SessionExceptions.InvalidHandoffCode.class);
    }

    @Test
    @DisplayName("an EXPIRED code is refused")
    void anExpiredCodeIsRefused() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-010", null));

        // Move the expiry into the past.
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET handoff_expires_at = now() - interval '1 "
                            + "minute' WHERE id = '" + created.sessionId() + "'");
        }

        assertThatThrownBy(() -> sessionService.exchange(created.handoffCode()))
                .isInstanceOf(SessionExceptions.InvalidHandoffCode.class);
    }

    @Test
    @DisplayName("the exchange works WITHOUT a tenant setting — the SECURITY DEFINER "
            + "lookup is what makes it possible")
    void theExchangeWorksWithoutATenantSetting() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-011", null));

        // THE POINT OF THIS TEST. The exchange runs BEFORE the tenant is known, so
        // `app.client_id` has never been set — and the table's RLS policy matches no
        // rows in that state. The lookup therefore goes through a SECURITY DEFINER
        // function, and this test proves that function works.
        //
        // WITHOUT the function this would return zero rows and the exchange would be
        // refused with "the code is not valid" — a failure that looks like a wrong code
        // and is not.
        SessionResponses.ExchangedSession exchanged =
                sessionService.exchange(created.handoffCode());

        assertThat(exchanged.session().sessionId()).isEqualTo(created.sessionId());
    }

    @Test
    @DisplayName("the exchange ISSUES A NEW token and REPLACES the old hash")
    void theExchangeIssuesANewTokenAndReplacesTheOldHash() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-012", null));

        String hashBefore = queryString(
                "SELECT session_token_hash FROM session.kyc_sessions WHERE id = '"
                        + created.sessionId() + "'");

        SessionResponses.ExchangedSession exchanged =
                sessionService.exchange(created.handoffCode());

        String hashAfter = queryString(
                "SELECT session_token_hash FROM session.kyc_sessions WHERE id = '"
                        + created.sessionId() + "'");

        assertThat(hashAfter).isNotEqualTo(hashBefore);
        assertThat(hashAfter).isEqualTo(FieldEncryptionService.hash(exchanged.sessionToken()));
    }

    // -------------------------------------------------------------------------
    //  The email — encrypted, hashed, masked, and NOT plaintext
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a supplied email is stored ENCRYPTED, HASHED and MASKED — never in "
            + "plaintext")
    void aSuppliedEmailIsStoredEncryptedHashedAndMasked() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-013", "Customer@Example.COM"));

        String masked = queryString(
                "SELECT customer_email_masked FROM session.kyc_sessions WHERE id = '"
                        + created.sessionId() + "'");
        String hash = queryString(
                "SELECT customer_email_hash FROM session.kyc_sessions WHERE id = '"
                        + created.sessionId() + "'");

        assertThat(masked).isEqualTo("c***@example.com");
        assertThat(hash).isEqualTo(FieldEncryptionService.hash("customer@example.com"));

        // And the ciphertext does NOT contain the plaintext.
        byte[] ciphertext = queryBytes(
                "SELECT customer_email_ciphertext FROM session.kyc_sessions WHERE id = '"
                        + created.sessionId() + "'");
        assertThat(ciphertext).isNotNull();
        assertThat(new String(ciphertext, java.nio.charset.StandardCharsets.UTF_8))
                .doesNotContain("customer@example.com");

        // And it DECRYPTS back to the normalised address.
        assertThat(encryption.decrypt(ciphertext)).isEqualTo("customer@example.com");
    }

    @Test
    @DisplayName("the email is OPTIONAL — a session with no email has no email columns")
    void theEmailIsOptional() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-014", null));

        String masked = queryString(
                "SELECT coalesce(customer_email_masked, '') FROM session.kyc_sessions WHERE id = '"
                        + created.sessionId() + "'");
        String ciphertext = queryString(
                "SELECT coalesce(customer_email_ciphertext::text, '') FROM session.kyc_sessions "
                        + "WHERE id = '" + created.sessionId() + "'");

        assertThat(masked).isEmpty();
        assertThat(ciphertext).isEmpty();
    }

    // -------------------------------------------------------------------------
    //  The RLS boundary
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the session role canNOT read another tenant's session")
    void theSessionRoleCannotReadAnotherTenantsSession() throws SQLException {
        UUID tenantA = seedTenantWithPublishedConfig();
        UUID tenantB = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession createdA = sessionService.create(tenantA,
                new SessionRequests.CreateSession("CUST-A", null));

        // Read it as tenant B. The RLS policy must hide it.
        Integer count = queryAsAppRoleFor(tenantB,
                "SELECT count(*) FROM session.kyc_sessions WHERE id = '" + createdA.sessionId()
                        + "'");

        assertThat(count).isZero();
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Seeds a tenant WITH a published configuration version — the precondition for a
     * session.
     */
    private UUID seedTenantWithPublishedConfig() throws SQLException {
        UUID tenant = seedTenantWithoutPublishedConfig();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            UUID versionId = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + versionId + "', '" + tenant + "', 1, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            // THE MODULE ROWS ARE PART OF THE FIXTURE, NOT AN OPTIONAL EXTRA.
            //
            // A published configuration version with no module rows is a journey with no
            // steps, and the platform refuses to start one — a session with no step rows
            // has no plan, so "what is next?" has no answer and every step would be
            // refused as "not in this session".
            //
            // The publish-time validation refuses an empty module set (PHONE_OTP is
            // mandatory), so a version like this cannot be published through the API. The
            // fixture has to carry the same shape a real published version has.
            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, step_type, "
                            + "enabled, required, position, depends_on) VALUES ('" + tenant
                            + "', '" + versionId + "', 'PHONE_OTP', true, true, 0, '[]'::jsonb)");
        }
        return tenant;
    }

    /**
     * Seeds a tenant with NO published configuration version.
     */
    private UUID seedTenantWithoutPublishedConfig() throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
    }

    /**
     * Reads a string as the OWNER, with the current tenant stated.
     */
    private String queryString(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getString(1);
            }
        }
    }

    /**
     * Reads an instant as the OWNER, with the current tenant stated.
     */
    private java.time.Instant queryInstant(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getTimestamp(1).toInstant();
            }
        }
    }

    /**
     * Reads a byte array as the OWNER, with the current tenant stated.
     */
    private byte[] queryBytes(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getBytes(1);
            }
        }
    }

    /**
     * Counts rows as the APP ROLE, for a SPECIFIC tenant.
     *
     * <p>The tenant is stated here rather than taken from {@link #CURRENT_TENANT}, because
     * this helper is used to assert that one tenant CANNOT see another's rows.
     */
    private Integer queryAsAppRoleFor(UUID tenant, String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }
}
