package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.Test;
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
import com.ekyc.api.common.RedisTestContainer;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the staff invitation route end to end — the tenant administrator who issues
 * invitations, the reviewer who may not, and the invitee who accepts.
 *
 * <p><strong>WHY THE ROUTE EXISTS.</strong> The invitation SERVICE has existed since task
 * 4.12 and the service-level tests cover it, but there was no HTTP door onto it. Task
 * 10.2 — provisioning the pilot bank's staff — needs one, and an administrator with no way
 * to issue an invitation has no way to onboard a reviewer.
 *
 * <p><strong>WHY THE WHOLE FLOW IS HERE AND NOT JUST THE POST.</strong> An invitation that
 * is issued and never accepted proves very little: the row could be written and the token
 * could be wrong and the invitee could still be unable to log in. So this file goes all the
 * way — invite, accept, log in — and the last test asserts that the invited person can
 * actually act. That is the property the pilot operator cares about, and it is the one a
 * test that stops at the POST would not have measured.
 *
 * <p><strong>THE TOKEN IS A REAL LOGIN, FOR THE SAME REASON IT IS IN THE REVIEW IT.</strong>
 * A hand-minted token would skip the {@code sub}-UUID parsing and the role lookup, and
 * the role lookup IS the mechanism this endpoint is about — the check reads the STORED
 * roles, and a hand-minted token would not exercise it.
 *
 * <p><strong>EVERY BREAK BELOW WAS RUN, AND EVERY ONE WENT RED (D110).</strong>
 *
 * <table>
 *   <caption>The breaks that were run, and what each one turned red.</caption>
 *   <tr><th>The mechanism</th><th>The break</th><th>What went red</th></tr>
 *   <tr><td>only an administrator may invite</td>
 *       <td>the role check removed</td>
 *       <td>{@code aReviewerMayNotInvite} and
 *           {@code aUserWithNoRoleMayNotInvite} — and the administrator's own test stayed
 *           GREEN, which is what makes it a control</td></tr>
 *   <tr><td>the tenant comes from the token</td>
 *       <td>the invitation issued under another tenant</td>
 *       <td>4 tests, including the cross-tenant one</td></tr>
 *   <tr><td>an unknown role is a 422</td>
 *       <td>the unknown-role check removed, falling back to MAKER</td>
 *       <td>{@code anUnknownRoleIsUnprocessable}</td></tr>
 *   <tr><td>the invitation stores no password</td>
 *       <td>a migration adding a {@code temporary_password} column</td>
 *       <td>{@code theInvitationTableHasNoPasswordColumn}</td></tr>
 * </table>
 *
 * <p><strong>ONE BREAK STAYED GREEN, AND IT CHANGED THE TEST.</strong> The first attempt
 * at the password break was to add a {@code password} field to the invitation request
 * record — and the suite stayed GREEN, because a record with no field for a password
 * SILENTLY IGNORES the one the caller sent. Nothing downstream can tell that a password
 * was offered, so no behavioural assertion could ever have caught it (D140).
 *
 * <p>So the guard is asserted where the guard actually is: in the TABLE. The invitation
 * row is what travels to the mail server, to a backup and to a colleague, and the schema
 * has no column for a password — so it cannot hold one however the code is written. The
 * break for THAT is a migration adding a column, and it went red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers

@ExtendWith(RedisTestContainer.Extension.class)
class InvitationControllerIT {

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

    private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OTHER_TENANT =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {

            insertClient(connection, TENANT);
            insertClient(connection, OTHER_TENANT);

            // THE INVITATION ROWS MUST NOT LEAK BETWEEN TESTS.
            //
            // The invitations are for addresses that are NOT seeded as users — they are
            // addresses the tests invite — so the user cleanup below never touches them.
            // And the invitation table has no cascade from anything the seed deletes. So
            // without this, a test would find the invitation a PREVIOUS test issued, and
            // an assertion that "no invitation row was written" would pass for the wrong
            // reason: the row it found is not the one it is talking about.
            clearInvitations(connection);

            // THE TENANT ADMIN — the only role that may invite.
            insertUser(connection, TENANT, "admin@bank.test", "TENANT_ADMIN");

            // A MAKER — a reviewer, and NOT an administrator.
            insertUser(connection, TENANT, "maker@bank.test", "MAKER");

            // A user with no role at all.
            insertUser(connection, TENANT, "norole@bank.test", null);

            // An administrator at ANOTHER tenant — the cross-tenant case.
            insertUser(connection, OTHER_TENANT, "admin@bank.test", "TENANT_ADMIN");
        }
    }

    private void clearInvitations(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.user_invitations")) {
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
    //  The tests
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a tenant administrator may invite, and the invitation names the role")
    void anAdministratorMayInvite() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = post("/dashboard/v1/auth/invitations",
                "{\"email\":\"new.reviewer@bank.test\",\"role\":\"CHECKER\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("email").asText()).isEqualTo("new.reviewer@bank.test");
        assertThat(data.get("role").asText())
                .as("the invitation names the role the invitee will HOLD once they accept")
                .isEqualTo("CHECKER");

        assertThat(data.get("token").asText())
                .as("there is no email provider yet, so the token comes back once")
                .isNotBlank();

        assertThat(data.get("expiresAt").asText())
                .as("the administrator has to be able to say when the invitation dies")
                .isNotBlank();

        // AND THE ROW IS THERE, WITH THE ROLE, AT THE CALLER'S TENANT.
        assertThat(invitationRole(TENANT, "new.reviewer@bank.test")).isEqualTo("CHECKER");
        assertThat(invitationRole(OTHER_TENANT, "new.reviewer@bank.test"))
                .as("the invitation must be at the CALLER's tenant, and nowhere else")
                .isNull();
    }

    @Test
    @DisplayName("a REVIEWER may not invite — an invitation creates a reviewer")
    void aReviewerMayNotInvite() throws Exception {
        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response = post("/dashboard/v1/auth/invitations",
                "{\"email\":\"new.reviewer@bank.test\",\"role\":\"CHECKER\"}", token);

        assertThat(response.getStatusCode())
                .as("a MAKER who could invite could create the second pair of eyes on a case "
                        + "and defeat the four-eyes rule by themselves")
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden_role");

        assertThat(invitationRole(TENANT, "new.reviewer@bank.test"))
                .as("the refused invitation must leave NO row")
                .isNull();
    }

    @Test
    @DisplayName("a user with NO role may not invite")
    void aUserWithNoRoleMayNotInvite() throws Exception {
        String token = tokenFor(TENANT, "norole@bank.test");

        ResponseEntity<String> response = post("/dashboard/v1/auth/invitations",
                "{\"email\":\"new.reviewer@bank.test\",\"role\":\"CHECKER\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(invitationRole(TENANT, "new.reviewer@bank.test")).isNull();
    }

    @Test
    @DisplayName("an invitation with NO staff token is 401")
    void anInvitationWithNoTokenIsUnauthorized() throws Exception {
        ResponseEntity<String> response = post("/dashboard/v1/auth/invitations",
                "{\"email\":\"new.reviewer@bank.test\",\"role\":\"CHECKER\"}", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(invitationRole(TENANT, "new.reviewer@bank.test")).isNull();
    }

    @Test
    @DisplayName("an invitation is issued at the CALLER's tenant, never another one")
    void anInvitationIsIssuedAtTheCallersTenant() throws Exception {
        String token = tokenFor(OTHER_TENANT, "admin@bank.test");

        ResponseEntity<String> response = post("/dashboard/v1/auth/invitations",
                "{\"email\":\"new.reviewer@bank.test\",\"role\":\"CHECKER\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(invitationRole(OTHER_TENANT, "new.reviewer@bank.test"))
                .isEqualTo("CHECKER");
        assertThat(invitationRole(TENANT, "new.reviewer@bank.test"))
                .as("the invitation must NOT appear at the other tenant")
                .isNull();
    }

    @Test
    @DisplayName("an unknown role is a 422 that names the legal values")
    void anUnknownRoleIsUnprocessable() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = post("/dashboard/v1/auth/invitations",
                "{\"email\":\"new.reviewer@bank.test\",\"role\":\"SUPERVISOR\"}", token);

        assertThat(response.getStatusCode())
                .as("the request is well-formed — it is the VALUE that is not one the "
                        + "platform knows")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response)).isEqualTo("auth.unknown_role");

        JsonNode error = json.readTree(response.getBody()).get("error");
        assertThat(error.get("message").asText())
                .as("the caller is told which roles exist")
                .contains("MAKER")
                .contains("CHECKER")
                .contains("TENANT_ADMIN")
                .contains("PLATFORM_ADMIN");

        assertThat(invitationRole(TENANT, "new.reviewer@bank.test")).isNull();
    }

    @Test
    @DisplayName("the request carries NO password field")
    void theRequestCarriesNoPassword() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        // A body with a password. The record has no field for it, so it is IGNORED — and
        // what matters is that no invitation row anywhere holds one.
        ResponseEntity<String> response = post("/dashboard/v1/auth/invitations",
                "{\"email\":\"new.reviewer@bank.test\",\"role\":\"CHECKER\","
                        + "\"password\":\"a-password-the-bank-chose\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        // THE INVITEE SETS THEIR OWN PASSWORD. The accept-invite route is the only place a
        // password is ever chosen, and it is the invitee's.
        String invitationToken = dataOf(response).get("token").asText();

        ResponseEntity<String> accepted = post("/api/v1/auth/accept-invite",
                "{\"invitationToken\":\"" + invitationToken + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);

        // AND THE USER CAN LOG IN WITH THE PASSWORD THEY CHOSE.
        ResponseEntity<String> login = post("/api/v1/auth/login",
                "{\"clientId\":\"" + TENANT + "\","
                        + "\"email\":\"new.reviewer@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("the invitation TABLE has no password column — the schema is the guard")
    void theInvitationTableHasNoPasswordColumn() throws Exception {
        // WHY THIS IS A SCHEMA ASSERTION AND NOT A BEHAVIOURAL ONE.
        //
        // The break that adds a `password` field to the request record stayed GREEN, and
        // the reason is worth recording: a record with no field for it SILENTLY IGNORES
        // the one the caller sent, so nothing downstream can tell that a password was
        // offered. A behavioural test cannot see a mechanism that is enforced by the
        // ABSENCE of something.
        //
        // So the guard is asserted where the guard actually is — in the table. The
        // invitation row is what travels to the mail server, to a backup, to a colleague;
        // if it held a password, that password would be everywhere that row is. The
        // schema has no column for one, so it CANNOT hold one, however the code is
        // written.
        //
        // And this is not a snapshot of the schema as it is today — it is a rule. A
        // column called `password`, `password_hash`, `initial_password` or
        // `temporary_password` would all be the same defect wearing different names, so
        // the assertion is on the NAMES, not on the exact column list.
        java.util.List<String> columns = new java.util.ArrayList<>();

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT column_name FROM information_schema.columns "
                                + "WHERE table_schema = 'auth' "
                                + "AND table_name = 'user_invitations'")) {
            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    columns.add(results.getString("column_name").toLowerCase());
                }
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not read the table's columns", exception);
        }

        assertThat(columns)
                .as("the invitation row travels to the mail server, to a backup and to "
                        + "colleagues — it must not carry a password in any form")
                .noneMatch(column -> column.contains("password"));

        assertThat(columns)
                .as("the invitation carries a TOKEN, and only the hash of it")
                .contains("token_hash");
    }

    @Test
    @DisplayName("the whole flow works — invite, accept, log in, and the role is there")
    void theWholeInvitationFlowWorks() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> invited = post("/dashboard/v1/auth/invitations",
                "{\"email\":\"new.checker@bank.test\",\"role\":\"CHECKER\"}", token);

        assertThat(invited.getStatusCode()).isEqualTo(HttpStatus.OK);

        String invitationToken = dataOf(invited).get("token").asText();

        // THE INVITEE ACCEPTS AND SETS THEIR OWN PASSWORD.
        ResponseEntity<String> accepted = post("/api/v1/auth/accept-invite",
                "{\"invitationToken\":\"" + invitationToken + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);

        // AND LOGS IN.
        ResponseEntity<String> login = post("/api/v1/auth/login",
                "{\"clientId\":\"" + TENANT + "\","
                        + "\"email\":\"new.checker@bank.test\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);

        // AND HOLDS THE ROLE THE INVITATION NAMED.
        assertThat(rolesOf(TENANT, "new.checker@bank.test")).containsExactly("CHECKER");

        // AND THE INVITATION IS SPENT — a second acceptance must not work.
        ResponseEntity<String> second = post("/api/v1/auth/accept-invite",
                "{\"invitationToken\":\"" + invitationToken + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(second.getStatusCode())
                .as("the invitation is single-use")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("an invitation may be REISSUED for the same address")
    void anInvitationMayBeReissued() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> first = post("/dashboard/v1/auth/invitations",
                "{\"email\":\"new.reviewer@bank.test\",\"role\":\"MAKER\"}", token);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);

        // THE SAME ADDRESS, A DIFFERENT ROLE — which is how a bank corrects a mistake.
        ResponseEntity<String> second = post("/dashboard/v1/auth/invitations",
                "{\"email\":\"new.reviewer@bank.test\",\"role\":\"CHECKER\"}", token);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(invitationRole(TENANT, "new.reviewer@bank.test"))
                .as("the reissued invitation carries the NEW role")
                .isEqualTo("CHECKER");

        // AND ONLY ONE INVITATION EXISTS FOR THE ADDRESS.
        assertThat(invitationCount(TENANT, "new.reviewer@bank.test")).isEqualTo(1);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * The role the invitation at a tenant names, or null when there is none.
     */
    private String invitationRole(UUID clientId, String email) {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT role FROM auth.user_invitations "
                                + "WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next()) {
                    return null;
                }
                return results.getString("role");
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not read the invitation", exception);
        }
    }

    private int invitationCount(UUID clientId, String email) {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM auth.user_invitations "
                                + "WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not count the invitations", exception);
        }
    }

    /**
     * The roles a user holds, read as the OWNER so the test is not testing the scope.
     */
    private java.util.List<String> rolesOf(UUID clientId, String email) {
        java.util.List<String> roles = new java.util.ArrayList<>();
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

    /**
     * A real access token, from a real login.
     */
    private String tokenFor(UUID clientId, String email) {
        ResponseEntity<String> response = post("/api/v1/auth/login",
                "{\"clientId\":\"" + clientId + "\","
                        + "\"email\":\"" + email + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException(
                    "could not log " + email + " in: " + response.getStatusCode());
        }

        try {
            return json.readTree(response.getBody()).get("data").get("accessToken").asText();
        } catch (Exception exception) {
            throw new IllegalStateException("could not read the access token", exception);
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

    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }

    private String errorCodeOf(ResponseEntity<String> response) throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("code").asText();
    }
}
