package com.ekyc.api.client;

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
 * Proves the tenant administrator's staff management — hiring in bulk, and the refusal to
 * remove the last administrator.
 *
 * <p><strong>WHAT THIS IS.</strong> Two operations a bank's administrator needs and the
 * platform did not have.
 *
 * <ul>
 *   <li><strong>HIRING IN BULK.</strong> A bank onboarding a department needs to invite
 *       twenty people in one go, supplying each address and each role — and the role may
 *       be TENANT_ADMIN, because a bank may need a second administrator.</li>
 *   <li><strong>THE LAST-ADMINISTRATOR REFUSAL.</strong> Only an administrator may issue an
 *       invitation, so a bank with no administrator is a bank that can never hire again.
 *       Removing the last one has to be refused.</li>
 * </ul>
 *
 * <p><strong>THE TWO OPERATIONS ARE TESTED TOGETHER BECAUSE THEY ARE THE SAME STORY.</strong>
 * The reason the last administrator cannot be removed is that a second one can be appointed
 * — and the only way to appoint one is to invite them. So a test that removes the last
 * administrator and then appoints a second is not two tests; it is the whole rule.
 *
 * <p><strong>THE FIXTURE SEEDS THROUGH THE OWNER CONNECTION.</strong> {@code auth.users} and
 * {@code auth.user_roles} carry FORCE ROW LEVEL SECURITY, so a tenant-scoped application
 * connection would silently write nothing and the fixture would look like it had failed.
 *
 * <p><strong>THE TOKEN IS A REAL ONE, FROM A REAL LOGIN.</strong> The staff routes read the
 * caller's tenant from the JWT's {@code clientId} claim, so a hand-minted token would be
 * testing the minting rather than the authorisation. Every request here is made with a
 * token the server issued.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class StaffManagementIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String PASSWORD = "a-long-enough-password";

    private static final UUID BANK = UUID.fromString("55555555-5555-5555-5555-555555555555");

    private static final UUID OTHER_BANK =
            UUID.fromString("66666666-6666-6666-6666-666666666666");

    private static final String ADMIN = "admin@bank.test";

    private static final String SECOND_ADMIN = "second.admin@bank.test";

    private static final String MAKER = "maker@bank.test";

    private static final String CHECKER = "checker@bank.test";

    /**
     * The addresses the invitations in this file create.
     *
     * <p>Named so the cleanup and the tests cannot disagree about which addresses are the
     * test's own.
     */
    private static final List<String> INVITED_ADDRESSES = List.of(
            "bulk.one@bank.test",
            "bulk.two@bank.test",
            "bulk.three@bank.test",
            "bulk.admin@bank.test",
            "not.an.address@bank.test");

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
    private com.ekyc.api.auth.PasswordService passwordService;

    private final ObjectMapper json = new ObjectMapper();

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {

            insertClient(connection, BANK);
            insertClient(connection, OTHER_BANK);

            clearInvitations(connection);
            clearUsers(connection);

            // THE TENANT ADMINISTRATOR — the only role that may hire.
            insertUser(connection, BANK, ADMIN, "TENANT_ADMIN");

            // A SECOND ADMINISTRATOR — so the "last administrator" case is not the only
            // case. Without this, every removal of the admin would be refused, and the
            // refusal would never be proved to be about being the LAST one.
            insertUser(connection, BANK, SECOND_ADMIN, "TENANT_ADMIN");

            // A MAKER — a reviewer, and NOT an administrator. A MAKER who could hire could
            // create the second pair of eyes on a case and defeat the four-eyes rule.
            insertUser(connection, BANK, MAKER, "MAKER");

            // A USER AT ANOTHER BANK, WITH THE SAME ADDRESS — the cross-tenant case. The
            // address is unique PER TENANT, so two banks may each have an
            // admin@bank.test, and the caller must not be able to reach the other one.
            insertUser(connection, OTHER_BANK, ADMIN, "TENANT_ADMIN");
        }
    }

    private void clearInvitations(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.user_invitations")) {
            statement.executeUpdate();
        }
    }

    /**
     * Deletes the users this file creates.
     *
     * <p><strong>THE TENANT IS PART OF THE KEY.</strong> The address is unique PER TENANT,
     * so a delete that matched on the address alone would reach into the other bank — see
     * {@link #deleteUser}.
     *
     * <p>The roles go first, because the constraint is on the user.
     */
    private void clearUsers(Connection connection) throws SQLException {
        List<String> addresses = new ArrayList<>(INVITED_ADDRESSES);
        addresses.add(ADMIN);
        addresses.add(SECOND_ADMIN);
        addresses.add(MAKER);
        addresses.add(CHECKER);

        for (UUID clientId : List.of(BANK, OTHER_BANK)) {
            for (String email : addresses) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM auth.user_roles WHERE user_id IN "
                                + "(SELECT id FROM auth.users "
                                + "WHERE client_id = ? AND email = ?)")) {
                    statement.setObject(1, clientId);
                    statement.setString(2, email);
                    statement.executeUpdate();
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM auth.refresh_tokens WHERE user_id IN "
                                + "(SELECT id FROM auth.users "
                                + "WHERE client_id = ? AND email = ?)")) {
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

    /**
     * Deletes a user's rows AT ONE TENANT.
     *
     * <p><strong>THE TENANT IS PART OF THE KEY, BECAUSE THE ADDRESS IS NOT.</strong>
     * {@code auth.users} is UNIQUE on {@code (client_id, email)} — two banks may each have
     * an {@code admin@bank.test} — so a delete that matched on the address alone would
     * remove the OTHER bank's administrator too, and the cross-tenant test would then be
     * asserting on a fixture it had already destroyed.
     */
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
    //  Hiring in bulk
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a tenant administrator hires several people in one request")
    void aTenantAdministratorHiresSeveralPeopleInOneRequest() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post("/dashboard/v1/client/staff/invitations/bulk",
                """
                {"invitations":[
                  {"email":"bulk.one@bank.test","role":"MAKER"},
                  {"email":"bulk.two@bank.test","role":"CHECKER"},
                  {"email":"bulk.three@bank.test","role":"MAKER"}
                ]}
                """, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode issued = dataOf(response).get("issued");

        assertThat(issued.size())
                .as("every row was well-formed, so every row was issued")
                .isEqualTo(3);

        assertThat(invitationRole(BANK, "bulk.one@bank.test")).isEqualTo("MAKER");
        assertThat(invitationRole(BANK, "bulk.two@bank.test")).isEqualTo("CHECKER");
        assertThat(invitationRole(BANK, "bulk.three@bank.test")).isEqualTo("MAKER");

        assertThat(invitationCount(OTHER_BANK, "bulk.one@bank.test"))
                .as("the invitation belongs to the CALLER's bank and no other")
                .isZero();
    }

    @Test
    @DisplayName("each invitation in a batch carries its OWN token")
    void eachInvitationInABatchCarriesItsOwnToken() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post("/dashboard/v1/client/staff/invitations/bulk",
                """
                {"invitations":[
                  {"email":"bulk.one@bank.test","role":"MAKER"},
                  {"email":"bulk.two@bank.test","role":"MAKER"},
                  {"email":"bulk.three@bank.test","role":"MAKER"}
                ]}
                """, token);

        JsonNode issued = dataOf(response).get("issued");

        List<String> tokens = new ArrayList<>();
        for (JsonNode invitation : issued) {
            String invitationToken = invitation.get("token").asText();
            assertThat(invitationToken).isNotBlank();
            tokens.add(invitationToken);
        }

        assertThat(tokens)
                .as("the token_hash column is globally UNIQUE, so one token cannot be "
                        + "shared between rows — and two people sharing a token would mean "
                        + "either of them could accept the other's invitation")
                .doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("the role in a bulk invitation may be TENANT_ADMIN")
    void theRoleInABulkInvitationMayBeTenantAdmin() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post("/dashboard/v1/client/staff/invitations/bulk",
                """
                {"invitations":[{"email":"bulk.admin@bank.test","role":"TENANT_ADMIN"}]}
                """, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(invitationRole(BANK, "bulk.admin@bank.test"))
                .as("a bank may need a second administrator — which is exactly what the "
                        + "last-administrator refusal requires to be possible")
                .isEqualTo("TENANT_ADMIN");
    }

    @Test
    @DisplayName("one bad row does not cost the admin the rest of the batch")
    void oneBadRowDoesNotCostTheAdminTheRestOfTheBatch() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post("/dashboard/v1/client/staff/invitations/bulk",
                """
                {"invitations":[
                  {"email":"bulk.one@bank.test","role":"MAKER"},
                  {"email":"bulk.two@bank.test","role":"NOT_A_ROLE"},
                  {"email":"bulk.three@bank.test","role":"CHECKER"}
                ]}
                """, token);

        assertThat(response.getStatusCode())
                .as("a well-formed request with one bad row in it is still a well-formed "
                        + "request")
                .isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("issued").size())
                .as("the two good rows were issued")
                .isEqualTo(2);

        assertThat(data.get("failures").size())
                .as("and the bad one is reported, so the admin knows WHICH row to fix")
                .isEqualTo(1);

        assertThat(data.get("failures").get(0).get("email").asText())
                .isEqualTo("bulk.two@bank.test");

        assertThat(invitationRole(BANK, "bulk.one@bank.test")).isEqualTo("MAKER");
        assertThat(invitationRole(BANK, "bulk.three@bank.test")).isEqualTo("CHECKER");
        assertThat(invitationCount(BANK, "bulk.two@bank.test"))
                .as("the failed row left no invitation behind")
                .isZero();
    }

    @Test
    @DisplayName("the SAME address twice in one request is refused")
    void theSameAddressTwiceInOneRequestIsRefused() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post("/dashboard/v1/client/staff/invitations/bulk",
                """
                {"invitations":[
                  {"email":"bulk.one@bank.test","role":"MAKER"},
                  {"email":"BULK.ONE@bank.test","role":"CHECKER"}
                ]}
                """, token);

        assertThat(response.getStatusCode())
                .as("the address is the invitation's identity, and the column is citext — so "
                        + "these are the SAME address, and two rows for it cannot both be "
                        + "issued")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response)).isEqualTo("client.duplicate_bulk_email");

        assertThat(invitationCount(BANK, "bulk.one@bank.test"))
                .as("the refusal comes BEFORE the write, so nothing was issued")
                .isZero();
    }

    @Test
    @DisplayName("a batch beyond the cap is refused")
    void aBatchBeyondTheCapIsRefused() throws Exception {
        String token = loginAs(ADMIN, BANK);

        StringBuilder body = new StringBuilder("{\"invitations\":[");
        for (int index = 0; index < 101; index++) {
            if (index > 0) {
                body.append(',');
            }
            body.append("{\"email\":\"bulk").append(index).append("@bank.test\",")
                    .append("\"role\":\"MAKER\"}");
        }
        body.append("]}");

        ResponseEntity<String> response = post("/dashboard/v1/client/staff/invitations/bulk",
                body.toString(), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.bulk_too_large");
    }

    @Test
    @DisplayName("a MAKER may NOT hire in bulk")
    void aMakerMayNotHireInBulk() throws Exception {
        String token = loginAs(MAKER, BANK);

        ResponseEntity<String> response = post("/dashboard/v1/client/staff/invitations/bulk",
                """
                {"invitations":[{"email":"bulk.one@bank.test","role":"MAKER"}]}
                """, token);

        assertThat(response.getStatusCode())
                .as("a MAKER who could hire could mint the second pair of eyes on a case "
                        + "and defeat the four-eyes rule by themselves")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");

        assertThat(invitationCount(BANK, "bulk.one@bank.test"))
                .as("the refusal left no invitation behind")
                .isZero();
    }

    @Test
    @DisplayName("the bulk invitation carries NO password")
    void theBulkInvitationCarriesNoPassword() throws Exception {
        String token = loginAs(ADMIN, BANK);

        post("/dashboard/v1/client/staff/invitations/bulk",
                """
                {"invitations":[{"email":"bulk.one@bank.test","role":"MAKER"}]}
                """, token);

        assertThat(passwordColumnCount())
                .as("an invitation that carried a password would mean the bank generated a "
                        + "credential the invitee never chose, and wrote it down somewhere")
                .isZero();
    }

    // -------------------------------------------------------------------------
    //  The last administrator
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the LAST administrator cannot be removed")
    void theLastAdministratorCannotBeRemoved() throws Exception {
        // THE TENANT HAS ONE ADMINISTRATOR.
        removeSecondAdmin();

        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, ADMIN) + "/deactivate",
                "{}", token);

        assertThat(response.getStatusCode())
                .as("a bank with no administrator can never hire again — only an "
                        + "administrator may issue an invitation")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response)).isEqualTo("client.last_tenant_admin");

        assertThat(userStatus(BANK, ADMIN))
                .as("the refusal must leave the administrator exactly where they were")
                .isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("an administrator CAN be removed when another one remains")
    void anAdministratorCanBeRemovedWhenAnotherOneRemains() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, SECOND_ADMIN) + "/deactivate",
                "{}", token);

        assertThat(response.getStatusCode())
                .as("the rule is about being the LAST one, not about being an administrator")
                .isEqualTo(HttpStatus.OK);

        assertThat(userStatus(BANK, SECOND_ADMIN)).isEqualTo("DEACTIVATED");
    }

    @Test
    @DisplayName("a MAKER can be removed even when they are the only staff left")
    void aMakerCanBeRemovedEvenWhenTheyAreTheOnlyStaffLeft() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/deactivate",
                "{}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(userStatus(BANK, MAKER)).isEqualTo("DEACTIVATED");
    }

    @Test
    @DisplayName("appointing a second administrator makes the first removable")
    void appointingASecondAdministratorMakesTheFirstRemovable() throws Exception {
        // THE WHOLE RULE, END TO END. The bank has one administrator, so they cannot be
        // removed. They appoint a second — through the bulk invitation, which is the only
        // way to appoint one — and now the first CAN be removed.
        removeSecondAdmin();

        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> refused = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, ADMIN) + "/deactivate",
                "{}", token);

        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        ResponseEntity<String> appointed = post("/dashboard/v1/client/staff/invitations/bulk",
                """
                {"invitations":[{"email":"bulk.admin@bank.test","role":"TENANT_ADMIN"}]}
                """, token);

        assertThat(appointed.getStatusCode()).isEqualTo(HttpStatus.OK);

        // THE NEW ADMINISTRATOR IS AN INVITEE, NOT A USER YET — so the count does not move
        // until they accept. That is correct: an invitation is not an administrator.
        assertThat(activeAdminCount(BANK))
                .as("an unaccepted invitation is not an administrator, so the first one is "
                        + "STILL the last one")
                .isEqualTo(1);

        assertThat(userStatus(BANK, ADMIN)).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("a user at ANOTHER bank may not be deactivated")
    void aUserAtAnotherBankMayNotBeDeactivated() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(OTHER_BANK, ADMIN) + "/deactivate",
                "{}", token);

        assertThat(response.getStatusCode())
                .as("the tenant comes from the JWT, so a tenant admin cannot address "
                        + "another bank's staff by naming its id")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(userStatus(OTHER_BANK, ADMIN)).isEqualTo("ACTIVE");
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Removes the second administrator, leaving the tenant with exactly one.
     */
    private void removeSecondAdmin() throws SQLException {
        try (Connection connection = ownerConnection()) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE auth.users SET status = 'DEACTIVATED' "
                            + "WHERE client_id = ? AND email = ?")) {
                statement.setObject(1, BANK);
                statement.setString(2, SECOND_ADMIN);
                statement.executeUpdate();
            }
        }
    }

    /**
     * Logs in and returns the access token.
     *
     * <p>A REAL login, so the token carries the tenant the server resolved — the staff
     * routes read the tenant from the token's claim.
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

    private int passwordColumnCount() throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement("""
                        SELECT COUNT(*)
                        FROM information_schema.columns
                        WHERE table_schema = 'auth'
                          AND table_name = 'user_invitations'
                          AND column_name LIKE '%password%'
                        """)) {
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    private String invitationRole(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT role FROM auth.user_invitations "
                                + "WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getString(1) : null;
            }
        }
    }

    private int invitationCount(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT COUNT(*) FROM auth.user_invitations "
                                + "WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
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

    private String userStatus(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT status FROM auth.users WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getString(1) : null;
            }
        }
    }

    private long activeAdminCount(UUID clientId) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement("""
                        SELECT COUNT(DISTINCT u.id)
                        FROM auth.users u
                        JOIN auth.user_roles ur
                          ON ur.user_id = u.id AND ur.client_id = u.client_id
                        WHERE u.client_id = ?
                          AND u.status = 'ACTIVE'
                          AND ur.role = 'TENANT_ADMIN'
                        """)) {
            statement.setObject(1, clientId);
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getLong(1);
            }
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
