package com.ekyc.api.risk;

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
 * THE RISK, OVER HTTP — the three claims that can only be proved at the edge.
 *
 * <p><strong>WHY THIS FILE EXISTS ALONGSIDE {@code RiskModuleIT}.</strong> The module
 * test drives the services directly, which is the right level for the ARITHMETIC — the
 * score, the breakdown, the snapshot, the audit trail. But three of the requirement's
 * claims are about what a CALLER receives, and no service-level test can see them:
 *
 * <ol>
 *   <li><strong>A MAKER AND A CHECKER GET 403.</strong> The requirement says so in
 *       words. The role check lives in the controller, so only an HTTP request proves
 *       it — and the shape of the refusal matters too, because a 400 (a complaint about
 *       the body) is a DIFFERENT ANSWER from a 403 (a complaint about the caller).</li>
 *   <li><strong>THE LIST CAN BE FILTERED BY RISK LEVEL.</strong> The filter is a query
 *       parameter on the reviewer's queue, and the only way to see it work is to put
 *       two cases with different grades in front of it.</li>
 *   <li><strong>NO CUSTOMER-FACING ROUTE EVER RETURNS THE RISK.</strong> This is a
 *       claim about ABSENCE, and absence is the hardest kind to test: it needs the
 *       customer's own routes to be called and their bodies to be searched.</li>
 * </ol>
 *
 * <p><strong>THE TOKEN IS A REAL LOGIN.</strong> A hand-minted token would skip the
 * {@code sub}-UUID parsing, the ACTIVE check, the token-version check and the
 * {@code setDetails(userId)} wiring — and the ROLE check reads the tenant's own rows
 * through {@code AuthService.rolesOf}, so a minted token would have to carry the roles
 * too, and then the test would be proving its own setup rather than the platform.
 *
 * <p><strong>AND THE TENANT IS CREATED THROUGH {@code client.create_client}.</strong>
 * That function is what seeds a new tenant's risk matrix, so a tenant inserted with a
 * plain INSERT would have NO matrix — and the admin's GET would then answer "no matrix"
 * instead of the default, and every assertion about the matrix would be about a tenant
 * that cannot exist in production.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class RiskHttpIT {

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

    private static final UUID TENANT = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private static final UUID OTHER_TENANT =
            UUID.fromString("44444444-4444-4444-4444-444444444444");

    // -------------------------------------------------------------------------
    //  THE FIXTURE
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {
            createTenant(connection, TENANT, "IT Risk Bank");
            createTenant(connection, OTHER_TENANT, "IT Other Risk Bank");

            insertUser(connection, TENANT, "admin@bank.test", "TENANT_ADMIN");
            insertUser(connection, TENANT, "maker@bank.test", "MAKER");
            insertUser(connection, TENANT, "checker@bank.test", "CHECKER");
            insertUser(connection, OTHER_TENANT, "admin@other.test", "TENANT_ADMIN");

            // THE REVIEWERS WORK AT THE BRANCH THE FIXTURE'S CASES ARE RAISED AT.
            //
            // A maker sees only their own branch, so the fixture's reviewer and the
            // fixture's cases have to be at the same branch. Without this the reviewer
            // would see an empty queue, and the risk-filter test would be measuring an
            // empty list rather than the filter.
            assignBranch(connection, TENANT, "maker@bank.test", FIXTURE_BRANCH);
            assignBranch(connection, TENANT, "checker@bank.test", FIXTURE_BRANCH);
        }
    }

    /**
     * The branch the fixture's reviewers work at, and the branch its cases are raised
     * at.
     *
     * <p><strong>THE TWO MUST MATCH.</strong> Under strict isolation a reviewer sees only
     * their own branch, so a case raised at no branch is invisible to a reviewer at
     * BRANCH-001 — and the filter tests here would be measuring an empty queue.
     */
    private static final String FIXTURE_BRANCH = "BRANCH-001";

    /**
     * Assigns a staff member to a branch.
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

    /**
     * Creates a tenant THROUGH {@code client.create_client}, so that it gets its risk
     * matrix.
     *
     * <p><strong>A PLAIN INSERT WOULD NOT DO.</strong> The matrix is seeded by the
     * onboarding FUNCTION, and a tenant inserted behind its back would have none. The
     * admin's GET would then answer "this tenant has no matrix" — a state no real
     * tenant is in — and the test would be proving something about a fiction.
     *
     * <p><strong>AND THE TENANT IS REMOVED FIRST, BECAUSE THE FUNCTION IS NOT
     * IDEMPOTENT.</strong> Every test in this class runs against the same container, so
     * the second test would find the tenant already there and the function would refuse
     * with a duplicate key. The delete cascades to the matrix, the settings and the
     * steps — but the AUDIT TRAIL has no foreign key, because a trail outlives the thing
     * it describes — so those rows are removed by hand.
     *
     * @param connection the owner's connection
     * @param clientId   the tenant
     * @param name       the tenant's name
     */
    private void createTenant(Connection connection, UUID clientId, String name)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM client.client_change_audit WHERE client_id = ?")) {
            statement.setObject(1, clientId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM client.clients WHERE id = ?")) {
            statement.setObject(1, clientId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT client.create_client(?, ?, 'SANDBOX', 'it@bank.test')")) {
            statement.setObject(1, clientId);
            statement.setString(2, name);
            statement.execute();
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
     * A session row, so a case can be built on it.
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

    /**
     * Gives a case a risk score, in BOTH places the platform keeps one.
     *
     * <p><strong>THERE ARE TWO TABLES, AND THEY SERVE TWO DIFFERENT READERS.</strong>
     * {@code client.tenant_risk_scores} holds the score WITH ITS BREAKDOWN, and it is
     * what the score endpoint reads. {@code workflow.kyc_applications.risk_grade} is
     * what the merged record view projects, and it is what the list filter reads. The
     * automatic scoring writes both, and a case that has a grade in one and not the
     * other is a case the platform would never produce.
     *
     * <p><strong>AND THE SCORE IS WRITTEN DIRECTLY, AND THAT IS THE POINT.</strong> The
     * automatic scoring is proved by the module test, from real customer facts. This
     * file needs two cases with KNOWN, DIFFERENT grades so that the filter's behaviour
     * can be read off the answer — and a filter that cannot be exercised cannot be
     * proved.
     *
     * @param applicationId the case
     * @param grade         the grade
     * @param score         the score
     */
    private void setRisk(UUID applicationId, String grade, String score) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        UPDATE workflow.kyc_applications
                           SET risk_grade = ?, risk_score = ?
                         WHERE id = ?
                        """)) {
            statement.setString(1, grade);
            statement.setBigDecimal(2, new java.math.BigDecimal(score));
            statement.setObject(3, applicationId);
            statement.executeUpdate();
        }

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO client.tenant_risk_scores
                            (client_id, application_id, score, grade, breakdown,
                             matrix_version, engine_version, source)
                        VALUES (?, ?, ?, ?, '{}'::jsonb, 1, 'risk-engine-1.0.0', 'AUTOMATIC')
                        ON CONFLICT (client_id, application_id) DO UPDATE
                           SET grade = EXCLUDED.grade, score = EXCLUDED.score
                        """)) {
            statement.setObject(1, TENANT);
            statement.setObject(2, applicationId);
            statement.setBigDecimal(3, new java.math.BigDecimal(score));
            statement.setString(4, grade);
            statement.executeUpdate();
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  THE HELPERS
    // -------------------------------------------------------------------------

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

    private ResponseEntity<String> put(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> get(String path, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    /**
     * A GET with the CUSTOMER's session token.
     *
     * <p><strong>A DIFFERENT HEADER, BECAUSE IT IS A DIFFERENT CREDENTIAL.</strong> The
     * staff JWT arrives in {@code Authorization}; the customer's session token arrives in
     * {@code X-Session-Token}. Sending the session token as a bearer token would have
     * the staff filter refuse it, and the test would be measuring a 401 instead of the
     * body — which is exactly the trap this helper exists to avoid.
     *
     * @param path         the route
     * @param sessionToken the customer's session token
     * @return the response
     */
    private ResponseEntity<String> getAsCustomer(String path, String sessionToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Session-Token", sessionToken);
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
    //  T1 — THE MATRIX IS THE TENANT ADMINISTRATOR'S
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the tenant administrator reads their own matrix, and it is the default")
    void theTenantAdministratorReadsTheirOwnMatrix() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response =
                get("/dashboard/v1/settings/risk-matrix", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("version").asInt())
                .as("a tenant that has never touched its matrix is on version 1 — the "
                        + "platform's default")
                .isEqualTo(1);

        assertThat(data.get("factors")).isNotEmpty();
        assertThat(data.get("thresholds")).isNotEmpty();
    }

    @Test
    @DisplayName("a MAKER gets 403 on the matrix — and a CHECKER gets 403 too")
    void aMakerAndACheckerGet403OnTheMatrix() {
        for (String email : List.of("maker@bank.test", "checker@bank.test")) {
            String token = tokenFor(TENANT, email);

            ResponseEntity<String> read =
                    get("/dashboard/v1/settings/risk-matrix", token);

            assertThat(read.getStatusCode())
                    .as("%s must not read the risk matrix", email)
                    .isEqualTo(HttpStatus.FORBIDDEN);
        }
    }

    @Test
    @DisplayName("a MAKER gets 403 on WRITING the matrix — whatever the body says")
    void aMakerGets403OnWritingTheMatrixWhateverTheBodySays() throws Exception {
        String token = tokenFor(TENANT, "maker@bank.test");

        // A WELL-FORMED BODY. The refusal must not depend on the body being right — a
        // maker who sent rubbish is still a maker, and still refused.
        ResponseEntity<String> wellFormed = put("/dashboard/v1/settings/risk-matrix", """
                {"factors":[{"code":"PROFESSION","label":"Profession","weight":1.0,
                "missingPoints":0,"values":[{"code":"SALARIED","label":"Salaried","points":10},
                {"code":"__MISSING__","label":"Not collected","points":0}]}],
                 "thresholds":[{"band":"LOW","grade":"LOW","minimumScore":0}]}
                """, token);

        assertThat(wellFormed.getStatusCode())
                .as("a maker must be refused with a 403 — a 400 would be a complaint about "
                        + "their body, which is not why they were refused")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCodeOf(wellFormed)).isEqualTo("auth.forbidden");

        // AND A MALFORMED BODY. The refusal must be the SAME refusal.
        ResponseEntity<String> malformed = put("/dashboard/v1/settings/risk-matrix",
                "{\"factors\":[],\"thresholds\":[]}", token);

        assertThat(malformed.getStatusCode())
                .as("the role is checked BEFORE the body, so a maker with a malformed body "
                        + "is refused for the same reason as one with a good body")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCodeOf(malformed))
                .as("the refusal is the SAME refusal — the body was never the subject")
                .isEqualTo(errorCodeOf(wellFormed));
    }

    @Test
    @DisplayName("a CHECKER gets 403 on writing the matrix too")
    void aCheckerGets403OnWritingTheMatrix() {
        String token = tokenFor(TENANT, "checker@bank.test");

        ResponseEntity<String> response = put("/dashboard/v1/settings/risk-matrix", """
                {"factors":[{"code":"PROFESSION","label":"Profession","weight":1.0,
                "missingPoints":0,"values":[{"code":"SALARIED","label":"Salaried","points":10},
                {"code":"__MISSING__","label":"Not collected","points":0}]}],
                 "thresholds":[{"band":"LOW","grade":"LOW","minimumScore":0}]}
                """, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("the tenant administrator's own bad matrix is a 422 that says what is wrong")
    void theAdministratorsOwnBadMatrixIs422() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        // THE WEIGHTS DO NOT ADD UP. The tenant administrator may try, and the answer
        // must name the problem — not the body's shape, but the rule it broke.
        ResponseEntity<String> response = put("/dashboard/v1/settings/risk-matrix", """
                {"factors":[{"code":"PROFESSION","label":"Profession","weight":0.9,
                "missingPoints":0,"values":[{"code":"SALARIED","label":"Salaried","points":10},
                {"code":"__MISSING__","label":"Not collected","points":0}]}],
                 "thresholds":[{"band":"LOW","grade":"LOW","minimumScore":0}]}
                """, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.invalid_risk_weights");

        JsonNode error = json.readTree(response.getBody()).get("error");
        assertThat(error.get("details").get("weightTotal").asDouble())
                .as("the refusal names the total the tenant has to fix")
                .isEqualTo(0.9);
    }

    @Test
    @DisplayName("one tenant's administrator cannot change another tenant's matrix")
    void oneTenantsAdministratorCannotChangeAnotherTenantsMatrix() throws Exception {
        String token = tokenFor(OTHER_TENANT, "admin@other.test");

        // THE MATRIX IS READ FROM THE JWT'S TENANT, AND THERE IS NO TENANT IN THE BODY.
        // So this request CANNOT name the other tenant — and the change lands on the
        // CALLER'S OWN matrix, or nowhere.
        ResponseEntity<String> response = put("/dashboard/v1/settings/risk-matrix", """
                {"factors":[{"code":"PROFESSION","label":"Profession","weight":1.0,
                "missingPoints":0,"values":[{"code":"SALARIED","label":"Salaried","points":10},
                {"code":"__MISSING__","label":"Not collected","points":0}]}],
                 "thresholds":[{"band":"LOW","grade":"LOW","minimumScore":0}]}
                """, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        // AND THE OTHER TENANT'S MATRIX IS UNTOUCHED.
        JsonNode otherMatrix = dataOf(
                get("/dashboard/v1/settings/risk-matrix", tokenFor(TENANT, "admin@bank.test")));

        assertThat(otherMatrix.get("version").asInt())
                .as("the other tenant's matrix must still be version 1 — the change landed "
                        + "on the CALLER's tenant, not on this one")
                .isEqualTo(1);
    }

    // -------------------------------------------------------------------------
    //  T2 — THE SCORE IS THE REVIEWERS'
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a MAKER reads a case's score, and a CHECKER reads it too")
    void aMakerAndACheckerReadACasesScore() throws Exception {
        UUID sessionId = insertSession(TENANT, "CUST-RISK-READ", "PENDING_MAKER");

        UUID applicationId = workflowService.submit(TENANT, sessionId,
                new WorkflowService.Submission("CUST-RISK-READ", List.of("PHONE_OTP"),
                        com.ekyc.contracts.domain.ReviewModel.MAKER_CHECKER_BANK,
                        null, null, FIXTURE_BRANCH)).application().id();

        setRisk(applicationId, "MEDIUM", "42.5");

        for (String email : List.of("maker@bank.test", "checker@bank.test")) {
            String token = tokenFor(TENANT, email);

            ResponseEntity<String> response =
                    get("/dashboard/v1/reviews/risk/" + applicationId, token);

            assertThat(response.getStatusCode())
                    .as("%s must be able to read a case's risk", email)
                    .isEqualTo(HttpStatus.OK);

            JsonNode data = dataOf(response);
            assertThat(data.get("grade").asText()).isEqualTo("MEDIUM");
        }
    }

    @Test
    @DisplayName("the TENANT ADMINISTRATOR gets 403 on a case's score — the administrator "
            + "sets the rules, the reviewers work under them")
    void theTenantAdministratorGets403OnACasesScore() throws Exception {
        UUID sessionId = insertSession(TENANT, "CUST-RISK-ADMIN", "PENDING_MAKER");

        UUID applicationId = workflowService.submit(TENANT, sessionId,
                new WorkflowService.Submission("CUST-RISK-ADMIN", List.of("PHONE_OTP"),
                        com.ekyc.contracts.domain.ReviewModel.MAKER_CHECKER_BANK,
                        null, null, FIXTURE_BRANCH)).application().id();

        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/risk/" + applicationId, token);

        assertThat(response.getStatusCode())
                .as("a person who can change the matrix must not also read the cases it "
                        + "scores — that is both halves of the control in one pair of hands")
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("a case with NO score is a 200 that says so — not a 404, and not a 500")
    void aCaseWithNoScoreIsTwoHundredThatSaysSo() throws Exception {
        UUID sessionId = insertSession(TENANT, "CUST-RISK-NONE", "PENDING_MAKER");

        // A CASE WITH NO SCORE — the score columns are empty, and there is no row in
        // the risk table.
        UUID applicationId = workflowService.submit(TENANT, sessionId,
                new WorkflowService.Submission("CUST-RISK-NONE", List.of("PHONE_OTP"),
                        com.ekyc.contracts.domain.ReviewModel.MAKER_CHECKER_BANK,
                        null, null, FIXTURE_BRANCH)).application().id();

        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/risk/" + applicationId, token);

        assertThat(response.getStatusCode())
                .as("a case with no score is a fact about the case, not a missing "
                        + "resource — and it is certainly not a broken platform")
                .isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("grade").asText())
                .as("the console needs to be able to say 'No risk score yet' — so the "
                        + "absence is named, not left as a missing field")
                .isEqualTo("NOT_SCORED");

        assertThat(data.get("score").isNull())
                .as("and there is no score, which is different from a score of zero")
                .isTrue();

        assertThat(data.get("breakdown").isArray())
                .as("the breakdown is an empty array, not null — the client iterates it")
                .isTrue();
        assertThat(data.get("breakdown").size()).isZero();
    }

    // -------------------------------------------------------------------------
    //  T3 — THE LIST FILTER
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the reviewer's queue filters by risk level")
    void theReviewersQueueFiltersByRiskLevel() throws Exception {
        UUID highSession = insertSession(TENANT, "CUST-RISK-HIGH", "PENDING_MAKER");
        UUID lowSession = insertSession(TENANT, "CUST-RISK-LOW", "PENDING_MAKER");

        UUID highApplication = workflowService.submit(TENANT, highSession,
                new WorkflowService.Submission("CUST-RISK-HIGH", List.of("PHONE_OTP"),
                        com.ekyc.contracts.domain.ReviewModel.MAKER_CHECKER_BANK,
                        null, null, FIXTURE_BRANCH)).application().id();

        UUID lowApplication = workflowService.submit(TENANT, lowSession,
                new WorkflowService.Submission("CUST-RISK-LOW", List.of("PHONE_OTP"),
                        com.ekyc.contracts.domain.ReviewModel.MAKER_CHECKER_BANK,
                        null, null, FIXTURE_BRANCH)).application().id();

        setRisk(highApplication, "HIGH", "88.0");
        setRisk(lowApplication, "LOW", "5.0");

        String token = tokenFor(TENANT, "maker@bank.test");

        JsonNode high = dataOf(
                get("/dashboard/v1/reviews/records?riskGrade=HIGH", token));

        List<String> highIds = new ArrayList<>();
        high.get("records").forEach(node -> highIds.add(node.get("recordId").asText()));

        assertThat(highIds)
                .as("the HIGH filter returns the HIGH case")
                .contains(highSession.toString());
        assertThat(highIds)
                .as("and NOT the LOW one — a filter that returned everything would look "
                        + "the same in a summary but not in a reviewer's queue")
                .doesNotContain(lowSession.toString());

        JsonNode low = dataOf(
                get("/dashboard/v1/reviews/records?riskGrade=LOW", token));

        List<String> lowIds = new ArrayList<>();
        low.get("records").forEach(node -> lowIds.add(node.get("recordId").asText()));

        assertThat(lowIds).contains(lowSession.toString());
        assertThat(lowIds).doesNotContain(highSession.toString());
    }

    // -------------------------------------------------------------------------
    //  T4 — THE CUSTOMER NEVER SEES THE RISK
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("NO customer-facing route returns the risk — and the search is over the "
            + "WHOLE body, not a field")
    void noCustomerFacingRouteReturnsTheRisk() throws Exception {
        UUID sessionId = insertSession(TENANT, "CUST-RISK-CUSTOMER", "PENDING_MAKER");

        UUID applicationId = workflowService.submit(TENANT, sessionId,
                new WorkflowService.Submission("CUST-RISK-CUSTOMER", List.of("PHONE_OTP"),
                        com.ekyc.contracts.domain.ReviewModel.MAKER_CHECKER_BANK,
                        null, null, FIXTURE_BRANCH)).application().id();

        setRisk(applicationId, "HIGH", "88.0");

        // THE CUSTOMER'S OWN ROUTES, called with a session token.
        String sessionToken = sessionTokenFor(sessionId);

        List<String> customerRoutes = List.of(
                "/verify/v1/session",
                "/verify/v1/steps/PHONE_OTP",
                "/verify/v1/resume/continue/code");

        for (String route : customerRoutes) {
            ResponseEntity<String> response = getAsCustomer(route, sessionToken);

            String body = response.getBody() == null ? "" : response.getBody();

            assertThat(body)
                    .as("the customer's route %s must not carry a risk score. The body "
                            + "was: %s", route, body)
                    .doesNotContain("riskScore")
                    .doesNotContain("riskGrade")
                    .doesNotContain("risk_score")
                    .doesNotContain("risk_grade")
                    .doesNotContain("88.0");
        }
    }

    @Test
    @DisplayName("the customer's own session read does not carry a risk field at all")
    void theCustomersOwnSessionReadDoesNotCarryARiskField() throws Exception {
        UUID sessionId = insertSession(TENANT, "CUST-RISK-SHAPE", "PENDING_MAKER");

        String sessionToken = sessionTokenFor(sessionId);

        ResponseEntity<String> response = getAsCustomer("/verify/v1/session", sessionToken);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        List<String> fields = new ArrayList<>();
        data.fieldNames().forEachRemaining(fields::add);

        assertThat(fields)
                .as("the customer's own view of their journey names no risk field — a "
                        + "field that is present and null is still a field, and the "
                        + "customer's client would read it")
                .noneMatch(field -> field.toLowerCase(java.util.Locale.ROOT).contains("risk"));
    }

    /**
     * A session token for a customer.
     *
     * <p><strong>THE TOKEN IS THE SESSION'S OWN, NOT A STAFF TOKEN.</strong> The claim
     * under test is that the CUSTOMER's routes do not carry the risk, so the caller
     * must be a customer — a maker's token would prove nothing about the customer's
     * view.
     *
     * @param sessionId the session
     * @return the session token
     */
    private String sessionTokenFor(UUID sessionId) throws SQLException {
        String token = UUID.randomUUID().toString();

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        UPDATE session.kyc_sessions
                           SET session_token_hash = ?
                         WHERE id = ?
                        """)) {
            statement.setString(1, hashOf(token));
            statement.setObject(2, sessionId);
            statement.executeUpdate();
        }

        return token;
    }

    /**
     * The hash the platform stores for a session token.
     *
     * <p><strong>THE PLATFORM'S OWN HASHER IS USED, NOT A COPY OF IT.</strong> The
     * session token is stored as a hash, and the filter hashes what it is given and
     * compares. A copy of the hash in the test could drift from the real one — and a
     * drifted hash would make the token refused, and the test would be measuring a 401
     * instead of the body.
     *
     * @param token the plain token
     * @return the stored hash
     */
    private String hashOf(String token) {
        return com.ekyc.api.gateway.SessionTokenResolver.hashToken(token);
    }
}
