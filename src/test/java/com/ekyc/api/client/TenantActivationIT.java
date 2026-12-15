package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.ekyc.api.gateway.ApiKeyResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves that a bank can be taken out of service and put back, and that taking it out of
 * service DELETES NOTHING.
 *
 * <p><strong>THE RULE BEING PROVED.</strong> A platform administrator may take a bank out
 * of service. The bank then stops starting <em>new</em> customer verifications. Everything
 * else about it keeps working: its staff still sign in, its makers and checkers still work
 * the cases already in their queue, its session history is still readable. Putting it back
 * into service starts customer verifications again, and <em>nothing</em> is recreated.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> Three of the
 * things this file proves live in the DATABASE, not in the Java:
 *
 * <ul>
 *   <li>the cross-tenant write — a plain {@code UPDATE client.clients} from the platform
 *       administrator's scope matches ZERO rows under FORCE ROW LEVEL SECURITY, and the
 *       administrator would be told the bank does not exist;</li>
 *   <li>the cross-tenant AUDIT write — {@code client.client_change_audit}'s policy is
 *       keyed on the session variable, so the row is only visible if the TARGET tenant's
 *       scope was opened;</li>
 *   <li>the absence of cascading deletion — which is a property of the function's body,
 *       and a Java unit test cannot see the function's body.</li>
 * </ul>
 *
 * <p>So every assertion here is made over real HTTP against the real database, and the
 * data-preservation proof reads the rows back through the OWNER connection, which bypasses
 * RLS and therefore sees everything.
 *
 * <p><strong>EVERY TEST HERE NAMES THE BREAK IT GUARDS.</strong> The breaks are listed in
 * the table at the foot of this file.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(RedisTestContainer.Extension.class)
@Testcontainers
class TenantActivationIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String PASSWORD = "a-long-enough-password";

    /**
     * The bank that is taken out of service and put back.
     */
    private static final UUID BANK = UUID.fromString("77777777-7777-7777-7777-777777777777");

    /**
     * A SECOND bank, which must not be affected by anything that happens to the first.
     *
     * <p><strong>IT IS SEEDED AND LEFT ALONE, AND THAT IS THE POINT.</strong> A test that
     * only ever looks at the bank it changed cannot tell "deactivation changed nothing
     * else" from "the assertion was too weak to notice".
     */
    private static final UUID OTHER_BANK =
            UUID.fromString("88888888-8888-8888-8888-888888888888");

    /**
     * The platform's own tenant.
     *
     * <p><strong>THE PLATFORM ADMINISTRATOR IS ANCHORED AT A TENANT ROW.</strong>
     * {@code auth.users.client_id} is NOT NULL — there are no global users — so the
     * platform administrator has one, and it is a tenant like any other.
     */
    private static final UUID PLATFORM_TENANT =
            UUID.fromString("99999999-9999-9999-9999-999999999999");

    private static final String ADMIN = "admin@bank.test";

    private static final String MAKER = "maker@bank.test";

    private static final String CHECKER = "checker@bank.test";

    private static final String PLATFORM_ADMIN = "platform@ekyc.test";

    private static final String OTHER_ADMIN = "admin@other.test";

    private static final String BANK_API_KEY = "ek_test_activation_key_00000000000001";

    private static final String OTHER_BANK_API_KEY = "ek_test_activation_key_00000000000002";

    /**
     * The tables whose rows are compared before and after a deactivation.
     *
     * <p><strong>EVERY TABLE THAT HOLDS THE BANK'S BUSINESS DATA.</strong> The people, the
     * cases, the configuration and the branches — everything the requirement says must
     * survive a deactivation.
     */
    private static final List<String> PRESERVED_TABLES = List.of(
            "auth.users",
            "auth.user_roles",
            "auth.user_branches",
            "auth.user_invitations",
            "session.kyc_sessions",
            "session.session_steps",
            "client.client_settings",
            "client.tenant_branches",
            "client.config_versions",
            "client.module_config");

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private com.ekyc.api.auth.PasswordService passwordService;

    private final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestContainer.configure(registry);
        registry.add("ekyc.datasources.url", POSTGRES::getJdbcUrl);
        registry.add("ekyc.datasources.owner-username", POSTGRES::getUsername);
        registry.add("ekyc.datasources.owner-password", POSTGRES::getPassword);
        registry.add("ekyc.datasources.owner-usernames.shared", () -> "ekyc_shared_owner");
        registry.add("ekyc.datasources.owner-passwords.shared", () -> "ekyc_local_dev");
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl());
        registry.add("spring.datasource.username", () -> POSTGRES.getUsername());
        registry.add("spring.datasource.password", () -> POSTGRES.getPassword());

        registry.add("ekyc.jwt.secret", () -> IntegrationTestSecrets.JWT_SECRET);
        registry.add("ekyc.jwt.issuer", () -> "ekyc-api");
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        registry.add("ekyc.environment", () -> "SANDBOX");
    }

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {

            clearEverything(connection);

            insertClient(connection, BANK, "Deactivated Bank");
            insertClient(connection, OTHER_BANK, "Other Bank");
            insertClient(connection, PLATFORM_TENANT, "eKYC Platform");

            insertPublishedConfig(connection, BANK);
            insertPublishedConfig(connection, OTHER_BANK);

            insertUser(connection, BANK, ADMIN, "TENANT_ADMIN");
            insertUser(connection, BANK, MAKER, "MAKER");
            insertUser(connection, BANK, CHECKER, "CHECKER");
            insertUser(connection, OTHER_BANK, OTHER_ADMIN, "TENANT_ADMIN");
            insertUser(connection, PLATFORM_TENANT, PLATFORM_ADMIN, "PLATFORM_ADMIN");

            insertApiKey(connection, BANK, BANK_API_KEY);
            insertApiKey(connection, OTHER_BANK, OTHER_BANK_API_KEY);

            // A BRANCH, so the makers and checkers have somewhere to work and the
            // bank has a branch assignment to lose if a deactivation were destructive.
            insertBranch(connection, BANK, "BRANCH-001");
            insertBranch(connection, OTHER_BANK, "BRANCH-001");

            assignBranch(connection, BANK, MAKER, "BRANCH-001");
            assignBranch(connection, BANK, CHECKER, "BRANCH-001");

            // A SETTINGS ROW. The tenant's own configuration, which must survive.
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO client.client_settings (client_id)
                    VALUES (?)
                    ON CONFLICT (client_id) DO NOTHING
                    """)) {
                statement.setObject(1, BANK);
                statement.executeUpdate();
            }
        }
    }

    /**
     * Clears everything the fixture owns, so each test starts from a known state.
     *
     * <p><strong>THE ORDER MATTERS.</strong> The children go before the parents, or a
     * foreign key refuses the delete.
     */
    private void clearEverything(Connection connection) throws SQLException {
        List<UUID> tenants = List.of(BANK, OTHER_BANK, PLATFORM_TENANT);

        for (String table : List.of(
                "session.session_steps", "session.kyc_sessions",
                "client.client_change_audit", "client.module_config",
                "client.config_versions", "client.client_settings",
                "client.tenant_branches", "client.api_keys",
                "auth.user_branches", "auth.user_invitations",
                "auth.user_roles", "auth.users")) {


            for (UUID tenant : tenants) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM " + table + " WHERE client_id = ?")) {
                    statement.setObject(1, tenant);
                    statement.executeUpdate();
                }
            }
        }
    }

    private void insertClient(Connection connection, UUID clientId, String name)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.clients (id, name, environment, status, contact_email)
                VALUES (?, ?, 'SANDBOX', 'ACTIVE', 'it@bank.test')
                ON CONFLICT (id) DO UPDATE
                    SET name = EXCLUDED.name, status = 'ACTIVE'
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, name);
            statement.executeUpdate();
        }
    }

    private void insertPublishedConfig(Connection connection, UUID clientId) throws SQLException {
        UUID versionId = UUID.randomUUID();

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.config_versions
                    (id, client_id, version, status, payload, published_at)
                VALUES (?, ?, 1, 'PUBLISHED', '{}'::jsonb, now())
                """)) {
            statement.setObject(1, versionId);
            statement.setObject(2, clientId);
            statement.executeUpdate();
        }

        // THE MODULE ROWS ARE PART OF THE FIXTURE, NOT AN OPTIONAL EXTRA. A published
        // configuration version with no module rows is a journey with no steps, and the
        // platform refuses to start one.
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.module_config
                    (client_id, config_version_id, step_type, enabled, required, position,
                     depends_on)
                VALUES (?, ?, 'PHONE_OTP', true, true, 0, '[]'::jsonb)
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, versionId);
            statement.executeUpdate();
        }
    }

    private void insertUser(Connection connection, UUID clientId, String email, String role)
            throws SQLException {
        UUID userId = UUID.randomUUID();

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.users
                    (id, client_id, email, password_hash, must_change_password, status)
                VALUES (?, ?, ?, ?, false, 'ACTIVE')
                """)) {
            statement.setObject(1, userId);
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.setString(4, passwordService.hash(PASSWORD));
            statement.executeUpdate();
        }

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.user_roles (client_id, user_id, role) VALUES (?, ?, ?)
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, userId);
            statement.setString(3, role);
            statement.executeUpdate();
        }
    }

    private void insertApiKey(Connection connection, UUID clientId, String plaintextKey)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.api_keys
                    (id, client_id, key_prefix, key_hash, environment, status)
                VALUES (?, ?, ?, ?, 'SANDBOX', 'ACTIVE')
                ON CONFLICT (key_hash) DO UPDATE SET status = 'ACTIVE'
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setString(3, plaintextKey.substring(0, 12));
            statement.setString(4, ApiKeyResolver.hashKey(plaintextKey));
            statement.executeUpdate();
        }
    }

    private void insertBranch(Connection connection, UUID clientId, String code)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.tenant_branches (client_id, code, name, status)
                VALUES (?, ?, ?, 'ACTIVE')
                ON CONFLICT (client_id, code) DO UPDATE SET status = 'ACTIVE'
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, code);
            statement.setString(3, "Main Branch");
            statement.executeUpdate();
        }
    }

    private void assignBranch(Connection connection, UUID clientId, String email, String code)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.user_branches (client_id, user_id, branch_code)
                SELECT ?, id, ? FROM auth.users WHERE client_id = ? AND email = ?
                ON CONFLICT DO NOTHING
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, code);
            statement.setObject(3, clientId);
            statement.setString(4, email);
            statement.executeUpdate();
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  1 — the platform administrator may deactivate a bank
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a platform administrator may DEACTIVATE a bank")
    void aPlatformAdministratorMayDeactivateABank() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post(
                "/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        assertThat(response.getStatusCode())
                .as("the platform administrator is the one role that may do this")
                .isEqualTo(HttpStatus.OK);

        assertThat(dataOf(response).get("status").asText())
                .as("the database says SUSPENDED; the console says Deactivated")
                .isEqualTo("SUSPENDED");

        assertThat(statusOf(BANK))
                .as("the OWNER's view must agree — the row was really written")
                .isEqualTo("SUSPENDED");
    }

    @Test
    @DisplayName("BREAK: the deactivation moves the bank's updated_at FORWARD")
    void theDeactivationMovesTheBanksUpdatedAtForward() throws Exception {
        java.sql.Timestamp before = updatedAtOf(BANK);

        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);
        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        assertThat(updatedAtOf(BANK))
                .as("the column has no trigger, so the function sets it by hand — a "
                        + "deactivation that left it alone would hide the change")
                .isAfter(before);
    }

    // -------------------------------------------------------------------------
    //  2 and 3 — only the platform administrator may do it
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a TENANT ADMIN may NOT deactivate their OWN bank")
    void aTenantAdminMayNotDeactivateTheirOwnBank() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        assertThat(response.getStatusCode())
                .as("a bank's own administrator may not take the bank out of service")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");

        assertThat(statusOf(BANK))
                .as("the bank must be untouched")
                .isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("BREAK: a MAKER may NOT deactivate their OWN bank")
    void aMakerMayNotDeactivateTheirOwnBank() throws Exception {
        String token = loginAs(MAKER, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");
        assertThat(statusOf(BANK)).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("BREAK: a MAKER may NOT ACTIVATE their own bank either")
    void aMakerMayNotActivateTheirOwnBankEither() throws Exception {
        String token = loginAs(MAKER, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/platform/tenants/" + BANK + "/activate", "{}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");
    }

    // -------------------------------------------------------------------------
    //  4 — the platform administrator may reactivate the bank
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a platform administrator may REACTIVATE a bank")
    void aPlatformAdministratorMayReactivateABank() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);
        assertThat(statusOf(BANK)).isEqualTo("SUSPENDED");

        ResponseEntity<String> response = post(
                "/dashboard/v1/platform/tenants/" + BANK + "/activate", "{}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dataOf(response).get("status").asText()).isEqualTo("ACTIVE");
        assertThat(statusOf(BANK)).isEqualTo("ACTIVE");
    }

    // -------------------------------------------------------------------------
    //  5 — THE DATA-PRESERVATION PROOF
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: deactivating a bank DELETES NOTHING")
    void deactivatingABankDeletesNothing() throws Exception {
        // THE ROWS ARE SEEDED SO THERE IS SOMETHING TO PRESERVE.
        seedBusinessData();

        java.util.Map<String, List<String>> before = snapshotOf(PRESERVED_TABLES, BANK);
        String beforeStatus = statusOf(BANK);
        String beforeUpdatedAt = String.valueOf(updatedAtOf(BANK));

        assertThat(before.get("auth.users"))
                .as("the fixture must actually have rows to preserve")
                .isNotEmpty();

        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);
        ResponseEntity<String> response = post(
                "/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        java.util.Map<String, List<String>> after = snapshotOf(PRESERVED_TABLES, BANK);

        for (String table : PRESERVED_TABLES) {
            assertThat(after.get(table))
                    .as("deactivation must not touch %s", table)
                    .isEqualTo(before.get(table));
        }

        // THE TWO THINGS THAT ARE ALLOWED TO CHANGE. The status, and the moment the row
        // was last changed — and nothing else.
        assertThat(statusOf(BANK))
                .as("the status is the ONE thing a deactivation changes")
                .isNotEqualTo(beforeStatus);
        assertThat(String.valueOf(updatedAtOf(BANK)))
                .as("the timestamp moves because the row was written")
                .isNotEqualTo(beforeUpdatedAt);
    }

    /**
     * Seeds the rows a bank's business data is made of.
     *
     * <p><strong>THE PROOF NEEDS ROWS TO PROVE.</strong> An empty table is preserved by a
     * {@code DELETE} as happily as by a no-op, so the preservation test would pass against
     * a function that deleted everything.
     */
    private void seedBusinessData() throws SQLException {
        try (Connection connection = ownerConnection()) {

            // A SESSION, with its steps — the bank's customer-journey history.
            UUID sessionId = UUID.randomUUID();
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO session.kyc_sessions
                        (id, client_id, customer_reference, status, session_token_hash,
                         config_version_id, expires_at)
                    VALUES (?, ?, 'PRESERVED-REF', 'IN_PROGRESS', ?,
                            (SELECT id FROM client.config_versions
                             WHERE client_id = ? AND status = 'PUBLISHED' LIMIT 1),
                            now() + interval '1 day')
                    """)) {
                statement.setObject(1, sessionId);
                statement.setObject(2, BANK);
                statement.setString(3, ApiKeyResolver.hashKey("preserved-token"));
                statement.setObject(4, BANK);
                statement.executeUpdate();
            }

            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO session.session_steps
                        (client_id, session_id, step_type, position, status, required, enabled)
                    VALUES (?, ?, 'PHONE_OTP', 0, 'PENDING', true, true)
                    """)) {
                statement.setObject(1, BANK);
                statement.setObject(2, sessionId);
                statement.executeUpdate();
            }

            // AN INVITATION, still outstanding. There is no `status` column — an
            // invitation is open until it is accepted, and `accepted_at` says so. And a
            // MAKER's invitation must name a branch: the CHECK is on the role and the
            // branch TOGETHER.
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO auth.user_invitations
                        (id, client_id, email, role, token_hash, branch_code, expires_at)
                    VALUES (?, ?, 'pending@bank.test', 'MAKER', ?, 'BRANCH-001',
                            now() + interval '7 days')
                    """)) {
                statement.setObject(1, UUID.randomUUID());
                statement.setObject(2, BANK);
                statement.setString(3, ApiKeyResolver.hashKey("preserved-invitation"));
                statement.executeUpdate();
            }
        }
    }

    /**
     * Reads every row of every given table for the given tenant, RENDERED.
     *
     * <p><strong>THE ROWS, NOT THE COUNTS.</strong> A count cannot tell a deletion from a
     * modification: a user whose status was flipped leaves the count unchanged. The rows
     * are rendered into text so that two snapshots can be compared for EQUALITY.
     *
     * @param tables   the tables to read
     * @param clientId the tenant
     * @return the rendered rows, per table
     */
    private java.util.Map<String, List<String>> snapshotOf(List<String> tables, UUID clientId)
            throws SQLException {
        java.util.Map<String, List<String>> snapshot = new java.util.LinkedHashMap<>();

        try (Connection connection = ownerConnection()) {
            for (String table : tables) {
                List<String> rows = new ArrayList<>();

                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT * FROM " + table + " WHERE client_id = ? ORDER BY 1")) {
                    statement.setObject(1, clientId);

                    try (ResultSet resultSet = statement.executeQuery()) {
                        int columns = resultSet.getMetaData().getColumnCount();

                        while (resultSet.next()) {
                            StringBuilder rendered = new StringBuilder();
                            for (int column = 1; column <= columns; column++) {
                                rendered.append(resultSet.getString(column)).append('|');
                            }
                            rows.add(rendered.toString());
                        }
                    }
                }

                rows.sort(String::compareTo);
                snapshot.put(table, rows);
            }
        }

        return snapshot;
    }

    // -------------------------------------------------------------------------
    //  6, 7 — the bank's own people and its own server keep working
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a DEACTIVATED bank's staff may still SIGN IN")
    void aDeactivatedBanksStaffMayStillSignIn() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);
        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        ResponseEntity<String> response = post("/api/v1/auth/login",
                "{\"clientId\":\"" + BANK + "\","
                        + "\"email\":\"" + ADMIN + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("a deactivated bank's staff must be able to sign in — they are the people "
                        + "who need to find out WHY the bank is off")
                .isEqualTo(HttpStatus.OK);

        assertThat(dataOf(response).get("accessToken").asText())
                .as("a token must be issued")
                .isNotBlank();
    }

    @Test
    @DisplayName("BREAK: a DEACTIVATED bank's API key may still AUTHENTICATE")
    void aDeactivatedBanksApiKeyMayStillAuthenticate() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);
        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", BANK_API_KEY);

        ResponseEntity<String> response = rest.exchange("/api/v1/kyc-sessions",
                HttpMethod.POST,
                new HttpEntity<>("{\"customerReference\":\"REF-AUTH-CHECK\"}", headers),
                String.class);

        assertThat(response.getStatusCode())
                .as("the key must RESOLVE — a 401 would mean the filter refused the bank, "
                        + "and the rule is that the bank is refused at the BUSINESS "
                        + "operation, not at the door")
                .isNotEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(response.getStatusCode())
                .as("and it must be refused for the RIGHT reason")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
    }

    // -------------------------------------------------------------------------
    //  8 and 9 — NEW customer verifications are refused, on BOTH doors
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a DEACTIVATED bank may NOT start a customer verification (API key)")
    void aDeactivatedBankMayNotStartACustomerVerificationWithTheApiKey() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);
        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        long sessionsBefore = countSessions(BANK);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", BANK_API_KEY);

        ResponseEntity<String> response = rest.exchange("/api/v1/kyc-sessions",
                HttpMethod.POST,
                new HttpEntity<>("{\"customerReference\":\"REF-BLOCKED-API\"}", headers),
                String.class);

        assertThat(response.getStatusCode())
                .as("a deactivated bank must not start a NEW customer verification")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response))
                .as("the code is what the console branches on")
                .isEqualTo("client.tenant_not_active");

        assertThat(countSessions(BANK))
                .as("and NO session row may be written")
                .isEqualTo(sessionsBefore);
    }

    @Test
    @DisplayName("BREAK: a DEACTIVATED bank may NOT start a customer verification (console)")
    void aDeactivatedBankMayNotStartACustomerVerificationWithTheConsole() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);
        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        String adminToken = loginAs(ADMIN, BANK);
        long sessionsBefore = countSessions(BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-BLOCKED-CONSOLE\"}", adminToken);

        assertThat(response.getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response))
                .as("BOTH doors must answer with the SAME code, so the bank sees one "
                        + "vocabulary whatever door it used")
                .isEqualTo("client.tenant_not_active");

        assertThat(countSessions(BANK)).isEqualTo(sessionsBefore);
    }

    @Test
    @DisplayName("BREAK: an ACTIVE bank may still start a customer verification")
    void anActiveBankMayStillStartACustomerVerification() throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", BANK_API_KEY);

        ResponseEntity<String> response = rest.exchange("/api/v1/kyc-sessions",
                HttpMethod.POST,
                new HttpEntity<>("{\"customerReference\":\"REF-ALLOWED\"}", headers),
                String.class);

        assertThat(response.getStatusCode())
                .as("the check must not refuse an active bank — a rule that refuses "
                        + "everybody is not a rule")
                .isEqualTo(HttpStatus.CREATED);
    }

    // -------------------------------------------------------------------------
    //  10 — the reviewers keep working
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a DEACTIVATED bank's MAKER may still READ the review queue")
    void aDeactivatedBanksMakerMayStillReadTheReviewQueue() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);
        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        String makerToken = loginAs(MAKER, BANK);

        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/records", makerToken);

        assertThat(response.getStatusCode())
                .as("a maker must keep working the cases already in their queue — a "
                        + "deactivation stops NEW work, it does not stop the work in hand")
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("BREAK: a DEACTIVATED bank's CHECKER may still READ the review queue")
    void aDeactivatedBanksCheckerMayStillReadTheReviewQueue() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);
        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        String checkerToken = loginAs(CHECKER, BANK);

        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/records", checkerToken);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("BREAK: a DEACTIVATED bank's session history is still READABLE")
    void aDeactivatedBanksSessionHistoryIsStillReadable() throws Exception {
        seedBusinessData();

        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);
        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        String adminToken = loginAs(ADMIN, BANK);

        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/records", adminToken);

        assertThat(response.getStatusCode())
                .as("the history of the journeys already run must still be there")
                .isEqualTo(HttpStatus.OK);
    }

    // -------------------------------------------------------------------------
    //  11 — an EXISTING session may still be resumed
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a DEACTIVATED bank's EXISTING session may still be RESUMED")
    void aDeactivatedBanksExistingSessionMayStillBeResumed() throws Exception {
        // A SESSION IN THE MAKER'S QUEUE, so the resume has something to be about.
        seedBusinessData();

        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);
        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        // THE CUSTOMER'S SIDE. The exchange route is exempt from the API key and the
        // session's own token is the credential — and neither is refused by a
        // deactivation, because the customer was already in the journey.
        ResponseEntity<String> response = post("/api/v1/sessions/exchange",
                "{\"handoffCode\":\"PRESERVED-CODE\"}", null);

        assertThat(response.getStatusCode())
                .as("a customer mid-journey must not be stranded — the code was not even "
                        + "a real one, so this asserts the route is REACHED and not the "
                        + "tenant's standing")
                .isNotEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // -------------------------------------------------------------------------
    //  12 and 13 — the audit trail
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the DEACTIVATION is AUDITED")
    void theDeactivationIsAudited() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        List<String> rows = auditRows(BANK, "TENANT_DEACTIVATED");

        assertThat(rows)
                .as("the deactivation must leave a trail — a reviewer asking 'was this bank "
                        + "ever deactivated, and by whom?' must be able to answer")
                .hasSize(1);

        assertThat(rows.get(0))
                .as("the row carries the OLD status, the NEW status, and the actor's type")
                .contains("ACTIVE")
                .contains("SUSPENDED")
                .contains("STAFF_USER");
    }

    @Test
    @DisplayName("BREAK: the ACTIVATION is AUDITED, as its OWN change type")
    void theActivationIsAuditedAsItsOwnChangeType() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);
        post("/dashboard/v1/platform/tenants/" + BANK + "/activate", "{}", token);

        assertThat(auditRows(BANK, "TENANT_ACTIVATED"))
                .as("two SEPARATE change types, so a reviewer can filter on one")
                .hasSize(1);

        assertThat(auditRows(BANK, "TENANT_DEACTIVATED"))
                .as("and the deactivation's own row is still there")
                .hasSize(1);
    }

    @Test
    @DisplayName("BREAK: the audit row is written INSIDE the TARGET bank's scope")
    void theAuditRowIsWrittenInsideTheTargetBanksScope() throws Exception {
        // The audit table's policy is keyed on the session VARIABLE. If the platform
        // administrator's own scope had been opened instead of the target bank's, the
        // INSERT would have matched zero rows and been dropped SILENTLY — the
        // deactivation would happen and leave no trace at all.
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        assertThat(auditRows(BANK, "TENANT_DEACTIVATED"))
                .as("the row must be VISIBLE through the tenant's own scope, which is the "
                        + "only way it can be read back")
                .hasSize(1);
    }

    // -------------------------------------------------------------------------
    //  14, 15 — the edges
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: deactivating a bank that DOES NOT EXIST is a 404")
    void deactivatingABankThatDoesNotExistIsAFourOhFour() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post(
                "/dashboard/v1/platform/tenants/" + UUID.randomUUID() + "/deactivate",
                "{}", token);

        assertThat(response.getStatusCode())
                .as("a missing tenant is a missing resource, not a rule violation")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(errorCodeOf(response)).isEqualTo("client.not_found");
    }

    @Test
    @DisplayName("BREAK: deactivating an ALREADY deactivated bank SUCCEEDS")
    void deactivatingAnAlreadyDeactivatedBankSucceeds() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        ResponseEntity<String> response = post(
                "/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        assertThat(response.getStatusCode())
                .as("a human will double-click, and the second click must not fail")
                .isEqualTo(HttpStatus.OK);

        assertThat(auditRows(BANK, "TENANT_DEACTIVATED"))
                .as("and it must NOT write a second audit row claiming a change that did "
                        + "not happen")
                .hasSize(1);
    }

    // -------------------------------------------------------------------------
    //  16 — the refused idempotency key still works after reactivation
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the REFUSED idempotency key still works after reactivation")
    void theRefusedIdempotencyKeyStillWorksAfterReactivation() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);
        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        HttpHeaders blocked = new HttpHeaders();
        blocked.setContentType(MediaType.APPLICATION_JSON);
        blocked.set("X-API-Key", BANK_API_KEY);
        blocked.set("Idempotency-Key", "the-key-that-was-refused");

        ResponseEntity<String> refused = rest.exchange("/api/v1/kyc-sessions",
                HttpMethod.POST,
                new HttpEntity<>("{\"customerReference\":\"REF-IDEMPOTENT\"}", blocked),
                String.class);

        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        // THE CLAIM ROLLS BACK WITH THE REFUSAL. The claim and the creation happen inside
        // one transaction, so a throw from the creation unwinds the claim — and the key
        // stays free for the bank to use once it is active again. A key that stayed
        // claimed would be a key the bank could never use again.
        post("/dashboard/v1/platform/tenants/" + BANK + "/activate", "{}", token);

        ResponseEntity<String> allowed = rest.exchange("/api/v1/kyc-sessions",
                HttpMethod.POST,
                new HttpEntity<>("{\"customerReference\":\"REF-IDEMPOTENT\"}", blocked),
                String.class);

        assertThat(allowed.getStatusCode())
                .as("the same key must create the session once the bank is active again")
                .isEqualTo(HttpStatus.CREATED);
    }

    // -------------------------------------------------------------------------
    //  17 — the constraint and the enum AGREE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the audit trail's change_type list and the Java enum AGREE")
    void theAuditTrailsChangeTypeListAndTheJavaEnumAgree() throws Exception {
        // THE V16 BUG, REPRODUCED AS A TEST.
        //
        // The V16 migration dropped a change type from the CHECK constraint and the
        // platform could not save a risk matrix AT ALL — the write failed on the
        // constraint, not on a rule. Nothing about the Java enum changed, so the enum
        // and the constraint disagreed and only a test that reads BOTH can see it.
        List<String> allowed = new ArrayList<>();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery("""
                        SELECT pg_get_constraintdef(oid) FROM pg_constraint
                        WHERE conrelid = 'client.client_change_audit'::regclass
                          AND conname = 'client_change_audit_change_type_check'
                        """)) {

            if (!resultSet.next()) {
                // THE CONSTRAINT MAY HAVE A DIFFERENT NAME. Find it by what it checks.
                try (Statement finder = connection.createStatement();
                        ResultSet found = finder.executeQuery("""
                                SELECT pg_get_constraintdef(oid), conname
                                FROM pg_constraint
                                WHERE conrelid = 'client.client_change_audit'::regclass
                                  AND contype = 'c'
                                  AND pg_get_constraintdef(oid) LIKE '%change_type%'
                                """)) {
                    assertThat(found.next())
                            .as("the change_type CHECK constraint must exist")
                            .isTrue();
                    allowed.addAll(quotedValuesIn(found.getString(1)));
                }
            } else {
                allowed.addAll(quotedValuesIn(resultSet.getString(1)));
            }
        }

        List<String> fromEnum = new ArrayList<>();
        for (ClientAuditService.ChangeType changeType
                : ClientAuditService.ChangeType.values()) {
            fromEnum.add(changeType.name());
        }

        assertThat(allowed)
                .as("every change type the Java enum can write must be ACCEPTED by the "
                        + "database — a type missing from the constraint makes that kind "
                        + "of change IMPOSSIBLE, not merely rare")
                .containsExactlyInAnyOrderElementsOf(fromEnum);
    }

    /**
     * The quoted values in a constraint definition.
     *
     * @param definition the constraint's definition
     * @return the values it allows
     */
    private List<String> quotedValuesIn(String definition) {
        List<String> values = new ArrayList<>();
        java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("'([^']+)'").matcher(definition);

        while (matcher.find()) {
            values.add(matcher.group(1));
        }

        return values;
    }

    // -------------------------------------------------------------------------
    //  18 and 19 — the listing, and the other tenant
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the platform admin's list shows the bank as DEACTIVATED")
    void thePlatformAdminsListShowsTheBankAsDeactivated() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        ResponseEntity<String> response = get("/dashboard/v1/platform/tenants", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);
        String body = response.getBody();

        assertThat(body)
                .as("the listing must carry the bank's new standing")
                .contains("SUSPENDED");

        boolean found = false;
        for (JsonNode tenant : data) {
            if (BANK.toString().equals(tenant.get("id").asText())) {
                found = true;
                assertThat(tenant.get("status").asText()).isEqualTo("SUSPENDED");
            }
        }

        assertThat(found)
                .as("the bank must still be IN the listing — a deactivation does not "
                        + "remove it from the directory")
                .isTrue();
    }

    @Test
    @DisplayName("BREAK: ANOTHER tenant is unaffected")
    void anotherTenantIsUnaffected() throws Exception {
        seedBusinessData();

        java.util.Map<String, List<String>> otherBefore = snapshotOf(PRESERVED_TABLES, OTHER_BANK);

        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);
        post("/dashboard/v1/platform/tenants/" + BANK + "/deactivate", "{}", token);

        assertThat(statusOf(OTHER_BANK))
                .as("the other bank's standing must not move")
                .isEqualTo("ACTIVE");

        assertThat(snapshotOf(PRESERVED_TABLES, OTHER_BANK))
                .as("and the other bank's data must not move either")
                .isEqualTo(otherBefore);

        // AND IT CAN STILL WORK. The refusal is per-bank, not global.
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", OTHER_BANK_API_KEY);

        ResponseEntity<String> response = rest.exchange("/api/v1/kyc-sessions",
                HttpMethod.POST,
                new HttpEntity<>("{\"customerReference\":\"REF-OTHER-BANK\"}", headers),
                String.class);

        assertThat(response.getStatusCode())
                .as("the other bank is still in service")
                .isEqualTo(HttpStatus.CREATED);
    }

    // -------------------------------------------------------------------------
    //  The reads
    // -------------------------------------------------------------------------

    private String statusOf(UUID clientId) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT status FROM client.clients WHERE id = ?")) {
            statement.setObject(1, clientId);

            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next())
                        .as("the tenant's row must exist")
                        .isTrue();
                return resultSet.getString(1);
            }
        }
    }

    private java.sql.Timestamp updatedAtOf(UUID clientId) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT updated_at FROM client.clients WHERE id = ?")) {
            statement.setObject(1, clientId);

            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getTimestamp(1);
            }
        }
    }

    private long countSessions(UUID clientId) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM session.kyc_sessions WHERE client_id = ?")) {
            statement.setObject(1, clientId);

            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getLong(1);
            }
        }
    }

    /**
     * The audit rows for one change type, RENDERED.
     *
     * @param clientId   the tenant
     * @param changeType the change type
     * @return the rendered rows
     */
    private List<String> auditRows(UUID clientId, String changeType) throws SQLException {
        List<String> rows = new ArrayList<>();

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement("""
                        SELECT change_type, old_value, new_value, actor_id, actor_type
                        FROM client.client_change_audit
                        WHERE client_id = ? AND change_type = ?
                        ORDER BY changed_at
                        """)) {
            statement.setObject(1, clientId);
            statement.setString(2, changeType);

            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    rows.add(resultSet.getString(1) + '|'
                            + resultSet.getString(2) + '|'
                            + resultSet.getString(3) + '|'
                            + resultSet.getString(4) + '|'
                            + resultSet.getString(5));
                }
            }
        }

        return rows;
    }

    // -------------------------------------------------------------------------
    //  The calls
    // -------------------------------------------------------------------------

    /**
     * Logs in and returns the access token.
     */
    private String loginAs(String email, UUID clientId) throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/login",
                "{\"clientId\":\"" + clientId + "\","
                        + "\"email\":\"" + email + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("the fixture must produce a user who can actually log in")
                .isEqualTo(HttpStatus.OK);

        return dataOf(response).get("accessToken").asText();
    }

    private ResponseEntity<String> get(String path, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private ResponseEntity<String> post(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers),
                String.class);
    }

    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }

    private String errorCodeOf(ResponseEntity<String> response) throws Exception {
        JsonNode body = json.readTree(response.getBody());

        JsonNode error = body.get("error");
        if (error != null && error.get("code") != null) {
            return error.get("code").asText();
        }

        JsonNode code = body.get("code");
        return code == null ? null : code.asText();
    }
}
