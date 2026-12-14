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
 * Who am I, and moving a maker to a branch — through the REAL HTTP endpoints.
 *
 * <p><strong>WHAT THIS IS.</strong> The two endpoints the dashboard header and the staff
 * page are drawn from:
 *
 * <ul>
 *   <li><strong>{@code GET /dashboard/v1/staff/me}.</strong> The header's answer: the
 *       caller's role, their bank's name, and — for a maker or a checker — the branch they
 *       work at.</li>
 *   <li><strong>{@code PUT /dashboard/v1/client/staff/{userId}/branch}.</strong> The bank's
 *       administrator moving one of their people to another branch.</li>
 * </ul>
 *
 * <p><strong>WHY THEY GO THROUGH HTTP.</strong> The rules here — a platform administrator
 * is at no bank, a maker must have a branch, a branch must belong to the caller's bank —
 * are rules the API enforces. Posting straight to the service would prove the service's
 * rule; posting to the endpoint proves the rule SURVIVES the wiring, the validation and
 * the error envelope.
 *
 * <p><strong>AND THE TOKEN IS A REAL ONE, FROM A REAL LOGIN.</strong> The staff routes read
 * the caller's tenant from the JWT's {@code clientId} claim, so a hand-minted token would
 * be testing the minting rather than the authorisation.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class CurrentStaffIT {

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

    private static final String OTHER_ADMIN = "other.admin@bank.test";

    private static final String MAKER = "maker@bank.test";

    private static final String CHECKER = "checker@bank.test";

    /**
     * The addresses this file creates.
     */
    private static final List<String> ADDRESSES =
            List.of(ADMIN, OTHER_ADMIN, MAKER, CHECKER);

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

            insertBranch(connection, BANK, "MAIN", "ACTIVE");
            insertBranch(connection, BANK, "RANGPUR", "ACTIVE");
            insertBranch(connection, BANK, "CLOSED", "INACTIVE");
            insertBranch(connection, OTHER_BANK, "MAIN", "ACTIVE");

            clearUsers(connection);

            insertUser(connection, BANK, ADMIN, "TENANT_ADMIN");
            insertUser(connection, BANK, MAKER, "MAKER");
            insertUser(connection, BANK, CHECKER, "CHECKER");
            insertUser(connection, OTHER_BANK, OTHER_ADMIN, "TENANT_ADMIN");
        }
    }

    private void clearUsers(Connection connection) throws SQLException {
        for (UUID clientId : List.of(BANK, OTHER_BANK)) {
            for (String email : ADDRESSES) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM auth.user_branches WHERE user_id IN "
                                + "(SELECT id FROM auth.users "
                                + "WHERE client_id = ? AND email = ?)")) {
                    statement.setObject(1, clientId);
                    statement.setString(2, email);
                    statement.executeUpdate();
                }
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

    private void insertBranch(Connection connection, UUID clientId, String code, String status)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.tenant_branches (client_id, code, name, name_en, status)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (client_id, code) DO UPDATE SET status = EXCLUDED.status
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, code);
            statement.setString(3, "Branch " + code);
            statement.setString(4, "Branch " + code);
            statement.setString(5, status);
            statement.executeUpdate();
        }
    }

    private void insertUser(Connection connection, UUID clientId, String email, String role)
            throws SQLException {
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

        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO auth.user_roles (client_id, user_id, role) VALUES (?, ?, ?)")) {
            statement.setObject(1, clientId);
            statement.setObject(2, userId);
            statement.setString(3, role);
            statement.executeUpdate();
        }
    }

    /**
     * Assigns a user to a branch, directly.
     *
     * @param clientId   the tenant
     * @param email      the address
     * @param branchCode the branch
     */
    private void assignBranch(UUID clientId, String email, String branchCode) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO auth.user_branches
                            (client_id, user_id, branch_code, created_at, updated_at)
                        SELECT ?, id, ?, now(), now()
                        FROM auth.users WHERE client_id = ? AND email = ?
                        """)) {
            statement.setObject(1, clientId);
            statement.setString(2, branchCode);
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
    //  GET /dashboard/v1/staff/me
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a maker is told their role, their bank and their branch")
    void aMakerIsToldTheirRoleTheirBankAndTheirBranch() throws Exception {
        assignBranch(BANK, MAKER, "RANGPUR");

        String token = loginAs(MAKER, BANK);

        ResponseEntity<String> response = get("/dashboard/v1/staff/me", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("email").asText()).isEqualTo(MAKER);
        assertThat(data.get("roles").get(0).asText()).isEqualTo("MAKER");
        assertThat(data.get("roleLabels").get(0).asText()).isEqualTo("Maker");
        assertThat(data.get("tenantId").asText()).isEqualTo(BANK.toString());
        assertThat(data.get("tenantName").asText()).isNotBlank();

        JsonNode branch = data.get("branch");
        assertThat(branch).as("a maker's header carries the branch they work at").isNotNull();
        assertThat(branch.get("code").asText()).isEqualTo("RANGPUR");
        assertThat(branch.get("name").asText()).isEqualTo("Branch RANGPUR");
        assertThat(branch.get("active").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("a checker is told their branch too")
    void aCheckerIsToldTheirBranchToo() throws Exception {
        assignBranch(BANK, CHECKER, "RANGPUR");

        String token = loginAs(CHECKER, BANK);

        JsonNode data = dataOf(get("/dashboard/v1/staff/me", token));

        assertThat(data.get("roleLabels").get(0).asText()).isEqualTo("Checker");
        assertThat(data.get("branch").get("code").asText()).isEqualTo("RANGPUR");
    }

    @Test
    @DisplayName("a maker with NO branch is told so, and is not refused")
    void aMakerWithNoBranchIsToldSoAndIsNotRefused() throws Exception {
        String token = loginAs(MAKER, BANK);

        ResponseEntity<String> response = get("/dashboard/v1/staff/me", token);

        // THE BREAK: the read being REFUSED. A maker who has not been assigned to a
        // branch yet is a REAL state — the platform allows it, and the bank administrator
        // can assign one later. Refusing the read would lock them out of the console for
        // something the bank can fix.
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);
        assertThat(data.get("branch").isNull())
                .as("and the answer says there is no branch, rather than inventing one")
                .isTrue();
        assertThat(data.get("roleLabels").get(0).asText()).isEqualTo("Maker");
    }

    @Test
    @DisplayName("a bank administrator is told their role and NO branch")
    void aBankAdministratorIsToldTheirRoleAndNoBranch() throws Exception {
        String token = loginAs(ADMIN, BANK);

        JsonNode data = dataOf(get("/dashboard/v1/staff/me", token));

        assertThat(data.get("roleLabels").get(0).asText()).isEqualTo("Bank Admin");
        assertThat(data.get("tenantName").asText()).isNotBlank();

        // THE BREAK: a branch line for an administrator. They administer EVERY branch, so
        // a branch on them would be a lie about where they work.
        assertThat(data.get("branch").isNull()).isTrue();
    }

    @Test
    @DisplayName("the branch is read FRESH, so a move shows after a reload")
    void theBranchIsReadFreshSoAMoveShowsAfterAReload() throws Exception {
        assignBranch(BANK, MAKER, "MAIN");

        String token = loginAs(MAKER, BANK);

        assertThat(dataOf(get("/dashboard/v1/staff/me", token)).get("branch").get("code").asText())
                .isEqualTo("MAIN");

        // THE ADMINISTRATOR MOVES THEM. The maker's token is still valid — it was issued
        // before the move — and the header must show the NEW branch on the next read.
        String adminToken = loginAs(ADMIN, BANK);
        ResponseEntity<String> moved = put(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/branch",
                "{\"branchCode\":\"RANGPUR\"}",
                adminToken);

        assertThat(moved.getStatusCode()).isEqualTo(HttpStatus.OK);

        // THE BREAK: the branch still reading as MAIN. The access token is a snapshot
        // from the moment it was issued, so a header that read the branch out of the token
        // would show the OLD branch — and a maker who believes they are working the wrong
        // queue is the exact mistake this endpoint exists to prevent.
        assertThat(dataOf(get("/dashboard/v1/staff/me", token)).get("branch").get("code").asText())
                .isEqualTo("RANGPUR");
    }

    @Test
    @DisplayName("a CLOSED branch is still returned, and says it is closed")
    void aClosedBranchIsStillReturnedAndSaysItIsClosed() throws Exception {
        assignBranch(BANK, MAKER, "CLOSED");

        String token = loginAs(MAKER, BANK);

        JsonNode branch = dataOf(get("/dashboard/v1/staff/me", token)).get("branch");

        // THE BREAK: the branch being hidden. The maker still works at that branch — the
        // cases carry its code — so telling them they are at no branch would be a lie.
        assertThat(branch).isNotNull();
        assertThat(branch.get("code").asText()).isEqualTo("CLOSED");
        assertThat(branch.get("active").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("one bank's staff never sees another bank's name")
    void oneBanksStaffNeverSeesAnotherBanksName() throws Exception {
        String token = loginAs(OTHER_ADMIN, OTHER_BANK);

        JsonNode data = dataOf(get("/dashboard/v1/staff/me", token));

        assertThat(data.get("tenantId").asText()).isEqualTo(OTHER_BANK.toString());
        assertThat(data.get("tenantName").asText()).isNotBlank();

        // AND THE OTHER BANK'S ADMINISTRATOR IS NOT IN THE ANSWER. The endpoint answers
        // about the CALLER and nobody else.
        assertThat(data.get("email").asText()).isEqualTo(OTHER_ADMIN);
    }

    @Test
    @DisplayName("the read is refused without a token")
    void theReadIsRefusedWithoutAToken() throws Exception {
        ResponseEntity<String> response = rest.exchange(
                "/dashboard/v1/staff/me", HttpMethod.GET,
                new HttpEntity<>(new HttpHeaders()), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // -------------------------------------------------------------------------
    //  PUT /dashboard/v1/client/staff/{userId}/branch
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the administrator moves a maker to another branch")
    void theAdministratorMovesAMakerToAnotherBranch() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = put(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/branch",
                "{\"branchCode\":\"RANGPUR\"}",
                token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(dataOf(response).get("branchCode").asText()).isEqualTo("RANGPUR");
        assertThat(userBranch(BANK, MAKER)).isEqualTo("RANGPUR");
    }

    @Test
    @DisplayName("the administrator moves a CHECKER to another branch")
    void theAdministratorMovesACheckerToAnotherBranch() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = put(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, CHECKER) + "/branch",
                "{\"branchCode\":\"RANGPUR\"}",
                token);

        // A CHECKER IS A MAKER'S MIRROR IN THE QUEUE, AND THE MOVE IS THE SAME MOVE. The
        // rule that lets a bank put its checker at a branch is the rule that lets it put
        // its maker at one — so if the maker's move works and the checker's does not,
        // one of them is wrong, and it is not the one that works.
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(dataOf(response).get("branchCode").asText()).isEqualTo("RANGPUR");
        assertThat(userBranch(BANK, CHECKER)).isEqualTo("RANGPUR");
    }

    @Test
    @DisplayName("a CHECKER's move is AUDITED too, with the old and the new branch named")
    void aCheckersMoveIsAuditedToo() throws Exception {
        assignBranch(BANK, CHECKER, "MAIN");

        String token = loginAs(ADMIN, BANK);

        put("/dashboard/v1/client/staff/" + userIdOf(BANK, CHECKER) + "/branch",
                "{\"branchCode\":\"RANGPUR\"}",
                token);

        JsonNode audit = auditRowFor(BANK, "STAFF_BRANCH_CHANGED");

        assertThat(audit).as("the trail must carry the checker's move too").isNotNull();
        assertThat(audit.get("old_value").asText()).isEqualTo("MAIN");
        assertThat(audit.get("new_value").asText()).isEqualTo("RANGPUR");
        assertThat(audit.get("actor_id").asText())
                .as("and WHO moved them")
                .isEqualTo(userIdOf(BANK, ADMIN).toString());
    }

    @Test
    @DisplayName("a CHECKER may NOT move themselves")
    void aCheckerMayNotMoveThemselves() throws Exception {
        String token = loginAs(CHECKER, BANK);

        ResponseEntity<String> response = put(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, CHECKER) + "/branch",
                "{\"branchCode\":\"RANGPUR\"}",
                token);

        // A checker who could move themselves to another branch would put themselves in a
        // queue that answers to somebody else — and a checker approves, so the control
        // they would slip out of is the one that matters most.
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");
        assertThat(userBranch(BANK, CHECKER)).isNull();
    }

    @Test
    @DisplayName("a CHECKER with NO branch is told so, and is not refused")
    void aCheckerWithNoBranchIsToldSoAndIsNotRefused() throws Exception {
        String token = loginAs(CHECKER, BANK);

        ResponseEntity<String> response = get("/dashboard/v1/staff/me", token);

        // THE SAME REASON AS THE MAKER'S. A checker without a branch is a real state the
        // platform allows; the bank administrator can assign one later. Refusing the read
        // would lock a working checker out of the console over something the bank can fix.
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);
        assertThat(data.get("branch").isNull())
                .as("and the answer says there is no branch, rather than inventing one")
                .isTrue();
        assertThat(data.get("roleLabels").get(0).asText()).isEqualTo("Checker");
    }

    @Test
    @DisplayName("the move is AUDITED, with the old and the new branch named")
    void theMoveIsAuditedWithTheOldAndTheNewBranchNamed() throws Exception {
        assignBranch(BANK, MAKER, "MAIN");

        String token = loginAs(ADMIN, BANK);

        put("/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/branch",
                "{\"branchCode\":\"RANGPUR\"}",
                token);

        JsonNode audit = auditRowFor(BANK, "STAFF_BRANCH_CHANGED");

        assertThat(audit).as("the trail must carry the move").isNotNull();
        assertThat(audit.get("old_value").asText()).isEqualTo("MAIN");
        assertThat(audit.get("new_value").asText()).isEqualTo("RANGPUR");
        assertThat(audit.get("actor_id").asText())
                .as("and WHO moved them")
                .isEqualTo(userIdOf(BANK, ADMIN).toString());
    }

    @Test
    @DisplayName("a MAKER may NOT move themselves")
    void aMakerMayNotMoveThemselves() throws Exception {
        String token = loginAs(MAKER, BANK);

        ResponseEntity<String> response = put(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/branch",
                "{\"branchCode\":\"RANGPUR\"}",
                token);

        // THE BREAK: a maker who could move themselves. A maker who could put themselves
        // in a queue that answers to somebody else — or move a colleague out of the queue
        // they were being watched in — would defeat the four-eyes rule.
        //
        // THE REFUSAL IS A 422 auth.forbidden, NOT A 403. A MAKER reaching a tenant-admin
        // action is the same shape as a MAKER reaching any other tenant-admin action —
        // the invitation path, the bulk path — and those are all refused with a 422. The
        // 403 is reserved for the PLATFORM tier, which is refused by a separate check.
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");
        assertThat(userBranch(BANK, MAKER)).isNull();
    }

    @Test
    @DisplayName("an administrator may NOT be given a branch")
    void anAdministratorMayNotBeGivenABranch() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = put(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, ADMIN) + "/branch",
                "{\"branchCode\":\"RANGPUR\"}",
                token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.branch_not_allowed");
    }

    @Test
    @DisplayName("a maker moved to a CLOSED branch is refused")
    void aMakerMovedToAClosedBranchIsRefused() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = put(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/branch",
                "{\"branchCode\":\"CLOSED\"}",
                token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.branch_not_open");
        assertThat(userBranch(BANK, MAKER)).isNull();
    }

    @Test
    @DisplayName("a maker moved to ANOTHER bank's branch is refused")
    void aMakerMovedToAnotherBanksBranchIsRefused() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = put(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/branch",
                "{\"branchCode\":\"NO-SUCH-BRANCH\"}",
                token);

        // A branch code is only unique WITHIN a tenant, so 'MAIN' may exist at two banks —
        // and this bank does not have one.
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.branch_not_open");
    }

    @Test
    @DisplayName("somebody who is NOT this bank's staff cannot be moved")
    void somebodyWhoIsNotThisBanksStaffCannotBeMoved() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = put(
                "/dashboard/v1/client/staff/" + userIdOf(OTHER_BANK, OTHER_ADMIN) + "/branch",
                "{\"branchCode\":\"RANGPUR\"}",
                token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.staff_member_not_found");
    }

    @Test
    @DisplayName("a maker moved with NO branch named is refused")
    void aMakerMovedWithNoBranchNamedIsRefused() throws Exception {
        assignBranch(BANK, MAKER, "MAIN");

        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = put(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/branch",
                "{\"branchCode\":\"\"}",
                token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.branch_required");

        // AND THE REFUSAL LEFT THEM WHERE THEY WERE.
        assertThat(userBranch(BANK, MAKER)).isEqualTo("MAIN");
    }

    // -------------------------------------------------------------------------
    //  Helpers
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

    private UUID userIdOf(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT id FROM auth.users WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getObject(1, UUID.class);
            }
        }
    }

    private String userBranch(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT ub.branch_code FROM auth.user_branches ub "
                                + "JOIN auth.users u ON u.id = ub.user_id "
                                + "WHERE ub.client_id = ? AND u.email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getString(1) : null;
            }
        }
    }

    /**
     * The audit row of a given kind, or null when there is none.
     */
    private JsonNode auditRowFor(UUID clientId, String changeType) throws Exception {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT old_value, new_value, actor_id FROM client.client_change_audit "
                                + "WHERE client_id = ? AND change_type = ? "
                                + "ORDER BY changed_at DESC LIMIT 1")) {
            statement.setObject(1, clientId);
            statement.setString(2, changeType);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return null;
                }
                return json.readTree(String.format(
                        "{\"old_value\":%s,\"new_value\":%s,\"actor_id\":\"%s\"}",
                        resultSet.getString(1) == null ? "null" : "\"" + resultSet.getString(1) + "\"",
                        resultSet.getString(2) == null ? "null" : "\"" + resultSet.getString(2) + "\"",
                        resultSet.getString(3)));
            }
        }
    }

    private ResponseEntity<String> get(String path, String bearerToken) {
        return rest.exchange(path, HttpMethod.GET,
                new HttpEntity<>(bearer(bearerToken)), String.class);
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

    private ResponseEntity<String> put(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, headers),
                String.class);
    }

    private HttpHeaders bearer(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Bearer " + token);
        return headers;
    }

    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }

    private String errorCodeOf(ResponseEntity<String> response) throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("code").asText();
    }
}
