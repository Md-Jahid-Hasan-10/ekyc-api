package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.client.ClientAuditService;
import com.ekyc.api.client.ClientService;
import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.client.CompliancePolicyService;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.record.RecordTenantScope;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionService;
import com.ekyc.api.session.SessionSubmissionRepository;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.SubmissionService;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.resume.ApplicationStatusRepository;
import com.ekyc.api.session.resume.ResumeContinuationService;
import com.ekyc.api.session.step.SessionStepRepository;
import com.ekyc.api.session.step.StepEngine;
import com.ekyc.api.session.step.StepRegistry;
import com.ekyc.api.workflow.ReviewService;
import com.ekyc.api.workflow.WorkflowRepository;
import com.ekyc.api.workflow.WorkflowService;
import com.ekyc.api.workflow.WorkflowTenantScope;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReviewModel;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * The customer's resume reports the application's CURRENT status, not the session's
 * frozen one.
 *
 * <p><strong>THE DEFECT THIS PROVES FIXED.</strong> The session row's status is set to
 * {@code PENDING_MAKER} at submission and nothing ever writes it again — so a customer whose
 * application the bank ACCEPTED yesterday was told "Its status is PENDING_MAKER". The
 * application's status moves; the session's does not.
 *
 * <p><strong>AND THE SESSION ROW IS STILL STALE AFTER THE FIX, ON PURPOSE.</strong> The session
 * row is the customer's record of a journey; it records "submitted", and it stops changing once
 * the case is the bank's. What the customer is TOLD comes from the application. So this test
 * asserts BOTH facts — the session says {@code PENDING_MAKER} and the customer is told
 * {@code ACCEPTED} — because a test that asserted only the outcome would pass against a fix
 * that had quietly rewritten the session row, and that is a different change with different
 * consequences.
 *
 * <p><strong>AND THE APPLICATION IS DECIDED THROUGH PRODUCTION CODE.</strong> There is no
 * {@code UPDATE} of the application's status anywhere in this file. The maker approves, the
 * checker approves — through {@link ReviewService}, exactly as the dashboard's decision
 * endpoint does.
 *
 * <p><strong>THE OLD FIXTURE STOOD IN FOR THE MISSING BEHAVIOUR, AND IT MUST NOT BE USED
 * HERE.</strong> {@code ResumeModuleIT.completeSession()} writes
 * {@code UPDATE session.kyc_sessions SET status = 'ACCEPTED'} by hand, which simulates a decision
 * that production never makes on the session row. A test that used it would prove that the
 * resume reports a status somebody wrote — not that the resume reports the bank's decision.
 *
 * <p><strong>WHY A REAL DATABASE, AND WHY THE APP ROLES.</strong> Three of the properties under
 * test are statements about the DATABASE: the merged view's {@code COALESCE}, its
 * {@code security_invoker} setting, and the two tables' forced row-level security. And the
 * boundary is the whole point of this module — so the view is read as {@code ekyc_record_view},
 * which is NOSUPERUSER and NOBYPASSRLS. Reading it as the superuser would prove nothing.
 */
@Testcontainers
class ResumeStatusScenariosIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String SESSION_ROLE = "ekyc_session_app";

    private static final String SESSION_ROLE_PASSWORD = "ekyc_local_dev";

    private static final String CLIENT_ROLE = "ekyc_client_app";

    private static final String CLIENT_ROLE_PASSWORD = "ekyc_local_dev";

    /**
     * The role that may read across the schema boundary — the one sanctioned reader.
     */
    private static final String RECORD_ROLE = "ekyc_record_view";

    private static final String RECORD_ROLE_PASSWORD = "ekyc_local_dev";

    /**
     * The bank's own role — the only one that may write to the {@code workflow} schema.
     */
    private static final String WORKFLOW_ROLE = "ekyc_workflow_app";

    private static final String WORKFLOW_ROLE_PASSWORD = "ekyc_local_dev";

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private static DataSource recordDataSource;

    private static DataSource workflowDataSource;

    private ResumeContinuationService continuationService;

    private ApplicationStatusRepository applicationStatusRepository;

    private RecordTenantScope recordScope;

    private SessionService sessionService;

    private WorkflowService workflowService;

    private ReviewService reviewService;

    private SubmissionService submissionService;

    /**
     * The tenant the CURRENT test is scoped to.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    /**
     * The counter behind the per-test phone numbers.
     */
    private static final java.util.concurrent.atomic.AtomicInteger PHONE_COUNTER =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * This test's phone number. Memoised, because the hash of the number is what binds the
     * session to the phone, and a helper that returned a different number on each call would
     * bind one number and look up another.
     */
    private String testPhone;

    @BeforeAll
    static void wire() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "session", POSTGRES.getUsername(),
                "client", POSTGRES.getUsername(),
                "workflow", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "session", POSTGRES.getPassword(),
                "client", POSTGRES.getPassword(),
                "workflow", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        Map<String, Flyway> flyways =
                new FlywayFactory().schemaFlyways(ownerDataSources, properties);

        // EVERY SCHEMA, IN THE DECLARED ORDER, AND THE RECORD LOCATION LAST.
        //
        // The merged view joins `session.kyc_sessions` with `workflow.kyc_applications`,
        // and Postgres resolves a view's references WHEN THE VIEW IS CREATED — so the
        // record location cannot migrate until both of them exist.
        for (String schema : properties.resolvedMigratedSchemas()) {
            flyways.get(schema).migrate();
        }

        flyways.get(SchemaDataSourceProperties.RECORD_MIGRATION_LOCATION).migrate();

        // THE APP ROLES.
        SchemaDataSourceProperties appProperties = new SchemaDataSourceProperties();
        appProperties.setUrl(POSTGRES.getJdbcUrl());
        appProperties.setOwnerUsername(SESSION_ROLE);
        appProperties.setOwnerPassword(SESSION_ROLE_PASSWORD);
        appProperties.setOwnerUsernames(Map.of(
                "session", SESSION_ROLE,
                "client", CLIENT_ROLE));
        appProperties.setOwnerPasswords(Map.of(
                "session", SESSION_ROLE_PASSWORD,
                "client", CLIENT_ROLE_PASSWORD));

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(appProperties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");

        // THE RECORD ROLE — the one pool that may read across the boundary.
        SchemaDataSourceProperties recordProperties = new SchemaDataSourceProperties();
        recordProperties.setUrl(POSTGRES.getJdbcUrl());
        recordProperties.setPassword(RECORD_ROLE_PASSWORD);
        recordProperties.setUsernames(Map.of(
                "record", RECORD_ROLE,
                "workflow", RECORD_ROLE,
                "session", RECORD_ROLE));

        Map<String, DataSource> recordDataSources =
                new SchemaDataSourceConfig().schemaDataSources(recordProperties);
        recordDataSource = recordDataSources.get("record");

        // THE WORKFLOW POOL — the bank's own pool, for the real decision path.
        //
        // It connects as `ekyc_workflow_app`, which is the only role that may write to
        // the `workflow` schema. The boundary is not a suggestion: the session role
        // cannot even name the schema.
        SchemaDataSourceProperties workflowProperties = new SchemaDataSourceProperties();
        workflowProperties.setUrl(POSTGRES.getJdbcUrl());
        workflowProperties.setPassword(WORKFLOW_ROLE_PASSWORD);
        workflowProperties.setUsernames(Map.of("workflow", WORKFLOW_ROLE));

        Map<String, DataSource> workflowDataSources =
                new SchemaDataSourceConfig().schemaDataSources(workflowProperties);
        workflowDataSource = workflowDataSources.get("workflow");
    }

    @BeforeEach
    void setUp() {
        GatewayProperties gatewayProperties = new GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        SessionTestFixture.Wiring wiring =
                SessionTestFixture.build(sessionDataSource, clientDataSource);

        sessionService = wiring.sessionService();

        JdbcTemplate sessionTemplate = wiring.sessionTemplate();
        SessionTenantScope sessionScope = wiring.tenantScope();

        JdbcTemplate recordTemplate = new JdbcTemplate(recordDataSource);
        recordScope = new RecordTenantScope(recordTemplate, gatewayProperties);

        applicationStatusRepository = new ApplicationStatusRepository(recordTemplate);

        StepEngine stepEngine = new StepEngine(
                new StepRegistry(),
                new SessionStepRepository(sessionTemplate),
                sessionScope);

        continuationService = new ResumeContinuationService(
                new com.ekyc.api.session.resume.ResumeRepository(sessionTemplate),
                stepEngine,
                sessionScope,
                applicationStatusRepository,
                recordScope,
                new com.ekyc.api.session.resume.ResumeClientNamesRepository(sessionTemplate));

        // THE BANK'S SIDE — the real decision path.
        JdbcTemplate workflowTemplate = new JdbcTemplate(workflowDataSource);
        WorkflowTenantScope workflowScope =
                new WorkflowTenantScope(workflowTemplate, gatewayProperties);
        WorkflowRepository workflowRepository = new WorkflowRepository(workflowTemplate);

        workflowService = new WorkflowService(workflowRepository, workflowScope);
        reviewService = new ReviewService(workflowRepository, workflowScope);

        // THE SESSION'S OWN SUBMISSION PATH.
        //
        // This is what writes the session row to PENDING_MAKER, and that write is the
        // reason the session's status is frozen for the rest of the case's life. Driving
        // the submission through the workflow module alone would leave the session row
        // saying IN_PROGRESS — which is not what production does, and would make this
        // test a statement about a state the platform never creates.
        JdbcTemplate clientTemplate = wiring.clientTemplate();
        ClientTenantScope clientTenantScope =
                new ClientTenantScope(clientTemplate, gatewayProperties);
        ClientService clientService = new ClientService(clientTemplate, clientTenantScope);

        submissionService = new SubmissionService(
                sessionScope,
                new SessionStepRepository(sessionTemplate),
                new SessionSubmissionRepository(sessionTemplate),
                workflowService,
                clientService,
                new CompliancePolicyService(clientTemplate, clientTenantScope,
                        new ClientAuditService(clientTemplate, clientTenantScope)),
                null,
                new com.ekyc.api.session.step.StepRegistry(),
                // THE RISK MODULE, OVER THE REAL CLIENT POOL. The submission scores the
                // case, and the score comes from the tenant's matrix — which lives in the
                // `client` schema and is tenant-scoped. A stub here would let the
                // submission path look green while the live platform scored nothing,
                // because a read made outside a scope matches zero rows SILENTLY.
                com.ekyc.api.risk.RiskTestFixture.build(clientDataSource).scoringService());
    }

    // -------------------------------------------------------------------------
    //  THE SCENARIO — A DECIDED APPLICATION IS REPORTED WITH ITS CURRENT STATUS
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a DECIDED application is reported with its CURRENT status, not the "
            + "session's frozen one")
    void aDecidedApplicationIsReportedWithItsCurrentStatus() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-DECIDED");
        bindPhone(sessionId, phone());
        completeRequiredSteps(sessionId);

        // THE SUBMISSION — the real one, through the workflow module's path.
        UUID applicationId = submit(tenant, sessionId);

        // THE PREMISE, ASSERTED FIRST. The application is with the bank and the session
        // row says so — and nobody has written to the session row since.
        assertThat(applicationStatus(tenant, applicationId))
                .as("the application must be with the bank")
                .isEqualTo("PENDING_MAKER");
        assertThat(sessionStatus(tenant, sessionId))
                .as("the session row is frozen at submission")
                .isEqualTo("PENDING_MAKER");

        // THE DECISION — through production code. Maker, then checker, then the verdict.
        decide(tenant, applicationId, KycApplication.ReviewAction.APPROVE);

        // THE APPLICATION MOVED. The session row did not.
        assertThat(applicationStatus(tenant, applicationId))
                .as("the application's status must have moved")
                .isEqualTo("ACCEPTED");
        assertThat(sessionStatus(tenant, sessionId))
                .as("the session row must STILL be frozen — that is what makes this a test "
                        + "of the status source and not of a rewritten row")
                .isEqualTo("PENDING_MAKER");

        // THE CUSTOMER'S ANSWER. This is the assertion that fails before the fix.
        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone());

        assertThat(continuation.submitted())
                .as("the application must not be reopened")
                .isTrue();
        assertThat(continuation.resumable())
                .as("the application must not be reopened")
                .isFalse();
        assertThat(continuation.sessionToken())
                .as("no fresh token may be minted for a submitted application")
                .isNull();
        assertThat(continuation.status())
                .as("the customer must be told the CURRENT status")
                .isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("a REJECTED application is reported as REJECTED")
    void aRejectedApplicationIsReportedAsRejected() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-REJECTED");
        bindPhone(sessionId, phone());
        completeRequiredSteps(sessionId);

        UUID applicationId = submit(tenant, sessionId);

        decide(tenant, applicationId, KycApplication.ReviewAction.REJECT);

        assertThat(applicationStatus(tenant, applicationId)).isEqualTo("REJECTED");

        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone());

        assertThat(continuation.status())
                .as("the customer must be told their application was refused")
                .isEqualTo("REJECTED");
    }

    @Test
    @DisplayName("a case in the CHECKER's queue is reported as PENDING_CHECKER")
    void aCaseInTheCheckersQueueIsReportedAsPendingChecker() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-HALF");
        bindPhone(sessionId, phone());
        completeRequiredSteps(sessionId);

        UUID applicationId = submit(tenant, sessionId);

        // ONLY THE MAKER ACTS. The case moves to the checker's queue and stops there.
        reviewService.review(tenant, applicationId, UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        assertThat(applicationStatus(tenant, applicationId)).isEqualTo("PENDING_CHECKER");

        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone());

        assertThat(continuation.status())
                .as("a case waiting on the checker must not be reported as PENDING_MAKER")
                .isEqualTo("PENDING_CHECKER");
    }

    // -------------------------------------------------------------------------
    //  THE CONTROL CASES — WHAT MUST NOT CHANGE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("CONTROL — a session with NO application reports its OWN status")
    void aSessionWithNoApplicationReportsItsOwnStatus() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-NO-APP");
        bindPhone(sessionId, phone());
        completeRequiredSteps(sessionId);

        // THE CUSTOMER WALKED AWAY. There is no application — the session row is the
        // only status there is.
        setStatus(tenant, sessionId, "ABANDONED");

        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone());

        assertThat(continuation.resumable())
                .as("an abandoned journey is picked up")
                .isTrue();
        assertThat(continuation.submitted())
                .as("there is no application, so there is nothing submitted")
                .isFalse();
        assertThat(continuation.status())
                .as("the session's own status is the only status there is")
                .isEqualTo("ABANDONED");
    }

    @Test
    @DisplayName("CONTROL — an application that is IN_PROGRESS is not reported as decided")
    void anApplicationThatIsInProgressIsNotReportedAsDecided() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-IN-PROGRESS-APP");
        bindPhone(sessionId, phone());
        completeRequiredSteps(sessionId);

        // AN APPLICATION THAT EXISTS BUT IS NOT IN REVIEW.
        //
        // This is the case that distinguishes "no application" from "an application the
        // bank has not taken up yet". Both have a row in the merged view, and only the
        // second one has an application id.
        insertApplication(tenant, sessionId, "CUST-IN-PROGRESS-APP", "IN_PROGRESS");

        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone());

        assertThat(continuation.submitted())
                .as("an application in progress is not with the bank yet")
                .isFalse();
        assertThat(continuation.status())
                .as("the session's own status is the authority for a journey in progress")
                .isEqualTo("IN_PROGRESS");
    }

    @Test
    @DisplayName("CONTROL — the read fails CLOSED for the wrong tenant")
    void theReadFailsClosedForTheWrongTenant() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-RLS");
        bindPhone(sessionId, phone());
        completeRequiredSteps(sessionId);

        UUID applicationId = submit(tenant, sessionId);
        decide(tenant, applicationId, KycApplication.ReviewAction.APPROVE);

        // THE RIGHT TENANT SEES IT.
        //
        // The read goes through the record pool's tenant scope, because that is where the
        // tenant setting is applied. Called WITHOUT the scope the same statement returns
        // nothing — row-level security fails closed — which is the point of the next
        // assertion.
        assertThat(readApplicationStatus(tenant, sessionId))
                .as("the tenant's own application is visible")
                .contains("ACCEPTED");

        // ANOTHER TENANT SEES NOTHING.
        //
        // Row-level security fails CLOSED — it returns no rows, not every row. So the
        // refusal is an empty result, and it is silent. A read that leaked would return
        // the status here.
        assertThat(readApplicationStatus(UUID.randomUUID(), sessionId))
                .as("another tenant must see nothing")
                .isEmpty();

        // AND WITH NO TENANT AT ALL, THE READ STILL RETURNS NOTHING.
        //
        // This is the failure mode the scope exists to prevent: a read on a connection
        // that never had the tenant applied returns zero rows, and the resume would report
        // "not resumable" — silently, and forever.
        assertThat(applicationStatusRepository.findStatus(tenant, sessionId))
                .as("a read outside the tenant scope must see nothing")
                .isEmpty();
    }

    /**
     * Reads the application's status through the record pool's tenant scope.
     *
     * @param clientId  the tenant to state
     * @param sessionId the session
     * @return the status, or empty
     */
    private Optional<String> readApplicationStatus(UUID clientId, UUID sessionId) {
        return recordScope.inScope(clientId,
                () -> applicationStatusRepository.findStatus(clientId, sessionId));
    }

    // -------------------------------------------------------------------------
    //  THE HELPERS
    // -------------------------------------------------------------------------

    /**
     * Submits the journey, through the session module's own submission path.
     *
     * <p><strong>THIS IS THE PATH THAT WRITES THE SESSION ROW.</strong> The submission
     * creates the case AND marks the session {@code PENDING_MAKER} — and that mark is the
     * last thing ever written to the session's status. So this is the moment the session
     * row starts telling the truth about the case and then stops.
     *
     * @param tenant    the tenant
     * @param sessionId the session
     * @return the application's id
     */
    private UUID submit(UUID tenant, UUID sessionId) {
        return submissionService.submit(tenant, sessionId).applicationId();
    }

    /**
     * Drives the decision to its end: the maker approves, and the checker approves.
     *
     * <p><strong>THE TWO REVIEWS ARE THE DECISION.</strong> The maker's approval moves the
     * case to the CHECKER queue — not to ACCEPTED, because a case that went straight to
     * ACCEPTED on a maker's word would be decided by one person. The checker's approval
     * ends the case at ACCEPTED, and the checker's rejection ends it at REJECTED. Both
     * are the state machine's own cells, read from
     * {@code DecisionStateMachine.buildTable()}.
     *
     * @param tenant        the tenant
     * @param applicationId the case
     * @param action        what the checker did
     */
    private void decide(UUID tenant, UUID applicationId, KycApplication.ReviewAction action) {
        reviewService.review(tenant, applicationId, UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));
        reviewService.review(tenant, applicationId, UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        action, null, null));
    }

    /**
     * Inserts an application row directly, for the case the real submission path cannot
     * produce: an application that exists and is not in review.
     */
    private void insertApplication(UUID tenant, UUID sessionId, String reference, String status)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO workflow.kyc_applications (id, client_id, session_id, "
                            + "customer_reference, status, review_model, completed_steps, "
                            + "version, created_at, updated_at) VALUES ('"
                            + UUID.randomUUID() + "', '" + tenant + "', '" + sessionId + "', '"
                            + reference + "', '" + status + "', 'MAKER_CHECKER_BANK', "
                            + "'[\"PHONE_OTP\"]'::jsonb, 0, now(), now())");
        }
    }

    /**
     * The application's status, read as the OWNER.
     */
    private String applicationStatus(UUID tenant, UUID applicationId) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            try (ResultSet resultSet = statement.executeQuery(
                    "SELECT status FROM workflow.kyc_applications WHERE id = '" + applicationId
                            + "'")) {
                resultSet.next();
                return resultSet.getString(1);
            }
        }
    }

    /**
     * The session's status, read as the OWNER.
     */
    private String sessionStatus(UUID tenant, UUID sessionId) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            try (ResultSet resultSet = statement.executeQuery(
                    "SELECT status FROM session.kyc_sessions WHERE id = '" + sessionId + "'")) {
                resultSet.next();
                return resultSet.getString(1);
            }
        }
    }

    /**
     * Sets the session's status.
     */
    private void setStatus(UUID tenant, UUID sessionId, String status) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET status = '" + status + "' WHERE id = '"
                            + sessionId + "'");
        }
    }

    private UUID createSession(UUID tenant, String reference) {
        return sessionService.create(tenant, new SessionRequests.CreateSession(reference, null))
                .sessionId();
    }

    /**
     * Binds a phone number to the session, as the OTP step would.
     */
    private void bindPhone(UUID sessionId, String phone) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET phone_hash = '"
                            + FieldEncryptionService.hash(phone)
                            + "', phone_masked = '***" + phone.substring(phone.length() - 4)
                            + "' WHERE id = '" + sessionId + "'");
        }
    }

    /**
     * Marks EVERY required step as completed, as the step engine would.
     *
     * <p><strong>ALL OF THEM, AND THE SUBMISSION REFUSES ANY OTHER ANSWER.</strong> The
     * submission path checks that every enabled AND required step is complete, and it
     * refuses with the names of the ones that are not — so a test that completed only the
     * step it cared about would be refused before it reached the thing it was testing.
     *
     * @param sessionId the session
     */
    private void completeRequiredSteps(UUID sessionId) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.session_steps SET status = 'SUCCESS', completed_at = now() "
                            + "WHERE session_id = '" + sessionId + "'");
        }
    }

    /**
     * Seeds a tenant with a published configuration carrying the steps the journey uses.
     */
    private UUID seedTenant() throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");

            UUID version = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + version + "', '" + tenant + "', 1, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            for (String step : List.of("PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION")) {
                statement.executeUpdate(
                        "INSERT INTO client.module_config (client_id, config_version_id, "
                                + "step_type, enabled, required, position, depends_on) VALUES ('"
                                + tenant + "', '" + version + "', '" + step + "', true, true, "
                                + positionOf(step) + ", '[]'::jsonb)");
            }
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    private int positionOf(String step) {
        return switch (step) {
            case "PHONE_OTP" -> 0;
            case "BRANCH_DETAILS" -> 1;
            default -> 2;
        };
    }

    /**
     * This test's phone number, stable for the whole test.
     */
    private String phone() {
        if (testPhone == null) {
            testPhone = "019" + String.format("%08d", PHONE_COUNTER.incrementAndGet());
        }
        return testPhone;
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
    }
}
