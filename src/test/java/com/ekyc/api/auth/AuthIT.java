package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.gateway.ApiKeyResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import com.ekyc.api.common.RedisTestContainer;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves task 4.12 end to end: a real login against a real database, a real token, and
 * the real consequences of that token.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> The unit tests
 * ({@code AuthServiceTest}, {@code JwtServiceTest}) stub the database and prove the LOGIC.
 * Every property that matters about this task is a property of the DATABASE and the
 * WIRE:
 *
 * <ul>
 *   <li>The login lookup goes through a SECURITY DEFINER function, because the tenant does
 *       not exist yet on the login path. Whether that function is granted to
 *       {@code ekyc_auth_app}, whether it is owned by a role with the right privileges, and
 *       whether it actually returns the row — none of that is answerable by a mock.</li>
 *   <li>The failed-login counter has to survive a real UPDATE against a real row with a
 *       real RLS policy on it.</li>
 *   <li>The token version has to be a real column that a real password change bumps, and
 *       that the real JWT filter then reads back.</li>
 *   <li>The response body has to not contain the hash — and a mock would happily serialise
 *       whatever the code put there.</li>
 * </ul>
 *
 * <p><strong>AND THE FAILURES THIS TEST IS MOST LIKELY TO FIND ARE THE INTERESTING ONES.</strong>
 * The unit tests could not find the two biggest defects in this module, and both were found
 * by RUNNING the service:
 *
 * <ol>
 *   <li><strong>The token was signed with the wrong algorithm.</strong> The JOSE header said
 *       {@code "alg":"HS384"} because the key length chose the algorithm.</li>
 *   <li><strong>A wrong password returned a 500, not a 401.</strong> The auth exceptions
 *       extended {@code RuntimeException} rather than Spring's
 *       {@code AuthenticationException}, so they fell through to the catch-all handler.
 *       Nothing in a unit test would have caught it: the unit test asserted that the service
 *       THREW, and it did — the mapping to a status code is the dispatcher's job.</li>
 * </ol>
 *
 * <p>Both are exactly the kind of thing this test exists to catch, and both would have
 * reached a bank's integration team.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(AuthIT.ProbeConfiguration.class)

@ExtendWith(RedisTestContainer.Extension.class)
class AuthIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /**
     * A secret long enough for HS256 (32 bytes minimum) and not a real one.
     *
     * <p>The IT needs the secret to be SET, because the filters fail closed without one —
     * and a fail-closed filter would make every assertion here pass for the wrong reason.
     *
     * <p>The value itself lives in {@link IntegrationTestSecrets}, because the encryption
     * master key is needed by every context-booting IT and the two belong together.
     */
    private static final String JWT_SECRET = IntegrationTestSecrets.JWT_SECRET;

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

        // The encryption master key. See IntegrationTestSecrets — the service decodes it
        // in its constructor, so a missing key refuses the boot.
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);

        // The lockout threshold, lowered so the test does not need five wrong passwords to
        // reach it. It is a policy number, and the policy is configuration — which is
        // exactly why this is a legitimate override rather than a test hack.
        registry.add("ekyc.auth.max-failed-logins", () -> 3);

        // The reset token IS returned in the sandbox, so the reset flow can be exercised
        // without a mail server. In prod this is false, and the prod profile says so.
        registry.add("ekyc.auth.expose-reset-token", () -> true);
    }

    private static final UUID TENANT = UUID.fromString("33333333-3333-3333-3333-333333333333");

    /**
     * The branch the tenant offers, and the one the invitations name.
     *
     * <p>A maker or a checker cannot be invited without a branch, and the acceptance
     * refuses an invitation whose branch has closed — so the fixture has to offer a real,
     * open one.
     */
    private static final String BRANCH = "MAIN";

    private static final UUID OTHER_TENANT =
            UUID.fromString("44444444-4444-4444-4444-444444444444");

    private static final String PASSWORD = "a-long-enough-password";

    private static final String NEW_PASSWORD = "another-long-enough-password";

    private static final String EMAIL = "staff@bank.test";

    /**
     * The OTHER tenant's staff member's address.
     *
     * <p><strong>IT IS NOT THE SAME ADDRESS, AND THAT IS NOW THE RULE.</strong> A staff
     * address is one person in the WHOLE system: {@code uq_users_email_global} forbids
     * the same normalised address at two banks, and the login path already refused to
     * resolve an ambiguous one. So the other tenant's fixture carries a DIFFERENT
     * address — the cross-tenant case is now "two different people at two banks", and
     * the ambiguity case has no way to exist.
     */
    private static final String OTHER_EMAIL = "other.staff@bank.test";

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

            // THE TENANT'S BRANCH. A maker or a checker cannot be invited without one,
            // and the acceptance refuses an invitation whose branch has closed.
            insertBranch(connection, TENANT, BRANCH);
            insertBranch(connection, OTHER_TENANT, BRANCH);

            // The user. must_change_password = false, so the user can use the dashboard
            // immediately — the forced-change case gets its own user below.
            deleteUser(connection, TENANT, EMAIL);
            insertUser(connection, TENANT, EMAIL, passwordService.hash(PASSWORD), false);

            // A second user at the SAME tenant, who must change their password.
            deleteUser(connection, TENANT, "mustchange@bank.test");
            insertUser(connection, TENANT, "mustchange@bank.test",
                    passwordService.hash(PASSWORD), true);

            // A user at a DIFFERENT tenant, with their OWN address. A staff address is
            // one person in the whole system, so the other tenant cannot hold this one.
            deleteUser(connection, OTHER_TENANT, OTHER_EMAIL);
            insertUser(connection, OTHER_TENANT, OTHER_EMAIL, passwordService.hash(PASSWORD),
                    false);

            // A role for the main user.
            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO auth.user_roles (client_id, user_id, role)
                    VALUES (?, (SELECT id FROM auth.users WHERE client_id = ? AND email = ?),
                            'MAKER')
                    ON CONFLICT DO NOTHING
                    """)) {
                statement.setObject(1, TENANT);
                statement.setObject(2, TENANT);
                statement.setString(3, EMAIL);
                statement.executeUpdate();
            }
        }
    }

    /**
     * Inserts one of the tenant's branches, open for business.
     *
     * <p><strong>THE OWNER, WITH THE TENANT STATED.</strong> {@code client.tenant_branches}
     * has FORCE ROW LEVEL SECURITY, so the owner cannot insert either without naming the
     * tenant it is writing.
     *
     * @param connection the connection
     * @param clientId   the tenant the branch belongs to
     * @param code       the bank's own identifier for the branch
     * @throws SQLException if the insert fails
     */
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

    private void insertUser(Connection connection, UUID clientId, String email, String hash,
            boolean mustChange) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.users (client_id, email, password_hash, must_change_password)
                VALUES (?, ?, ?, ?)
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.setString(3, hash);
            statement.setBoolean(4, mustChange);
            statement.executeUpdate();
        }
    }

    /**
     * Removes a user, so a test that changes a password does not poison the next one.
     *
     * <p>The refresh tokens and the reset tokens cascade. The invitation does not — it has
     * no user id — so it is deleted separately.
     */
    private void deleteUser(Connection connection, UUID clientId, String email)
            throws SQLException {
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
                DELETE FROM auth.user_invitations WHERE client_id = ? AND email = ?
                """)) {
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
    //  Login
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a correct password returns the token pair, and no password hash")
    void aCorrectPasswordReturnsTheTokenPair() throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/login", loginBody(TENANT, EMAIL,
                PASSWORD));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("accessToken").asText()).isNotBlank();
        assertThat(data.get("refreshToken").asText()).isNotBlank();
        assertThat(data.get("mustChangePassword").asBoolean()).isFalse();
        assertThat(data.get("expiresInSeconds").asLong()).isEqualTo(900);

        // THE SPEC'S HARDEST RULE ON THIS TASK: the response never carries the hash or the
        // user entity. A hash on the wire is a credential on the wire.
        assertThat(response.getBody())
                .doesNotContain("passwordHash")
                .doesNotContain("$argon2id$")
                .doesNotContain("must_change_password")
                .doesNotContain("tokenVersion");
    }

    @Test
    @DisplayName("the access token is signed HS256, whatever the secret's length")
    void theAccessTokenIsSignedHs256() throws Exception {
        // THIS IS THE REGRESSION GUARD FOR A REAL DEFECT.
        //
        // The key used to be built with `Keys.hmacShaKeyFor(byte[])`, which picks the
        // algorithm from the secret's LENGTH — 48 bytes gives HS384. The token was still
        // valid, and every test that only checked "the token verifies" passed. Only a test
        // that reads the JOSE HEADER sees it.
        String token = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD))).get("accessToken").asText();

        String header = new String(Base64.getUrlDecoder().decode(token.split("\\.")[0]));

        assertThat(header)
                .as("the spec names HS256, and an algorithm chosen by the length of a "
                        + "password-shaped secret is an algorithm the operator does not "
                        + "control — rotating the secret to a different length would "
                        + "silently change it and every outstanding token would stop "
                        + "verifying. The header was: " + header)
                .contains("\"alg\":\"HS256\"")
                .doesNotContain("HS384")
                .doesNotContain("HS512");
    }

    @Test
    @DisplayName("a wrong password is 401 — not 500")
    void aWrongPasswordIsUnauthorized() throws Exception {
        // THIS IS THE REGRESSION GUARD FOR THE OTHER REAL DEFECT.
        //
        // The auth exceptions extended RuntimeException, not Spring's AuthenticationException,
        // so they fell through the gateway's advice to the catch-all Exception handler and
        // came back as a 500. A 500 says "the platform is broken"; a 401 says "your
        // password is wrong". The unit test could not catch it — the unit test asserted the
        // service THREW, and the status code is the DISPATCHER's job.
        ResponseEntity<String> response = post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, "the-wrong-password"));

        assertThat(response.getStatusCode())
                .as("a wrong password is a 401. A 500 here says the platform is broken, "
                        + "pages an operator, and tells the caller nothing about what to fix. "
                        + "The body was: " + response.getBody())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(errorCodeOf(response))
                .isEqualTo("auth.invalid_credentials");
    }

    @Test
    @DisplayName("an unknown email is refused with the SAME answer as a wrong password")
    void anUnknownEmailIsRefusedIdentically() throws Exception {
        ResponseEntity<String> unknown = post("/api/v1/auth/login",
                loginBody(TENANT, "nobody@bank.test", PASSWORD));

        ResponseEntity<String> wrong = post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, "the-wrong-password"));

        assertThat(unknown.getStatusCode()).isEqualTo(wrong.getStatusCode());
        assertThat(errorCodeOf(unknown)).isEqualTo(errorCodeOf(wrong));

        // The bodies must not differ in any way the caller can measure — not the code, not
        // the message. If they did, the endpoint would be an account enumeration oracle.
        //
        // THE CORRELATION ID IS EXCLUDED, AND THAT IS THE POINT.
        //
        // Every response carries a `requestId`, and it is DIFFERENT on every request — it
        // is the id of THIS request, not a property of the failure. A caller who saw the
        // same requestId twice would learn that the two requests were the same request,
        // which is nothing. So the assertion compares the bodies with that node removed.
        //
        // Comparing the raw bodies would be a test that fails for the WRONG reason: it
        // would be asserting that two separate HTTP requests produce byte-identical
        // responses, which is false for every correlation-id-carrying envelope and has
        // nothing to do with the enumeration property being tested here.
        assertThat(bodyWithoutRequestId(unknown))
                .as("the bodies must be identical once the per-request correlation id is "
                        + "removed — a different body for a known address is an account "
                        + "enumeration oracle, and a list of the bank's staff addresses is "
                        + "worth building")
                .isEqualTo(bodyWithoutRequestId(wrong));
    }

    /**
     * The response body with its {@code requestId} node removed.
     *
     * <p>Everything else — the status, the error code, the error message — is compared.
     */
    private JsonNode bodyWithoutRequestId(ResponseEntity<String> response) throws Exception {
        return bodyWithout(response, "requestId");
    }

    /**
     * The response body with one node removed.
     *
     * @param response the response
     * @param node     the node to remove
     * @return the body, without that node
     */
    private JsonNode bodyWithout(ResponseEntity<String> response, String node) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode body =
                (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(response.getBody());
        body.remove(node);
        return body;
    }

    /**
     * The {@code data} node with one field removed, plus the request id removed.
     *
     * <p>The reset token lives INSIDE {@code data}, so removing it from the body would
     * not touch it. This removes it from where it is, and also drops the correlation id
     * — which differs on every request, and is not a property of the failure.
     *
     * @param response the response
     * @param field    the field to remove from {@code data}
     * @return the comparable shape
     */
    private JsonNode dataWithout(ResponseEntity<String> response, String field) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode data =
                (com.fasterxml.jackson.databind.node.ObjectNode) dataOf(response);
        data.remove(field);
        return data;
    }

    @Test
    @DisplayName("a login at the WRONG tenant does not authenticate here")
    void aLoginAtTheWrongTenantDoesNotAuthenticate() throws Exception {
        // The tenant is a CREDENTIAL INPUT. Two different people hold two different
        // addresses, one at each tenant, and a login that names the wrong tenant must
        // fail — otherwise alice at bank A signs in as alice at bank B, and every request
        // afterwards carries the wrong tenant, so the RLS policy evaluates against the
        // wrong tenant.
        ResponseEntity<String> response = post("/api/v1/auth/login",
                loginBody(OTHER_TENANT, EMAIL, PASSWORD));

        // It FAILS — the address belongs to the other tenant, and naming the wrong
        // tenant with the right address is not a valid credential.
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // And the OTHER tenant's own person logs in at THEIR tenant, and the token names
        // it.
        ResponseEntity<String> theirs = post("/api/v1/auth/login",
                loginBody(OTHER_TENANT, OTHER_EMAIL, PASSWORD));

        assertThat(theirs.getStatusCode()).isEqualTo(HttpStatus.OK);

        String token = dataOf(theirs).get("accessToken").asText();
        assertThat(claimOf(token, "clientId")).isEqualTo(OTHER_TENANT.toString());

        // And the token from the FIRST tenant names the first tenant.
        String firstToken = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD))).get("accessToken").asText();
        assertThat(claimOf(firstToken, "clientId")).isEqualTo(TENANT.toString());
    }

    @Test
    @DisplayName("the access token carries the five claims the spec names")
    void theAccessTokenCarriesTheFiveClaims() throws Exception {
        String token = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD))).get("accessToken").asText();

        assertThat(claimOf(token, "sub")).isNotBlank();
        assertThat(claimOf(token, "email")).isEqualTo(EMAIL);
        assertThat(claimOf(token, "clientId")).isEqualTo(TENANT.toString());
        assertThat(claimOf(token, "tokenVersion")).isEqualTo("0");
        assertThat(claimOf(token, "roles")).contains("MAKER");
        assertThat(claimOf(token, "iss")).isEqualTo("ekyc-api");
    }

    // -------------------------------------------------------------------------
    //  The lockout
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a wrong password increments the counter in the DATABASE")
    void aWrongPasswordIncrementsTheCounterInTheDatabase() throws Exception {
        post("/api/v1/auth/login", loginBody(TENANT, EMAIL, "wrong-one"));

        assertThat(failedLoginCount(TENANT, EMAIL)).isEqualTo(1);
    }

    @Test
    @DisplayName("the account locks at the threshold, and a CORRECT password is still 401")
    void theAccountLocksAtTheThreshold() throws Exception {
        // Three failures (the threshold the test context configures).
        post("/api/v1/auth/login", loginBody(TENANT, EMAIL, "wrong-one"));
        post("/api/v1/auth/login", loginBody(TENANT, EMAIL, "wrong-two"));
        post("/api/v1/auth/login", loginBody(TENANT, EMAIL, "wrong-three"));

        assertThat(lockedUntil(TENANT, EMAIL))
                .as("the lock must be IN FORCE — the account is locked now")
                .isNotNull();

        // THE CORRECT PASSWORD IS REFUSED WHILE THE LOCK HOLDS.
        //
        // This is the security property, and it is worth stating why it is a refusal and
        // not a success: a locked account that still accepted the correct password would
        // be a lockout that does not lock out. The attacker's cost per guess would be an
        // Argon2id hash against every account, every fifteen minutes.
        ResponseEntity<String> response = post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("a successful login clears the counter")
    void aSuccessfulLoginClearsTheCounter() throws Exception {
        post("/api/v1/auth/login", loginBody(TENANT, EMAIL, "wrong-one"));
        assertThat(failedLoginCount(TENANT, EMAIL)).isEqualTo(1);

        post("/api/v1/auth/login", loginBody(TENANT, EMAIL, PASSWORD));

        assertThat(failedLoginCount(TENANT, EMAIL)).isZero();
    }

    @Test
    @DisplayName("an expired lock does not lock the account")
    void anExpiredLockDoesNotLockTheAccount() throws Exception {
        // A lock that ended a minute ago. The lockout is TIME-BASED, so it expires on its
        // own with no operator action.
        expireTheLock(TENANT, EMAIL);

        ResponseEntity<String> response = post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // -------------------------------------------------------------------------
    //  The token version — the mechanism that makes a password change immediate
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a password change invalidates the OLD access token IMMEDIATELY")
    void aPasswordChangeInvalidatesTheOldAccessTokenImmediately() throws Exception {
        String oldAccessToken = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD))).get("accessToken").asText();

        // The old token works BEFORE the change.
        assertThat(get("/dashboard/v1/auth/whoami", oldAccessToken).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        ResponseEntity<String> change = post("/dashboard/v1/auth/change-password",
                changePasswordBody(PASSWORD, NEW_PASSWORD), oldAccessToken);

        assertThat(change.getStatusCode()).isEqualTo(HttpStatus.OK);

        // The token version was bumped in the DATABASE.
        assertThat(tokenVersion(TENANT, EMAIL)).isEqualTo(1);

        // AND THE OLD TOKEN IS DEAD — immediately, not when it expires.
        //
        // This is what the token version is FOR. A JWT's authority is its signature and its
        // expiry, so without the version the old token would keep working for up to
        // fifteen minutes after the password changed. The version is what makes it stop.
        ResponseEntity<String> afterChange = get("/dashboard/v1/auth/whoami", oldAccessToken);

        assertThat(afterChange.getStatusCode())
                .as("the old token must stop working the MOMENT the password changes, not "
                        + "when it happens to expire")
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        // And the new password works, producing a token at the NEW version.
        String newToken = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, NEW_PASSWORD))).get("accessToken").asText();
        assertThat(claimOf(newToken, "tokenVersion")).isEqualTo("1");
    }

    @Test
    @DisplayName("a password change with the WRONG current password is 401")
    void aPasswordChangeWithTheWrongCurrentPasswordIsUnauthorized() throws Exception {
        String token = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD))).get("accessToken").asText();

        ResponseEntity<String> response = post("/dashboard/v1/auth/change-password",
                changePasswordBody("not-the-current-password", NEW_PASSWORD), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        // AND THE CODE IS ITS OWN.
        //
        // <p><strong>WHY THIS IS NOT {@code auth.invalid_credentials}.</strong> The rule
        // that makes every LOGIN failure one indistinguishable answer is that the caller
        // must not learn whether an ADDRESS exists. This endpoint's caller already proved
        // who they are — they hold a valid access token for a real account — so "your
        // current password is wrong" tells them nothing they did not already know. And the
        // remedy differs: a revoked token means "sign in again", a wrong current password
        // means "type your old password again".
        assertThat(errorCodeOf(response)).isEqualTo("auth.wrong_current_password");
        // And the password was NOT changed.
        assertThat(tokenVersion(TENANT, EMAIL)).isZero();
    }

    @Test
    @DisplayName("a password change whose CONFIRMATION does not match is 422")
    void aPasswordChangeWithAMismatchedConfirmationIsUnprocessable() throws Exception {
        String token = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD))).get("accessToken").asText();

        // The two fields say different things about the password that was wanted.
        ResponseEntity<String> response = post("/dashboard/v1/auth/change-password",
                changePasswordBody(PASSWORD, NEW_PASSWORD, "a-different-password"), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("auth.password_confirmation_mismatch");
        // AND NOTHING CHANGED — a refused request must not have touched the hash.
        assertThat(tokenVersion(TENANT, EMAIL)).isZero();
    }

    @Test
    @DisplayName("a password change with a WEAK password is 422")
    void aPasswordChangeWithAWeakPasswordIsUnprocessable() throws Exception {
        String token = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD))).get("accessToken").asText();

        ResponseEntity<String> response = post("/dashboard/v1/auth/change-password",
                changePasswordBody(PASSWORD, "short"), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("auth.weak_password");
    }

    // -------------------------------------------------------------------------
    //  Refresh
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a refresh rotates the token — the presented one is revoked")
    void aRefreshRotatesTheToken() throws Exception {
        String refreshToken = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD))).get("refreshToken").asText();

        ResponseEntity<String> refreshed = post("/api/v1/auth/refresh",
                refreshBody(refreshToken));

        assertThat(refreshed.getStatusCode()).isEqualTo(HttpStatus.OK);

        String newRefreshToken = dataOf(refreshed).get("refreshToken").asText();
        assertThat(newRefreshToken).isNotBlank().isNotEqualTo(refreshToken);

        // The OLD token is dead. This is the theft-detection property: a token presented
        // twice means one copy is in somebody else's hands.
        ResponseEntity<String> reuse = post("/api/v1/auth/refresh",
                refreshBody(refreshToken));
        assertThat(reuse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // AND THE NEW ONE IS ALSO DEAD — because presenting the old one is the theft
        // signal, and the theft signal revokes the WHOLE FAMILY.
        ResponseEntity<String> family = post("/api/v1/auth/refresh",
                refreshBody(newRefreshToken));
        assertThat(family.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("a logout revokes the refresh token")
    void aLogoutRevokesTheRefreshToken() throws Exception {
        String refreshToken = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD))).get("refreshToken").asText();

        assertThat(post("/api/v1/auth/logout", logoutBody(refreshToken)).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        assertThat(post("/api/v1/auth/refresh", refreshBody(refreshToken)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("a logout with a token nobody has SUCCEEDS — it must not leak existence")
    void aLogoutWithAnUnknownTokenSucceeds() throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/logout",
                logoutBody("a-token-nobody-has"));

        assertThat(response.getStatusCode())
                .as("a logout that returned an error would tell the caller whether the token "
                        + "existed, and a client that retried a failed logout would be left "
                        + "holding a live token it believes it destroyed")
                .isEqualTo(HttpStatus.OK);
    }

    // -------------------------------------------------------------------------
    //  Forgot password — no account enumeration
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("forgot-password returns the SAME body for a known and an unknown email")
    void forgotPasswordDoesNotEnumerateAccounts() throws Exception {
        ResponseEntity<String> known = post("/api/v1/auth/forgot-password",
                forgotPasswordBody(TENANT, EMAIL));

        ResponseEntity<String> unknown = post("/api/v1/auth/forgot-password",
                forgotPasswordBody(TENANT, "nobody@bank.test"));

        assertThat(known.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.OK);

        // THE BODIES MUST MATCH. Not the status — the BODY. A 200 with a different body is
        // just as good an oracle as a 404.
        //
        // THE `resetToken` NODE IS EXCLUDED, AND THE REASON IS THE SANDBOX FLAG.
        //
        // This test runs with `ekyc.auth.expose-reset-token=true`, which is the SANDBOX
        // setting: the reset token is returned in the body so the flow can be exercised
        // without a mail server. In PRODUCTION the flag is false, the token is never
        // disclosed, and the endpoint cannot tell the caller whether the address exists —
        // the two bodies are identical because neither carries a token.
        //
        // So the sandbox bodies differ in exactly one node, and that node is the
        // disclosure the sandbox deliberately makes. The property being tested — "the
        // response does not reveal whether the account exists" — is a property of the
        // PRODUCTION response, so it is asserted on the production shape: the bodies with
        // the disclosure removed.
        //
        // Asserting the raw bodies here would be asserting that the sandbox does NOT
        // disclose the token, which is false by design and would be a test that fails for
        // the right reason in the wrong place.
        assertThat(dataWithout(known, "resetToken"))
                .as("the bodies must be identical once the sandbox-only reset token is "
                        + "removed — a different body for a known address is an account "
                        + "enumeration oracle, and a list of the bank's staff addresses is "
                        + "worth building")
                .isEqualTo(dataWithout(unknown, "resetToken"));

        // AND THE DISCLOSURE ITSELF IS THE SANDBOX'S, NOT THE ENDPOINT'S.
        //
        // The known address got a token; the unknown one did not. In production neither
        // would, and both bodies would be the same. This assertion documents that the
        // difference the sandbox introduces is the token and nothing else.
        assertThat(dataOf(known).has("resetToken")).isTrue();
        assertThat(dataOf(unknown).has("resetToken")).isFalse();
    }

    @Test
    @DisplayName("a reset token is single-use")
    void aResetTokenIsSingleUse() throws Exception {
        String resetToken = dataOf(post("/api/v1/auth/forgot-password",
                forgotPasswordBody(TENANT, EMAIL))).get("resetToken").asText();

        ResponseEntity<String> first = post("/api/v1/auth/reset-password",
                resetPasswordBody(resetToken, NEW_PASSWORD));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);

        // The SAME token a second time. It is already used, so it must be refused.
        ResponseEntity<String> second = post("/api/v1/auth/reset-password",
                resetPasswordBody(resetToken, "yet-another-long-password"));
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // And the password really did change.
        assertThat(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, NEW_PASSWORD)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("a reset invalidates the outstanding access tokens")
    void aResetInvalidatesTheOutstandingAccessTokens() throws Exception {
        String accessToken = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD))).get("accessToken").asText();

        String resetToken = dataOf(post("/api/v1/auth/forgot-password",
                forgotPasswordBody(TENANT, EMAIL))).get("resetToken").asText();

        post("/api/v1/auth/reset-password", resetPasswordBody(resetToken, NEW_PASSWORD));

        assertThat(get("/dashboard/v1/auth/whoami", accessToken).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // -------------------------------------------------------------------------
    //  Invitations
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("accept-invite creates the user with the named role")
    void acceptInviteCreatesTheUserWithTheNamedRole() throws Exception {
        String invitationToken = issueInvitation(TENANT, "invitee@bank.test", "CHECKER");

        ResponseEntity<String> response = post("/api/v1/auth/accept-invite",
                acceptInviteBody(invitationToken, NEW_PASSWORD));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        // The user exists, with the role the invitation named.
        assertThat(roleOf(TENANT, "invitee@bank.test")).isEqualTo("CHECKER");

        // And they can log in with the password THEY chose — and they are NOT forced to
        // change it, because they chose it.
        ResponseEntity<String> login = post("/api/v1/auth/login",
                loginBody(TENANT, "invitee@bank.test", NEW_PASSWORD));
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dataOf(login).get("mustChangePassword").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("an invitation is single-use")
    void anInvitationIsSingleUse() throws Exception {
        String invitationToken = issueInvitation(TENANT, "invitee2@bank.test", "MAKER");

        assertThat(post("/api/v1/auth/accept-invite",
                acceptInviteBody(invitationToken, NEW_PASSWORD)).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        assertThat(post("/api/v1/auth/accept-invite",
                acceptInviteBody(invitationToken, "yet-another-long-password"))
                .getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // -------------------------------------------------------------------------
    //  The forced password change
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a user who must change their password is refused on a dashboard route")
    void aUserWhoMustChangeTheirPasswordIsRefusedOnADashboardRoute() throws Exception {
        String token = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, "mustchange@bank.test", PASSWORD))).get("accessToken").asText();

        assertThat(dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, "mustchange@bank.test", PASSWORD)))
                .get("mustChangePassword").asBoolean())
                .isTrue();

        ResponseEntity<String> response = get("/dashboard/v1/auth/whoami", token);

        assertThat(response.getStatusCode())
                .as("the token is VALID — it is the ACCOUNT that is not ready. A 401 here "
                        + "would say 'sign in again', and the sign-in route is the one route "
                        + "they are allowed to reach, so the user would loop forever")
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(errorCodeOf(response)).isEqualTo("auth.password_change_required");
    }

    @Test
    @DisplayName("a user who must change their password CAN reach the change-password route")
    void aUserWhoMustChangeTheirPasswordCanReachTheChangePasswordRoute() throws Exception {
        String token = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, "mustchange@bank.test", PASSWORD))).get("accessToken").asText();

        ResponseEntity<String> response = post("/dashboard/v1/auth/change-password",
                changePasswordBody(PASSWORD, NEW_PASSWORD), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        // And the flag is cleared, so they can use the dashboard now.
        assertThat(mustChangePassword(TENANT, "mustchange@bank.test")).isFalse();

        String newToken = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, "mustchange@bank.test", NEW_PASSWORD)))
                .get("accessToken").asText();

        assertThat(get("/dashboard/v1/auth/whoami", newToken).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    // -------------------------------------------------------------------------
    //  The API key exemption
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the auth routes are reachable with NO API key")
    void theAuthRoutesAreReachableWithNoApiKey() throws Exception {
        // WITHOUT THE EXEMPTION THIS IS A DEADLOCK: the API key filter covers /api/v1/**,
        // so logging in would require a machine credential to obtain a human one.
        ResponseEntity<String> response = post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("the dashboard change-password route needs NO API key either")
    void theDashboardChangePasswordRouteNeedsNoApiKey() throws Exception {
        String token = dataOf(post("/api/v1/auth/login",
                loginBody(TENANT, EMAIL, PASSWORD))).get("accessToken").asText();

        ResponseEntity<String> response = post("/dashboard/v1/auth/change-password",
                changePasswordBody(PASSWORD, NEW_PASSWORD), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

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

    private String refreshBody(String refreshToken) {
        return """
                {"refreshToken":"%s"}
                """.formatted(refreshToken);
    }

    private String logoutBody(String refreshToken) {
        return """
                {"refreshToken":"%s"}
                """.formatted(refreshToken);
    }

    /**
     * The change-password body, with the confirmation matching the new password.
     *
     * <p><strong>THE CONFIRMATION IS SENT, AND IT IS SENT AS THE SAME STRING.</strong> The
     * request carries three fields now, and the third is the new password again. This is
     * the honest shape of the request — the endpoint compares the pair, and a body that
     * omitted the confirmation would be a body the endpoint has to treat as a mismatch.
     */
    private String changePasswordBody(String currentPassword, String newPassword) {
        return changePasswordBody(currentPassword, newPassword, newPassword);
    }

    /**
     * The change-password body, with a confirmation that may differ from the new
     * password.
     *
     * @param currentPassword the password as it is now
     * @param newPassword     the password to set
     * @param confirmPassword what the user typed into the confirmation field
     */
    private String changePasswordBody(String currentPassword, String newPassword,
            String confirmPassword) {
        return """
                {"currentPassword":"%s","newPassword":"%s","confirmPassword":"%s"}
                """.formatted(currentPassword, newPassword, confirmPassword);
    }

    private String forgotPasswordBody(UUID clientId, String email) {
        return """
                {"clientId":"%s","email":"%s"}
                """.formatted(clientId, email);
    }

    private String resetPasswordBody(String resetToken, String newPassword) {
        return """
                {"resetToken":"%s","newPassword":"%s"}
                """.formatted(resetToken, newPassword);
    }

    private String acceptInviteBody(String invitationToken, String password) {
        return """
                {"invitationToken":"%s","password":"%s"}
                """.formatted(invitationToken, password);
    }

    /**
     * Issues an invitation directly, the way the client module will.
     *
     * <p>The endpoint does not exist yet — task 4.14 brings the client module. So the
     * invitation is written the way {@code InvitationService.invite} writes it, and the
     * ACCEPTANCE is what is under test.
     */
    private String issueInvitation(UUID clientId, String email, String role) throws SQLException {
        // THE TOKEN MUST BE RANDOM, NOT ZEROES.
        //
        // `new byte[32]` is 32 zero bytes, so every invitation hashed to the SAME value —
        // and `user_invitations.token_hash` is UNIQUE, so the second invitation in a test
        // class failed with "duplicate key value violates unique constraint". That is a
        // FIXTURE bug, not a production bug: the production code hashes a real random
        // token. But it is worth being explicit about, because the alternative is a
        // fixture that only works until the second call.
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        String plaintext = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO auth.user_invitations
                            (client_id, email, role, token_hash, expires_at, created_at,
                             branch_code)
                        VALUES (?, ?, ?, ?, now() + interval '7 days', now(), ?)
                        ON CONFLICT (client_id, email) DO UPDATE
                            SET role = EXCLUDED.role,
                                token_hash = EXCLUDED.token_hash,
                                expires_at = EXCLUDED.expires_at,
                                accepted_at = NULL,
                                branch_code = EXCLUDED.branch_code
                        """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.setString(3, role);
            statement.setString(4, AuthService.hashToken(plaintext));
            // THE BRANCH, AND ONLY FOR THE ROLES THAT HAVE ONE.
            //
            // The invitation table's CHECK ties the branch to the role: a maker or a
            // checker MUST name one, an administrator must NOT. And the acceptance
            // REFUSES an invitation whose branch has closed in the meantime — so the
            // branch has to be a real one, at a real tenant, that is still open.
            statement.setString(5, "MAKER".equals(role) || "CHECKER".equals(role)
                    ? BRANCH : null);
            statement.executeUpdate();
        }

        return plaintext;
    }

    /**
     * The {@code data} node of the response envelope.
     */
    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }

    /**
     * The {@code error.code} of the response envelope.
     */
    private String errorCodeOf(ResponseEntity<String> response) throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("code").asText();
    }

    /**
     * Reads one claim out of a JWT, WITHOUT verifying the signature.
     *
     * <p>This is a test helper, and the distinction matters: the production code verifies
     * the signature. Here the token was just minted by the service under test, so the
     * signature is not what is being asserted — the CLAIM is.
     */
    private String claimOf(String token, String claim) throws Exception {
        String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
        JsonNode node = json.readTree(payload).get(claim);
        return node == null ? null : node.isArray()
                ? node.toString()
                : node.asText();
    }

    private int failedLoginCount(UUID clientId, String email) throws SQLException {
        return queryInt("""
                SELECT failed_login_count FROM auth.users
                WHERE client_id = ? AND email = ?
                """, clientId, email);
    }

    private int tokenVersion(UUID clientId, String email) throws SQLException {
        return queryInt("""
                SELECT token_version FROM auth.users
                WHERE client_id = ? AND email = ?
                """, clientId, email);
    }

    private boolean mustChangePassword(UUID clientId, String email) throws SQLException {
        return queryBoolean("""
                SELECT must_change_password FROM auth.users
                WHERE client_id = ? AND email = ?
                """, clientId, email);
    }

    private String roleOf(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        SELECT r.role FROM auth.user_roles r
                        JOIN auth.users u ON u.id = r.user_id
                        WHERE r.client_id = ? AND u.email = ?
                        """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getString(1) : null;
            }
        }
    }

    private java.time.Instant lockedUntil(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        SELECT locked_until FROM auth.users
                        WHERE client_id = ? AND email = ?
                        """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return null;
                }
                java.sql.Timestamp timestamp = resultSet.getTimestamp(1);
                return timestamp == null ? null : timestamp.toInstant();
            }
        }
    }

    private void expireTheLock(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        UPDATE auth.users SET locked_until = now() - interval '1 minute'
                        WHERE client_id = ? AND email = ?
                        """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.executeUpdate();
        }
    }

    private int queryInt(String sql, UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getInt(1) : -1;
            }
        }
    }

    private boolean queryBoolean(String sql, UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() && resultSet.getBoolean(1);
            }
        }
    }

    // -------------------------------------------------------------------------
    //  The probe
    // -------------------------------------------------------------------------

    /**
     * A dashboard route that echoes back who the caller is.
     *
     * <p><strong>WHY THE TEST BRINGS ITS OWN ROUTE.</strong> The application has no
     * "who am I" endpoint, and one is not this task's to build. But the assertions here
     * need a route that REQUIRES a valid staff token, so that a token can be proven to
     * work — and, more importantly, so that a token can be proven to STOP working the
     * moment the password changes.
     *
     * <p>A login endpoint cannot prove either: it takes a password, not a token. So the
     * probe exists to be the thing the token is presented to.
     *
     * <p>It is on {@code /dashboard/v1/**}, so the JWT filter guards it — and the forced
     * password change filter sits in front of it, which is what lets the test observe the
     * 403 that filter writes.
     */
    @RestController
    static class ProbeController {

        @GetMapping("/dashboard/v1/auth/whoami")
        public String whoami() {
            Authentication authentication =
                    SecurityContextHolder.getContext().getAuthentication();
            return authentication == null ? "anonymous" : String.valueOf(authentication.getName());
        }
    }

    @TestConfiguration
    static class ProbeConfiguration {

        @Bean
        ProbeController probeController() {
            return new ProbeController();
        }
    }
}
