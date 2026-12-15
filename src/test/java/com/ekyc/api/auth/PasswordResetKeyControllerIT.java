package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
 * Proves the ADMIN-ISSUED password reset key end to end — the two tiers, the rules about
 * who may be reset, the single use, the expiry, and the reset itself.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST.</strong> Every property that matters here is
 * a property of the DATABASE and the WIRE:
 *
 * <ul>
 *   <li>The key is stored as a HASH, so the row must not carry the plaintext — and the
 *       reset path must find the row by the hash.</li>
 *   <li>The "the previous key is retired" rule is an UPDATE on a row with FORCE ROW LEVEL
 *       SECURITY on it, inside the tenant scope.</li>
 *   <li>The cross-tenant refusal is an RLS POLICY, not a WHERE clause: the target read
 *       runs inside the tenant scope, so a user at another bank is not merely refused —
 *       the row is not visible.</li>
 *   <li>The single-use rule is a PREDICATE on the UPDATE that consumes the token, so two
 *       concurrent resets cannot both win.</li>
 * </ul>
 *
 * <p>A mock would prove none of that, because a mock returns whatever the code asks it to.
 *
 * <p><strong>THE TOKEN IS A REAL LOGIN, FOR THE SAME REASON IT IS IN THE OTHER ITs.</strong>
 * The staff routes read the caller's tenant and roles from the credential, so a
 * hand-minted token would be testing the minting rather than the authorisation.
 *
 * <p><strong>AND THE KEY IS CONSUMED BY THE REAL RESET ROUTE.</strong> The point of the
 * feature is that the person who holds the key can set their own password, so the last
 * test in this file does exactly that: it takes the key from the response body and posts
 * it to {@code /api/v1/auth/reset-password}, then logs in with the new password. A test
 * that stopped at "the key was issued" would prove that a string came back.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class PasswordResetKeyControllerIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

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

    private static final String PASSWORD = "a-long-enough-password";

    private static final String NEW_PASSWORD = "a-brand-new-long-password";

    /**
     * The bank whose staff is at stake.
     */
    private static final UUID BANK = UUID.fromString("77777777-7777-7777-7777-777777777777");

    /**
     * The platform administrator's own anchor tenant.
     *
     * <p>A platform administrator is anchored at a tenant like everybody else; their scope
     * is every bank, but the credential they hold names one.
     */
    private static final UUID PLATFORM_TENANT =
            UUID.fromString("88888888-8888-8888-8888-888888888888");

    /**
     * Another bank — the cross-tenant case.
     */
    private static final UUID OTHER_BANK =
            UUID.fromString("99999999-9999-9999-9999-999999999999");

    private static final String PLATFORM_ADMIN = "platform@ekyc.local";

    private static final String TENANT_ADMIN = "admin@bank.test";

    private static final String MAKER = "maker@bank.test";

    private static final String CHECKER = "checker@bank.test";

    private static final String NO_ROLE = "norole@bank.test";

    private static final String OTHER_BANK_ADMIN = "admin@other.test";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private PasswordService passwordService;

    private final ObjectMapper json = new ObjectMapper();

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {

            insertClient(connection, BANK);
            insertClient(connection, PLATFORM_TENANT);
            insertClient(connection, OTHER_BANK);

            insertBranch(connection, BANK, "MAIN");
            insertBranch(connection, OTHER_BANK, "MAIN");

            // THE RESET KEYS MUST NOT LEAK BETWEEN TESTS.
            //
            // The reset tokens are for people who may not exist as users, and the table
            // has no cascade from the users the cleanup deletes. So without this, a test
            // could find the key a PREVIOUS test issued — and an assertion that "one key
            // is live" would pass for the wrong reason: the row it found is not the one it
            // is talking about.
            clearResetTokens(connection);

            insertUser(connection, PLATFORM_TENANT, PLATFORM_ADMIN, "PLATFORM_ADMIN");
            insertUser(connection, BANK, TENANT_ADMIN, "TENANT_ADMIN");
            insertUser(connection, BANK, MAKER, "MAKER");
            insertUser(connection, BANK, CHECKER, "CHECKER");
            insertUser(connection, BANK, NO_ROLE, null);
            insertUser(connection, OTHER_BANK, OTHER_BANK_ADMIN, "TENANT_ADMIN");
        }
    }

    private void clearResetTokens(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.password_reset_tokens")) {
            statement.executeUpdate();
        }
    }

    private void insertClient(Connection connection, UUID clientId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.clients (id, name, environment, contact_email)
                VALUES (?, ?, 'SANDBOX', 'it@bank.test')
                ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, "IT Bank " + clientId);
            statement.executeUpdate();
        }
    }

    private void insertBranch(Connection connection, UUID clientId, String code)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.tenant_branches (client_id, code, name, name_en, status)
                VALUES (?, ?, ?, ?, 'ACTIVE')
                ON CONFLICT (client_id, code) DO UPDATE SET status = EXCLUDED.status
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, code);
            statement.setString(3, "Branch " + code);
            statement.setString(4, "Branch " + code);
            statement.executeUpdate();
        }
    }

    private void insertUser(Connection connection, UUID clientId, String email, String role)
            throws SQLException {
        deleteUser(connection, clientId, email);

        UUID userId = UUID.randomUUID();

        try (PreparedStatement statement = connection.prepareStatement(
                """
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

        if (role != null) {
            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO auth.user_roles (client_id, user_id, role)
                    VALUES (?, ?, ?)
                    """)) {
                statement.setObject(1, clientId);
                statement.setObject(2, userId);
                statement.setString(3, role);
                statement.executeUpdate();
            }
        }
    }

    private void deleteUser(Connection connection, UUID clientId, String email)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.user_roles WHERE user_id IN "
                        + "(SELECT id FROM auth.users WHERE client_id = ? AND email = ?)")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.users WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.executeUpdate();
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  The tenant tier — a tenant administrator resets their own makers and checkers
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a tenant administrator may issue a reset key for a MAKER")
    void aTenantAdministratorMayIssueAKeyForAMaker() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("email").asText()).isEqualTo(MAKER);
        assertThat(data.get("key").asText())
                .as("there is no email provider yet, so the key comes back once")
                .isNotBlank();
        assertThat(data.get("expiresAt").asText())
                .as("the administrator has to be able to say when the key dies")
                .isNotBlank();
        assertThat(data.get("roles").get(0).asText()).isEqualTo("MAKER");
    }

    @Test
    @DisplayName("a tenant administrator may issue a reset key for a CHECKER")
    void aTenantAdministratorMayIssueAKeyForAChecker() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, CHECKER) + "/password-reset-keys",
                "{}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dataOf(response).get("email").asText()).isEqualTo(CHECKER);
        assertThat(dataOf(response).get("roles").get(0).asText()).isEqualTo("CHECKER");
    }

    @Test
    @DisplayName("the key is stored as a HASH — the row never carries the plaintext")
    void theKeyIsStoredAsAHash() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        String key = dataOf(post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", token)).get("key").asText();

        assertThat(storedHashOf(BANK, MAKER))
                .as("the row holds the SHA-256 of the key, never the key")
                .isEqualTo(AuthService.hashToken(key));

        assertThat(storedHashOf(BANK, MAKER))
                .as("and the key itself is nowhere in the row")
                .doesNotContain(key);
    }

    @Test
    @DisplayName("a MAKER may not issue a reset key — a reviewer cannot mint a credential")
    void aMakerMayNotIssueAResetKey() throws Exception {
        String token = loginAs(MAKER, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, CHECKER) + "/password-reset-keys",
                "{}", token);

        assertThat(response.getStatusCode())
                .as("a MAKER who could mint a credential could hand a colleague a way into "
                        + "the account, and then act under it")
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(liveKeyCount(BANK, MAKER))
                .as("the refused request must leave NO key")
                .isZero();
    }

    @Test
    @DisplayName("a user with NO role may not issue a reset key")
    void aUserWithNoRoleMayNotIssueAResetKey() throws Exception {
        String token = loginAs(NO_ROLE, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(liveKeyCount(BANK, MAKER)).isZero();
    }

    @Test
    @DisplayName("a tenant administrator may NOT issue a key for another administrator")
    void aTenantAdministratorMayNotIssueAKeyForAnotherAdministrator() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, TENANT_ADMIN)
                        + "/password-reset-keys",
                "{}", token);

        assertThat(response.getStatusCode())
                .as("the tenant administrator's own tier is answerable to the platform, and "
                        + "an administrator who could mint their colleagues' credentials could "
                        + "take the bank's four-eyes rule apart")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response)).isEqualTo("auth.reset_key_not_permitted");
        assertThat(liveKeyCount(BANK, TENANT_ADMIN)).isZero();
    }

    @Test
    @DisplayName("a tenant administrator may NOT issue a key for a user at ANOTHER bank")
    void aTenantAdministratorMayNotIssueAKeyAcrossTenants() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(OTHER_BANK, OTHER_BANK_ADMIN)
                        + "/password-reset-keys",
                "{}", token);

        assertThat(response.getStatusCode())
                .as("the target is not merely refused — under the tenant's own row-level "
                        + "security policy the row is not even visible")
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(liveKeyCount(OTHER_BANK, OTHER_BANK_ADMIN)).isZero();
    }

    @Test
    @DisplayName("a reset key with NO staff token is 401")
    void aResetKeyWithNoTokenIsUnauthorized() throws Exception {
        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(liveKeyCount(BANK, MAKER)).isZero();
    }

    // -------------------------------------------------------------------------
    //  The platform tier — a platform administrator resets a tenant administrator
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a platform administrator may issue a reset key for a TENANT ADMIN")
    void aPlatformAdministratorMayIssueAKeyForATenantAdmin() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post(
                "/dashboard/v1/platform/tenants/" + BANK + "/staff/"
                        + userIdOf(BANK, TENANT_ADMIN) + "/password-reset-keys",
                "{}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("email").asText()).isEqualTo(TENANT_ADMIN);
        assertThat(data.get("key").asText()).isNotBlank();
        assertThat(data.get("expiresAt").asText()).isNotBlank();
        assertThat(data.get("roles").get(0).asText()).isEqualTo("TENANT_ADMIN");
    }

    @Test
    @DisplayName("a platform administrator may NOT issue a key for a MAKER")
    void aPlatformAdministratorMayNotIssueAKeyForAMaker() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post(
                "/dashboard/v1/platform/tenants/" + BANK + "/staff/" + userIdOf(BANK, MAKER)
                        + "/password-reset-keys",
                "{}", token);

        assertThat(response.getStatusCode())
                .as("a bank's makers and checkers are that bank's own business — the "
                        + "platform tier is refused on the tenant's staff-management routes "
                        + "for exactly this reason")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response)).isEqualTo("auth.reset_key_not_permitted");
        assertThat(liveKeyCount(BANK, MAKER)).isZero();
    }

    @Test
    @DisplayName("a TENANT ADMIN may not use the platform route")
    void aTenantAdministratorMayNotUseThePlatformRoute() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/platform/tenants/" + BANK + "/staff/"
                        + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(liveKeyCount(BANK, MAKER)).isZero();
    }

    @Test
    @DisplayName("a PLATFORM ADMIN may not use the tenant route")
    void aPlatformAdministratorMayNotUseTheTenantRoute() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", token);

        assertThat(response.getStatusCode())
                .as("the platform tier manages banks; a bank's own people are managed by "
                        + "that bank's tenant administrator")
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(liveKeyCount(BANK, MAKER)).isZero();
    }

    // -------------------------------------------------------------------------
    //  The key's own rules — expiry, single use, and the previous key
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("issuing a NEW key retires the PREVIOUS one")
    void issuingANewKeyRetiresThePreviousOne() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);
        String path = "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER)
                + "/password-reset-keys";

        String first = dataOf(post(path, "{}", token)).get("key").asText();
        String second = dataOf(post(path, "{}", token)).get("key").asText();

        assertThat(first).isNotEqualTo(second);

        assertThat(liveKeyCount(BANK, MAKER))
                .as("two live keys for one person means the older one — the one lying "
                        + "around in a mailbox — is still a way into the account")
                .isEqualTo(1);

        assertThat(resetWith(first).getStatusCode())
                .as("the retired key must NOT work")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("a key is SINGLE USE — the second reset with it is refused")
    void aKeyIsSingleUse() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        String key = dataOf(post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", token)).get("key").asText();

        assertThat(resetWith(key).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(resetWith(key).getStatusCode())
                .as("a consumed key must not work again")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("an EXPIRED key is refused")
    void anExpiredKeyIsRefused() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        String key = dataOf(post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", token)).get("key").asText();

        expireTheKey(BANK, MAKER);

        assertThat(resetWith(key).getStatusCode())
                .as("a key is a window of opportunity, and the window closes")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("a key may NOT be used for a WEAK password")
    void aKeyMayNotBeUsedForAWeakPassword() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        String key = dataOf(post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", token)).get("key").asText();

        ResponseEntity<String> response = post("/api/v1/auth/reset-password",
                "{\"resetToken\":\"" + key + "\",\"newPassword\":\"short\"}", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("auth.weak_password");

        assertThat(liveKeyCount(BANK, MAKER))
                .as("a refused reset must NOT consume the key — the person may try again "
                        + "with a password the policy accepts")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a key may NOT reset a DIFFERENT user's password")
    void aKeyMayNotResetADifferentUsersPassword() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        String key = dataOf(post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", token)).get("key").asText();

        // The key is bound to the MAKER's row. The reset route takes no user at all — the
        // key alone names the person — so this is asserted by the OTHER user being
        // untouched after the reset.
        assertThat(resetWith(key).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(loginsWith(BANK, MAKER, PASSWORD).getStatusCode())
                .as("the MAKER's OLD password must be dead")
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(loginsWith(BANK, CHECKER, NEW_PASSWORD).getStatusCode())
                .as("the CHECKER's password must be untouched")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("a key issued to a MAKER may NOT reset the TENANT ADMIN's password")
    void aKeyMayNotResetTheAdministratorsPassword() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        String key = dataOf(post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", token)).get("key").asText();

        assertThat(resetWith(key).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(loginsWith(BANK, TENANT_ADMIN, PASSWORD).getStatusCode())
                .as("the key was for the MAKER, so the administrator's password is "
                        + "untouched — and still works")
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("a DEACTIVATED user may not be given a key")
    void aDeactivatedUserMayNotBeGivenAKey() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        deactivate(BANK, MAKER);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", token);

        assertThat(response.getStatusCode())
                .as("a key that could restore a leaver's access is the opposite of what "
                        + "deactivation is for")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(liveKeyCount(BANK, MAKER)).isZero();
    }

    // -------------------------------------------------------------------------
    //  The whole workflow — the key sets the password, and the person can log in
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("THE WHOLE WORKFLOW — a maker's administrator issues a key, and the maker "
            + "sets their own password and logs in")
    void theWholeWorkflowWorks() throws Exception {
        String adminToken = loginAs(TENANT_ADMIN, BANK);

        String key = dataOf(post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", adminToken)).get("key").asText();

        assertThat(resetWith(key).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(loginsWith(BANK, MAKER, NEW_PASSWORD).getStatusCode())
                .as("the maker chose their own password, and it works")
                .isEqualTo(HttpStatus.OK);

        assertThat(loginsWith(BANK, MAKER, PASSWORD).getStatusCode())
                .as("the OLD password must be dead")
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(liveKeyCount(BANK, MAKER))
                .as("the key is consumed by the reset")
                .isZero();
    }

    @Test
    @DisplayName("THE WHOLE WORKFLOW — a platform administrator resets a tenant administrator")
    void theWholeWorkflowWorksForThePlatformTier() throws Exception {
        String platformToken = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        String key = dataOf(post(
                "/dashboard/v1/platform/tenants/" + BANK + "/staff/"
                        + userIdOf(BANK, TENANT_ADMIN) + "/password-reset-keys",
                "{}", platformToken)).get("key").asText();

        assertThat(resetWith(key).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(loginsWith(BANK, TENANT_ADMIN, NEW_PASSWORD).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(loginsWith(BANK, TENANT_ADMIN, PASSWORD).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("the reset key's expiry is the SAME window the reset route honours")
    void theKeyCarriesAnExpiry() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        JsonNode data = dataOf(post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/password-reset-keys",
                "{}", token));

        Instant expiresAt = Instant.parse(data.get("expiresAt").asText());

        assertThat(expiresAt)
                .as("the console shows what was actually stored, not what it hoped was "
                        + "stored")
                .isAfter(Instant.now())
                .isBefore(Instant.now().plusSeconds(60 * 60));

        assertThat(storedExpiryOf(BANK, MAKER))
                .as("the expiry in the response is the expiry in the row")
                .isCloseTo(expiresAt, within(1, ChronoUnit.MILLIS));
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Logs a user in and returns the access token.
     */
    private String loginAs(String email, UUID clientId) throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/login",
                "{\"clientId\":\"" + clientId + "\","
                        + "\"email\":\"" + email + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException(
                    "could not log " + email + " in: " + response.getStatusCode());
        }

        return dataOf(response).get("accessToken").asText();
    }

    /**
     * Whether a login with the given password succeeds.
     */
    private ResponseEntity<String> loginsWith(UUID clientId, String email, String password) {
        return post("/api/v1/auth/login",
                "{\"clientId\":\"" + clientId + "\","
                        + "\"email\":\"" + email + "\","
                        + "\"password\":\"" + password + "\"}", null);
    }

    /**
     * Spends a reset key.
     */
    private ResponseEntity<String> resetWith(String key) {
        return post("/api/v1/auth/reset-password",
                "{\"resetToken\":\"" + key + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}",
                null);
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
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("code").asText();
    }

    private UUID userIdOf(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT id FROM auth.users WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next())
                        .as("the fixture must have created the user")
                        .isTrue();
                return resultSet.getObject(1, UUID.class);
            }
        }
    }

    /**
     * The hash the reset-token row holds for the person's live key.
     */
    private String storedHashOf(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        SELECT t.token_hash FROM auth.password_reset_tokens t
                        JOIN auth.users u ON u.id = t.user_id
                        WHERE t.client_id = ? AND u.email = ? AND t.used_at IS NULL
                        """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next())
                        .as("the fixture must have produced a live key")
                        .isTrue();
                return resultSet.getString(1);
            }
        }
    }

    /**
     * How many of the person's keys are still usable.
     */
    private int liveKeyCount(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        SELECT COUNT(*) FROM auth.password_reset_tokens t
                        JOIN auth.users u ON u.id = t.user_id
                        WHERE t.client_id = ? AND u.email = ? AND t.used_at IS NULL
                        """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    /**
     * Moves the person's live key's expiry into the past.
     */
    private void expireTheKey(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        UPDATE auth.password_reset_tokens SET expires_at = now() - interval '1 minute'
                        WHERE client_id = ? AND used_at IS NULL
                          AND user_id IN (SELECT id FROM auth.users WHERE client_id = ? AND email = ?)
                        """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.executeUpdate();
        }
    }

    /**
     * Deactivates a user.
     */
    private void deactivate(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE auth.users SET status = 'DEACTIVATED' "
                                + "WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.executeUpdate();
        }
    }

    /**
     * The expiry the live key's row carries.
     */
    private Instant storedExpiryOf(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        SELECT t.expires_at FROM auth.password_reset_tokens t
                        JOIN auth.users u ON u.id = t.user_id
                        WHERE t.client_id = ? AND u.email = ? AND t.used_at IS NULL
                        """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next())
                        .as("the fixture must have produced a live key")
                        .isTrue();
                return resultSet.getTimestamp(1).toInstant();
            }
        }
    }
}
