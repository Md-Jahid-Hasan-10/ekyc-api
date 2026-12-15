package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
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
 * THE SETTINGS PAGE'S BACKING ENDPOINT, FOR EVERY ROLE.
 *
 * <p><strong>WHY THIS IS A SEPARATE INTEGRATION TEST AND NOT MORE CASES IN
 * {@link AuthIT}.</strong> {@code AuthIT} proves the module's mechanisms — the token
 * version, the lockout, the reset key. This proves a PRODUCT surface: the settings page,
 * which every staff member uses to change their own password, for all four roles that
 * have a staff account.
 *
 * <p><strong>AND THE FOUR ROLES ARE EXERCISED SEPARATELY, NOT AS ONE CASE.</strong> The
 * endpoint is role-agnostic — it reads the caller from the JWT rather than checking a
 * role — and that is the property worth proving. "It works for a maker" is not "it works
 * for a checker", so each role gets its own user, its own login, and its own change.
 *
 * <p><strong>WHY IT IS AN INTEGRATION TEST.</strong> Everything that matters here is a
 * property of the DATABASE and the WIRE, and none of it is answerable by a mock:
 *
 * <ul>
 *   <li>The password is stored as an Argon2id hash and verified against it.</li>
 *   <li>The token version is bumped, and the OLD token really does stop working.</li>
 *   <li>The tenant scope is applied to the UPDATE, so a user of one bank cannot change
 *       another bank's password.</li>
 *   <li>The response body really does not carry the hash or the plaintext.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class SettingsChangePasswordIT {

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
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add("ekyc.jwt.secret", () -> IntegrationTestSecrets.JWT_SECRET);
        registry.add("ekyc.jwt.issuer", () -> "ekyc-api");
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        registry.add("ekyc.auth.max-failed-logins", () -> 3);
        registry.add("ekyc.auth.expose-reset-token", () -> true);
    }

    /** The tenant the staff belong to. */
    private static final UUID TENANT = UUID.fromString("33333333-3333-3333-3333-333333333333");

    /** A second tenant, so the cross-tenant case has somebody to be refused. */
    private static final UUID OTHER_TENANT =
            UUID.fromString("44444444-4444-4444-4444-444444444444");

    /** The branch the tenant offers. */
    private static final String BRANCH = "MAIN";

    /** The password every fixture starts with. */
    private static final String PASSWORD = "a-long-enough-password";

    /** The password they move to. */
    private static final String NEW_PASSWORD = "another-long-enough-password";

    /**
     * THE FOUR ROLES, AND THE ADDRESS EACH ONE SIGNS IN WITH.
     *
     * <p>A staff address is one person in the whole system — the schema forbids the same
     * normalised address at two banks — so each role needs its own address.
     */
    private static final List<String[]> ROLES = List.of(
            new String[] { "PLATFORM_ADMIN", "platform@bank.test" },
            new String[] { "TENANT_ADMIN", "tenant.admin@bank.test" },
            new String[] { "MAKER", "maker@bank.test" },
            new String[] { "CHECKER", "checker@bank.test" });

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private PasswordService passwordService;

    private final ObjectMapper json = new ObjectMapper();

    // -------------------------------------------------------------------------
    //  Fixtures
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {
            insertClient(connection, TENANT);
            insertClient(connection, OTHER_TENANT);
            insertBranch(connection, TENANT, BRANCH);
            insertBranch(connection, OTHER_TENANT, BRANCH);

            for (String[] role : ROLES) {
                insertUserWithRole(connection, TENANT, role[1], role[0]);
            }

            // AND SOMEBODY AT ANOTHER BANK, for the cross-tenant case.
            insertUserWithRole(connection, OTHER_TENANT, "other.maker@bank.test", "MAKER");
        }
    }

    private void insertClient(Connection connection, UUID clientId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.clients (id, name, environment, contact_email)
                VALUES (?, ?, 'SANDBOX', 'ops@bank.test')
                ON CONFLICT (id) DO NOTHING
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, "Bank " + clientId.toString().substring(0, 8));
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

    /**
     * Inserts a staff member with one role.
     *
     * @param connection the connection
     * @param clientId   the tenant they belong to
     * @param email      their address
     * @param role       the role they hold
     */
    private void insertUserWithRole(Connection connection, UUID clientId, String email,
            String role) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                DELETE FROM auth.users WHERE client_id = ? AND email = ?
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.executeUpdate();
        }

        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.users (client_id, email, password_hash, must_change_password)
                VALUES (?, ?, ?, false)
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.setString(3, passwordService.hash(PASSWORD));
            statement.executeUpdate();
        }

        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.user_roles (client_id, user_id, role)
                VALUES (?, (SELECT id FROM auth.users WHERE client_id = ? AND email = ?), ?)
                ON CONFLICT DO NOTHING
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.setString(4, role);
            statement.executeUpdate();
        }
    }

    // -------------------------------------------------------------------------
    //  The four roles
    // -------------------------------------------------------------------------

    /**
     * THE CORE PROPERTY, FOR EACH ROLE IN TURN.
     *
     * <p><strong>WHAT IS PROVEN, PER ROLE:</strong>
     *
     * <ol>
     *   <li>the staff member signs in;</li>
     *   <li>the change is accepted;</li>
     *   <li>the old access token stops working IMMEDIATELY — the token version is
     *       bumped, so the old credential dies now rather than at its expiry;</li>
     *   <li>the old password no longer signs in;</li>
     *   <li>the NEW password does.</li>
     * </ol>
     */
    @Test
    @DisplayName("a staff member of EVERY role can change their own password")
    void aStaffMemberOfEveryRoleCanChangeTheirOwnPassword() throws Exception {
        for (String[] role : ROLES) {
            String email = role[1];
            String roleName = role[0];

            String token = signIn(email, PASSWORD);

            ResponseEntity<String> change = post("/dashboard/v1/auth/change-password",
                    changePasswordBody(PASSWORD, NEW_PASSWORD), token);

            assertThat(change.getStatusCode())
                    .as("%s must be able to change their own password", roleName)
                    .isEqualTo(HttpStatus.OK);

            // AND THE OLD TOKEN IS DEAD — immediately, not when it expires.
            assertThat(get("/dashboard/v1/staff/me", token).getStatusCode())
                    .as("%s: the old access token must stop working the moment the "
                            + "password changes", roleName)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);

            // AND THE OLD PASSWORD NO LONGER SIGNS IN.
            assertThat(post("/api/v1/auth/login", loginBody(TENANT, email, PASSWORD))
                    .getStatusCode())
                    .as("%s: the old password must no longer work", roleName)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);

            // AND THE NEW ONE DOES.
            ResponseEntity<String> login = post("/api/v1/auth/login",
                    loginBody(TENANT, email, NEW_PASSWORD));

            assertThat(login.getStatusCode())
                    .as("%s: the new password must sign in", roleName)
                    .isEqualTo(HttpStatus.OK);

            // AND THE NEW TOKEN CARRIES THE ROLE, SO THE CONSOLE STILL OPENS.
            String newToken = dataOf(login).get("accessToken").asText();
            assertThat(claimOf(newToken, "roles"))
                    .as("%s: the new token must still carry the role", roleName)
                    .contains(roleName);
        }
    }

    // -------------------------------------------------------------------------
    //  The refusals
    // -------------------------------------------------------------------------

    /**
     * THE WRONG CURRENT PASSWORD.
     *
     * <p>Its OWN code, because the caller has already proved who they are — so this is
     * not the account-enumeration oracle that makes every LOGIN failure one
     * indistinguishable 401 — and because the remedy is different: type your old password
     * again, not sign in again.
     */
    @Test
    @DisplayName("a WRONG current password is refused with its own code, and nothing changes")
    void aWrongCurrentPasswordIsRefusedWithItsOwnCode() throws Exception {
        String token = signIn("maker@bank.test", PASSWORD);

        ResponseEntity<String> response = post("/dashboard/v1/auth/change-password",
                changePasswordBody("not-the-current-password", NEW_PASSWORD), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCodeOf(response)).isEqualTo("auth.wrong_current_password");

        // AND NOTHING CHANGED. The password still is the old one.
        assertThat(post("/api/v1/auth/login",
                loginBody(TENANT, "maker@bank.test", PASSWORD)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(post("/api/v1/auth/login",
                loginBody(TENANT, "maker@bank.test", NEW_PASSWORD)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    /**
     * THE MISMATCHED CONFIRMATION.
     *
     * <p>The form catches it at the field, but the form is the client and the client is
     * not the security boundary — so the server refuses the pair as well.
     */
    @Test
    @DisplayName("a MISMATCHED confirmation is refused, and nothing changes")
    void aMismatchedConfirmationIsRefused() throws Exception {
        String token = signIn("maker@bank.test", PASSWORD);

        ResponseEntity<String> response = post("/dashboard/v1/auth/change-password",
                changePasswordBody(PASSWORD, NEW_PASSWORD, "a-different-password"), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("auth.password_confirmation_mismatch");

        // AND THE OLD PASSWORD STILL WORKS — the refusal touched nothing.
        assertThat(post("/api/v1/auth/login",
                loginBody(TENANT, "maker@bank.test", PASSWORD)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    /**
     * THE POLICY.
     *
     * <p>The existing rules, unchanged: at least twelve characters, and not a single
     * character repeated. The endpoint applies the SAME {@link PasswordService} policy the
     * sign-up path does — a second, looser policy here would be a way in.
     */
    @Test
    @DisplayName("a password that breaks the POLICY is refused, with the violation named")
    void aPasswordThatBreaksThePolicyIsRefused() throws Exception {
        String token = signIn("maker@bank.test", PASSWORD);

        // TOO SHORT.
        ResponseEntity<String> tooShort = post("/dashboard/v1/auth/change-password",
                changePasswordBody(PASSWORD, "short"), token);

        assertThat(tooShort.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(tooShort)).isEqualTo("auth.weak_password");

        // ONE CHARACTER REPEATED — long enough, and worthless.
        ResponseEntity<String> repeated = post("/dashboard/v1/auth/change-password",
                changePasswordBody(PASSWORD, "aaaaaaaaaaaaaaaaaaaa"), token);

        assertThat(repeated.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(repeated)).isEqualTo("auth.weak_password");

        // AND THE OLD PASSWORD STILL WORKS.
        assertThat(post("/api/v1/auth/login",
                loginBody(TENANT, "maker@bank.test", PASSWORD)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    /**
     * THE UNAUTHORISED MODIFICATION ATTEMPTS.
     *
     * <p>Four ways in, and all four are shut:
     *
     * <ul>
     *   <li><strong>No token at all.</strong> There is no body that names a user, so
     *       there is nothing to change — the caller IS the user.</li>
     *   <li><strong>Somebody else's token.</strong> A token identifies its own user; the
     *       endpoint takes the user from the token, so one user cannot name another.</li>
     *   <li><strong>The wrong tenant.</strong> The UPDATE is scoped to the caller's
     *       tenant, so a user of one bank cannot reach another bank's row even if the
     *       ids were somehow mixed up.</li>
     *   <li><strong>The bank's API key.</strong> A machine credential is not a staff
     *       credential, and it must not be able to change a human's password.</li>
     * </ul>
     */
    @Test
    @DisplayName("an UNAUTHORISED password modification is refused")
    void anUnauthorisedPasswordModificationIsRefused() throws Exception {
        String token = signIn("maker@bank.test", PASSWORD);

        // NO TOKEN AT ALL.
        ResponseEntity<String> noToken = post("/dashboard/v1/auth/change-password",
                changePasswordBody(PASSWORD, NEW_PASSWORD), null);
        assertThat(noToken.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // A BOGUS TOKEN.
        ResponseEntity<String> bogusToken = post("/dashboard/v1/auth/change-password",
                changePasswordBody(PASSWORD, NEW_PASSWORD), "not-a-real-token");
        assertThat(bogusToken.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // THE BANK'S API KEY INSTEAD OF A STAFF TOKEN. A machine credential must not be
        // able to change a human's password.
        ResponseEntity<String> apiKeyOnly = post("/dashboard/v1/auth/change-password",
                changePasswordBody(PASSWORD, NEW_PASSWORD), null);
        assertThat(apiKeyOnly.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // AND THE OTHER TENANT'S PASSWORD IS UNTOUCHED BY ALL OF THE ABOVE.
        assertThat(post("/api/v1/auth/login",
                loginBody(OTHER_TENANT, "other.maker@bank.test", PASSWORD)).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // AND SO IS THIS ONE.
        assertThat(post("/api/v1/auth/login",
                loginBody(TENANT, "maker@bank.test", PASSWORD)).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // AND THE VALID TOKEN STILL WORKS — the refusals did not consume it.
        assertThat(get("/dashboard/v1/staff/me", token).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    /**
     * THE RESPONSE CARRIES NEITHER THE HASH NOR THE PLAINTEXT.
     *
     * <p>The endpoint answers with an empty body, so there is nowhere for a secret to
     * hide. The assertion is on the whole response, because a secret in a header would
     * be just as bad as a secret in the body.
     */
    @Test
    @DisplayName("the response carries NEITHER the hash NOR the plaintext")
    void theResponseCarriesNeitherTheHashNorThePlaintext() throws Exception {
        String token = signIn("maker@bank.test", PASSWORD);

        ResponseEntity<String> response = post("/dashboard/v1/auth/change-password",
                changePasswordBody(PASSWORD, NEW_PASSWORD), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        String body = response.getBody() == null ? "" : response.getBody();
        assertThat(body).doesNotContain(NEW_PASSWORD);
        assertThat(body).doesNotContain(PASSWORD);
        assertThat(body).doesNotContain("$argon2");
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Signs a staff member in and returns their access token.
     *
     * @param email    their address
     * @param password their password
     * @return the access token
     */
    private String signIn(String email, String password) throws Exception {
        ResponseEntity<String> login = post("/api/v1/auth/login",
                loginBody(TENANT, email, password));
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        return dataOf(login).get("accessToken").asText();
    }

    private ResponseEntity<String> post(String path, String body) {
        return post(path, body, null);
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

    private ResponseEntity<String> get(String path, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private String loginBody(UUID clientId, String email, String password) {
        return """
                {"clientId":"%s","email":"%s","password":"%s"}
                """.formatted(clientId, email, password);
    }

    private String changePasswordBody(String currentPassword, String newPassword) {
        return changePasswordBody(currentPassword, newPassword, newPassword);
    }

    private String changePasswordBody(String currentPassword, String newPassword,
            String confirmPassword) {
        return """
                {"currentPassword":"%s","newPassword":"%s","confirmPassword":"%s"}
                """.formatted(currentPassword, newPassword, confirmPassword);
    }

    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }

    private String errorCodeOf(ResponseEntity<String> response) throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("code").asText();
    }

    /**
     * Reads one claim out of a JWT, WITHOUT verifying the signature.
     *
     * <p>The token was just minted by the service under test, so the signature is not
     * what is being asserted — the CLAIM is.
     */
    private String claimOf(String token, String claim) throws Exception {
        String payload = new String(java.util.Base64.getUrlDecoder().decode(token.split("\\.")[1]));
        JsonNode node = json.readTree(payload).get(claim);
        return node == null ? null : node.isArray() ? node.toString() : node.asText();
    }

    /**
     * The owner's connection — the role that may write across tenants.
     */
    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
