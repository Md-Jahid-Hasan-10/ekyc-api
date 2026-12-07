package com.ekyc.api.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the reviewer's decision endpoint, end to end, over real HTTP.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> Every property
 * that matters here is a property of the WIRE and the DATABASE:
 *
 * <ul>
 *   <li>The reviewer comes from the STAFF JWT — so the test needs a real token, a real user
 *       row, a real token version, and the real JWT filter that checks all three.</li>
 *   <li>The queue comes from the STORED roles — so the test needs a real
 *       {@code auth.user_roles} row, read through the real RLS policy on the real auth
 *       pool.</li>
 *   <li>The four-eyes rule is enforced against the review ROWS — so the test needs a real
 *       maker's review before the checker's approval can succeed.</li>
 *   <li>The refusals must survive the platform's exception handling — so the test must go
 *       over HTTP, through the dispatcher, because a unit test of the handler proves the
 *       handler BUILDS a response and proves nothing about whether it is REACHED.</li>
 * </ul>
 *
 * <p><strong>AND THE POINT OF THE WHOLE TASK IS THE LAST ONE.</strong> Task 9.11's pilot
 * reviewer page needs an endpoint to call. Task 9.1 built the rules and task 9.2 built the
 * table, and between them the workflow module had NO HTTP SURFACE AT ALL — the four-eyes
 * rule existed, was tested, and could not be invoked. So this test is what makes the
 * endpoint exist rather than merely compile.
 *
 * <p><strong>THE TEETH CHECK — WHICH TEST CATCHES WHICH BUG.</strong> Every test here was
 * proven to FAIL when the bug it guards against was deliberately injected, and then
 * restored. A test that has never been seen to fail is not evidence of anything.
 *
 * <table>
 *   <caption>The injections, and the tests that caught them</caption>
 *   <tr><th>Injected bug</th><th>Caught by</th></tr>
 *   <tr>
 *     <td>the reviewer's id replaced with a constant, so the identity comes from
 *         nowhere the platform controls</td>
 *     <td>4 tests: {@code aMakerApprovesAPendingMakerCase} (the reviewer is the
 *         AUTHENTICATED user), {@code aStaleVersionIsAConflict},
 *         {@code theCheckersApprovalWritesTheVerdict},
 *         {@code theSamePersonMayNotMakeAndCheckTheSameCase}</td>
 *   </tr>
 *   <tr>
 *     <td>the four-eyes refusal mapped to 500 instead of 409</td>
 *     <td>{@code theSamePersonMayNotMakeAndCheckTheSameCase}</td>
 *   </tr>
 *   <tr>
 *     <td>the queue hardcoded to MAKER, so the state machine is re-implemented
 *         client-side</td>
 *     <td>3 tests: {@code aCheckerMayNotActOnAMakerCase},
 *         {@code aReviewerWithNoRoleInTheQueueIsRefused},
 *         {@code theCheckersApprovalWritesTheVerdict}</td>
 *   </tr>
 *   <tr>
 *     <td>a verdict asked for after the MAKER's review, so a successful act is
 *         reported as a four-eyes refusal</td>
 *     <td>3 tests: {@code aMakerApprovesAPendingMakerCase},
 *         {@code theCheckersApprovalWritesTheVerdict},
 *         {@code theSamePersonMayNotMakeAndCheckTheSameCase}</td>
 *   </tr>
 * </table>
 *
 * <p><strong>THE FOURTH INJECTION WAS A REAL BUG, NOT A HYPOTHETICAL ONE.</strong> It is
 * the defect this test file was written to find: asking for a verdict after the maker's
 * approval made the server refuse a reviewer's CORRECT action with a four-eyes error,
 * while the case had already moved to the checker's queue. The reviewer would have been
 * told they had failed at something they had done right, and the case would have sat in
 * the checker's queue with the maker believing their approval had been rolled back. The
 * bug was in the controller, not in the service — {@code VerdictService} was right and
 * refused, and the controller was swallowing the refusal's meaning by asking at all.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ReviewEndpointIT {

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
    }

    private static final UUID TENANT = UUID.fromString("55555555-5555-5555-5555-555555555555");

    private static final UUID OTHER_TENANT =
            UUID.fromString("66666666-6666-6666-6666-666666666666");

    private static final String MAKER_EMAIL = "maker@bank.test";

    private static final String CHECKER_EMAIL = "checker@bank.test";

    private static final String NO_ROLE_EMAIL = "norole@bank.test";

    private static final String PASSWORD = "a-long-enough-password";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private com.ekyc.api.auth.PasswordService passwordService;

    @Autowired
    private com.ekyc.api.auth.JwtService jwtService;

    private final ObjectMapper json = new ObjectMapper();

    // -------------------------------------------------------------------------
    //  Fixtures
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {
            insertClient(connection, TENANT);
            insertClient(connection, OTHER_TENANT);

            insertUser(connection, TENANT, MAKER_EMAIL, "MAKER");
            insertUser(connection, TENANT, CHECKER_EMAIL, "CHECKER");
            insertUser(connection, TENANT, NO_ROLE_EMAIL, null);
            insertUser(connection, OTHER_TENANT, MAKER_EMAIL, "MAKER");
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

        UUID userId = UUID.randomUUID();

        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.users
                    (id, client_id, email, password_hash, must_change_password)
                VALUES (?, ?, ?, ?, false)
                ON CONFLICT (client_id, email) DO UPDATE
                    SET password_hash = EXCLUDED.password_hash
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
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  The decision
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a MAKER approves a PENDING_MAKER case — and the review names the reviewer "
            + "who was authenticated")
    void aMakerApprovesAPendingMakerCase() throws Exception {
        UUID applicationId = seedCase(TENANT, "PENDING_MAKER");

        String token = tokenFor(TENANT, MAKER_EMAIL);

        ResponseEntity<String> response = decide(applicationId, token, "APPROVE",
                "HIGH_RISK_MANUAL_REVIEW", null);

        assertThat(response.getStatusCode())
                .as("body: %s", response.getBody())
                .isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("review").get("action").asText()).isEqualTo("APPROVE");
        assertThat(data.get("review").get("role").asText()).isEqualTo("MAKER");
        assertThat(data.get("review").get("reasonCode").asText())
                .as("the reason code goes on the wire as its STABLE string, which is what "
                        + "the bank stores in its own systems")
                .isEqualTo("HIGH_RISK_MANUAL_REVIEW");

        assertThat(data.get("review").get("reviewerId").asText())
                .as("the reviewer is the AUTHENTICATED user — never a value the request "
                        + "supplied")
                .isEqualTo(userIdOf(TENANT, MAKER_EMAIL).toString());

        assertThat(data.get("status").asText())
                .as("the maker's approval moves the case to the CHECKER queue — not to "
                        + "ACCEPTED, because a case decided by one person is not decided")
                .isEqualTo("PENDING_CHECKER");

        assertThat(data.get("verdict").isNull())
                .as("the maker's review produces NO verdict — workflow.md §6.4 says the "
                        + "verdict is written by the CHECKER's decision")
                .isTrue();
    }

    @Test
    @DisplayName("the maker's approval moves the case to the checker queue, and the "
            + "checker's approval then writes the verdict")
    void theCheckersApprovalWritesTheVerdict() throws Exception {
        UUID applicationId = seedCase(TENANT, "PENDING_MAKER");

        String makerToken = tokenFor(TENANT, MAKER_EMAIL);
        String checkerToken = tokenFor(TENANT, CHECKER_EMAIL);

        assertThat(decide(applicationId, makerToken, "APPROVE", null, null)
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> response = decide(applicationId, checkerToken, "APPROVE",
                "RISK_THRESHOLD_EXCEEDED", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("verdict").isNull()).isFalse();
        assertThat(data.get("verdict").get("verdict").asText()).isEqualTo("APPROVE");
        assertThat(data.get("verdict").get("decisionSource").asText())
                .as("two distinct people decided it, so the source is FOUR_EYES — and the "
                        + "source is DERIVED from the reviews, never chosen by the caller")
                .isEqualTo("FOUR_EYES");

        assertThat(data.get("verdict").get("makerId").asText())
                .isEqualTo(userIdOf(TENANT, MAKER_EMAIL).toString());
        assertThat(data.get("verdict").get("checkerId").asText())
                .isEqualTo(userIdOf(TENANT, CHECKER_EMAIL).toString());

        assertThat(data.get("status").asText()).isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("a REJECTION with no reason code is refused — the notification is built "
            + "from the code")
    void aRejectionWithNoReasonCodeIsRefused() throws Exception {
        UUID applicationId = seedCase(TENANT, "PENDING_MAKER");

        ResponseEntity<String> response = decide(applicationId, tokenFor(TENANT, MAKER_EMAIL),
                "REJECT", null, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(response.getBody())
                .contains("review.reason_code_required")
                .doesNotContain("internal.error");
    }

    @Test
    @DisplayName("a reviewer with NO role in the case's queue is refused — and the refusal "
            + "says which role the queue needs")
    void aReviewerWithNoRoleInTheQueueIsRefused() throws Exception {
        UUID applicationId = seedCase(TENANT, "PENDING_MAKER");

        ResponseEntity<String> response = decide(applicationId, tokenFor(TENANT, NO_ROLE_EMAIL),
                "APPROVE", null, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(response.getBody())
                .as("the refusal must be honest and specific — the pilot page shows it "
                        + "verbatim, so it has to say what the caller needs")
                .contains("review.role_not_permitted")
                .contains("MAKER")
                .doesNotContain("internal.error");
    }

    @Test
    @DisplayName("a CHECKER may not act on a case in the MAKER queue")
    void aCheckerMayNotActOnAMakerCase() throws Exception {
        UUID applicationId = seedCase(TENANT, "PENDING_MAKER");

        ResponseEntity<String> response = decide(applicationId, tokenFor(TENANT, CHECKER_EMAIL),
                "APPROVE", null, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(response.getBody())
                .contains("review.role_not_permitted")
                .doesNotContain("internal.error");
    }

    @Test
    @DisplayName("the SAME person may not make and check the same case — the four-eyes "
            + "refusal is a 409, not a 500")
    void theSamePersonMayNotMakeAndCheckTheSameCase() throws Exception {
        UUID applicationId = seedCase(TENANT, "PENDING_MAKER");

        // A user who holds BOTH roles — the bank's normal arrangement.
        UUID userId = userIdOf(TENANT, MAKER_EMAIL);
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO auth.user_roles (client_id, user_id, role)
                        VALUES (?, ?, 'CHECKER')
                        ON CONFLICT DO NOTHING
                        """)) {
            statement.setObject(1, TENANT);
            statement.setObject(2, userId);
            statement.executeUpdate();
        }

        String token = tokenFor(TENANT, MAKER_EMAIL);

        // The maker's approval moves the case to PENDING_CHECKER.
        assertThat(decide(applicationId, token, "APPROVE", null, null).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // The SAME person now acts as the checker. The four-eyes rule refuses it.
        ResponseEntity<String> response = decide(applicationId, token, "APPROVE", null, null);

        assertThat(response.getStatusCode())
                .as("a four-eyes refusal is a CONFLICT, not a platform fault — and not a 422, "
                        + "because the reviewer did nothing wrong")
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(response.getBody())
                .contains("review.four_eyes_violation")
                .doesNotContain("internal.error");
    }

    @Test
    @DisplayName("a stale version is a 409 — the remedy is to reload, not to pick another "
            + "action")
    void aStaleVersionIsAConflict() throws Exception {
        UUID applicationId = seedCase(TENANT, "PENDING_MAKER");

        ResponseEntity<String> response = decide(applicationId, tokenFor(TENANT, MAKER_EMAIL),
                "APPROVE", null, 99);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody())
                .contains("review.stale_write")
                .doesNotContain("internal.error");
    }

    @Test
    @DisplayName("a case that does not exist is a 404, not a 500")
    void aMissingCaseIsAFourOhFour() throws Exception {
        ResponseEntity<String> response = decide(UUID.randomUUID(),
                tokenFor(TENANT, MAKER_EMAIL), "APPROVE", null, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody())
                .contains("review.case_not_found")
                .doesNotContain("internal.error");
    }

    @Test
    @DisplayName("another tenant's case is NOT this tenant's case — a 404, not a 403")
    void anotherTenantsCaseIsNotFound() throws Exception {
        UUID applicationId = seedCase(OTHER_TENANT, "PENDING_MAKER");

        ResponseEntity<String> response = decide(applicationId, tokenFor(TENANT, MAKER_EMAIL),
                "APPROVE", null, null);

        assertThat(response.getStatusCode())
                .as("a caller that could tell 'not yours' from 'does not exist' could probe "
                        + "for another tenant's cases")
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).contains("review.case_not_found");
    }

    @Test
    @DisplayName("an action that is not APPROVE or REJECT is refused")
    void anActionThatIsNotADecisionIsRefused() throws Exception {
        UUID applicationId = seedCase(TENANT, "PENDING_MAKER");

        ResponseEntity<String> response = decide(applicationId, tokenFor(TENANT, MAKER_EMAIL),
                "ESCALATE", null, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(response.getBody())
                .contains("review.unsupported_action")
                .doesNotContain("internal.error");
    }

    @Test
    @DisplayName("no credential is a 401 — the endpoint is behind the staff JWT")
    void noCredentialIsUnauthorized() throws Exception {
        UUID applicationId = seedCase(TENANT, "PENDING_MAKER");

        ResponseEntity<String> response = decide(applicationId, null, "APPROVE", null, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody())
                .doesNotContain("internal.error");
    }

    // -------------------------------------------------------------------------
    //  The reason codes
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the reason codes are served from the contracts' enum — the pilot page's "
            + "hardcoded list can be checked against something")
    void theReasonCodesAreServedFromTheEnum() throws Exception {
        ResponseEntity<String> response = get("/dashboard/v1/reviews/reason-codes",
                tokenFor(TENANT, MAKER_EMAIL));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode codes = dataOf(response);

        assertThat(codes.isArray()).isTrue();
        assertThat(codes.size()).isEqualTo(
                com.ekyc.contracts.domain.ReasonCode.values().length);

        // THE WHOLE POINT: the page's hardcoded list must MATCH this one. The pilot page
        // hardcodes them because it cannot import a Java enum, and this endpoint is what
        // makes that hardcoded list checkable rather than a promise.
        assertThat(codes.get(0).asText()).isEqualTo("NID_MISMATCH");
        assertThat(codes.get(codes.size() - 1).asText()).isEqualTo("OTP_EXPIRED");

        for (JsonNode code : codes) {
            assertThat(com.ekyc.contracts.domain.ReasonCode.fromCode(code.asText()))
                    .as("every served code must be one the server's enum knows")
                    .isNotNull();
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Seeds a case in a state, as the workflow schema's owner.
     *
     * <p><strong>THE OWNER IS SUBJECT TO THE POLICY TOO.</strong> The table has
     * {@code FORCE ROW LEVEL SECURITY}, so even the owner must state the tenant before the
     * INSERT. The fixture therefore writes through the owner WITH the tenant stated — the
     * same lesson as the audit projection fixture.
     */
    private UUID seedCase(UUID clientId, String status) throws SQLException {
        UUID applicationId = UUID.randomUUID();

        try (Connection connection = ownerConnection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement tenant = connection.prepareStatement(
                        "SELECT set_config('app.client_id', ?, true)")) {
                    tenant.setObject(1, clientId.toString());
                    tenant.execute();
                }

                try (PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO workflow.kyc_applications
                            (id, client_id, session_id, customer_reference, status,
                             review_model, risk_score, risk_grade, branch_code,
                             completed_steps, submitted_at, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, 'MAKER_CHECKER_BANK', 10.00, 'LOW', 'BRANCH-1',
                                '["PHONE_OTP", "NATIONAL_ID"]'::jsonb,
                                now(), now(), now())
                        """)) {
                    statement.setObject(1, applicationId);
                    statement.setObject(2, clientId);
                    statement.setObject(3, UUID.randomUUID());
                    statement.setString(4, "CUST-" + applicationId.toString().substring(0, 8));
                    statement.setString(5, status);
                    statement.executeUpdate();
                }

                connection.commit();
            } catch (SQLException exception) {
                connection.rollback();
                throw exception;
            }
        }

        return applicationId;
    }

    private UUID userIdOf(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT id FROM auth.users WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (java.sql.ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    return resultSet.getObject("id", UUID.class);
                }
            }
        }
        throw new AssertionError("no user " + email + " at " + clientId);
    }

    /**
     * A staff access token for a seeded user.
     *
     * <p><strong>THE TOKEN IS ISSUED WITH THE USER'S STORED TOKEN VERSION.</strong> The JWT
     * filter compares the token's {@code tokenVersion} claim against the stored user, and a
     * token minted with the wrong version is refused — which would make every assertion
     * here pass for the wrong reason.
     */
    private String tokenFor(UUID clientId, String email) throws SQLException {
        UUID userId = userIdOf(clientId, email);

        int tokenVersion;
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT token_version FROM auth.users WHERE id = ?")) {
            statement.setObject(1, userId);
            try (java.sql.ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                tokenVersion = resultSet.getInt("token_version");
            }
        }

        return jwtService.issueAccessToken(userId, email, List.of(), clientId, tokenVersion,
                false, Instant.now());
    }

    private ResponseEntity<String> decide(UUID applicationId, String token, String action,
            String reasonCode, Integer expectedVersion) {

        String body = """
                {
                  "action": "%s",
                  "reasonCode": %s,
                  "expectedVersion": %s
                }
                """.formatted(
                action,
                reasonCode == null ? "null" : "\"" + reasonCode + "\"",
                expectedVersion == null ? "null" : expectedVersion.toString());

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.set("Authorization", "Bearer " + token);
        }

        return rest.exchange("/dashboard/v1/reviews/" + applicationId + "/decision",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> get(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.set("Authorization", "Bearer " + token);
        }
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }
}
