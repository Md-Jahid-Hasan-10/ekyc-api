package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.ekyc.api.gateway.GatewayExceptionHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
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
 * THE BRANCH CONTROLLER'S REFUSALS REACH THE CALLER.
 *
 * <p><strong>WHAT THIS IS.</strong> The client module's advice
 * ({@link ClientExceptionHandler}) names the refusals the client module throws — a
 * missing resource, a write that breaks a rule — and maps them to a 404 and a 422. The
 * branch controller throws exactly those exceptions. It was not, however, named in that
 * advice's {@code assignableTypes} list, and {@code assignableTypes} is not a filter —
 * it is the advice's <strong>applicability</strong>. A controller that is not named there
 * gets <strong>no advice at all</strong>, so its designed refusal falls through to the
 * global catch-all and comes back as {@code 500 internal.error}.
 *
 * <p><strong>MEASURED, ON THE RUNNING SERVICE, BEFORE THE FIX.</strong>
 *
 * <pre>
 *   POST /dashboard/v1/client/branches/RB4/close   (a branch that does not exist)
 *       -&gt;  HTTP 500  request.failed   (designed: 404 client.not_found)
 *
 *   and the API log carried the exception itself:
 *       com.ekyc.api.client.ClientExceptions$NotFound: No branch with that code exists.
 *         at com.ekyc.api.client.BranchService.lambda$close$3(BranchService.java:231)
 *         ...
 *       com.ekyc.api.gateway.GatewayExceptionHandler: Unhandled exception on POST
 * </pre>
 *
 * <p>The exception was CORRECT and its handler was CORRECT. What was missing was the
 * wiring that says <em>this advice applies to this controller</em> — so the platform told
 * a tenant administrator that closing a branch that does not exist was an internal fault.
 *
 * <p><strong>WHY THIS HAD TO BE AN INTEGRATION TEST, AND NOT A UNIT TEST OF THE
 * HANDLER.</strong> {@code BranchControllerTest} calls the handler methods directly. That
 * proves the handler <strong>builds</strong> a 404; it proves nothing about whether the
 * handler is ever <strong>reached</strong>. The defect was entirely in the reachability,
 * so the test has to travel the whole chain — filter, security chain, dispatcher, advice
 * — and the status that comes back is the thing that matters. This is the same reasoning
 * that {@code ErrorMappingIT} documents for the other modules, and this defect is the
 * same defect, in a controller the earlier scan did not name.
 *
 * <p><strong>AND THE TOKEN IS A REAL ONE, FROM A REAL LOGIN.</strong> The staff routes
 * read the caller's tenant and roles from the credential, so a hand-minted token would be
 * testing the minting rather than the authorisation.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class BranchExceptionMappingIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String PASSWORD = "a-long-enough-password";

    /** The bank whose branches are at stake. */
    private static final UUID BANK = UUID.fromString("99999999-9999-9999-9999-999999999999");

    private static final String TENANT_ADMIN = "admin@branch.map.test";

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
            insertUser(connection, BANK, TENANT_ADMIN, "TENANT_ADMIN");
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
            statement.setString(2, "IT Branch Map Bank");
            statement.executeUpdate();
        }
    }

    private void insertUser(Connection connection, UUID clientId, String email, String role)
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

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /**
     * Assigns a staff member to a branch — the fact that makes closing it illegal.
     *
     * <p><strong>WHY IT IS WRITTEN DIRECTLY.</strong> The invitation endpoint refuses a
     * maker with no branch, so the only way to give a user a branch through the API is to
     * invite them WITH one. That would work too — but the fixture would then depend on
     * the very assignment rule this file's subject is about, and the assignment would be
     * made by the code under test. Writing the row directly keeps the fixture independent
     * of the rule it exercises.
     */
    private void insertStaffAssignment(UUID clientId, String email, String branchCode)
            throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO auth.user_branches (client_id, user_id, branch_code)
                        SELECT ?, id, ? FROM auth.users
                        WHERE client_id = ? AND email = ?
                        ON CONFLICT (user_id, client_id)
                        DO UPDATE SET branch_code = EXCLUDED.branch_code
                        """)) {
            statement.setObject(1, clientId);
            statement.setString(2, branchCode);
            statement.setObject(3, clientId);
            statement.setString(4, email);
            statement.executeUpdate();
        }
    }

    // -------------------------------------------------------------------------
    //  The tests
    // -------------------------------------------------------------------------

    /**
     * Closing a branch that does not exist is a 404, and it says so.
     *
     * <p><strong>THIS IS THE TEST THAT FAILS WITHOUT THE FIX.</strong> Before the fix this
     * came back <strong>500</strong> with {@code request.failed} — the global catch-all's
     * generic answer — even though {@code BranchService} had thrown a correctly-named
     * {@code ClientExceptions.NotFound} and the client advice had a handler for it.
     */
    @Test
    @DisplayName("closing a branch that does not exist is a 404, not a 500")
    void closingAMissingBranchIsAFourOhFour() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/branches/NO-SUCH-BRANCH/close", "", token);

        assertThat(response.getStatusCode())
                .as("a branch that does not exist must not be a platform fault")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(response.getBody())
                .as("the console branches on error.code, so the code must be the designed one")
                .contains("client.not_found")
                .doesNotContain(GatewayExceptionHandler.UNMAPPED_FAILURE_CODE)
                .doesNotContain("An unexpected error occurred");
    }

    /**
     * Re-opening a branch that does not exist is the same 404 — the second route that
     * reaches the same refusal.
     *
     * <p><strong>WHY IT IS A SEPARATE TEST.</strong> The two routes are separate
     * {@code @PostMapping}s that happen to share a code path. A fix that patched only
     * {@code close} — or, worse, one that only ever exercised {@code close} — would pass
     * the first test and leave this one answering 500. The defect was in the advice's
     * applicability, which is shared, and two routes prove the sharing.
     */
    @Test
    @DisplayName("re-opening a branch that does not exist is a 404, not a 500")
    void openingAMissingBranchIsAFourOhFour() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/branches/NO-SUCH-BRANCH/open", "", token);

        assertThat(response.getStatusCode())
                .as("a branch that does not exist must not be a platform fault")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(response.getBody())
                .contains("client.not_found")
                .doesNotContain(GatewayExceptionHandler.UNMAPPED_FAILURE_CODE);
    }

    /**
     * A branch write that breaks a rule is a 422 that NAMES the rule.
     *
     * <p><strong>THIS IS THE OTHER HALF OF THE SAME GAP.</strong> {@code NotFound} is not
     * the only client exception the branch controller throws — it throws
     * {@code Unprocessable} too, and the rule it enforces there is the one that matters
     * most for the four-eyes guarantee: <strong>a branch that still has staff assigned to
     * it may not be closed</strong>. Closing it would strand the reviewers who work at
     * that place with no queue to answer.
     *
     * <p>That refusal carries its own code, its own message and its own details (the
     * branch code and how many staff are assigned), because the console needs to tell the
     * administrator WHICH rule they broke and what to do about it. Before the fix it came
     * back as a 500 as well, because the same advice did not apply to the controller.
     */
    @Test
    @DisplayName("closing a branch that still has staff assigned is a 422 that names the rule")
    void closingABranchThatStillHasStaffIsAFourTwentyTwo() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        // A branch with a maker assigned to it. The assignment is what makes the close
        // illegal, and it lives in auth.user_branches.
        ResponseEntity<String> created = put(
                "/dashboard/v1/client/branches/STAFFED",
                "{\"name\":\"Staffed Branch\",\"district\":\"Dhaka\",\"nameEn\":\"Staffed Branch\"}",
                token);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);

        insertStaffAssignment(BANK, TENANT_ADMIN, "STAFFED");

        ResponseEntity<String> response = post(
                "/dashboard/v1/client/branches/STAFFED/close", "", token);

        assertThat(response.getStatusCode())
                .as("a rule the platform enforces is a refusal, not a platform fault")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(response.getBody())
                .as("the refusal must name the rule and say what to do about it")
                .contains("STAFFED")
                .doesNotContain(GatewayExceptionHandler.UNMAPPED_FAILURE_CODE)
                .doesNotContain("An unexpected error occurred");
    }

    /**
     * The successful path still works — the fix did not break the branch console.
     *
     * <p><strong>WHY IT IS HERE.</strong> A fix that made the advice apply to the branch
     * controller could in principle have changed what the advice does to the controller's
     * <em>successful</em> responses — a handler that matched too broadly, or an advice
     * that began answering the route instead of only its refusals. The 404 tests above
     * would all still pass in that world, because they only look at refusals. This test
     * looks at the success, so the fix is pinned on both sides.
     */
    @Test
    @DisplayName("a branch the administrator creates is a 200, and it is listed")
    void aBranchTheAdministratorCreatesIsCreatedAndListed() throws Exception {
        String token = loginAs(TENANT_ADMIN, BANK);

        ResponseEntity<String> created = put(
                "/dashboard/v1/client/branches/MAP-BRANCH",
                "{\"name\":\"Map Branch\",\"district\":\"Dhaka\",\"nameEn\":\"Map Branch\"}",
                token);

        assertThat(created.getStatusCode())
                .as("the branch console must still work after the fix")
                .isEqualTo(HttpStatus.OK);

        assertThat(created.getBody())
                .doesNotContain(GatewayExceptionHandler.UNMAPPED_FAILURE_CODE);

        ResponseEntity<String> listed = get("/dashboard/v1/client/branches", token);

        assertThat(listed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(listed.getBody()).contains("MAP-BRANCH");
    }

    // -------------------------------------------------------------------------
    //  The plumbing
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

    private ResponseEntity<String> put(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, headers),
                String.class);
    }

    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }
}
