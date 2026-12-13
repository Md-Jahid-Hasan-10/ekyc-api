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
 * THE BOUNDARY BETWEEN THE PLATFORM TIER AND THE TENANT TIER.
 *
 * <p><strong>WHAT THIS IS.</strong> The two tiers are different in kind, and this file
 * proves the difference is enforced by the server rather than only by the console's
 * navigation. A PLATFORM_ADMIN manages banks; a TENANT_ADMIN manages their own bank's
 * staff and their own bank's cases. The platform administrator may READ any bank's staff
 * through the platform console — that is the support tool — but may not hire and fire that
 * bank's people, and may not read that bank's case queue.
 *
 * <p><strong>WHY IT NEEDS PROVING AT ALL, WHEN THE CONSOLE ALSO HIDES THE LINKS.</strong>
 * A navigation link can be typed as a URL. The console hiding "Staff" and "Review queue"
 * from the platform administrator is a convenience; the API refusing them is the
 * enforcement. If either were missing, the platform tier could reach into a bank's people
 * and its cases — and a platform administrator who could hire a reviewer into one bank
 * could mint the second pair of eyes on that bank's cases and defeat the four-eyes rule
 * alone.
 *
 * <p><strong>AND THE SUPPORT TOOL SURVIVES.</strong> The platform console's own routes —
 * the tenant directory and the per-tenant staff READ — are the platform team's working
 * surface, and they must keep answering. A boundary that stopped them would break the
 * platform team during a pilot, so they are asserted here too, not left to be discovered
 * later.
 *
 * <p><strong>THE TOKEN IS A REAL ONE, FROM A REAL LOGIN.</strong> The staff routes read the
 * caller's tenant and roles from the credential, so a hand-minted token would be testing
 * the minting rather than the authorisation. Every request here is made with a token the
 * server issued.
 *
 * <p><strong>AND A REFUSED INVITATION MUST LEAVE NO ROW.</strong> A 403 with a row behind
 * it is not a refusal. The invitation endpoints really do write — a probe during
 * development created a real invitation row — so the status code alone would not prove the
 * operation was stopped. The row's absence is asserted.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class PlatformStaffBoundaryIT {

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
     * The bank whose staff and cases are at stake.
     */
    private static final UUID BANK = UUID.fromString("77777777-7777-7777-7777-777777777777");

    /**
     * The platform administrator's own anchor tenant.
     *
     * <p><strong>A PLATFORM ADMIN IS ANCHORED AT A TENANT, LIKE EVERYBODY ELSE.</strong>
     * Their scope is every bank, but the credential they hold names one — and the routes
     * under test read the tenant from that claim.
     */
    private static final UUID PLATFORM_TENANT =
            UUID.fromString("88888888-8888-8888-8888-888888888888");

    private static final String PLATFORM_ADMIN = "platform@ekyc.local";

    private static final String TENANT_ADMIN = "admin@bank.test";

    private static final String MAKER = "maker@bank.test";

    private static final String INVITED = "invited.by.platform@bank.test";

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
            insertClient(connection, PLATFORM_TENANT);

            clearInvitations(connection);

            // THE BANK'S BRANCH. A maker cannot be hired without one, because a queue
            // with no branch can never be routed to — so the fixture grows the branch the
            // invitation names. Without it this file's invitation test asserts a 200 for a
            // request the platform correctly refuses with 422 client.branch_required.
            insertBranch(connection, BANK, "MAIN", "ACTIVE");

            // THE PLATFORM ADMINISTRATOR, at their own anchor tenant.
            insertUser(connection, PLATFORM_TENANT, PLATFORM_ADMIN, "PLATFORM_ADMIN");

            // THE BANK'S OWN PEOPLE, at the bank.
            insertUser(connection, BANK, TENANT_ADMIN, "TENANT_ADMIN");
            insertUser(connection, BANK, MAKER, "MAKER");
        }
    }

    /**
     * A branch of the tenant, open.
     *
     * <p><strong>THE OWNER, WITH THE TENANT STATED.</strong> {@code client.tenant_branches}
     * has FORCE ROW LEVEL SECURITY, so the owner cannot insert either without naming the
     * tenant it is writing.
     *
     * @param connection the connection
     * @param clientId   the tenant the branch belongs to
     * @param code       the bank's own identifier for the branch
     * @param status     ACTIVE or INACTIVE
     * @throws SQLException if the insert fails
     */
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
    //  The platform tier is refused on the tenant-scoped staff routes
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a platform administrator may not read a bank's staff list")
    void aPlatformAdministratorMayNotReadABanksStaffList() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response =
                get("/dashboard/v1/client/staff", token);

        assertThat(response.getStatusCode())
                .as("the platform tier manages banks; a bank's staff list is the bank's")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");
    }

    @Test
    @DisplayName("a platform administrator may not deactivate a bank's staff")
    void aPlatformAdministratorMayNotDeactivateABanksStaff() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/staff/" + userIdOf(BANK, MAKER) + "/deactivate",
                "{}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");

        assertThat(userStatus(BANK, MAKER))
                .as("the refusal must not have deactivated anybody")
                .isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("a platform administrator may not invite a bank's staff — and no row is left")
    void aPlatformAdministratorMayNotInviteABanksStaff() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post("/dashboard/v1/client/staff/invitations",
                "{\"email\":\"" + INVITED + "\",\"role\":\"MAKER\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");

        // THE ROW'S ABSENCE, NOT JUST THE STATUS. A 403 with a row behind it is not a
        // refusal — this endpoint really does write.
        assertThat(invitationCount(BANK, INVITED))
                .as("the refused invitation must not have created a row")
                .isZero();
    }

    @Test
    @DisplayName("a platform administrator may not invite a bank's staff in bulk")
    void aPlatformAdministratorMayNotInviteABanksStaffInBulk() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post("/dashboard/v1/client/staff/invitations/bulk",
                "{\"invitations\":[{\"email\":\"" + INVITED + "\",\"role\":\"MAKER\"}]}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(invitationCount(BANK, INVITED)).isZero();
    }

    @Test
    @DisplayName("a platform administrator may not invite staff through the auth module")
    void aPlatformAdministratorMayNotInviteStaffThroughTheAuthModule() throws Exception {
        // THE OTHER INVITATION ROUTE. It creates the same thing, so a refusal on the
        // client module's route alone would leave a hole in the boundary.
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post("/dashboard/v1/auth/invitations",
                "{\"email\":\"" + INVITED + "\",\"role\":\"MAKER\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(invitationCount(PLATFORM_TENANT, INVITED)).isZero();
    }

    @Test
    @DisplayName("a platform administrator may not read a bank's case queue")
    void aPlatformAdministratorMayNotReadABanksCaseQueue() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/records?status=PENDING_MAKER", token);

        assertThat(response.getStatusCode())
                .as("a bank's cases are reviewed by that bank's own staff")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");
    }

    // -------------------------------------------------------------------------
    //  The platform tier's OWN routes still answer
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a platform administrator may still list the banks")
    void aPlatformAdministratorMayStillListTheBanks() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = get("/dashboard/v1/platform/tenants", token);

        assertThat(response.getStatusCode())
                .as("the tenant directory IS the platform console")
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("a platform administrator may still READ a bank's staff — the support tool")
    void aPlatformAdministratorMayStillReadABanksStaff() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response =
                get("/dashboard/v1/platform/tenants/" + BANK + "/staff", token);

        assertThat(response.getStatusCode())
                .as("the platform team reads a bank's staff during support work")
                .isEqualTo(HttpStatus.OK);
    }

    // -------------------------------------------------------------------------
    //  The tenant tier is untouched
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a tenant administrator may still read their own bank's staff")
    void aTenantAdministratorMayStillReadTheirOwnBanksStaff() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        ResponseEntity<String> response = get("/dashboard/v1/client/staff", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("a tenant administrator may still invite their own bank's staff")
    void aTenantAdministratorMayStillInviteTheirOwnBanksStaff() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        // THE BRANCH IS NAMED, BECAUSE A MAKER MUST BE HIRED AT ONE. The rule — a maker
        // or a checker with no branch is refused with 422 client.branch_required, because
        // a queue with no branch can never be routed to — is the rule this file's subject
        // is about, so the fixture obeys it rather than working around it.
        ResponseEntity<String> response = post("/dashboard/v1/client/staff/invitations",
                "{\"email\":\"" + INVITED + "\",\"role\":\"MAKER\",\"branchCode\":\"MAIN\"}",
                token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(invitationCount(BANK, INVITED))
                .as("the invitation was issued")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a maker may still read the case queue")
    void aMakerMayStillReadTheCaseQueue() throws Exception {
        String token = loginAs(MAKER, BANK);

        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/records?status=PENDING_MAKER", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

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
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("code").asText();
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
                assertThat(resultSet.next())
                        .as("the fixture must have created the user")
                        .isTrue();
                return resultSet.getString(1);
            }
        }
    }
}
