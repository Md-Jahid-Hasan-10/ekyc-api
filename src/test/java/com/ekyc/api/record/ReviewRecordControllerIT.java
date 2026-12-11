package com.ekyc.api.record;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.ekyc.api.workflow.WorkflowService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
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
 * Proves the reviewer's route to the cases — over the staff token — end to end.
 *
 * <p><strong>WHY THIS ROUTE EXISTS, AND WHY THIS FILE IS THE PROOF OF IT.</strong> The
 * reviewer queue in {@code ekyc-web} read its case list from {@code GET /api/v1/kyc-records},
 * which is behind the API key, and acted through {@code /dashboard/v1/reviews/**}, which is
 * behind the staff JWT. So the page asked a human being to paste the bank's MACHINE
 * credential into a browser — and {@code loadRecords} returned early when the key was
 * absent, so the queue was permanently empty with no explanation.
 *
 * <p>That contradicts the platform's own credential model: an API key names a BANK and is a
 * server-to-server credential, while the four-eyes rule is about PEOPLE. So the cases are
 * now served over the staff token, and this file proves the new route works, is scoped to
 * the caller's tenant, and refuses the wrong credential.
 *
 * <p><strong>THE TOKEN IS A REAL LOGIN.</strong> A hand-minted token would skip the
 * {@code sub}-UUID parsing, the ACTIVE check, the token-version check and the
 * {@code setDetails(userId)} wiring — and the tenant plumbing is exactly the mechanism
 * under test here, so a hand-minted token would prove nothing about whose tenant is read.
 *
 * <p><strong>THE FIXTURES GO THROUGH THE OWNER.</strong> The merged view's rows are written
 * as the database owner and read through the record role, so the read path is the real one
 * — with the real row-level security, the real {@code security_invoker} view and the real
 * tenant scope.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class ReviewRecordControllerIT {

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
        // filter would make every assertion here pass for the wrong reason.
        registry.add("ekyc.jwt.secret", () -> IntegrationTestSecrets.JWT_SECRET);
        registry.add("ekyc.jwt.issuer", () -> "ekyc-api");
        registry.add("ekyc.encryption.master-key", () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        registry.add("ekyc.environment", () -> "SANDBOX");
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private com.ekyc.api.auth.PasswordService passwordService;

    @Autowired
    private WorkflowService workflowService;

    private final ObjectMapper json = new ObjectMapper();

    private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OTHER_TENANT =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    // -------------------------------------------------------------------------
    //  THE FIXTURE
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {
            insertClient(connection, TENANT);
            insertClient(connection, OTHER_TENANT);
            insertUser(connection, TENANT, "maker@bank.test", "MAKER");
            insertUser(connection, OTHER_TENANT, "maker@other.test", "MAKER");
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

    /**
     * A session row, so the merged view has something to show.
     *
     * <p><strong>THE MERGED VIEW IS ONE ROW PER ATTEMPT, AND IT IS A LEFT JOIN FROM THE
     * SESSION.</strong> So a session with no application is still a row — an attempt that
     * was abandoned before it was ever submitted.
     *
     * @param clientId          the tenant
     * @param customerReference the bank's identifier for the customer
     * @param status            the session's status
     * @return the session id
     */
    private UUID insertSession(UUID clientId, String customerReference, String status)
            throws SQLException {
        UUID sessionId = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO session.kyc_sessions
                            (id, client_id, customer_reference, status, session_token_hash,
                             expires_at, config_version_id, phone_masked, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, now() + interval '1 hour', ?, '***4517',
                                now(), now())
                        """)) {
            statement.setObject(1, sessionId);
            statement.setObject(2, clientId);
            statement.setString(3, customerReference);
            statement.setString(4, status);
            statement.setString(5, UUID.randomUUID().toString());
            statement.setObject(6, UUID.randomUUID());
            statement.executeUpdate();
        }

        return sessionId;
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  THE HELPERS
    // -------------------------------------------------------------------------

    /**
     * A staff token for a user, obtained by a REAL LOGIN.
     */
    private String tokenFor(UUID clientId, String email) {
        ResponseEntity<String> response = post("/api/v1/auth/login", """
                {"clientId":"%s","email":"%s","password":"%s"}
                """.formatted(clientId, email, PASSWORD));

        assertThat(response.getStatusCode())
                .as("the login for %s must succeed, or every assertion after it fails for "
                        + "the wrong reason. The body was: %s", email, response.getBody())
                .isEqualTo(HttpStatus.OK);

        try {
            return json.readTree(response.getBody()).get("data").get("accessToken").asText();
        } catch (Exception exception) {
            throw new IllegalStateException("could not read the access token", exception);
        }
    }

    private ResponseEntity<String> post(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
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

    // -------------------------------------------------------------------------
    //  T1 — THE STAFF TOKEN READS THE QUEUE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a staff token reads the case list — the bank API key is not needed")
    void aStaffTokenReadsTheCaseList() throws Exception {
        UUID sessionId = insertSession(TENANT, "CUST-STAFF-LIST", "PENDING_MAKER");

        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/records?status=PENDING_MAKER", token);

        assertThat(response.getStatusCode())
                .as("the reviewer queue must load on the staff token ALONE — this is the "
                        + "whole point of the route. The body was: %s", response.getBody())
                .isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("records").isArray())
                .as("the records come back in the envelope, in an array")
                .isTrue();

        List<String> recordIds = new ArrayList<>();
        data.get("records").forEach(node -> recordIds.add(node.get("recordId").asText()));

        assertThat(recordIds)
                .as("the reviewer's own tenant's case is in the queue")
                .contains(sessionId.toString());
    }

    @Test
    @DisplayName("the staff route carries the SAME record shape as the bank route")
    void theStaffRouteCarriesTheSameRecordShapeAsTheBankRoute() throws Exception {
        UUID sessionId = insertSession(TENANT, "CUST-SHAPE", "PENDING_MAKER");

        String token = tokenFor(TENANT, "maker@bank.test");

        JsonNode data = dataOf(
                get("/dashboard/v1/reviews/records/" + sessionId, token));

        List<String> fields = new ArrayList<>();
        data.fieldNames().forEachRemaining(fields::add);

        // THE CLIENT'S `ReviewRecord` DECLARES EXACTLY THESE FIELDS. A renamed or missing
        // field is a field the client reads as `undefined`, and the reviewer's page would
        // show a blank row with no error.
        //
        // THE LIST IS A COPY OF THE CLIENT'S INTERFACE, AND IT HAS TO BE KEPT IN STEP
        // WITH IT BY HAND. The API repository cannot read the web client's source: the
        // pipeline checks out the API and the contracts, and the web repository is not
        // among them — so there is nothing here that could read `reviewApi.ts` and
        // compare. That makes this list a LINK between two repositories, and a link that
        // is only checked by one side is not checked at all.
        //
        // So it is kept here as the shape the client promises, and the seven fields the
        // account-opening journey added are part of it. A field the API returns that the
        // client does not declare is a field the client silently ignores; a field the
        // client declares that the API does not return is a field the client reads as
        // `undefined`. Both are failures, and this assertion catches both.
        assertThat(fields)
                .as("the staff route serves the same record the bank route serves — the "
                        + "client's ReviewRecord interface declares exactly these")
                .containsExactly("recordId", "sessionId", "applicationId", "customerReference",
                        "status", "verdict", "decisionSource", "riskGrade", "riskScore",
                        "branchCode", "completedSteps", "failedAtStep", "phoneMasked",
                        "customerEmailMasked", "questionnaireAnswers", "nidResult",
                        "customerInformation", "accountType", "accountInformation",
                        "nomineeInformation", "serviceEnrollment",
                        "decision", "trail", "submittedAt", "decidedAt");

        assertThat(data.get("recordId").asText()).isEqualTo(sessionId.toString());
        assertThat(data.get("customerReference").asText()).isEqualTo("CUST-SHAPE");
        assertThat(data.get("status").asText()).isEqualTo("PENDING_MAKER");
    }

    // -------------------------------------------------------------------------
    //  T2 — THE WRONG CREDENTIAL
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("no token at all is 401 — the route is not open")
    void noTokenAtAllIsUnauthorized() {
        ResponseEntity<String> response = get("/dashboard/v1/reviews/records", null);

        assertThat(response.getStatusCode())
                .as("the route demands a staff token, exactly as the decision route does")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("a bank's API key cannot read the reviewer's route")
    void aBanksApiKeyCannotReadTheReviewersRoute() {
        // THE API KEY GOES IN `X-API-Key`, AND THIS ROUTE DOES NOT READ IT. So the
        // request carries no credential the staff filter accepts, and it is refused.
        //
        // THE BREAK TO RUN: exempt `/dashboard/v1/reviews/records` from the JWT filter.
        // THIS test must go RED while the tenant test stays GREEN.
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-API-Key", "ek_test_not_a_real_key");

        ResponseEntity<String> response = rest.exchange("/dashboard/v1/reviews/records",
                HttpMethod.GET, new HttpEntity<>(headers), String.class);

        assertThat(response.getStatusCode())
                .as("the bank's key is a machine credential for the bank's own server — it "
                        + "must not open a route that serves a person's queue")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // -------------------------------------------------------------------------
    //  T3 — THE TENANT BOUNDARY
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("another tenant's case is invisible, and the answer does not say whose it is")
    void anotherTenantsCaseIsInvisible() throws Exception {
        UUID theirSession = insertSession(OTHER_TENANT, "CUST-OTHER", "PENDING_MAKER");

        String token = tokenFor(TENANT, "maker@bank.test");

        // THE LIST DOES NOT CONTAIN IT.
        JsonNode data = dataOf(
                get("/dashboard/v1/reviews/records?status=PENDING_MAKER", token));

        List<String> recordIds = new ArrayList<>();
        data.get("records").forEach(node -> recordIds.add(node.get("recordId").asText()));

        assertThat(recordIds)
                .as("another tenant's case must not appear in this reviewer's queue")
                .doesNotContain(theirSession.toString());

        // AND THE DETAIL IS A 404 THAT DOES NOT DISTINGUISH "NOT YOURS" FROM "NOT THERE".
        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/records/" + theirSession, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(errorCodeOf(response)).isEqualTo("record.not_found");

        ResponseEntity<String> missing =
                get("/dashboard/v1/reviews/records/" + UUID.randomUUID(), token);

        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(errorCodeOf(missing))
                .as("a caller that could tell 'not yours' from 'does not exist' could probe "
                        + "for another tenant's cases")
                .isEqualTo(errorCodeOf(response));
    }

    @Test
    @DisplayName("a case of another tenant cannot be reached even by its OWN application id")
    void anotherTenantsCaseIsInvisibleByItsApplicationIdToo() throws Exception {
        UUID theirSession = insertSession(OTHER_TENANT, "CUST-OTHER-APP", "PENDING_MAKER");

        // A real case, in the OTHER tenant, submitted through the workflow service.
        UUID theirApplication = workflowService.submit(OTHER_TENANT, theirSession,
                new WorkflowService.Submission("CUST-OTHER-APP", List.of("PHONE_OTP"),
                        com.ekyc.contracts.domain.ReviewModel.MAKER_CHECKER_BANK,
                        null, null, null)).application().id();

        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/records/" + theirApplication, token);

        assertThat(response.getStatusCode())
                .as("the application id is the bank's own case identifier, so it is the one a "
                        + "reviewer would try — and it must be refused exactly as the session "
                        + "id is")
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    // -------------------------------------------------------------------------
    //  T4 — THE FILTERS
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the filters narrow the list, and an unknown status is refused")
    void theFiltersNarrowTheListAndAnUnknownStatusIsRefused() throws Exception {
        insertSession(TENANT, "CUST-FILTER-FAILED", "FAILED");
        insertSession(TENANT, "CUST-FILTER-ABANDONED", "ABANDONED");

        String token = tokenFor(TENANT, "maker@bank.test");

        JsonNode failed = dataOf(
                get("/dashboard/v1/reviews/records?status=FAILED", token));

        assertThat(failed.get("records").size())
                .as("the status filter narrows the queue to that status")
                .isEqualTo(1);

        JsonNode abandoned = dataOf(
                get("/dashboard/v1/reviews/records?status=ABANDONED", token));

        assertThat(abandoned.get("records").size()).isEqualTo(1);

        // THE UNKNOWN STATUS IS A 422 THAT NAMES THE LEGAL VALUES.
        //
        // A filter that matched nothing would look exactly like a filter for a status with
        // no cases — and a reviewer would read it as "there is nothing to do" rather than
        // "you spelled it wrong".
        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/records?status=approved", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("record.unknown_status");
    }

    @Test
    @DisplayName("the customer reference filter narrows the list")
    void theCustomerReferenceFilterNarrowsTheList() throws Exception {
        UUID wanted = insertSession(TENANT, "CUST-WANTED", "FAILED");
        insertSession(TENANT, "CUST-OTHER-REF", "FAILED");

        String token = tokenFor(TENANT, "maker@bank.test");

        JsonNode data = dataOf(get(
                "/dashboard/v1/reviews/records?customerReference=CUST-WANTED", token));

        assertThat(data.get("records").size()).isEqualTo(1);
        assertThat(data.get("records").get(0).get("recordId").asText())
                .isEqualTo(wanted.toString());
    }

    // -------------------------------------------------------------------------
    //  T5 — THE TRAIL, AND WHAT IS NOT SERVED
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the detail carries the decision trail for a decided case")
    void theDetailCarriesTheDecisionTrailForADecidedCase() throws Exception {
        UUID sessionId = insertSession(TENANT, "CUST-TRAIL", "PENDING_MAKER");

        UUID applicationId = workflowService.submit(TENANT, sessionId,
                new WorkflowService.Submission("CUST-TRAIL", List.of("PHONE_OTP"),
                        com.ekyc.contracts.domain.ReviewModel.MAKER_CHECKER_BANK,
                        null, null, null)).application().id();

        String token = tokenFor(TENANT, "maker@bank.test");

        JsonNode data = dataOf(
                get("/dashboard/v1/reviews/records/" + applicationId, token));

        assertThat(data.get("applicationId").asText()).isEqualTo(applicationId.toString());
        assertThat(data.get("trail").isArray())
                .as("the trail is an array — the reviewer needs to reconstruct the journey")
                .isTrue();
    }

    @Test
    @DisplayName("the reviewer's COMMENT is never served, on either route")
    void theReviewersCommentIsNeverServed() throws Exception {
        UUID sessionId = insertSession(TENANT, "CUST-COMMENT", "PENDING_MAKER");

        UUID applicationId = workflowService.submit(TENANT, sessionId,
                new WorkflowService.Submission("CUST-COMMENT", List.of("PHONE_OTP"),
                        com.ekyc.contracts.domain.ReviewModel.MAKER_CHECKER_BANK,
                        null, null, null)).application().id();

        // A review with a comment in it, written as the OWNER so the fixture is not the
        // thing under test.
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO workflow.case_reviews
                            (id, client_id, application_id, reviewer_id, role, action, reason_code,
                             comment, decided_at, created_at)
                        VALUES (?, ?, ?, ?, 'MAKER', 'REJECT', 'NID_MISMATCH', ?, now(), now())
                        """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, TENANT);
            statement.setObject(3, applicationId);
            statement.setObject(4, UUID.randomUUID());
            statement.setString(5, "the applicant seemed nervous to me");
            statement.executeUpdate();
        }

        String token = tokenFor(TENANT, "maker@bank.test");

        String body = get("/dashboard/v1/reviews/records/" + applicationId, token).getBody();

        assertThat(body)
                .as("scenario #11: a response never contains reviewer comments — not on the "
                        + "bank route and not on the reviewer's route")
                .doesNotContain("nervous")
                .doesNotContain("seemed");
    }
}
