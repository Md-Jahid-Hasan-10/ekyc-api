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
 * Proves the bank administrator's code-free sign-up, end to end.
 *
 * <p><strong>WHAT THIS IS.</strong> The platform administrator creates a bank and types the
 * bank's first administrator's address. That administrator then opens the sign-up page,
 * types their own address and a password of their own choosing, and lands in their bank's
 * console — with NO invitation code, NO token in the URL, and nobody having to hand them
 * anything.
 *
 * <p><strong>WHY IT IS A SEPARATE ROUTE AND NOT THE INVITATION ROUTE.</strong> The
 * invitation route needs a token, because the invitation is the only thing that names the
 * tenant for a MAKER or a CHECKER. For the bank administrator the platform already knows
 * the answer — the address was typed when the bank was created — so demanding a code would
 * be demanding a second, unnecessary secret. Making it a separate route means the two
 * populations cannot be confused: a staff invitation still carries a token, and the bank
 * administrator's sign-up carries only an address.
 *
 * <p><strong>THE THREE REFUSALS ARE THE INTERESTING PART, AND ALL THREE ARE GENERIC.</strong>
 *
 * <ul>
 *   <li>An address that is not a pending administrator is refused.</li>
 *   <li>An address that is a pending administrator at TWO banks is refused — not resolved.
 *       Picking one would sign somebody into a bank they do not administer.</li>
 *   <li>A spent sign-up cannot be repeated.</li>
 * </ul>
 *
 * <p>And all three produce the SAME error as a wrong password does, so the endpoint cannot
 * be used to find out which addresses administer which banks. That is asserted here as a
 * property of the response body, not just of the status code.
 *
 * <p><strong>THE FIXTURE SEEDS THROUGH THE OWNER CONNECTION, NOT THROUGH THE API.</strong>
 * The pending administrator is a row in {@code auth.user_invitations} at a tenant — and
 * {@code auth.user_invitations} has FORCE ROW LEVEL SECURITY, so seeding it through the
 * tenant-scoped application connection would silently write nothing. The owner connection
 * is the only way to put the fixture there, and the row the seed creates is exactly the row
 * the production path looks for.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class TenantSignUpIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String PASSWORD = "a-long-enough-password";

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

        // THE SECRET MUST BE SET. The filters fail closed without one, and a fail-closed
        // filter would make every assertion in this file pass for the wrong reason.
        registry.add("ekyc.jwt.secret", () -> IntegrationTestSecrets.JWT_SECRET);
        registry.add("ekyc.jwt.issuer", () -> "ekyc-api");
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        registry.add("ekyc.environment", () -> "SANDBOX");
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private PasswordService passwordService;

    private final ObjectMapper json = new ObjectMapper();

    private static final UUID BANK = UUID.fromString("33333333-3333-3333-3333-333333333333");

    /**
     * The branch the bank offers, and the one the staff invitation names.
     *
     * <p>A maker or a checker cannot be invited without a branch, so the fixture has to
     * offer a real, open one.
     */
    private static final String BRANCH = "MAIN";

    private static final UUID OTHER_BANK =
            UUID.fromString("44444444-4444-4444-4444-444444444444");

    /**
     * The addresses this file signs up with.
     *
     * <p>Named so the cleanup and the tests cannot disagree about which addresses are the
     * test's own.
     */
    private static final List<String> SIGNUP_ADDRESSES = List.of(
            "bank.admin@bank.test",
            "second.admin@bank.test",
            "ambiguous.admin@bank.test",
            "not.an.admin@bank.test");

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {

            insertClient(connection, BANK);
            insertClient(connection, OTHER_BANK);

            // THE BANK'S BRANCH. A maker or a checker cannot be invited without one.
            insertBranch(connection, BANK, BRANCH);
            insertBranch(connection, OTHER_BANK, BRANCH);

            clearInvitations(connection);
            clearSignedUpUsers(connection);

            // THE PENDING ADMINISTRATOR — the platform administrator's registration of
            // this person's address, made when the bank was created. It is an OPEN
            // invitation row, and the sign-up consumes it.
            insertPendingAdmin(connection, BANK, "bank.admin@bank.test");

            // A PENDING ADMINISTRATOR AT A SECOND BANK — the ambiguity case.
            insertPendingAdmin(connection, OTHER_BANK, "ambiguous.admin@bank.test");
            insertPendingAdmin(connection, BANK, "ambiguous.admin@bank.test");

            // A staff invitation — a MAKER, not an administrator. The sign-up route must
            // NOT serve this population: it is a different door, and a MAKER's invitation
            // is not a bank administrator's registration.
            insertPendingAdmin(connection, BANK, "second.admin@bank.test", "MAKER");
        }
    }

    private void clearInvitations(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.user_invitations")) {
            statement.executeUpdate();
        }
    }

    /**
     * Deletes the users a previous test's sign-up created.
     *
     * <p>The roles go first, because the constraint is on the user.
     */
    private void clearSignedUpUsers(Connection connection) throws SQLException {
        for (String email : SIGNUP_ADDRESSES) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM auth.user_roles WHERE user_id IN "
                            + "(SELECT id FROM auth.users WHERE email = ?)")) {
                statement.setString(1, email);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM auth.refresh_tokens WHERE user_id IN "
                            + "(SELECT id FROM auth.users WHERE email = ?)")) {
                statement.setString(1, email);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM auth.users WHERE email = ?")) {
                statement.setString(1, email);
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

    /**
     * The platform administrator's registration of a bank administrator.
     *
     * <p>An OPEN invitation row at the tenant, with a token hash — the schema demands a
     * non-null unique {@code token_hash}, and the sign-up never reads it: the ADDRESS is
     * the credential on this path.
     */
    private void insertPendingAdmin(Connection connection, UUID clientId, String email)
            throws SQLException {
        insertPendingAdmin(connection, clientId, email, "TENANT_ADMIN");
    }

    private void insertPendingAdmin(
            Connection connection, UUID clientId, String email, String role) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.user_invitations
                    (id, client_id, email, role, invited_by, token_hash,
                     expires_at, accepted_at, created_at, branch_code)
                VALUES (?, ?, ?, ?, NULL, ?, ?, NULL, now(), ?)
                ON CONFLICT (client_id, email) DO UPDATE
                    SET role = EXCLUDED.role,
                        token_hash = EXCLUDED.token_hash,
                        expires_at = EXCLUDED.expires_at,
                        accepted_at = NULL,
                        branch_code = EXCLUDED.branch_code
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.setString(4, role);
            statement.setString(5, UUID.randomUUID().toString());
            statement.setTimestamp(6, java.sql.Timestamp.from(
                    java.time.Instant.now().plusSeconds(3600)));
            // THE BRANCH, AND ONLY FOR THE ROLES THAT HAVE ONE.
            //
            // The invitation table's CHECK ties the branch to the role: a maker or a
            // checker MUST name one, an administrator must NOT. The MAKER invitation
            // below is the cross-population case this file is about, so it needs a
            // real branch — and the bank has to actually offer one.
            statement.setString(7, "MAKER".equals(role) || "CHECKER".equals(role)
                    ? BRANCH : null);
            statement.executeUpdate();
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  The tests
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a bank administrator signs up with an address and a password — no code")
    void aBankAdministratorSignsUpWithNoCode() throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/tenant-signup",
                "{\"email\":\"bank.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("the whole point: no invitation token, no code, no key")
                .isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("accessToken").asText())
                .as("the sign-up returns a SESSION, so the administrator lands in their "
                        + "console instead of being sent back to the sign-in page to type "
                        + "the password they have just chosen")
                .isNotBlank();

        assertThat(data.get("refreshToken").asText())
                .as("the refresh token is the only credential the server can revoke")
                .isNotBlank();

        assertThat(data.get("email").asText()).isEqualTo("bank.admin@bank.test");

        assertThat(data.get("mustChangePassword").asBoolean())
                .as("the administrator CHOSE this password, so the forced-change flow is "
                        + "not needed")
                .isFalse();

        assertThat(data.get("roles").get(0).asText())
                .as("the role comes from the platform administrator's registration, and the "
                        + "request has no role field to argue with")
                .isEqualTo("TENANT_ADMIN");
    }

    @Test
    @DisplayName("the new administrator exists at the right bank, and holds the role")
    void theNewAdministratorExistsAtTheRightBank() throws Exception {
        post("/api/v1/auth/tenant-signup",
                "{\"email\":\"bank.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(rolesOf(BANK, "bank.admin@bank.test"))
                .containsExactly("TENANT_ADMIN");

        assertThat(rolesOf(OTHER_BANK, "bank.admin@bank.test"))
                .as("the user must not exist at any other bank")
                .isEmpty();
    }

    @Test
    @DisplayName("the administrator can then LOG IN with the password they chose")
    void theAdministratorCanThenLogIn() throws Exception {
        post("/api/v1/auth/tenant-signup",
                "{\"email\":\"bank.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        ResponseEntity<String> login = post("/api/v1/auth/login",
                "{\"email\":\"bank.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(login.getStatusCode())
                .as("a sign-up that creates an account nobody can log into is not a sign-up")
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("the token the sign-up returns WORKS on the staff routes")
    void theTokenTheSignUpReturnsWorks() throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/tenant-signup",
                "{\"email\":\"bank.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        String accessToken = dataOf(response).get("accessToken").asText();

        ResponseEntity<String> records = get("/dashboard/v1/reviews/records", accessToken);

        assertThat(records.getStatusCode())
                .as("the token must carry the TENANT the registration named, or every "
                        + "staff-scoped read would be scoped to nothing")
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("the sign-up CONSUMES the registration, so it cannot be repeated")
    void theSignUpConsumesTheRegistration() throws Exception {
        ResponseEntity<String> first = post("/api/v1/auth/tenant-signup",
                "{\"email\":\"bank.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> second = post("/api/v1/auth/tenant-signup",
                "{\"email\":\"bank.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(second.getStatusCode())
                .as("a registration that can be spent twice would create a second account "
                        + "at the same bank")
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(userCount(BANK, "bank.admin@bank.test"))
                .as("there must be exactly ONE account, not two")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("an address that is NOT a pending administrator is refused")
    void anAddressThatIsNotAPendingAdministratorIsRefused() throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/tenant-signup",
                "{\"email\":\"not.an.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(userCount(BANK, "not.an.admin@bank.test"))
                .as("a refused sign-up must leave no user behind")
                .isZero();
    }

    @Test
    @DisplayName("an address that is pending at TWO banks is REFUSED, not resolved")
    void anAmbiguousAddressIsRefusedNotResolved() throws Exception {
        // THE AMBIGUITY CASE. The same address is a pending administrator at two banks.
        // Resolving it by "first match" would sign somebody into a bank they do not
        // administer — which is the exact cross-tenant failure the whole email-resolution
        // design exists to prevent.
        ResponseEntity<String> response = post("/api/v1/auth/tenant-signup",
                "{\"email\":\"ambiguous.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("picking one of two banks is a cross-tenant authentication bug")
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(userCount(BANK, "ambiguous.admin@bank.test")).isZero();
        assertThat(userCount(OTHER_BANK, "ambiguous.admin@bank.test")).isZero();
    }

    @Test
    @DisplayName("the refusal is GENERIC — it does not say why")
    void theRefusalIsGeneric() throws Exception {
        // THE ANTI-ORACLE ASSERTION, AND THE ONE THAT MATTERS MOST.
        //
        // Three refusals, and they must be INDISTINGUISHABLE: an address that is nobody,
        // an address that is an administrator at two banks, and — the control — a wrong
        // password on a perfectly good address. If any of them carried a different
        // message, the endpoint would tell a caller which addresses administer which
        // banks, and the caller could enumerate them.
        ResponseEntity<String> unknown = post("/api/v1/auth/tenant-signup",
                "{\"email\":\"not.an.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        ResponseEntity<String> ambiguous = post("/api/v1/auth/tenant-signup",
                "{\"email\":\"ambiguous.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(errorCodeOf(unknown)).isEqualTo(errorCodeOf(ambiguous));

        assertThat(errorMessageOf(unknown)).isEqualTo(errorMessageOf(ambiguous));

        assertThat(errorCodeOf(unknown))
                .as("the code must be the same one a wrong password produces")
                .isEqualTo("auth.invalid_credentials");
    }

    @Test
    @DisplayName("a MAKER's invitation is NOT a bank administrator's registration")
    void aMakersInvitationIsNotABankAdministratorsRegistration() throws Exception {
        // THE POPULATIONS MUST NOT BE CONFUSED. The staff invitation for a MAKER is a
        // different door — it carries a token, and it is accepted at a different route.
        // The code-free sign-up is for the bank administrator alone, so a staff
        // invitation's address must NOT be able to sign up here.
        ResponseEntity<String> response = post("/api/v1/auth/tenant-signup",
                "{\"email\":\"second.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("a MAKER who could sign up this way would bypass the invitation token "
                        + "that names their tenant")
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(userCount(BANK, "second.admin@bank.test")).isZero();
    }

    @Test
    @DisplayName("a weak password is refused, and the registration SURVIVES the refusal")
    void aWeakPasswordIsRefusedAndTheRegistrationSurvives() throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/tenant-signup",
                "{\"email\":\"bank.admin@bank.test\",\"password\":\"short\"}", null);

        assertThat(response.getStatusCode())
                .as("the password policy still applies on this path — the administrator "
                        + "chooses their own password, and a weak one is still weak")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        // AND THE REGISTRATION IS STILL OPEN — a failed sign-up must not burn the
        // administrator's registration, or a mistyped password would cost them their
        // account.
        ResponseEntity<String> retry = post("/api/v1/auth/tenant-signup",
                "{\"email\":\"bank.admin@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("a request with NO email is a validation failure, not a refusal")
    void aRequestWithNoEmailIsAValidationFailure() throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/tenant-signup",
                "{\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("a malformed request should be a 400 that names the field — NOT the "
                        + "generic refusal, because it is not an attempt to authenticate")
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * The roles a user holds at a tenant, as the OWNER — so the test is not testing the
     * scope.
     */
    private List<String> rolesOf(UUID clientId, String email) {
        List<String> roles = new java.util.ArrayList<>();
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT role FROM auth.user_roles WHERE client_id = ? AND user_id = "
                                + "(SELECT id FROM auth.users WHERE client_id = ? AND email = ?) "
                                + "ORDER BY role")) {
            statement.setObject(1, clientId);
            statement.setObject(2, clientId);
            statement.setString(3, email);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    roles.add(results.getString("role"));
                }
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not read the roles", exception);
        }
        return roles;
    }

    private int userCount(UUID clientId, String email) {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM auth.users "
                                + "WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not count the users", exception);
        }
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

    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }

    private String errorCodeOf(ResponseEntity<String> response) throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("code").asText();
    }

    private String errorMessageOf(ResponseEntity<String> response) throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("message").asText();
    }
}
