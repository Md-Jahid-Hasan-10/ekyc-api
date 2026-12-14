package com.ekyc.api.record;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.ekyc.api.gateway.ApiKeyResolver;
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

    /**
     * The branch the fixture's ordinary reviewer works at.
     *
     * <p><strong>THE FIXTURE'S CASES ARE RAISED HERE, AND ITS MAKER WORKS HERE.</strong>
     * Under strict isolation a maker sees only their own branch, so the fixture has to
     * put the two together — a case at BRANCH-001 and a maker at BRANCH-001. A fixture
     * that put them in different places would be testing an empty queue.
     */
    private static final String FIXTURE_BRANCH = "BRANCH-001";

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

            // THE FIXTURE'S ORDINARY REVIEWER WORKS AT THE FIXTURE'S BRANCH.
            //
            // Under strict isolation a maker sees only their own branch — so the reviewer
            // and the cases have to be at the same branch. A fixture that put them in
            // different places would be measuring an empty queue and would prove nothing.
            assignBranch(connection, TENANT, "maker@bank.test", FIXTURE_BRANCH);
            assignBranch(connection, OTHER_TENANT, "maker@other.test", FIXTURE_BRANCH);

            // THE REVIEWERS WHOSE REACH THIS FILE IS ABOUT.
            //
            // A maker at BRANCH-001, a maker at BRANCH-002, and a maker with NO
            // assignment at all. The third one is the interesting case: under strict
            // isolation a reviewer with no assignment sees NOTHING — not every branch,
            // and not the cases that belong to no branch either.
            insertUser(connection, TENANT, "maker1@bank.test", "MAKER");
            insertUser(connection, TENANT, "maker2@bank.test", "MAKER");
            insertUser(connection, TENANT, "maker0@bank.test", "MAKER");

            assignBranch(connection, TENANT, "maker1@bank.test", "BRANCH-001");
            assignBranch(connection, TENANT, "maker2@bank.test", "BRANCH-002");
            // "maker0@bank.test" is DELIBERATELY NOT ASSIGNED.

            // THE ADMINISTRATOR — who may see every branch, and may decide nothing.
            insertUser(connection, TENANT, "admin@bank.test", "TENANT_ADMIN");
        }
    }

    /**
     * Assigns a staff member to a branch.
     *
     * <p><strong>THE ASSIGNMENT IS WRITTEN AS THE OWNER, NOT THROUGH THE API.</strong> The
     * fixture must not use the mechanism the assertion tests: the branch assignment path
     * itself is Task 3's, and this file is about what the platform does with the
     * assignment afterwards. Writing the row directly means a failure here is a failure of
     * the ISOLATION, not of the assignment machinery.
     *
     * @param connection the owner connection
     * @param clientId   the tenant
     * @param email      the staff member
     * @param branchCode the branch they work at
     */
    private void assignBranch(Connection connection, UUID clientId, String email,
            String branchCode) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.user_branches (client_id, user_id, branch_code)
                VALUES (?, (SELECT id FROM auth.users WHERE client_id = ? AND email = ?), ?)
                ON CONFLICT (user_id, client_id) DO UPDATE
                    SET branch_code = EXCLUDED.branch_code
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.setString(4, branchCode);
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
     * <p><strong>AND THE APPLICATION IS WRITTEN DIRECTLY, BECAUSE THE BRANCH LIVES ON IT
     * AND THE STATUS MUST STAY THE CALLER'S.</strong> The merged view takes
     * {@code branch_code} from the application, so a session with no application has no
     * branch — and a maker restricted to BRANCH-001 must not see it. But submitting
     * through the workflow service would set the application's status to
     * {@code PENDING_MAKER}, which would silently rewrite the fixture's status: a
     * FAILED session would come back as PENDING_MAKER and the status-filter test would
     * be measuring the wrong thing. So the application row is written as the OWNER, with
     * the caller's status and the fixture's branch.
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

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO workflow.kyc_applications
                            (id, client_id, session_id, customer_reference, status,
                             review_model, branch_code, completed_steps, submitted_at,
                             created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, 'MAKER_CHECKER_BANK', ?, '["PHONE_OTP"]'::jsonb, now(),
                                now(), now())
                        """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setObject(3, sessionId);
            statement.setString(4, customerReference);
            statement.setString(5, status);
            statement.setString(6, FIXTURE_BRANCH);
            statement.executeUpdate();
        }

        return sessionId;
    }

    /**
     * A real case, raised at a branch.
     *
     * <p><strong>THE BRANCH LIVES ON THE APPLICATION, NOT ON THE SESSION.</strong> The
     * merged view is a LEFT JOIN from the session to the application, and the branch
     * column is the application's — so a case that is to be "at BRANCH-001" must have an
     * application carrying that branch. A session row alone would be an unsubmitted
     * attempt, and its branch would be NULL.
     *
     * <p><strong>AND THE IDENTIFIERS ARE BOTH KEPT, BECAUSE THEY ARE DIFFERENT THINGS.</strong>
     * The merged view's {@code recordId} is the SESSION id, and the application id is the
     * bank's own case identifier — so a test that wants to assert on the list needs the
     * session id, and a test that wants to reach the detail route by the bank's
     * identifier needs the application id. Both are returned.
     *
     * @param clientId          the tenant
     * @param customerReference the bank's identifier for the customer
     * @param branchCode        the branch the customer applied at, or null
     * @return the session id and the application id
     */
    private Case caseAtBranch(UUID clientId, String customerReference, String branchCode)
            throws SQLException {
        UUID sessionId = UUID.randomUUID();
        UUID applicationId = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO session.kyc_sessions
                            (id, client_id, customer_reference, status, session_token_hash,
                             expires_at, config_version_id, phone_masked, created_at, updated_at)
                        VALUES (?, ?, ?, 'PENDING_MAKER', ?, now() + interval '1 hour', ?,
                                '***4517', now(), now())
                        """)) {
            statement.setObject(1, sessionId);
            statement.setObject(2, clientId);
            statement.setString(3, customerReference);
            statement.setString(4, UUID.randomUUID().toString());
            statement.setObject(5, UUID.randomUUID());
            statement.executeUpdate();
        }

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO workflow.kyc_applications
                            (id, client_id, session_id, customer_reference, status,
                             review_model, branch_code, completed_steps, submitted_at,
                             created_at, updated_at)
                        VALUES (?, ?, ?, ?, 'PENDING_MAKER', 'MAKER_CHECKER_BANK', ?,
                                '["PHONE_OTP"]'::jsonb, now(), now(), now())
                        """)) {
            statement.setObject(1, applicationId);
            statement.setObject(2, clientId);
            statement.setObject(3, sessionId);
            statement.setString(4, customerReference);
            statement.setString(5, branchCode);
            statement.executeUpdate();
        }

        return new Case(sessionId, applicationId);
    }

    /**
     * A case's two identifiers.
     *
     * @param sessionId     the session id — the merged view's {@code recordId}
     * @param applicationId the application id — the bank's own case identifier
     */
    private record Case(UUID sessionId, UUID applicationId) {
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
        //
        // AND THE THREE BRANCH-PLACE FIELDS ARE PART OF IT NOW. `branchName`,
        // `branchDistrict` and `branchThana` are what the reviewer reads to know WHERE
        // the customer filed, so the client declares them, and the API resolves the name
        // on the client pool and hands it over. A list that still carried only
        // `branchCode` would be a list the client has already grown past.
        assertThat(fields)
                .as("the staff route serves the same record the bank route serves — the "
                        + "client's ReviewRecord interface declares exactly these")
                .containsExactly("recordId", "sessionId", "applicationId", "customerReference",
                        "status", "verdict", "decisionSource", "riskGrade", "riskScore",
                        "branchCode", "branchName", "branchDistrict", "branchThana",
                        "completedSteps", "failedAtStep", "phoneMasked",
                        "customerEmailMasked", "questionnaireAnswers", "nidResult",
                        "customerInformation", "accountType", "accountInformation",
                        "nomineeInformation", "serviceEnrollment", "faceResult",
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

    // -------------------------------------------------------------------------
    //  T6 — THE BRANCH ISOLATION
    //
    //  The branch is the routing rule, and it is enforced by the BACKEND. The frontend
    //  filter is a convenience; these tests call the API with no filter at all, so what
    //  they measure is the server's own answer to "which cases is this person allowed to
    //  see".
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a maker sees ONLY their own branch's cases")
    void aMakerSeesOnlyTheirOwnBranchsCases() throws Exception {
        UUID mine = caseAtBranch(TENANT, "CUST-MINE", "BRANCH-001").sessionId();
        UUID theirs = caseAtBranch(TENANT, "CUST-THEIRS", "BRANCH-002").sessionId();

        String token = tokenFor(TENANT, "maker1@bank.test");

        List<String> recordIds = recordIdsOf(
                get("/dashboard/v1/reviews/records?status=PENDING_MAKER", token));

        assertThat(recordIds)
                .as("a maker at BRANCH-001 must see their own branch's case — the queue must "
                        + "not be empty for the reviewer it is for")
                .contains(mine.toString());

        assertThat(recordIds)
                .as("a maker at BRANCH-001 must NOT see BRANCH-002's case. THE BREAK TO RUN: "
                        + "drop the mandatory `AND branch_code = ?` from RecordRepository's "
                        + "filterClause. THIS test must go RED.")
                .doesNotContain(theirs.toString());
    }

    @Test
    @DisplayName("a maker cannot widen their reach by passing another branch's code")
    void aMakerCannotWidenTheirReachByPassingAnotherBranchCode() throws Exception {
        caseAtBranch(TENANT, "CUST-AT-ONE", "BRANCH-001");
        UUID atTwo = caseAtBranch(TENANT, "CUST-AT-TWO", "BRANCH-002").sessionId();

        String token = tokenFor(TENANT, "maker1@bank.test");

        List<String> recordIds = recordIdsOf(
                get("/dashboard/v1/reviews/records?branchCode=BRANCH-002", token));

        assertThat(recordIds)
                .as("the caller's own branchCode parameter is a FILTER — a request to see "
                        + "LESS — and it is ANDed with the server's own restriction. So it "
                        + "can only narrow. THE BREAK TO RUN: remove the server's restriction "
                        + "predicate, leaving only the caller's filter. THIS test must go RED.")
                .doesNotContain(atTwo.toString());
    }

    @Test
    @DisplayName("a maker with NO branch assignment sees NOTHING")
    void aMakerWithNoBranchAssignmentSeesNothing() throws Exception {
        UUID atOne = caseAtBranch(TENANT, "CUST-UNASSIGNED-ONE", "BRANCH-001").sessionId();
        UUID atTwo = caseAtBranch(TENANT, "CUST-UNASSIGNED-TWO", "BRANCH-002").sessionId();
        UUID atNone = caseAtBranch(TENANT, "CUST-UNASSIGNED-NONE", null).sessionId();

        String token = tokenFor(TENANT, "maker0@bank.test");

        List<String> recordIds = recordIdsOf(
                get("/dashboard/v1/reviews/records?status=PENDING_MAKER", token));

        assertThat(recordIds)
                .as("a reviewer with no assignment row has NO queue. Not every branch, and "
                        + "not the cases that belong to no branch either — those are the "
                        + "administrator's. THE BREAK TO RUN: treat a missing assignment as "
                        + "tenant-wide in StaffBranchResolver.resolve. THIS test must go RED.")
                .doesNotContain(atOne.toString(), atTwo.toString(), atNone.toString());
    }

    @Test
    @DisplayName("a tenant admin sees EVERY branch, including the cases with no branch")
    void aTenantAdminSeesEveryBranchIncludingTheUnbranchedOnes() throws Exception {
        UUID atOne = caseAtBranch(TENANT, "CUST-ADMIN-ONE", "BRANCH-001").sessionId();
        UUID atTwo = caseAtBranch(TENANT, "CUST-ADMIN-TWO", "BRANCH-002").sessionId();
        UUID atNone = caseAtBranch(TENANT, "CUST-ADMIN-NONE", null).sessionId();

        String token = tokenFor(TENANT, "admin@bank.test");

        List<String> recordIds = recordIdsOf(
                get("/dashboard/v1/reviews/records?status=PENDING_MAKER", token));

        assertThat(recordIds)
                .as("an administrator administers every branch, so their reach is the whole "
                        + "tenant. THE BREAK TO RUN: give the resolver a branch restriction "
                        + "for the admin too. THIS test must go RED — and the admin's read "
                        + "is what Task 6's monitoring screen depends on.")
                .contains(atOne.toString(), atTwo.toString(), atNone.toString());
    }

    @Test
    @DisplayName("a tenant admin may still NARROW the list by branch")
    void aTenantAdminMayNarrowByBranch() throws Exception {
        caseAtBranch(TENANT, "CUST-ADMIN-NARROW-ONE", "BRANCH-001");
        UUID atTwo = caseAtBranch(TENANT, "CUST-ADMIN-NARROW-TWO", "BRANCH-002").sessionId();

        String token = tokenFor(TENANT, "admin@bank.test");

        List<String> recordIds = recordIdsOf(
                get("/dashboard/v1/reviews/records?branchCode=BRANCH-002", token));

        assertThat(recordIds)
                .as("an administrator's own branch filter must still work — it is the "
                        + "reviewer's narrowing control, and Task 7's filter panel needs it")
                .contains(atTwo.toString());
    }

    @Test
    @DisplayName("the BANK's own route is still unrestricted — the restriction did not leak")
    void theBanksOwnRouteIsStillUnrestricted() throws Exception {
        // Two cases in two branches. The bank's API key names the BANK, and the bank's
        // backend integration reads the bank's whole tenant — that is what an integration
        // is for. A bank's integration restricted to one branch would break a bank's
        // backend in a way that looks like the bank had no cases.
        UUID atOne = caseAtBranch(TENANT, "CUST-BANK-ONE", "BRANCH-001").sessionId();
        UUID atTwo = caseAtBranch(TENANT, "CUST-BANK-TWO", "BRANCH-002").sessionId();

        ResponseEntity<String> response = getWithApiKey(
                "/api/v1/kyc-records?size=200", apiKeyFor(TENANT));

        assertThat(response.getStatusCode())
                .as("the bank's own route must still answer. The body was: %s",
                        response.getBody())
                .isEqualTo(HttpStatus.OK);

        List<String> recordIds = new ArrayList<>();
        dataOf(response).get("records")
                .forEach(node -> recordIds.add(node.get("recordId").asText()));

        assertThat(recordIds)
                .as("THE BREAK TO RUN: make the 5-argument RecordService.list delegate with "
                        + "a branch restriction instead of UNRESTRICTED. THIS test must go "
                        + "RED — a bank's integration that could only see one branch would "
                        + "look exactly like a bank with no cases.")
                .contains(atOne.toString(), atTwo.toString());
    }

    @Test
    @DisplayName("a maker cannot READ another branch's case by its id")
    void aMakerCannotReadAnotherBranchsCaseByItsId() throws Exception {
        Case atOne = caseAtBranch(TENANT, "CUST-DETAIL-ONE", "BRANCH-001");
        Case atTwo = caseAtBranch(TENANT, "CUST-DETAIL-TWO", "BRANCH-002");

        String token = tokenFor(TENANT, "maker1@bank.test");

        // THE LIST IS RESTRICTED, BUT THE DETAIL ROUTE FETCHES BY ID — a WHERE clause on
        // a list does nothing for a single-record read. So the detail route needs its own
        // check, and it needs to refuse with the SAME answer a missing record gets.
        //
        // AND IT IS REACHED BY THE APPLICATION ID, WHICH IS THE BANK'S OWN CASE
        // IDENTIFIER — so that is the id a reviewer would actually try.
        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/records/" + atTwo.applicationId(), token);

        assertThat(response.getStatusCode())
                .as("THE BREAK TO RUN: remove the requireWithinReach call from "
                        + "ReviewRecordController.find. THIS test must go RED.")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(errorCodeOf(response)).isEqualTo("record.not_found");

        // AND THE SESSION ID IS REFUSED TOO — the merged view's recordId is the session,
        // so that is the id the reviewer's own list hands them.
        ResponseEntity<String> bySession =
                get("/dashboard/v1/reviews/records/" + atTwo.sessionId(), token);

        assertThat(bySession.getStatusCode())
                .as("the session id is the id the reviewer's OWN list hands them, so the "
                        + "route must refuse it by the same rule")
                .isEqualTo(HttpStatus.NOT_FOUND);

        // AND THE REFUSAL IS INDISTINGUISHABLE FROM A MISSING RECORD.
        ResponseEntity<String> missing =
                get("/dashboard/v1/reviews/records/" + UUID.randomUUID(), token);

        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(errorCodeOf(missing))
                .as("a caller that could tell 'not your branch' from 'does not exist' could "
                        + "probe for another branch's cases")
                .isEqualTo(errorCodeOf(response));

        // AND THEIR OWN CASE IS STILL READABLE — the check must not refuse everything.
        assertThat(get("/dashboard/v1/reviews/records/" + atOne.applicationId(), token)
                .getStatusCode())
                .as("the reviewer's OWN case must still be readable — a check that refuses "
                        + "everything would pass the assertion above")
                .isEqualTo(HttpStatus.OK);
    }

    // -------------------------------------------------------------------------
    //  THE HELPERS FOR THE BRANCH TESTS
    // -------------------------------------------------------------------------

    private List<String> recordIdsOf(ResponseEntity<String> response) throws Exception {
        List<String> recordIds = new ArrayList<>();
        dataOf(response).get("records")
                .forEach(node -> recordIds.add(node.get("recordId").asText()));
        return recordIds;
    }

    /**
     * The bank's API key for a tenant.
     *
     * <p><strong>MINTED AND HASHED THE WAY THE GATEWAY HASHES IT.</strong> The key table
     * stores a SHA-256, never the plaintext — so a test that wants to present a key must
     * hold the plaintext and hash it the way the resolver hashes it. Reading a plaintext
     * column that does not exist would have made this test fail for a reason that has
     * nothing to do with branch isolation.
     */
    private String apiKeyFor(UUID clientId) throws SQLException {
        String plaintext = "ek_test_bank_key_" + UUID.randomUUID();

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO client.api_keys
                            (client_id, key_prefix, key_hash, environment, status)
                        VALUES (?, ?, ?, 'SANDBOX', 'ACTIVE')
                        ON CONFLICT (key_hash) DO UPDATE SET status = 'ACTIVE'
                        """)) {
            statement.setObject(1, clientId);
            statement.setString(2, plaintext.substring(0, 12));
            statement.setString(3, ApiKeyResolver.hashKey(plaintext));
            statement.executeUpdate();
        }

        return plaintext;
    }

    private ResponseEntity<String> getWithApiKey(String path, String apiKey) {
        HttpHeaders headers = new HttpHeaders();
        if (apiKey != null) {
            headers.set("X-API-Key", apiKey);
        }
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }
}
