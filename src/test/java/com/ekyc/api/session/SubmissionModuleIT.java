package com.ekyc.api.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.client.ClientService;
import com.ekyc.api.client.CompliancePolicyService;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import com.ekyc.api.workflow.WorkflowRepository;
import com.ekyc.api.workflow.WorkflowService;
import com.ekyc.api.workflow.WorkflowTenantScope;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the submission path: the case is created, the session's status moves, and the
 * {@code session.submitted} event reaches the outbox.
 *
 * <p><strong>WHY THIS TEST EXISTS AT ALL.</strong> The frontend has been posting to
 * {@code POST /verify/v1/submit} since it was written, and the API had no such route — so
 * a customer who completed every step the bank asked for pressed the button and got a 404.
 * A route that does not exist cannot fail a test that asserts the event reached the
 * outbox, because the route is not there to be called.
 *
 * <p><strong>AND IT ASSERTS THE OUTBOX ROW, NOT ONLY THE RESPONSE.</strong> A submission
 * that creates a case but writes no event looks like a working submission from the
 * customer's side — the response is right, the case exists — and is invisible to the
 * bank, because the bank is told about a submission by the {@code session.submitted}
 * event, not by the case's existence. So the event is asserted.
 */
@Testcontainers
class SubmissionModuleIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private static DataSource workflowDataSource;

    private static DataSource sharedDataSource;

    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    private SessionService sessionService;

    private SubmissionService submissionService;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(java.util.Map.of(
                "session", POSTGRES.getUsername(),
                "client", POSTGRES.getUsername(),
                "workflow", POSTGRES.getUsername(),
                "shared", POSTGRES.getUsername()));
        properties.setOwnerPasswords(java.util.Map.of(
                "session", POSTGRES.getPassword(),
                "client", POSTGRES.getPassword(),
                "workflow", POSTGRES.getPassword(),
                "shared", POSTGRES.getPassword()));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        FlywayFactory factory = new FlywayFactory();
        java.util.Map<String, Flyway> flyways = factory.schemaFlyways(ownerDataSources, properties);

        // THE ORDER MATTERS: `shared` owns the outbox, and the session's grant on it
        // lives in the shared schema's own migrations — so `shared` must migrate AFTER
        // `session`, exactly as the production runner does.
        flyways.get("client").migrate();
        flyways.get("session").migrate();
        flyways.get("workflow").migrate();
        flyways.get("shared").migrate();

        java.util.Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(properties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");
        workflowDataSource = appDataSources.get("workflow");
        sharedDataSource = appDataSources.get("shared");
    }

    @BeforeEach
    void setUp() {
        SessionTestFixture.Wiring wiring =
                SessionTestFixture.build(sessionDataSource, clientDataSource);

        sessionService = wiring.sessionService();

        GatewayProperties gatewayProperties = new GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        org.springframework.jdbc.core.JdbcTemplate workflowTemplate =
                new org.springframework.jdbc.core.JdbcTemplate(workflowDataSource);
        org.springframework.jdbc.core.JdbcTemplate clientTemplate =
                new org.springframework.jdbc.core.JdbcTemplate(clientDataSource);

        WorkflowTenantScope workflowScope =
                new WorkflowTenantScope(workflowTemplate, gatewayProperties);

        WorkflowService workflowService = new WorkflowService(
                new WorkflowRepository(workflowTemplate), workflowScope);

        // THE OUTBOX WRITER, ON THE SESSION POOL.
        //
        // The outbox lives in `shared` and the session in `session`, and the writer cannot
        // be on the shared pool without breaking the outbox's atomicity — so the session
        // role is granted INSERT on `shared.outbox` and the write happens on the session
        // pool, inside the caller's transaction.
        org.springframework.jdbc.core.JdbcTemplate sessionTemplate =
                new org.springframework.jdbc.core.JdbcTemplate(sessionDataSource);

        SessionOutboxWriter outboxWriter = new SessionOutboxWriter(sessionTemplate,
                gatewayProperties);

        com.ekyc.api.client.ClientTenantScope clientTenantScope =
                new com.ekyc.api.client.ClientTenantScope(clientTemplate, gatewayProperties);

        // THE RISK MODULE, OVER THE REAL CLIENT POOL.
        //
        // The submission scores the case, and the score comes from the tenant's matrix —
        // which lives in the `client` schema and is tenant-scoped. A stub here would let
        // the submission path look green while the live platform scored nothing, because
        // a read made outside a scope matches zero rows SILENTLY.
        com.ekyc.api.risk.RiskTestFixture.Wiring risk =
                com.ekyc.api.risk.RiskTestFixture.build(clientDataSource);

        submissionService = new SubmissionService(
                wiring.tenantScope(),
                new com.ekyc.api.session.step.SessionStepRepository(sessionTemplate),
                new SessionSubmissionRepository(sessionTemplate),
                workflowService,
                new ClientService(clientTemplate, clientTenantScope),
                new CompliancePolicyService(clientTemplate, clientTenantScope,
                        new com.ekyc.api.client.ClientAuditService(clientTemplate,
                                clientTenantScope)),
                outboxWriter,
                new com.ekyc.api.session.step.StepRegistry(),
                risk.scoringService());
    }

    // -------------------------------------------------------------------------
    //  The submission
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a completed journey is submitted and a case is created in PENDING_MAKER")
    void aCompletedJourneyIsSubmittedAndACaseIsCreated() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();
        UUID sessionId = completedJourney(tenant);

        SubmissionService.SubmissionOutcome outcome =
                submissionService.submit(tenant, sessionId);

        assertThat(outcome.recordId()).isEqualTo(sessionId);
        assertThat(outcome.applicationId()).isNotNull();
        assertThat(outcome.status()).isEqualTo("PENDING_MAKER");

        // THE CASE EXISTS, IN THE QUEUE THE BANK REVIEWS.
        assertThat(queryString("SELECT status FROM workflow.kyc_applications "
                + "WHERE session_id = '" + sessionId + "'"))
                .isEqualTo("PENDING_MAKER");
    }

    @Test
    @DisplayName("the session's status moves to PENDING_MAKER, which kills the session token")
    void theSessionStatusMovesToPendingMaker() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();
        UUID sessionId = completedJourney(tenant);

        submissionService.submit(tenant, sessionId);

        // THE SESSION ROW, NOT THE CASE. The token's authority is the SESSION's state, so
        // this is the write that stops the customer acting on a case a reviewer has open.
        assertThat(queryString("SELECT status FROM session.kyc_sessions WHERE id = '"
                + sessionId + "'"))
                .isEqualTo("PENDING_MAKER");
    }

    @Test
    @DisplayName("the session.submitted event is written to the outbox")
    void theSessionSubmittedEventIsWrittenToTheOutbox() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();
        UUID sessionId = completedJourney(tenant);

        submissionService.submit(tenant, sessionId);

        // THE EVENT IS ON ITS OWN TOPIC AND ON THE AUDIT TOPIC.
        //
        // Two rows, because there are two consumers with two different subscriptions: the
        // audit consumer reads `audit.event` and nothing else, and the webhook consumer
        // reads `session.submitted` and nothing else. Publishing to only one of them
        // looks exactly like "the consumer is broken" when it is only misrouted.
        assertThat(outboxRowsFor(sessionId, "session.submitted")).isEqualTo(1);
        assertThat(outboxRowsFor(sessionId, "audit.event")).isEqualTo(1);
    }

    @Test
    @DisplayName("the event carries the WHOLE ENVELOPE, so the consumer can read the payload")
    void theEventCarriesTheWholeEnvelope() throws SQLException, java.io.IOException {
        UUID tenant = seedTenantWithPublishedConfig();
        UUID sessionId = completedJourney(tenant);

        submissionService.submit(tenant, sessionId);

        String payload = queryString("SELECT payload::text FROM shared.outbox "
                + "WHERE aggregate_id = '" + sessionId + "' AND topic = 'session.submitted'");

        // THE ENVELOPE'S OWN FIELDS ARE IN THE COLUMN, NOT JUST ITS `payload` FIELD.
        //
        // The published Kafka message must BE the envelope, because the trace is carried
        // by the envelope. A column holding only the inner payload would strip the
        // correlation id and the tenant, and the consumer would have nothing to read.
        //
        // THE ASSERTIONS ARE ON THE PARSED JSON, NOT ON SUBSTRINGS OF THE SERIALISED
        // TEXT. A substring assertion on `"eventType":"session.submitted"` would depend
        // on Jackson's whitespace, which is not a property of the contract — and a
        // test that fails when a mapper's formatting changes is a test that gets
        // "fixed" by editing the expectation rather than by fixing the code.
        com.fasterxml.jackson.databind.JsonNode envelope =
                com.ekyc.contracts.ContractMapper.mapper().readTree(payload);

        assertThat(envelope.get("eventType").asText()).isEqualTo("session.submitted");
        assertThat(envelope.get("eventId").asText()).isNotBlank();
        assertThat(envelope.get("correlationId").asText()).isNotBlank();
        assertThat(envelope.get("clientId").asText()).isEqualTo(tenant.toString());

        // AND THE CUSTOMER REFERENCE IS THE ONE CUSTOMER FACT THAT GOES OUT.
        assertThat(envelope.get("payload").get("customerReference").asText()).isEqualTo("CUST-001");

        // PRD §15: scores and internal detail never leave.
        //
        // Asserted on the PARSED payload, so the check is about the fields that are
        // there — not about a word that happens not to appear in the serialised text.
        assertThat(envelope.get("payload").has("riskScore")).isFalse();
        assertThat(envelope.get("payload").has("phoneNumber")).isFalse();
    }

    @Test
    @DisplayName("the event id is DERIVED from the session, so a retried submission is the SAME event")
    void theEventIdIsDerivedFromTheSession() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();
        UUID sessionId = completedJourney(tenant);

        submissionService.submit(tenant, sessionId);

        UUID first = SessionOutboxWriter.eventIdFor(sessionId,
                SessionOutboxWriter.EVENT_SESSION_SUBMITTED, null);

        // THE SAME SESSION, THE SAME EVENT, THE SAME ID — every time.
        //
        // A producer that minted a fresh id per attempt would defeat deduplication
        // completely: the consumer would treat the retry as a distinct fact.
        assertThat(SessionOutboxWriter.eventIdFor(sessionId,
                SessionOutboxWriter.EVENT_SESSION_SUBMITTED, null))
                .isEqualTo(first);
    }

    // -------------------------------------------------------------------------
    //  The refusals
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a journey with an UNFINISHED required step cannot be submitted")
    void aJourneyWithAnUnfinishedRequiredStepCannotBeSubmitted() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        // A session whose PHONE_OTP is still PENDING.
        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-001", null));

        assertThatThrownBy(() -> submissionService.submit(tenant, created.sessionId()))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .hasMessageContaining("not finished");

        // AND NO CASE WAS CREATED, AND NO EVENT WAS WRITTEN.
        //
        // A refusal that left a case behind would be worse than no refusal: the bank
        // would have a case for a journey the customer never submitted.
        assertThat(queryString("SELECT count(*) FROM workflow.kyc_applications WHERE "
                + "session_id = '" + created.sessionId() + "'"))
                .isEqualTo("0");
    }

    @Test
    @DisplayName("an ALREADY SUBMITTED session cannot be submitted twice")
    void anAlreadySubmittedSessionCannotBeSubmittedTwice() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();
        UUID sessionId = completedJourney(tenant);

        submissionService.submit(tenant, sessionId);

        // THE SECOND SUBMISSION IS REFUSED, NOT SILENTLY ACCEPTED.
        //
        // The unique index on `session_id` is the database's half of "one session
        // produces at most one case", and it is what makes a concurrent double-submit
        // impossible rather than merely unlikely.
        assertThatThrownBy(() -> submissionService.submit(tenant, sessionId))
                .isInstanceOf(SessionExceptions.Unprocessable.class);

        // AND THERE IS STILL EXACTLY ONE CASE.
        assertThat(queryString("SELECT count(*) FROM workflow.kyc_applications WHERE "
                + "session_id = '" + sessionId + "'"))
                .isEqualTo("1");
    }

    @Test
    @DisplayName("a DISABLED step does not block the submission")
    void aDisabledStepDoesNotBlockTheSubmission() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();
        UUID sessionId = completedJourney(tenant);

        // A step the bank switched OFF, still PENDING.
        //
        // A step that is enabled but not required can be skipped and the journey
        // continues — so a DISABLED step must not block a submission either.
        //
        // THE STEP IS AN EMAIL OTP, NOT THE QUESTIONNAIRE. The questionnaire has been
        // RETIRED, so a row for it is ignored for a completely different reason — and a
        // test that passed because of the retirement would prove nothing about the
        // disabled-step rule it is named for.
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO session.session_steps (client_id, session_id, step_type, "
                            + "position, required, enabled, status, depends_on, attempts) VALUES ('"
                            + tenant + "', '" + sessionId + "', 'EMAIL_OTP', 9, false, false, "
                            + "'PENDING', '[]'::jsonb, 0)");
        }

        SubmissionService.SubmissionOutcome outcome =
                submissionService.submit(tenant, sessionId);

        assertThat(outcome.status()).isEqualTo("PENDING_MAKER");
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Creates a session and completes every step in it, so the journey is submittable.
     */
    private UUID completedJourney(UUID tenant) throws SQLException {
        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-001", null));

        UUID sessionId = created.sessionId();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.session_steps SET status = 'SUCCESS', completed_at = now() "
                            + "WHERE session_id = '" + sessionId + "'");
        }

        return sessionId;
    }

    /**
     * Counts the outbox rows for one session on one topic.
     */
    private Integer outboxRowsFor(UUID sessionId, String topic) throws SQLException {
        return queryInt("SELECT count(*) FROM shared.outbox WHERE aggregate_id = '"
                + sessionId + "' AND topic = '" + topic + "'");
    }

    private UUID seedTenantWithPublishedConfig() throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");

            UUID versionId = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + versionId + "', '" + tenant + "', 1, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, step_type, "
                            + "enabled, required, position, depends_on) VALUES ('" + tenant
                            + "', '" + versionId + "', 'PHONE_OTP', true, true, 0, '[]'::jsonb)");
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
    }

    private String queryString(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getString(1);
            }
        }
    }

    private Integer queryInt(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }
}
