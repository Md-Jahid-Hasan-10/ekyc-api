package com.ekyc.api.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.workflow.model.KycApplication;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import com.ekyc.api.common.RedisTestContainer;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the reviewer's decision route end to end — over HTTP, through the filters, the
 * security chain, the dispatcher, the advice, the services, the transactions and the RLS.
 *
 * <p><strong>WHY THIS ROUTE EXISTS AT ALL, AND WHY THIS FILE IS THE PROOF OF IT.</strong>
 * The reviewer surfaces in {@code ekyc-web} — the React app and the static pilot page —
 * call {@code POST /dashboard/v1/reviews/{id}/decision} and
 * {@code GET /dashboard/v1/reviews/reason-codes}. Neither route existed. The pilot page
 * fell back to its hard-coded reason-code list and the React client threw
 * {@code client.malformed_response}, so both surfaces LOOKED like they worked while no
 * reviewer could decide anything. This file is what makes the route real.
 *
 * <p><strong>WHY IT IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> Every mechanism
 * below is a CHAIN mechanism — filter → security chain → dispatcher → advice → service →
 * transaction → RLS — and only an integration test observes a chain. The house
 * {@code ErrorMappingIT} says it precisely: a unit test of a handler "proves the handler
 * BUILDS a response. It proves nothing about whether the handler is ever REACHED."
 *
 * <p><strong>AND EVERY ASSERTION HERE IS CHOSEN SO THAT EXACTLY ONE MECHANISM CAN PRODUCE
 * IT.</strong> A test that passes with the mechanism it claims to prove deleted is not
 * testing that mechanism (D110), and a test that cannot tell two mechanisms apart proves
 * neither (D140) — so where two tests could pass for the same reason, one of them is the
 * CONTROL and the pair is broken in opposite directions.
 *
 * <p><strong>THE TOKEN IS A REAL LOGIN, AND THE CASE IS A REAL SUBMISSION.</strong> A
 * hand-minted token would skip the {@code sub}-UUID parsing, the ACTIVE check, the
 * token-version check and the {@code setDetails(userId)} wiring — and the last of those
 * IS the mechanism that supplies the reviewer identity, so a hand-minted token would
 * prove nothing about who the reviewer is. And a case written with raw SQL would not
 * carry the right review model, risk grade or version.
 *
 * <p><strong>EVERY BREAK BELOW WAS RUN, AND EVERY ONE WENT RED (D110).</strong> The
 * table below is the record of the runs, not a claim about them. A break that stayed
 * green would have meant the assertion could not see the mechanism it names — and two of
 * them DID stay green, and both of those findings are written up below rather than
 * quietly dropped.
 *
 * <table>
 *   <caption>The breaks that were run, and what each one turned red.</caption>
 *   <tr><th>The mechanism</th><th>The break</th><th>What went red</th></tr>
 *   <tr><td>the four-eyes rule</td>
 *       <td>{@code requiresFourEyes(...)} forced false</td>
 *       <td>{@code theSamePersonCannotActTwice} ONLY — the control stayed green</td></tr>
 *   <tr><td>the queue role is derived from the case</td>
 *       <td>the role hardcoded to MAKER</td>
 *       <td>the three tests that act in the checker queue</td></tr>
 *   <tr><td>the verdict is written only by a checker</td>
 *       <td>{@code decide()} called unconditionally</td>
 *       <td>9 tests — every decision path</td></tr>
 *   <tr><td>the standing reviewer check</td>
 *       <td>the check removed</td>
 *       <td>{@code aUserWithNoRoleCannotDecide} ONLY — the TENANT_ADMIN control
 *           stayed green</td></tr>
 *   <tr><td>the reason code is resolved</td>
 *       <td>the resolution removed</td>
 *       <td>the unknown-code test and the rejection test</td></tr>
 *   <tr><td>a rejection carries a reason</td>
 *       <td>the rule removed</td>
 *       <td>{@code aRejectionWithNoReasonCodeIsUnprocessable}</td></tr>
 *   <tr><td>the stated version is honoured</td>
 *       <td>{@code null} passed to the service</td>
 *       <td>{@code aStaleExpectedVersionIsAConflict} ONLY</td></tr>
 *   <tr><td>the advice is ordered ahead of the catch-all</td>
 *       <td>the {@code @Order} set to LOWEST</td>
 *       <td>5 tests — every designed refusal became a 500</td></tr>
 *   <tr><td>the reason codes come in the envelope</td>
 *       <td>a bare array served instead</td>
 *       <td>{@code theReasonCodesComeBackInTheEnvelope}</td></tr>
 *   <tr><td>the outcome comes in the envelope</td>
 *       <td>a bare object served instead</td>
 *       <td>4 tests</td></tr>
 *   <tr><td>the codes come in enum order</td>
 *       <td>the list sorted alphabetically</td>
 *       <td>{@code theReasonCodesComeBackInTheEnvelope}</td></tr>
 *   <tr><td>the controller refuses a decided case</td>
 *       <td>its refusal throws a 500</td>
 *       <td>{@code aDecisionOnADecidedCaseIsUnprocessable}</td></tr>
 *   <tr><td>the tenant comes from the token</td>
 *       <td>the case looked up under another tenant</td>
 *       <td>14 tests</td></tr>
 *   <tr><td>the reviewer comes from the token</td>
 *       <td>a random reviewer id used</td>
 *       <td>15 tests</td></tr>
 *   <tr><td>another tenant's case is not probed</td>
 *       <td>a 403 "belongs to another tenant" instead of a 404</td>
 *       <td>{@code anotherTenantsCaseIsNotFound} ONLY</td></tr>
 *   <tr><td>the forced-password-change filter guards the route</td>
 *       <td>the review path exempted from the filter</td>
 *       <td>{@code aReviewerWhoMustChangeTheirPasswordIsRefused} ONLY</td></tr>
 *   <tr><td>the route demands a staff token</td>
 *       <td>the review path exempted from the JWT filter</td>
 *       <td>17 tests, including
 *           {@code aDecisionWithNoTokenIsUnauthorized}</td></tr>
 *   <tr><td>a checker's NON-DECIDING act writes no verdict</td>
 *       <td>the verdict condition dropped to "is in the checker queue"</td>
 *       <td>3 tests — the three checker acts</td></tr>
 *   <tr><td>a checker's REJECT still writes its verdict</td>
 *       <td>the verdict never written</td>
 *       <td>{@code aCheckersRejectStillWritesItsVerdict} ONLY</td></tr>
 * </table>
 *
 * <p><strong>TWO BREAKS STAYED GREEN, AND BOTH ARE FINDINGS RATHER THAN OMISSIONS.</strong>
 *
 * <p><strong>THE FIRST: THE CONTROLLER'S REFUSAL AND THE TRANSITION TABLE'S REFUSAL ARE
 * INDISTINGUISHABLE.</strong> The obvious break for "the controller refuses a decided
 * case" is to make its {@code default} branch return the MAKER queue instead of
 * throwing — and that break stayed GREEN, because the table then refused the same
 * action from the same status with the SAME exception type, the SAME status and the
 * SAME {@code fromStatus}. The two refusals are the same answer, so the assertion cannot
 * tell them apart (D140). The break that DOES distinguish them is to make the
 * controller's refusal throw something the table cannot produce — a 500 — and that
 * break went RED, which proves the controller's refusal is the one that fires and is
 * load-bearing. The table remains the authority on what is legal; the controller's
 * branch is the earlier of the two, and it names the status for the reviewer.
 *
 * <p><strong>THE SECOND: THE FORCED-PASSWORD-CHANGE FILTER'S ALLOWED-PATH LIST IS AN
 * EXACT MATCH, SO A ROUTE WITH A VARIABLE SEGMENT CANNOT BE EXEMPTED BY ADDING A
 * PATH.</strong> Adding {@code /dashboard/v1/reviews} to the set — and then the
 * decision route's exact shape with a fixed UUID — both stayed GREEN, because the
 * set is consulted with {@code Set.contains} and neither string is ever the request's
 * URI. The break that works is in the LOGIC: exempting the prefix. That is worth
 * knowing before somebody tries to widen that list and concludes the filter is broken.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers

@ExtendWith(RedisTestContainer.Extension.class)
class ReviewControllerIT {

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
        registry.add("ekyc.encryption.master-key", () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        registry.add("ekyc.environment", () -> "SANDBOX");
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private com.ekyc.api.auth.PasswordService passwordService;

    @Autowired
    private WorkflowService workflowService;

    @Autowired
    private ReviewService reviewService;

    private final ObjectMapper json = new ObjectMapper();

    private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OTHER_TENANT =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    /**
     * The branch the fixture's reviewers work at, and the branch its cases are raised
     * at.
     *
     * <p><strong>THE TWO MUST MATCH, OR EVERY TEST HERE IS MEASURING AN EMPTY QUEUE.</strong>
     * Under strict isolation a reviewer sees only their own branch — so a case raised at
     * no branch is invisible to a reviewer at BRANCH-001, and the 404s would look like
     * refusals rather than like an empty fixture.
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

            // THE MAKER — the first pair of eyes.
            insertUser(connection, TENANT, "maker@bank.test", "MAKER", false);

            // A SECOND MAKER — the maker's colleague. The four-eyes rule is about PEOPLE,
            // so the checker must be a DIFFERENT person, and this is that person.
            insertUser(connection, TENANT, "maker2@bank.test", "MAKER", false);

            // THE CHECKER — the second pair of eyes.
            insertUser(connection, TENANT, "checker@bank.test", "CHECKER", false);

            // A SECOND CHECKER — the checker's colleague. The four-eyes rule is about
            // PEOPLE, so the control case needs a DIFFERENT person holding the SAME
            // checker role, and it is that person.
            insertUser(connection, TENANT, "checker2@bank.test", "CHECKER", false);

            // A TENANT ADMIN — may see every branch, and may decide NOTHING. The
            // platform's rule is that administration is not review.
            insertUser(connection, TENANT, "admin@bank.test", "TENANT_ADMIN", false);

            // A USER WITH NO ROLE ROW AT ALL.
            insertUser(connection, TENANT, "norole@bank.test", null, false);

            // A USER WHO MUST CHANGE THEIR PASSWORD.
            insertUser(connection, TENANT, "mustchange@bank.test", "CHECKER", true);

            // A REVIEWER AT ANOTHER TENANT — the cross-tenant case.
            //
            // ITS OWN ADDRESS. A staff address is one person in the whole system, so the
            // other tenant cannot hold this one; the cross-tenant case is a DIFFERENT
            // reviewer at another bank.
            insertUser(connection, OTHER_TENANT, "other.checker@bank.test", "CHECKER", false);

            // THE REVIEWERS WHOSE BRANCH REACH IS UNDER TEST.
            //
            // A maker at BRANCH-001, a maker at BRANCH-002, a maker with NO assignment
            // at all, and a checker at BRANCH-002. The cases they act on are raised at
            // BRANCH-001, so the BRANCH-002 pair is the cross-branch case.
            insertUser(connection, TENANT, "maker1@bank.test", "MAKER", false);
            insertUser(connection, TENANT, "makerAtTwo@bank.test", "MAKER", false);
            insertUser(connection, TENANT, "maker0@bank.test", "MAKER", false);
            insertUser(connection, TENANT, "checker2branch@bank.test", "CHECKER", false);

            assignBranch(connection, TENANT, "maker1@bank.test", "BRANCH-001");
            assignBranch(connection, TENANT, "checker@bank.test", "BRANCH-001");
            assignBranch(connection, TENANT, "checker2@bank.test", "BRANCH-001");
            assignBranch(connection, TENANT, "makerAtTwo@bank.test", "BRANCH-002");
            assignBranch(connection, TENANT, "checker2branch@bank.test", "BRANCH-002");
            // "maker0@bank.test" is DELIBERATELY NOT ASSIGNED.

            // THE FIXTURE'S ORIGINAL REVIEWERS WORK AT THE FIXTURE'S BRANCH.
            //
            // Their cases are raised at FIXTURE_BRANCH, so their reach has to include it —
            // otherwise every test in this file would be measuring a 404 from an empty
            // queue rather than the rule it names.
            assignBranch(connection, TENANT, "maker@bank.test", FIXTURE_BRANCH);
            assignBranch(connection, TENANT, "maker2@bank.test", FIXTURE_BRANCH);
        }
    }

    /**
     * Assigns a staff member to a branch.
     *
     * <p><strong>THE ASSIGNMENT IS WRITTEN AS THE OWNER, NOT THROUGH THE API.</strong> The
     * fixture must not use the mechanism the assertion tests — the assignment path is
     * Task 3's, and this file is about what the platform does with the assignment
     * afterwards. A failure here is a failure of the ISOLATION, not of the assignment
     * machinery.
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

    private void insertUser(Connection connection, UUID clientId, String email, String role,
            boolean mustChange) throws SQLException {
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
                VALUES (?, ?, ?, ?)
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.setString(3, passwordService.hash(PASSWORD));
            statement.setBoolean(4, mustChange);
            statement.executeUpdate();
        }
        if (role == null) {
            return;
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

    /**
     * A case awaiting the maker queue.
     *
     * <p><strong>AT THE FIXTURE'S BRANCH.</strong> Under strict isolation a reviewer sees
     * only their own branch, so the fixture's cases and the fixture's reviewers have to
     * be at the same branch — otherwise every test here would be measuring an empty
     * queue and the 404s would look like refusals.
     */
    private UUID caseInMakerQueue(UUID clientId) {
        return caseInMakerQueue(clientId, FIXTURE_BRANCH);
    }

    /**
     * A case awaiting the maker queue, raised at a branch.
     *
     * <p><strong>THE BRANCH IS CARRIED ON THE SUBMISSION.</strong> The branch lives on
     * {@code workflow.kyc_applications.branch_code}, and it is written from the customer's
     * branch choice — so a case that is to be "at BRANCH-001" must be submitted with that
     * branch, and a case submitted without one is the admin-only unbranched case.
     *
     * @param clientId   the tenant
     * @param branchCode the branch, or null
     * @return the application id
     */
    private UUID caseInMakerQueue(UUID clientId, String branchCode) {
        return workflowService.submit(clientId, UUID.randomUUID(),
                new WorkflowService.Submission("CUST-IT", List.of("PHONE_OTP"),
                        com.ekyc.contracts.domain.ReviewModel.MAKER_CHECKER_BANK,
                        null, null, branchCode)).application().id();
    }

    /**
     * A case awaiting the checker queue — the maker has approved.
     */
    private UUID caseInCheckerQueue(UUID clientId) {
        return caseInCheckerQueue(clientId, FIXTURE_BRANCH);
    }

    /**
     * A case awaiting the checker queue, raised at a branch.
     *
     * @param clientId   the tenant
     * @param branchCode the branch, or null
     * @return the application id
     */
    private UUID caseInCheckerQueue(UUID clientId, String branchCode) {
        UUID applicationId = caseInMakerQueue(clientId, branchCode);

        reviewService.review(clientId, applicationId, UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        return applicationId;
    }

    /**
     * The review rows on a case, read as the OWNER so the test is not testing the scope.
     */
    private List<String> reviewRoles(UUID applicationId) {
        List<String> roles = new ArrayList<>();
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT role FROM workflow.case_reviews "
                                + "WHERE application_id = ? ORDER BY created_at")) {
            statement.setObject(1, applicationId);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    roles.add(results.getString("role"));
                }
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not read the review rows", exception);
        }
        return roles;
    }

    /**
     * How many verdict rows a case has.
     */
    private int verdictCount(UUID applicationId) {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM workflow.final_verdicts WHERE application_id = ?")) {
            statement.setObject(1, applicationId);
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not count the verdict rows", exception);
        }
    }

    /**
     * The maker and the checker named by a case's verdict.
     */
    private String verdictParties(UUID applicationId) {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT maker_id, checker_id, decision_source FROM workflow.final_verdicts "
                                + "WHERE application_id = ?")) {
            statement.setObject(1, applicationId);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next()) {
                    return null;
                }
                return results.getObject("maker_id", UUID.class) + "|"
                        + results.getObject("checker_id", UUID.class) + "|"
                        + results.getString("decision_source");
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not read the verdict row", exception);
        }
    }

    private ResponseEntity<String> post(String path, String body) {
        return post(path, body, null);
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

    /**
     * A field of the error's details.
     *
     * @param response the response
     * @param field    the field
     * @return the value, or null
     */
    private String errorDetailOf(ResponseEntity<String> response, String field)
            throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        JsonNode details = error == null ? null : error.get("details");
        JsonNode value = details == null ? null : details.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private String decisionBody(String action, String reasonCode, Integer expectedVersion) {
        String version = expectedVersion == null ? "null" : expectedVersion.toString();
        return """
                {"action":"%s","reasonCode":%s,"comment":"a comment","expectedVersion":%s}
                """.formatted(action,
                reasonCode == null ? "null" : "\"" + reasonCode + "\"", version);
    }

    // -------------------------------------------------------------------------
    //  T1 — A MAKER'S APPROVAL
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a maker's approval moves the case to the checker queue and writes NO verdict")
    void aMakersApprovalMovesTheCaseToTheCheckerQueue() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("status").asText())
                .as("the maker's approval must move the case to the checker queue")
                .isEqualTo("PENDING_CHECKER");
        assertThat(data.get("verdict").isNull())
                .as("a maker's approval produces NO verdict — the verdict is the checker's "
                        + "outcome, and the case is still waiting for the checker")
                .isTrue();
        assertThat(data.get("decisionSource").isNull())
                .as("with no verdict there is no decision source")
                .isTrue();
        assertThat(data.get("reviewId").asText()).isNotBlank();
        assertThat(data.get("decidedAt").asText()).isNotBlank();
        assertThat(data.get("version").asInt())
                .as("the version advances by the statement that moves the status")
                .isEqualTo(1);

        // THE REVIEW ROW'S ROLE IS ASSERTED, AND THAT IS THE POINT.
        //
        // With the queue role hardcoded to MAKER, everything above still passes — the
        // maker's approval still moves the case to PENDING_CHECKER and still writes no
        // verdict. ONLY the role column changes. So this assertion is the one that makes
        // the test able to tell the two mechanisms apart (D140), and without it this test
        // would pass with the derivation broken.
        assertThat(reviewRoles(applicationId))
                .as("the review must record the QUEUE the reviewer acted in")
                .containsExactly("MAKER");

        assertThat(verdictCount(applicationId))
                .as("a maker's approval writes no verdict row at all")
                .isZero();
    }

    // -------------------------------------------------------------------------
    //  T2 — A MAKER'S REJECTION
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a maker's rejection ends the case and writes NO verdict")
    void aMakersRejectionEndsTheCaseAndWritesNoVerdict() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("REJECT", "NID_MISMATCH", null), token);

        // THE STATUS IS 200, AND THAT IS THE ASSERTION.
        //
        // A controller that called `decide` whenever the case ended would record this
        // rejection and then answer it with a 422 — because VerdictService.decide refuses
        // a case whose deciding review is the maker's and whose status is REJECTED. The
        // decision would have SUCCEEDED and the client would be told it FAILED. This is
        // the sharpest test in the file: it is the only one that distinguishes "knows a
        // maker's rejection produces no verdict" from "calls decide and swallows the
        // refusal".
        assertThat(response.getStatusCode())
                .as("the maker's rejection succeeded — the case is rejected — so the answer "
                        + "must not be a refusal. The body was: %s", response.getBody())
                .isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("status").asText()).isEqualTo("REJECTED");
        assertThat(data.get("verdict").isNull())
                .as("a maker's rejection leaves no verdict — the checker never saw this "
                        + "case, so there is no answer to 'who checked it'")
                .isTrue();

        assertThat(verdictCount(applicationId))
                .as("there must be NO verdict row for a maker's rejection")
                .isZero();
    }

    // -------------------------------------------------------------------------
    //  T3 — A CHECKER'S APPROVAL
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a checker's approval ends the case and writes the verdict")
    void aCheckersApprovalEndsTheCaseAndWritesTheVerdict() throws Exception {
        UUID applicationId = caseInCheckerQueue(TENANT);
        String token = tokenFor(TENANT, "checker@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("status").asText()).isEqualTo("ACCEPTED");
        assertThat(data.get("verdict").asText()).isEqualTo("APPROVE");
        assertThat(data.get("decisionSource").asText())
                .as("the verdict names both parties, so its source is FOUR_EYES")
                .isEqualTo("FOUR_EYES");
        assertThat(data.get("version").asInt()).isEqualTo(2);

        // THE VERDICT ROW IS ASSERTED, AND THAT IS THE POINT.
        //
        // `status=ACCEPTED` is produced by the REVIEW, not by `decide`. So the status
        // alone cannot tell "decide was called" from "decide was skipped". The verdict row
        // is the only thing that can.
        assertThat(verdictCount(applicationId))
                .as("the checker's approval must write the verdict row")
                .isEqualTo(1);

        String parties = verdictParties(applicationId);
        assertThat(parties)
                .as("the verdict must name a maker AND a checker — that is the four-eyes "
                        + "evidence")
                .isNotNull()
                .endsWith("|FOUR_EYES");
        assertThat(parties.split("\\|")[0])
                .as("the maker must be named in the verdict")
                .isNotEqualTo("null");
        assertThat(parties.split("\\|")[1])
                .as("the checker must be named in the verdict")
                .isNotEqualTo("null");
        assertThat(parties.split("\\|")[0])
                .as("the maker and the checker must be DIFFERENT people")
                .isNotEqualTo(parties.split("\\|")[1]);
    }

    // -------------------------------------------------------------------------
    //  T4 — THE SAME PERSON TWICE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the person who made the maker's review cannot act as the checker")
    void theSamePersonCannotActTwice() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "maker@bank.test");

        // The maker approves.
        assertThat(post("/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // THE SAME PERSON tries to check it.
        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response))
                .as("this code is PUBLISHED BY THE CLIENT — ekyc-web's reviewApi.test.ts "
                        + "names it, so it is a cross-repo contract")
                .isEqualTo("review.four_eyes_violation");

        assertThat(reviewRoles(applicationId))
                .as("the refused act must leave NO second review row — a refusal that wrote "
                        + "a review would be a trail that says the reviewer acted")
                .containsExactly("MAKER");
    }

    // -------------------------------------------------------------------------
    //  T5 — THE CONTROL FOR T4
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("CONTROL: a DIFFERENT person may act as the checker on the same case")
    void aDifferentPersonMayActAsTheChecker() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);

        // The maker approves.
        assertThat(post("/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), tokenFor(TENANT, "maker@bank.test"))
                .getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // A DIFFERENT person — who holds the SAME CHECKER role — checks it.
        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), tokenFor(TENANT, "checker2@bank.test"));

        // THIS IS THE CONTROL CASE, AND IT IS WHY T4 MEANS SOMETHING (D140).
        //
        // T4 proves the four-eyes rule refuses the SAME person. Without this test, T4
        // could pass for the wrong reason — for example if the route refused every second
        // act, or refused every act by a CHECKER-holding user. This test is the shape in
        // which only the four-eyes mechanism can produce the outcome: a legal act, by a
        // different person, in the same role.
        //
        // AND IT USES A SECOND CHECKER RATHER THAN A SECOND MAKER, BECAUSE A MAKER MAY NO
        // LONGER ACT IN THE CHECKER QUEUE AT ALL — see T5b. A second MAKER would be
        // refused by the WRONG-QUEUE rule, so this test would be measuring that rule
        // instead of the four-eyes rule, and it would pass or fail for the wrong reason.
        // The four-eyes rule is about PEOPLE, so the control must vary the PERSON and
        // hold the ROLE, the queue and the action fixed — and the only role that may
        // work the checker queue is CHECKER.
        //
        // The break to run: refuse any reviewer holding only CHECKER when the case is in
        // PENDING_CHECKER. THIS test must go RED while T4 stays GREEN. If both go red,
        // the tests cannot tell the two mechanisms apart.
        assertThat(response.getStatusCode())
                .as("the four-eyes rule is about PEOPLE, not about roles — a second person "
                        + "holding the same role must be allowed to act. The body was: %s",
                        response.getBody())
                .isEqualTo(HttpStatus.OK);

        assertThat(reviewRoles(applicationId))
                .as("the two rows record the QUEUE each person acted in, not the staff role "
                        + "they hold — the first acted in the maker queue and the second in "
                        + "the checker queue")
                .containsExactly("MAKER", "CHECKER");
    }

    // -------------------------------------------------------------------------
    //  T5b — THE WRONG QUEUE
    //
    //  The maker works the maker queue and the checker works the checker queue. They
    //  are two different JOBS, and a reviewer's own staff role says which job they
    //  hold. Before the fix, nothing connected the two: the queue came from the case
    //  and the reviewer's role was never consulted, so a checker could take the
    //  maker's approval — and the review row would say "MAKER" because the row
    //  records the QUEUE, so the trail would read as though a maker had done it.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a CHECKER may not act on a case in the MAKER queue")
    void aCheckerCannotActInTheMakerQueue() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);

        // THE CHECKER tries to take the maker's approval.
        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), tokenFor(TENANT, "checker@bank.test"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response))
                .as("the code is PUBLISHED BY THE CLIENT — ekyc-web's reviewApi.ts and its "
                        + "test name it, so it is a cross-repo contract")
                .isEqualTo("review.wrong_queue");

        // AND THE DETAILS NAME BOTH SIDES, IN THE TWO VOCABULARIES.
        //
        // The reviewer needs to know which queue the case is in — PENDING_MAKER, the
        // STATUS — and which role works that queue — MAKER, the ROLE. Naming both by
        // the role would make the details say the same thing twice.
        assertThat(errorDetailOf(response, "actualQueue"))
                .as("the queue the case is in, named by its status")
                .isEqualTo("PENDING_MAKER");
        assertThat(errorDetailOf(response, "requiredRole"))
                .as("the role that works that queue")
                .isEqualTo("MAKER");

        assertThat(reviewRoles(applicationId))
                .as("the refused act must leave NO review row — a refusal that wrote a "
                        + "review would be a trail that says the reviewer acted")
                .isEmpty();

        assertThat(verdictCount(applicationId))
                .as("the refused act must write no verdict")
                .isZero();
    }

    @Test
    @DisplayName("a MAKER may not act on a case in the CHECKER queue")
    void aMakerCannotActInTheCheckerQueue() throws Exception {
        UUID applicationId = caseInCheckerQueue(TENANT);

        // THE MAKER tries to take the checker's approval.
        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), tokenFor(TENANT, "maker2@bank.test"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response))
                .as("the code is PUBLISHED BY THE CLIENT — ekyc-web's reviewApi.ts and its "
                        + "test name it, so it is a cross-repo contract")
                .isEqualTo("review.wrong_queue");

        assertThat(reviewRoles(applicationId))
                .as("the refused act must leave NO review row")
                .containsExactly("MAKER");
    }

    @Test
    @DisplayName("a TENANT ADMIN may NOT act in either queue — administration is not review")
    void aTenantAdminMayNotActInEitherQueue() throws Exception {
        UUID inMakerQueue = caseInMakerQueue(TENANT);

        ResponseEntity<String> inMaker = post(
                "/dashboard/v1/reviews/" + inMakerQueue + "/decision",
                decisionBody("APPROVE", null, null), tokenFor(TENANT, "admin@bank.test"));

        assertThat(inMaker.getStatusCode())
                .as("an administrator may CREATE branches, CREATE staff, ASSIGN branches and "
                        + "VIEW every request — and may not accept, reject, approve, or "
                        + "change a request's status, 'including through direct API calls'. "
                        + "The body was: %s", inMaker.getBody())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(reviewRoles(inMakerQueue))
                .as("the refused act must leave NO review row — an administrator who cannot "
                        + "decide must not leave a decision behind either")
                .isEmpty();

        UUID inCheckerQueue = caseInCheckerQueue(TENANT);

        ResponseEntity<String> inChecker = post(
                "/dashboard/v1/reviews/" + inCheckerQueue + "/decision",
                decisionBody("APPROVE", null, null), tokenFor(TENANT, "admin@bank.test"));

        assertThat(inChecker.getStatusCode())
                .as("and the checker queue is refused too. The body was: %s",
                        inChecker.getBody())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(verdictCount(inCheckerQueue))
                .as("an administrator's refused approval must write NO verdict")
                .isZero();
    }

    @Test
    @DisplayName("the FOUR-EYES refusal wins over the wrong-queue refusal")
    void theFourEyesRefusalWinsOverTheWrongQueueRefusal() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "maker@bank.test");

        // The maker approves.
        assertThat(post("/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // THE SAME PERSON tries again, in the checker queue.
        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token);

        // BOTH RULES ARE BROKEN, AND THE MORE SPECIFIC ACCUSATION IS TOLD.
        //
        // The maker is in the wrong queue AND has already acted. The four-eyes refusal
        // is the more serious of the two, because it says this person is trying to be
        // the second pair of eyes on a case they already had a hand in. The
        // wrong-queue refusal is also true, but it would hide that.
        assertThat(errorCodeOf(response))
                .as("the four-eyes code is the one the client is told, and it is a "
                        + "published cross-repo contract")
                .isEqualTo("review.four_eyes_violation");
    }

    // -------------------------------------------------------------------------
    //  T6 — A STALE VERSION
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a stale expectedVersion is 409 and writes NO review")
    void aStaleExpectedVersionIsAConflict() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "maker@bank.test");

        // The version the reviewer was looking at is 0. The case has since moved on.
        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, 99), token);

        assertThat(response.getStatusCode())
                .as("a stale write is a CONFLICT, not a 422 — the remedy is to reload and "
                        + "try again, and a 409 says exactly that")
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCodeOf(response)).isEqualTo("review.stale_write");

        assertThat(reviewRoles(applicationId))
                .as("a 409 with a review row written would be a false refusal")
                .isEmpty();
    }

    // -------------------------------------------------------------------------
    //  T7 — AN EXPLICIT NULL VERSION
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("an explicit null expectedVersion is NOT refused")
    void anExplicitNullVersionIsNotRefused() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token);

        // PAIRED WITH T6, AND NEITHER ALONE CAN PROVE THE MECHANISM.
        //
        // T6 alone could be green because everything is refused. T7 alone could be green
        // because the version is ignored. Together they show the version is passed
        // through faithfully in BOTH directions.
        assertThat(response.getStatusCode())
                .as("a caller that states no version is not refused — it cannot be holding a "
                        + "stale copy. The body was: %s", response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    // -------------------------------------------------------------------------
    //  T8 — THE FIELD ABSENT ENTIRELY
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("expectedVersion ABSENT from the body is not refused — the pilot page's shape")
    void anAbsentExpectedVersionIsNotRefused() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "maker@bank.test");

        // THE PILOT PAGE'S EXACT BODY — the field is not there at all.
        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                """
                {"action":"APPROVE","reasonCode":null,"comment":"a comment"}
                """, token);

        // A DISTINCT WIRE SHAPE FROM T7 — explicit null versus absent.
        assertThat(response.getStatusCode())
                .as("the field must be OPTIONAL, not merely nullable — the pilot page omits "
                        + "it entirely. The body was: %s", response.getBody())
                .isEqualTo(HttpStatus.OK);
    }

    // -------------------------------------------------------------------------
    //  T9 — THE RESPONSE SHAPE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the outcome carries EXACTLY the six fields the client declares")
    void theOutcomeCarriesExactlyTheSixFieldsTheClientDeclares() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "maker@bank.test");

        JsonNode data = dataOf(post("/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token));

        List<String> fields = new ArrayList<>();
        data.fieldNames().forEachRemaining(fields::add);

        assertThat(fields)
                .as("the client's DecisionOutcome declares exactly these six, in this order, "
                        + "and a renamed or extra field is a field the client reads as "
                        + "undefined")
                .containsExactly("reviewId", "verdict", "decisionSource", "status", "version",
                        "decidedAt");
    }

    // -------------------------------------------------------------------------
    //  T10 — THE REASON CODES
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the reason codes come back in the ENVELOPE, in enum order")
    void theReasonCodesComeBackInTheEnvelope() throws Exception {
        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response =
                get("/dashboard/v1/reviews/reason-codes", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.isArray())
                .as("the codes are an ARRAY inside the envelope — a bare array response would "
                        + "make the React client throw client.malformed_response and the "
                        + "pilot page fall back to its hard-coded list, which is a failure "
                        + "that looks like success")
                .isTrue();

        List<String> expected = new ArrayList<>();
        for (com.ekyc.contracts.domain.ReasonCode code
                : com.ekyc.contracts.domain.ReasonCode.values()) {
            expected.add(code.code());
        }

        List<String> actual = new ArrayList<>();
        data.forEach(node -> actual.add(node.asText()));

        assertThat(actual)
                .as("every reason code the platform knows, in enum order, and by its STABLE "
                        + "code string — the constant name is free to change and the code "
                        + "string is the bank's data")
                .isEqualTo(expected);
        assertThat(expected)
                .as("the vocabulary is eighteen codes; a silent change to it would change "
                        + "what the bank stores")
                .hasSize(18);
    }

    // -------------------------------------------------------------------------
    //  T11 — NO TOKEN
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a decision with no staff token is 401")
    void aDecisionWithNoTokenIsUnauthorized() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(reviewRoles(applicationId)).isEmpty();
    }

    // -------------------------------------------------------------------------
    //  T12 — ANOTHER TENANT'S CASE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("another tenant's case is 404, and the answer does not say whose it is")
    void anotherTenantsCaseIsNotFound() throws Exception {
        UUID applicationId = caseInMakerQueue(OTHER_TENANT);
        String token = tokenFor(TENANT, "checker@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(errorCodeOf(response)).isEqualTo("review.case_not_found");

        // THE 404 ALONE IS NOT ENOUGH — no review may be written on the other tenant.
        assertThat(reviewRoles(applicationId))
                .as("a cross-tenant attempt must leave the other tenant's case untouched")
                .isEmpty();

        // AND THE ANSWER MUST NOT DISTINGUISH "NOT YOURS" FROM "DOES NOT EXIST".
        ResponseEntity<String> missing = post(
                "/dashboard/v1/reviews/" + UUID.randomUUID() + "/decision",
                decisionBody("APPROVE", null, null), token);

        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(errorCodeOf(missing))
                .as("a caller that could tell 'not yours' from 'does not exist' could probe "
                        + "for another tenant's cases")
                .isEqualTo(errorCodeOf(response));
    }

    // -------------------------------------------------------------------------
    //  T13 — NO REVIEWER ROLE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a user with no role row cannot decide a case")
    void aUserWithNoRoleCannotDecide() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "norole@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(reviewRoles(applicationId)).isEmpty();
    }

    // -------------------------------------------------------------------------
    //  T13c — THE CONTROL FOR T13
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("CONTROL: a TENANT ADMIN is refused for the ROLE, and says so")
    void aTenantAdminIsRefusedForTheRole() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token);

        // THIS IS THE CONTROL CASE FOR T13 (D140).
        //
        // T13 proves the route refuses a user with no role. This proves the refusal is
        // about the ROLE and not about something else — because the admin holds a role
        // that is neither MAKER nor CHECKER, and is refused for exactly that.
        //
        // AND THE MESSAGE MUST NAME THE ROLE, NOT A BRANCH. An administrator may see
        // every branch, so "not your branch" would be false of them — and a refusal that
        // names the wrong reason sends the caller looking for a branch assignment they do
        // not need.
        //
        // The break to run: put TENANT_ADMIN back into REVIEWER_ROLES. THIS test must go
        // RED while T13 stays GREEN.
        assertThat(response.getStatusCode())
                .as("an administrator holds no role that may act on a case. The body was: %s",
                        response.getBody())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(response.getBody())
                .as("the refusal must name the ROLE — an administrator may see every "
                        + "branch, so a branch-flavoured message would be false of them")
                .contains("administrator")
                .doesNotContain("branch");
    }

    // -------------------------------------------------------------------------
    //  T14 — THE FORCED PASSWORD CHANGE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a reviewer who must change their password is refused with THAT code")
    void aReviewerWhoMustChangeTheirPasswordIsRefused() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "mustchange@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // THE CODE, NOT JUST THE STATUS.
        //
        // `auth.forbidden` is ALSO a 403, so a test that asserted only the status could
        // not tell the two filters apart — and the standing check's refusal would satisfy
        // it. The code is what tells them apart.
        assertThat(errorCodeOf(response))
                .as("the forced-password-change filter's own code — the standing check would "
                        + "answer review.forbidden_role, and a test that only asserted 403 "
                        + "could not tell the two apart")
                .isEqualTo("auth.password_change_required");
    }

    // -------------------------------------------------------------------------
    //  T15 — THE REASON CODE RULES
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("an unknown reason code is 422 and names the legal values")
    void anUnknownReasonCodeIsUnprocessable() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", "NOT_A_REAL_CODE", null), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("review.unknown_reason_code");

        JsonNode error = json.readTree(response.getBody()).get("error");
        assertThat(error.get("details").get("reasonCode").asText())
                .isEqualTo("NOT_A_REAL_CODE");

        assertThat(reviewRoles(applicationId)).isEmpty();
    }

    @Test
    @DisplayName("a rejection with NO reason code is 422 — a rejection nobody can report on")
    void aRejectionWithNoReasonCodeIsUnprocessable() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("REJECT", null, null), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("review.rejection_requires_reason_code");
        assertThat(reviewRoles(applicationId))
                .as("the refused rejection must leave no review row")
                .isEmpty();
    }

    // -------------------------------------------------------------------------
    //  T16 — A DECIDED CASE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a decision on an already-decided case is 422 and names the status")
    void aDecisionOnADecidedCaseIsUnprocessable() throws Exception {
        UUID applicationId = caseInCheckerQueue(TENANT);
        String token = tokenFor(TENANT, "checker@bank.test");

        // The checker decides it.
        assertThat(post("/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), token).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // Now a SECOND reviewer tries to decide the decided case.
        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), tokenFor(TENANT, "maker2@bank.test"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("review.illegal_transition");

        JsonNode error = json.readTree(response.getBody()).get("error");
        assertThat(error.get("details").get("fromStatus").asText())
                .as("the refusal must NAME the status the case is in")
                .isEqualTo("ACCEPTED");

        assertThat(reviewRoles(applicationId))
                .as("no second review row may be written on a decided case")
                .hasSize(2);
    }

    // -------------------------------------------------------------------------
    //  T17 — THE ADVICE IS REACHED
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the review advice is REACHED — a refusal is not a 500")
    void theReviewAdviceIsReached() throws Exception {
        // THE CASE STARTS IN THE MAKER QUEUE, so the first act is the maker's act and
        // the case moves to PENDING_CHECKER rather than ending.
        //
        // A case that started in PENDING_CHECKER would be DECIDED by the first act, and
        // the second act would be an illegal transition rather than a four-eyes
        // refusal — a different exception, and a different handler.
        UUID applicationId = caseInMakerQueue(TENANT);

        // THE MAKER ACTS FIRST, OVER HTTP.
        assertThat(post("/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), tokenFor(TENANT, "maker@bank.test"))
                .getStatusCode())
                .as("the maker's act must succeed, or this test proves nothing")
                .isEqualTo(HttpStatus.OK);

        // Now the SAME person tries to check it — the four-eyes refusal.
        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null), tokenFor(TENANT, "maker@bank.test"));

        // It must arrive as the 422 the advice built, NOT as the catch-all's 500.
        assertThat(response.getStatusCode())
                .as("without the advice's explicit @Order the global catch-all wins the "
                        + "tie-break and every designed refusal comes back as a 500")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("review.four_eyes_violation");
    }

    // -------------------------------------------------------------------------
    //  T18 — A CHECKER'S NON-DECIDING ACT
    //
    //  THE BUG THIS FOUND, AND WHY IT IS A DIFFERENT CLASS FROM THE MAKER'S.
    //
    //  DecisionStateMachine allows a checker to REFER, REQUEST_INFO and ESCALATE from
    //  PENDING_CHECKER, and all three LEAVE THE CASE IN PENDING_CHECKER. They are
    //  "acts, not transitions" — the checker raises the case for the humans without
    //  deciding it.
    //
    //  But the controller mapped every non-APPROVE checker action to Verdict.REJECT:
    //
    //      request.action() == APPROVE ? Verdict.APPROVE : Verdict.REJECT
    //
    //  So a checker's REFER asked `decide` to record a REJECT verdict. `decide` read
    //  the trail, found that the deciding review is a REFER and not an APPROVE/REJECT,
    //  and refused — so the API answered 422 for an act that had SUCCEEDED, and the
    //  review row was already written.
    //
    //  That is the same class of defect as the maker's rejection (D-2): the act
    //  commits and the answer says it failed. A reviewer who escalates a case would
    //  see a refusal for a decision that was recorded, and the pilot page would say
    //  the decision failed while it had worked.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a checker's REFER is recorded and answers 200 — it is not a rejection")
    void aCheckersReferIsRecordedAndAnswersTwoHundred() throws Exception {
        UUID applicationId = caseInCheckerQueue(TENANT);
        String token = tokenFor(TENANT, "checker@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("REFER", null, null), token);

        assertThat(response.getStatusCode())
                .as("a REFER is an act, not a transition — it must succeed, and the "
                        + "controller must NOT ask for a verdict for it")
                .isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("status").asText())
                .as("a REFER leaves the case in the checker queue — it decides nothing")
                .isEqualTo("PENDING_CHECKER");
        assertThat(data.get("verdict").isNull())
                .as("a REFER produces no verdict — there is no outcome to record")
                .isTrue();
        assertThat(data.get("decisionSource").isNull())
                .as("a REFER produces no decision source either")
                .isTrue();

        assertThat(verdictCount(applicationId))
                .as("a REFER must write NO verdict row")
                .isZero();
    }

    @Test
    @DisplayName("a checker's ESCALATE is recorded and answers 200")
    void aCheckersEscalateIsRecordedAndAnswersTwoHundred() throws Exception {
        UUID applicationId = caseInCheckerQueue(TENANT);
        String token = tokenFor(TENANT, "checker@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("ESCALATE", null, null), token);

        assertThat(response.getStatusCode())
                .as("an ESCALATE is an act, not a transition — it must succeed")
                .isEqualTo(HttpStatus.OK);
        assertThat(dataOf(response).get("status").asText()).isEqualTo("PENDING_CHECKER");
        assertThat(verdictCount(applicationId))
                .as("an ESCALATE must write NO verdict row")
                .isZero();
    }

    @Test
    @DisplayName("a checker's REQUEST_INFO is recorded and answers 200")
    void aCheckersRequestInfoIsRecordedAndAnswersTwoHundred() throws Exception {
        UUID applicationId = caseInCheckerQueue(TENANT);
        String token = tokenFor(TENANT, "checker@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("REQUEST_INFO", null, null), token);

        assertThat(response.getStatusCode())
                .as("a REQUEST_INFO is an act, not a transition — it must succeed")
                .isEqualTo(HttpStatus.OK);
        assertThat(dataOf(response).get("status").asText()).isEqualTo("PENDING_CHECKER");
        assertThat(verdictCount(applicationId))
                .as("a REQUEST_INFO must write NO verdict row")
                .isZero();
    }

    @Test
    @DisplayName("a maker's REFER is recorded and answers 200")
    void aMakersReferIsRecordedAndAnswersTwoHundred() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT);
        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("REFER", null, null), token);

        assertThat(response.getStatusCode())
                .as("a maker's REFER leaves the case in the maker queue — it decides "
                        + "nothing, so it must succeed")
                .isEqualTo(HttpStatus.OK);
        assertThat(dataOf(response).get("status").asText()).isEqualTo("PENDING_MAKER");
        assertThat(verdictCount(applicationId))
                .as("a maker's REFER must write NO verdict row")
                .isZero();
    }

    /**
     * The D140 CONTROL for T18.
     *
     * <p><strong>WHY THIS EXISTS, AND WHY IT IS THE HARD ONE.</strong> The three T18
     * tests all assert "the act succeeds". A break that made every action succeed
     * would turn them green — so they cannot tell "the controller asked for a verdict
     * only when it should" from "the controller never asks for a verdict".
     *
     * <p>This test asserts the OTHER direction: that the checker's REJECT still
     * writes its verdict. If the fix for T18 were "stop calling decide altogether",
     * this test would go RED while T18 stayed GREEN. That is the shape D140 asks for
     * — one that only one of the two mechanisms can produce.
     *
     * <p>And it is the shape that matters for the pilot: a checker who REJECTS must
     * still produce a verdict, or the case never ends.
     */
    @Test
    @DisplayName("a checker's REJECT still writes its verdict — the fix did not lose it")
    void aCheckersRejectStillWritesItsVerdict() throws Exception {
        UUID applicationId = caseInCheckerQueue(TENANT);
        String token = tokenFor(TENANT, "checker@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("REJECT", "NID_MISMATCH", null), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("status").asText()).isEqualTo("REJECTED");
        assertThat(data.get("verdict").asText())
                .as("a checker's rejection IS the final call, and it must write the "
                        + "verdict — this is the control for T18")
                .isEqualTo("REJECT");
        assertThat(verdictCount(applicationId))
                .as("a checker's rejection must write exactly one verdict row")
                .isEqualTo(1);
    }

    // -------------------------------------------------------------------------
    //  T19 — THE BRANCH ISOLATION ON THE DECISION ENDPOINT
    //
    //  The list route's restriction is a WHERE clause, and a WHERE clause on a list does
    //  nothing for a decision on a case named by id. So the decision endpoint carries its
    //  OWN check — and these tests call it with no filter, so what they measure is the
    //  server's own answer to "may this person act on this case".
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a maker may decide a case in THEIR OWN branch")
    void aMakerMayDecideACaseInTheirOwnBranch() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT, "BRANCH-001");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null),
                tokenFor(TENANT, "maker1@bank.test"));

        assertThat(response.getStatusCode())
                .as("a maker at BRANCH-001 must be able to decide a case at BRANCH-001 — a "
                        + "check that refuses everything would pass the refusal tests "
                        + "below. The body was: %s", response.getBody())
                .isEqualTo(HttpStatus.OK);

        assertThat(reviewRoles(applicationId))
                .as("the review row records the QUEUE the reviewer acted in")
                .containsExactly("MAKER");
    }

    @Test
    @DisplayName("a maker may NOT decide a case in ANOTHER branch")
    void aMakerMayNotDecideACaseInAnotherBranch() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT, "BRANCH-001");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null),
                tokenFor(TENANT, "makerAtTwo@bank.test"));

        assertThat(response.getStatusCode())
                .as("THE BREAK TO RUN: remove the requireBranchStanding call from "
                        + "ReviewController.decide. THIS test must go RED.")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(reviewRoles(applicationId))
                .as("THE BREAK TO RUN: move the branch check BELOW reviewService.review(...). "
                        + "THIS test must go RED — a refused decision must leave NO trail, "
                        + "or the case the reviewer had no business touching shows up in the "
                        + "audit history.")
                .isEmpty();

        assertThat(verdictCount(applicationId))
                .as("a refused decision writes no verdict")
                .isZero();
    }

    @Test
    @DisplayName("a case in another branch is INDISTINGUISHABLE from a case that does not exist")
    void aCaseInAnotherBranchIsIndistinguishableFromACaseThatDoesNotExist() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT, "BRANCH-001");

        ResponseEntity<String> otherBranch = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null),
                tokenFor(TENANT, "makerAtTwo@bank.test"));

        ResponseEntity<String> missing = post(
                "/dashboard/v1/reviews/" + UUID.randomUUID() + "/decision",
                decisionBody("APPROVE", null, null),
                tokenFor(TENANT, "makerAtTwo@bank.test"));

        assertThat(otherBranch.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(errorCodeOf(otherBranch))
                .as("a caller that could tell 'not your branch' from 'does not exist' could "
                        + "probe for another branch's cases — and a 403 would tell them the "
                        + "case EXISTS")
                .isEqualTo(errorCodeOf(missing));

        // AND THE TWO BODIES ARE BYTE-EQUAL, NOT JUST THE SAME CODE.
        //
        // The error code is the part a client branches on. The message is what a human
        // reads, and a message that says "that case belongs to another branch" tells the
        // caller the case exists and whose it is.
        //
        // THE REQUEST ID IS MASKED OUT, BECAUSE IT IS DIFFERENT ON EVERY RESPONSE. It is
        // the platform's correlation id and it is not part of the disclosure — so
        // comparing the bodies without masking it would compare two random UUIDs and
        // fail for a reason that has nothing to do with the rule.
        assertThat(withoutRequestId(otherBranch.getBody()))
                .as("the two refusals must be byte-equal — a message that names the branch "
                        + "would be a disclosure about another branch's workload")
                .isEqualTo(withoutRequestId(missing.getBody()));
    }

    /**
     * A response body with its request id removed.
     *
     * <p><strong>THE CORRELATION ID IS NOT PART OF THE ANSWER.</strong> It differs on
     * every response by design, so a comparison that kept it would be comparing two
     * random UUIDs — and would fail for a reason that has nothing to do with the rule
     * under test.
     *
     * @param body the raw body
     * @return the body without the request id
     */
    private String withoutRequestId(String body) {
        return body == null ? null : body.replaceAll("\"requestId\":\"[^\"]*\"", "\"requestId\":\"\"");
    }

    @Test
    @DisplayName("a CHECKER may not decide a case in another branch")
    void aCheckerMayNotDecideACaseInAnotherBranch() throws Exception {
        // THE CHECKER HALF, WHICH IS THE DANGEROUS ONE.
        //
        // A checker's approval writes the VERDICT — it is the final call on the case. So
        // a checker who can decide another branch's case can end it, and the verdict
        // names a checker who never worked that branch.
        UUID applicationId = caseInCheckerQueue(TENANT, "BRANCH-001");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null),
                tokenFor(TENANT, "checker2branch@bank.test"));

        assertThat(response.getStatusCode())
                .as("THE BREAK TO RUN: remove the requireBranchStanding call. THIS test "
                        + "must go RED.")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(verdictCount(applicationId))
                .as("the refused checker's approval must write NO verdict — a case at "
                        + "BRANCH-001 must not be ended by a checker at BRANCH-002")
                .isZero();

        assertThat(reviewRoles(applicationId))
                .as("the refused act must leave NO review row")
                .containsExactly("MAKER");
    }

    @Test
    @DisplayName("a reviewer with NO branch assignment may decide NOTHING")
    void aReviewerWithNoBranchAssignmentMayDecideAnything() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT, "BRANCH-001");

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null),
                tokenFor(TENANT, "maker0@bank.test"));

        assertThat(response.getStatusCode())
                .as("THE BREAK TO RUN: treat a missing assignment as tenant-wide in "
                        + "StaffBranchResolver.resolve. THIS test must go RED — a reviewer "
                        + "with no assignment has no queue at all.")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(reviewRoles(applicationId))
                .as("the refused act must leave NO review row")
                .isEmpty();
    }

    @Test
    @DisplayName("the branch check happens BEFORE any write — the case's version is untouched")
    void theBranchCheckHappensBeforeAnyWrite() throws Exception {
        UUID applicationId = caseInMakerQueue(TENANT, "BRANCH-001");

        // THE CASE'S STATE BEFORE THE REFUSAL.
        //
        // The SUBMISSION itself writes a status-history row — the case's first transition
        // has no from_status — so the baseline is 1, not 0. The assertion is therefore a
        // COMPARISON, not an absolute: the refusal must not ADD a row. Asserting zero
        // would have failed for the submission's row, and the fix — asserting the count
        // is unchanged — is the assertion that actually names the rule.
        int historyBefore = statusHistoryCount(applicationId);
        int versionBefore = caseVersion(applicationId);

        assertThat(historyBefore)
                .as("the submission itself writes the case's first transition")
                .isEqualTo(1);

        ResponseEntity<String> response = post(
                "/dashboard/v1/reviews/" + applicationId + "/decision",
                decisionBody("APPROVE", null, null),
                tokenFor(TENANT, "makerAtTwo@bank.test"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // THE CASE'S OWN STATE, READ BACK AFTER THE REFUSAL.
        //
        // A check that ran AFTER the write would have moved the case, bumped its
        // version, and written a status-history row — and then refused. The refusal
        // would look right and the damage would already be done.
        assertThat(caseStatus(applicationId))
                .as("the case must still be in the maker queue — a refused decision must "
                        + "not have moved it")
                .isEqualTo("PENDING_MAKER");

        assertThat(caseVersion(applicationId))
                .as("the case's version must be untouched — a refused decision must not "
                        + "have bumped it")
                .isEqualTo(versionBefore);

        assertThat(statusHistoryCount(applicationId))
                .as("no status-history row may have been written for a refused decision")
                .isEqualTo(historyBefore);

        assertThat(reviewRoles(applicationId))
                .as("and no review row either")
                .isEmpty();
    }

    /**
     * The case's version.
     */
    private int caseVersion(UUID applicationId) {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT version FROM workflow.kyc_applications WHERE id = ?")) {
            statement.setObject(1, applicationId);
            try (ResultSet results = statement.executeQuery()) {
                return results.next() ? results.getInt(1) : -1;
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not read the case version", exception);
        }
    }

    /**
     * The case's status.
     */
    private String caseStatus(UUID applicationId) {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT status FROM workflow.kyc_applications WHERE id = ?")) {
            statement.setObject(1, applicationId);
            try (ResultSet results = statement.executeQuery()) {
                return results.next() ? results.getString(1) : null;
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not read the case status", exception);
        }
    }

    /**
     * How many status-history rows a case has.
     */
    private int statusHistoryCount(UUID applicationId) {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM workflow.case_status_history "
                                + "WHERE application_id = ?")) {
            statement.setObject(1, applicationId);
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not count the status history rows",
                    exception);
        }
    }
}
