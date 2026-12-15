package com.ekyc.api.record;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ekyc.api.client.BranchDisplayNames;
import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.workflow.WorkflowRepository;
import com.ekyc.api.workflow.WorkflowTenantScope;
import com.ekyc.api.workflow.model.CaseAuditEvent;
import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.ReviewModel;
import com.ekyc.contracts.domain.RiskGrade;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves task 9.8: the merged kyc-records view works against the real database.
 *
 * <p><strong>WHY EVERYTHING HERE IS BEHAVIOURAL.</strong> The merged view's whole job is
 * to show the bank what happened to a customer. A test that inspected the catalog would
 * pass on a view that returned the wrong rows. So every assertion below READS the rows
 * back through the endpoint's own repository, over the role that is allowed to read them.
 *
 * <p><strong>AND THE WRITES GO THROUGH THE OWNER, WHILE THE READS GO THROUGH THE RECORD
 * ROLE.</strong> The merged view is granted to {@code ekyc_record_view}, which holds SELECT
 * on two tables and nothing else. Reading the view as the superuser would prove nothing —
 * the superuser bypasses row-level security and can read anything.
 *
 * <p><strong>THE SCENARIOS ARE NAMED IN THE TEST NAMES, BECAUSE THE SCENARIOS ARE THE
 * REQUIREMENT.</strong> Scenario #9 is "a failed pre-review step produces a bank-visible
 * FAILED record with failedAtStep"; scenario #10 is "an abandoned session produces a
 * bank-visible ABANDONED record"; scenario #11 is "a rejection response never contains
 * thresholds, scores, or reviewer comments". Each has a test whose name says which one it
 * is.
 */
@Testcontainers
class RecordViewIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String RECORD_ROLE = "ekyc_record_view";

    private static final String RECORD_ROLE_PASSWORD = "ekyc_local_dev";

    private static final String APP_ROLE = "ekyc_workflow_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    private static final String SESSION_ROLE = "ekyc_session_app";

    private static final String SESSION_ROLE_PASSWORD = "ekyc_local_dev";

    private static final String CLIENT_ROLE = "ekyc_client_app";

    private static final String CLIENT_ROLE_PASSWORD = "ekyc_local_dev";

    private static RecordRepository recordRepository;

    private static RecordTenantScope recordScope;

    private static RecordService recordService;

    private static WorkflowRepository workflowRepository;

    private static WorkflowTenantScope workflowScope;

    private static JdbcTemplate ownerTemplate;

    private static JdbcTemplate recordTemplate;

    private static JdbcTemplate clientTemplate;

    @BeforeAll
    static void wire() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of("workflow", POSTGRES.getUsername(),
                "session", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of("workflow", POSTGRES.getPassword(),
                "session", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        Map<String, Flyway> flyways =
                new FlywayFactory().schemaFlyways(ownerDataSources, properties);

        // BOTH SCHEMAS ARE MIGRATED, AND THE ORDER IS THE DECLARED ORDER.
        //
        // The merged view joins `session.kyc_sessions` with
        // `workflow.kyc_applications`, and Postgres resolves a view's references when the
        // view is CREATED — so the view's own migration (the `record` location) has to
        // run AFTER both of them. `session` is declared before `workflow` in
        // `SchemaDataSourceProperties.API_SCHEMAS`, and the record location is applied
        // last by the production runner — so this is not a test-only ordering, it is THE
        // ordering, and the test follows it rather than inventing its own.
        for (String schema : properties.resolvedMigratedSchemas()) {
            flyways.get(schema).migrate();
        }

        flyways.get(SchemaDataSourceProperties.RECORD_MIGRATION_LOCATION).migrate();

        // THE READS GO THROUGH THE RECORD ROLE.
        //
        // `ekyc_record_view` is NOSUPERUSER and NOBYPASSRLS, so the view's
        // security_invoker setting and the two tables' forced policies are all real here.
        recordTemplate = new JdbcTemplate(poolFor(RECORD_ROLE, RECORD_ROLE_PASSWORD));

        // THE REVIEWS AND THE VERDICT COME FROM THE WORKFLOW ROLE'S OWN POOL.
        JdbcTemplate workflowTemplate =
                new JdbcTemplate(poolFor(APP_ROLE, APP_ROLE_PASSWORD));

        recordRepository = new RecordRepository(recordTemplate);
        recordScope = new RecordTenantScope(recordTemplate, gatewayProperties());

        workflowRepository = new WorkflowRepository(workflowTemplate);
        workflowScope = new WorkflowTenantScope(workflowTemplate, gatewayProperties());

        // THE BRANCH'S NAME IS RESOLVED ON THE CLIENT POOL.
        //
        // The name lives on `client.tenant_branches`, and the record role holds no grant
        // on the client schema — so the name cannot come out of the merged view. It is
        // resolved by the client role, in the client scope, exactly as it is in
        // production. See `BranchDisplayNames`.
        clientTemplate = new JdbcTemplate(poolFor(CLIENT_ROLE, CLIENT_ROLE_PASSWORD));

        ClientTenantScope clientScope =
                new ClientTenantScope(clientTemplate, gatewayProperties());

        BranchDisplayNames branchDisplayNames =
                new BranchDisplayNames(clientTemplate, clientScope);

        recordService = new RecordService(recordRepository, recordScope,
                workflowRepository, workflowScope, branchDisplayNames);

        // THE WRITES GO THROUGH THE OWNER — they are FIXTURES, not the code under test.
        ownerTemplate = new JdbcTemplate(poolFor(POSTGRES.getUsername(),
                POSTGRES.getPassword()));
    }

    /**
     * A pool bound to one role.
     *
     * @param username the role
     * @param password the role's password
     * @return the pool
     */
    private static DataSource poolFor(String username, String password) {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setPassword(password);
        properties.setUsernames(Map.of(
                "record", username,
                "workflow", username,
                "session", username));

        Map<String, DataSource> sources =
                new SchemaDataSourceConfig().schemaDataSources(properties);

        return sources.get("record");
    }

    private static com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        var properties = new com.ekyc.api.gateway.GatewayProperties();
        properties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return properties;
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    private UUID insertSession(UUID clientId, String customerReference, String status,
            String phoneMasked) {
        UUID sessionId = UUID.randomUUID();

        // `config_version_id` is NOT NULL on `session.kyc_sessions` — it is the snapshot of
        // the tenant's configuration the journey was admitted under, and a session with no
        // configuration version is a session the platform cannot explain. It carries no
        // foreign key, so a generated id is a legitimate fixture.
        ownerTemplate.update("""
                INSERT INTO session.kyc_sessions
                    (id, client_id, customer_reference, status, session_token_hash,
                     expires_at, config_version_id, phone_masked, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, now() + interval '1 hour', ?, ?, now(), now())
                """, sessionId, clientId, customerReference, status,
                UUID.randomUUID().toString(), UUID.randomUUID(), phoneMasked);

        return sessionId;
    }

    private UUID insertApplication(UUID clientId, UUID sessionId, String customerReference,
            KycApplication.Status status, String failedAtStep) {
        UUID applicationId = UUID.randomUUID();

        ownerTemplate.update("""
                INSERT INTO workflow.kyc_applications
                    (id, client_id, session_id, customer_reference, status, review_model,
                     risk_score, risk_grade, branch_code, completed_steps, failed_at_step,
                     submitted_at, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, now(), now(), now(), 0)
                """, applicationId, clientId, sessionId, customerReference, status.value(),
                ReviewModel.MAKER_CHECKER_BANK.name(), new BigDecimal("78.00"), RiskGrade.HIGH.name(),
                "DHK-014", "[\"PHONE_OTP\",\"LIVENESS\"]", failedAtStep);

        return applicationId;
    }

    private UUID insertReview(UUID clientId, UUID applicationId, UUID reviewerId,
            KycApplication.ReviewerRole role, KycApplication.ReviewAction action,
            ReasonCode reasonCode, String comment) {
        UUID reviewId = UUID.randomUUID();

        ownerTemplate.update("""
                INSERT INTO workflow.case_reviews
                    (id, client_id, application_id, reviewer_id, role, action, reason_code,
                     comment, decided_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, now(), now())
                """, reviewId, clientId, applicationId, reviewerId, role.value(),
                action.value(), reasonCode == null ? null : reasonCode.code(), comment);

        return reviewId;
    }

    private UUID insertVerdict(UUID clientId, UUID applicationId,
            KycApplication.Verdict verdict, KycApplication.DecisionSource source,
            UUID makerId, UUID checkerId, ReasonCode reasonCode) {
        UUID verdictId = UUID.randomUUID();

        ownerTemplate.update("""
                INSERT INTO workflow.final_verdicts
                    (id, client_id, application_id, verdict, decision_source, maker_id,
                     checker_id, reason_code, decided_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, now(), now())
                """, verdictId, clientId, applicationId, verdict.value(), source.value(),
                makerId, checkerId, reasonCode == null ? null : reasonCode.code());

        return verdictId;
    }

    private UUID insertAuditEvent(UUID clientId, UUID applicationId, String eventType,
            String action) {
        return insertAuditEvent(clientId, applicationId, 1L, eventType, action);
    }

    private UUID insertAuditEvent(UUID clientId, UUID applicationId, long sequenceNumber,
            String eventType, String action) {
        UUID eventId = UUID.randomUUID();

        ownerTemplate.update("""
                INSERT INTO workflow.audit_projection
                    (event_id, client_id, application_id, sequence_number, event_type, action,
                     actor_type, actor_id, payload, payload_hash, occurred_at, recorded_at,
                     event_hash)
                VALUES (?, ?, ?, ?, ?, ?, 'USER', ?, '{}'::jsonb, 'hash', now(), now(), 'hash')
                """, eventId, clientId, applicationId, sequenceNumber, eventType, action,
                UUID.randomUUID().toString());

        return eventId;
    }

    // -------------------------------------------------------------------------
    //  1. The view exists, and it is the sanctioned exception
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the kyc_record_view exists and runs as the invoker")
    void theViewExistsAndRunsAsInvoker() {
        assertThat(viewExists("workflow", "kyc_record_view"))
                .as("workflow.kyc_record_view must exist — it is the ONLY path to the "
                        + "merged view")
                .isTrue();

        assertThat(viewRunsAsInvoker("workflow", "kyc_record_view"))
                .as("workflow.kyc_record_view MUST be created WITH (security_invoker = true) "
                        + "— WITHOUT IT THIS VIEW LEAKS EVERY TENANT'S ROWS")
                .isTrue();
    }

    @Test
    @DisplayName("the record role may read the view, and the workflow role may not")
    void theRecordRoleMayReadTheViewAndTheWorkflowRoleMayNot() {
        assertThat(hasTablePrivilege(RECORD_ROLE, "workflow.kyc_record_view", "SELECT"))
                .as("ekyc_record_view must be able to read the merged view")
                .isTrue();

        assertThat(hasTablePrivilege(APP_ROLE, "workflow.kyc_record_view", "SELECT"))
                .as("ekyc_workflow_app must NOT be able to read the merged view — it has no "
                        + "grant on the session schema, and granting it the view would hand "
                        + "the workflow role a path across the schema boundary")
                .isFalse();
    }

    @Test
    @DisplayName("the record role holds SELECT on the two base tables and nothing else")
    void theRecordRoleHoldsSelectOnTwoTablesAndNothingElse() {
        assertThat(hasTablePrivilege(RECORD_ROLE, "session.kyc_sessions", "SELECT"))
                .isTrue();
        assertThat(hasTablePrivilege(RECORD_ROLE, "workflow.kyc_applications", "SELECT"))
                .isTrue();

        assertThat(hasTablePrivilege(RECORD_ROLE, "workflow.case_reviews", "SELECT"))
                .as("the record role is a reader of the MERGED view — the reviews are read "
                        + "by the workflow role")
                .isFalse();
        assertThat(hasTablePrivilege(RECORD_ROLE, "workflow.final_verdicts", "SELECT"))
                .isFalse();
        assertThat(hasTablePrivilege(RECORD_ROLE, "workflow.audit_projection", "SELECT"))
                .isFalse();
        assertThat(hasTablePrivilege(RECORD_ROLE, "session.kyc_sessions", "INSERT"))
                .as("the record role is a PURE READER — it holds no write privilege "
                        + "anywhere")
                .isFalse();
        assertThat(hasTablePrivilege(RECORD_ROLE, "workflow.case_reviews", "INSERT"))
                .as("the record role is a PURE READER — it holds no write privilege "
                        + "anywhere, including on the reviews it may not read")
                .isFalse();
        assertThat(hasTablePrivilege(RECORD_ROLE, "workflow.kyc_applications", "UPDATE"))
                .as("the record role is a PURE READER — it holds no write privilege "
                        + "anywhere")
                .isFalse();
    }

    // -------------------------------------------------------------------------
    //  2. Scenario #9 — a failed pre-review step
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("scenario #9 — a failed pre-review step shows FAILED and failedAtStep")
    void scenarioNineAFailedPreReviewStepShowsFailedAndFailedAtStep() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-FAIL-" + UUID.randomUUID(),
                "FAILED", null);

        UUID applicationId = insertApplication(clientId, sessionId, "CUST-FAIL",
                KycApplication.Status.FAILED, "FACE_MATCH");

        KycRecord record = recordService.find(clientId, applicationId).orElseThrow();

        assertThat(record.status())
                .as("scenario #9: a failed pre-review step produces a bank-visible FAILED "
                        + "record")
                .isEqualTo(KycApplication.Status.FAILED);

        assertThat(record.failedAtStep())
                .as("scenario #9: the record carries WHICH step failed")
                .isEqualTo("FACE_MATCH");
    }

    @Test
    @DisplayName("a failed pre-review step is NOT a verdict")
    void aFailedPreReviewStepIsNotAVerdict() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-NOVERDICT",
                "FAILED", null);
        UUID applicationId = insertApplication(clientId, sessionId, "CUST-NOVERDICT",
                KycApplication.Status.FAILED, "DOCUMENT_CAPTURE");

        List<KycRecord> records = recordService.list(clientId,
                new RecordService.Query("CUST-NOVERDICT", null, null, null, null, null),
                0, 20).records();

        assertThat(records).hasSize(1);
        assertThat(records.get(0).status()).isEqualTo(KycApplication.Status.FAILED);
        assertThat(records.get(0).applicationId()).isNotNull();

        // NO VERDICT — the case failed before it was ever decided.
        assertThat(recordService.verdict(clientId, applicationId)).isEmpty();
    }

    // -------------------------------------------------------------------------
    //  3. Scenario #10 — an abandoned session
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("scenario #10 — an abandoned session shows ABANDONED")
    void scenarioTenAnAbandonedSessionShowsAbandoned() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-ABANDONED",
                "ABANDONED", null);

        KycRecord record = recordService.find(clientId, sessionId).orElseThrow();

        assertThat(record.status())
                .as("scenario #10: an abandoned session produces a bank-visible ABANDONED "
                        + "record")
                .isEqualTo(KycApplication.Status.ABANDONED);

        assertThat(record.applicationId())
                .as("an abandoned attempt was never submitted, so it has NO application — "
                        + "and it is still in the bank's merged view")
                .isNull();
    }

    @Test
    @DisplayName("an abandoned session appears in the list, and so does a failed one")
    void abandonedAndFailedAttemptsBothAppearInTheList() {
        UUID clientId = UUID.randomUUID();
        insertSession(clientId, "CUST-LIST-ABANDONED", "ABANDONED", null);
        insertSession(clientId, "CUST-LIST-FAILED", "FAILED", null);
        insertSession(clientId, "CUST-LIST-INPROGRESS", "IN_PROGRESS", null);

        List<KycRecord> records = recordService.list(clientId,
                new RecordService.Query(null, null, null, null, null, null), 0, 50).records();

        assertThat(records)
                .as("the merged view is ONE ROW PER ATTEMPT — including the attempts that "
                        + "never reached submission")
                .hasSize(3);

        assertThat(records.stream().map(KycRecord::status))
                .containsExactlyInAnyOrder(
                        KycApplication.Status.ABANDONED,
                        KycApplication.Status.FAILED,
                        KycApplication.Status.IN_PROGRESS);
    }

    // -------------------------------------------------------------------------
    //  4. Scenario #11 — no internal detail
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("scenario #11 — a rejection response carries no reviewer comment")
    void scenarioElevenARejectionCarriesNoReviewerComment() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-REJECT",
                "PENDING_MAKER", null);
        UUID applicationId = insertApplication(clientId, sessionId, "CUST-REJECT",
                KycApplication.Status.REJECTED, null);

        UUID maker = UUID.randomUUID();
        UUID checker = UUID.randomUUID();

        insertReview(clientId, applicationId, maker, KycApplication.ReviewerRole.MAKER,
                KycApplication.ReviewAction.REJECT, ReasonCode.FACE_MATCH_BELOW_THRESHOLD,
                "The applicant's face looked wrong to me, they seemed nervous");
        insertReview(clientId, applicationId, checker, KycApplication.ReviewerRole.CHECKER,
                KycApplication.ReviewAction.REJECT, ReasonCode.FACE_MATCH_BELOW_THRESHOLD,
                "Agreeing with the maker - this applicant was clearly not a match");
        insertVerdict(clientId, applicationId, KycApplication.Verdict.REJECT,
                KycApplication.DecisionSource.FOUR_EYES, maker, checker,
                ReasonCode.FACE_MATCH_BELOW_THRESHOLD);

        KycRecord record = recordService.find(clientId, applicationId).orElseThrow();

        List<CaseReview> reviews = recordService.reviews(clientId, applicationId);
        FinalVerdictHolder verdict = new FinalVerdictHolder(
                recordService.verdict(clientId, applicationId).orElseThrow());

        RecordResponses.Record response =
                RecordResponses.toRecord(record, reviews, verdict.verdict(), List.of());

        assertThat(response.decision().reviewers()).hasSize(2);
        assertThat(response.decision().reviewers().get(0).reasonCode())
                .isEqualTo("FACE_MATCH_BELOW_THRESHOLD");

        // THE COMMENT IS NOT SERVED.
        //
        // This is the assertion scenario #11 makes, and it is made on the RESPONSE — not
        // on the repository, which does return the comment.
        String serialised = serialise(response);

        assertThat(serialised)
                .as("scenario #11: a rejection response never contains reviewer comments")
                .doesNotContain("looked wrong")
                .doesNotContain("nervous")
                .doesNotContain("clearly not a match")
                .doesNotContain("comment");
    }

    @Test
    @DisplayName("the reason codes carry the reviews' AND the verdict's, without duplicates")
    void theReasonCodesCarryTheReviewsAndTheVerdictsWithoutDuplicates() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-CODES", "PENDING_MAKER", null);
        UUID applicationId = insertApplication(clientId, sessionId, "CUST-CODES",
                KycApplication.Status.REJECTED, null);

        UUID maker = UUID.randomUUID();
        UUID checker = UUID.randomUUID();

        // The two reviews carry ONE code between them — the same one.
        insertReview(clientId, applicationId, maker, KycApplication.ReviewerRole.MAKER,
                KycApplication.ReviewAction.REJECT, ReasonCode.DOCUMENT_QUALITY_FAILED,
                "the scan was too blurry");
        insertReview(clientId, applicationId, checker, KycApplication.ReviewerRole.CHECKER,
                KycApplication.ReviewAction.REJECT, ReasonCode.DOCUMENT_QUALITY_FAILED,
                "agreeing");
        // The VERDICT carries a DIFFERENT one — the code that produced the outcome.
        insertVerdict(clientId, applicationId, KycApplication.Verdict.REJECT,
                KycApplication.DecisionSource.FOUR_EYES, maker, checker,
                ReasonCode.PEP_HIT);

        KycRecord record = recordService.find(clientId, applicationId).orElseThrow();

        RecordResponses.Record response = RecordResponses.toRecord(
                record,
                recordService.reviews(clientId, applicationId),
                recordService.verdict(clientId, applicationId).orElseThrow(),
                List.of());

        assertThat(response.decision().reasonCodes())
                .as("a bank asking 'why was this case refused' wants EVERY code that "
                        + "applies — the reviews' codes and the verdict's own")
                .containsExactlyInAnyOrder("DOCUMENT_QUALITY_FAILED", "PEP_HIT");
        assertThat(response.decision().reasonCodes())
                .as("the same code on two reviews is ONE code, not two")
                .doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("the response carries no threshold, no provider name and no model version")
    void theResponseCarriesNoThresholdNoProviderAndNoModelVersion() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-NODETAIL",
                "PENDING_MAKER", null);
        UUID applicationId = insertApplication(clientId, sessionId, "CUST-NODETAIL",
                KycApplication.Status.REJECTED, null);

        insertReview(clientId, applicationId, UUID.randomUUID(),
                KycApplication.ReviewerRole.MAKER, KycApplication.ReviewAction.REJECT,
                ReasonCode.FACE_MATCH_BELOW_THRESHOLD, null);
        // FOUR_EYES is the platform's own check: a maker AND a checker. The verdict row
        // carries both ids, and that pair IS the four-eyes evidence the bank sees.
        insertVerdict(clientId, applicationId, KycApplication.Verdict.REJECT,
                KycApplication.DecisionSource.FOUR_EYES, UUID.randomUUID(),
                UUID.randomUUID(), ReasonCode.FACE_MATCH_BELOW_THRESHOLD);

        KycRecord record = recordService.find(clientId, applicationId).orElseThrow();

        String serialised = serialise(RecordResponses.toRecord(
                record,
                recordService.reviews(clientId, applicationId),
                recordService.verdict(clientId, applicationId).orElseThrow(),
                List.of()));

        assertThat(serialised)
                .as("the response carries no thresholds, no provider names and no model "
                        + "versions")
                .doesNotContain("threshold")
                .doesNotContain("Threshold")
                .doesNotContain("provider")
                .doesNotContain("Provider")
                .doesNotContain("modelVersion")
                .doesNotContain("OSS_EMBED")
                .doesNotContain("MOCK");
    }

    // -------------------------------------------------------------------------
    //  5. The decision trail
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the decision trail is served, and it is NOT empty")
    void theDecisionTrailIsServed() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-TRAIL", "PENDING_MAKER", null);
        UUID applicationId = insertApplication(clientId, sessionId, "CUST-TRAIL",
                KycApplication.Status.ACCEPTED, null);

        insertAuditEvent(clientId, applicationId, "kyc.review.recorded", "REVIEW");

        List<CaseAuditEvent> trail = recordService.trail(clientId, applicationId);

        assertThat(trail)
                .as("the decision trail must NOT be silently empty — that is the whole "
                        + "dependency on task 5.13")
                .hasSize(1);
        assertThat(trail.get(0).eventType()).isEqualTo("kyc.review.recorded");
        assertThat(trail.get(0).action()).isEqualTo("REVIEW");
    }

    @Test
    @DisplayName("the trail is served in CHAIN ORDER")
    void theTrailIsServedInChainOrder() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-ORDER", "PENDING_MAKER", null);
        UUID applicationId = insertApplication(clientId, sessionId, "CUST-ORDER",
                KycApplication.Status.ACCEPTED, null);

        // INSERTED OUT OF ORDER, so the ordering comes from the QUERY and not from the
        // order the rows happened to be written in. A trail that comes back in insertion
        // order would be a trail whose order is an accident of the write pattern.
        insertAuditEvent(clientId, applicationId, 3L, "kyc.verdict.decided", "DECIDE");
        insertAuditEvent(clientId, applicationId, 1L, "kyc.application.submitted", "SUBMIT");
        insertAuditEvent(clientId, applicationId, 2L, "kyc.review.recorded", "REVIEW");

        List<CaseAuditEvent> trail = recordService.trail(clientId, applicationId);

        assertThat(trail)
                .as("the whole point of a trail is that it reconstructs the journey in "
                        + "the order the journey happened")
                .hasSize(3);
        assertThat(trail.stream().map(CaseAuditEvent::sequenceNumber).toList())
                .containsExactly(1L, 2L, 3L);
        assertThat(trail.stream().map(CaseAuditEvent::eventType).toList())
                .containsExactly("kyc.application.submitted", "kyc.review.recorded",
                        "kyc.verdict.decided");
    }

    @Test
    @DisplayName("the trail carries no payload and no hash")
    void theTrailCarriesNoPayloadAndNoHash() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-TRAIL-SAFE", "PENDING_MAKER", null);
        UUID applicationId = insertApplication(clientId, sessionId, "CUST-TRAIL-SAFE",
                KycApplication.Status.ACCEPTED, null);

        insertAuditEvent(clientId, applicationId, "kyc.review.recorded", "REVIEW");

        String serialised = serialise(recordService.trail(clientId, applicationId));

        assertThat(serialised)
                .as("the trail carries the FACT of each event — not the payload, which "
                        + "can hold thresholds, scores and provider answers")
                .doesNotContain("payload")
                .doesNotContain("payloadHash")
                .doesNotContain("eventHash")
                .doesNotContain("previousHash");
    }

    @Test
    @DisplayName("a case with reviews and NO trail is LOGGED, not silently served empty")
    void aCaseWithReviewsAndNoTrailIsLoggedNotSilentlyServedEmpty() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-NO-TRAIL", "PENDING_MAKER", null);
        UUID applicationId = insertApplication(clientId, sessionId, "CUST-NO-TRAIL",
                KycApplication.Status.PENDING_MAKER, null);

        // A review exists, and the audit projection has NOT been written for this case.
        insertReview(clientId, applicationId, UUID.randomUUID(),
                KycApplication.ReviewerRole.MAKER, KycApplication.ReviewAction.REJECT,
                ReasonCode.DUPLICATE_ID, "looks fine");

        List<CaseAuditEvent> trail = recordService.trail(clientId, applicationId);
        List<CaseReview> reviews = recordService.reviews(clientId, applicationId);

        assertThat(trail)
                .as("this is the broken state — the projection is missing for this case")
                .isEmpty();
        assertThat(reviews)
                .as("the case HAS reviews, so an empty trail is a defect, not an absence")
                .hasSize(1);

        List<String> warnings = captureWarnings(() ->
                recordService.warnIfTrailMissing(clientId, applicationId, reviews.size(),
                        trail.size()));

        assertThat(warnings)
                .as("the prompt is explicit: 'If the projection is missing, the endpoint "
                        + "must NOT silently return an empty trail. If the projection is "
                        + "missing, log a clear warning.' A silent empty trail would look "
                        + "to the bank like a case with no history.")
                .isNotEmpty();
        assertThat(warnings.stream().anyMatch(warning ->
                warning.contains(applicationId.toString())
                        && warning.contains("NO decision trail")))
                .as("the warning names the case and says what is wrong: %s", warnings)
                .isTrue();
    }

    @Test
    @DisplayName("a case WITH a trail is NOT warned about")
    void aCaseWithATrailIsNotWarnedAbout() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-HAS-TRAIL", "PENDING_MAKER", null);
        UUID applicationId = insertApplication(clientId, sessionId, "CUST-HAS-TRAIL",
                KycApplication.Status.PENDING_MAKER, null);

        insertReview(clientId, applicationId, UUID.randomUUID(),
                KycApplication.ReviewerRole.MAKER, KycApplication.ReviewAction.REJECT,
                ReasonCode.DUPLICATE_ID, "looks fine");
        insertAuditEvent(clientId, applicationId, "kyc.review.recorded", "REVIEW");

        List<CaseAuditEvent> trail = recordService.trail(clientId, applicationId);
        List<CaseReview> reviews = recordService.reviews(clientId, applicationId);

        List<String> warnings = captureWarnings(() ->
                recordService.warnIfTrailMissing(clientId, applicationId, reviews.size(),
                        trail.size()));

        assertThat(warnings)
                .as("a case whose projection IS written must not cry wolf — a warning "
                        + "that fires on healthy cases is a warning nobody reads")
                .isEmpty();
    }

    @Test
    @DisplayName("an unknown status is REFUSED, not coerced into an empty result")
    void anUnknownStatusIsRefusedNotCoercedIntoAnEmptyResult() {
        // A filter that matched nothing would look exactly like a filter for a status
        // that has no records — and a bank would read that as "we have no accepted
        // cases" rather than "you spelled it wrong".
        assertThat(RecordService.isKnownStatus("accepted"))
                .as("the status values are the platform's exact names — a bank that "
                        + "spells one wrong is told, not silently given nothing")
                .isFalse();
        assertThat(RecordService.isKnownStatus("PENDING_MAKER")).isTrue();
        assertThat(RecordService.isKnownStatus("ACCEPTED")).isTrue();
        assertThat(RecordService.isKnownStatus("REJECTED")).isTrue();
        assertThat(RecordService.isKnownStatus("ABANDONED")).isTrue();
        assertThat(RecordService.isKnownStatus("FAILED")).isTrue();
        assertThat(RecordService.isKnownStatus("IN_PROGRESS")).isTrue();
        assertThat(RecordService.isKnownStatus("PENDING_CHECKER")).isTrue();

        // NO STATUS AT ALL IS NOT AN UNKNOWN STATUS — it is "no filter".
        assertThat(RecordService.isKnownStatus(null)).isTrue();
        assertThat(RecordService.isKnownStatus("  ")).isTrue();
    }

    // -------------------------------------------------------------------------
    //  6. The tenant boundary
    // -------------------------------------------------------------------------
    @Test
    @DisplayName("one tenant's records are invisible to another tenant")
    void oneTenantsRecordsAreInvisibleToAnotherTenant() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();

        UUID sessionA = insertSession(tenantA, "CUST-TENANT-A", "FAILED", null);
        UUID applicationA = insertApplication(tenantA, sessionA, "CUST-TENANT-A",
                KycApplication.Status.FAILED, "FACE_MATCH");

        assertThat(recordService.find(tenantA, applicationA)).isPresent();

        assertThat(recordService.find(tenantB, applicationA))
                .as("another tenant's record is not merely hidden — it does not exist")
                .isEmpty();

        assertThat(recordService.list(tenantB,
                new RecordService.Query(null, null, null, null, null, null), 0, 50).records())
                .as("the merged view returns another tenant's rows, the row-level security "
                        + "on the view's base tables is not being applied")
                .isEmpty();
    }

    @Test
    @DisplayName("the view returns zero rows with no tenant context")
    void theViewReturnsZeroRowsWithNoTenantContext() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-NOCTX", "FAILED", null);

        // A session exists, so the view HAS a row for this tenant.
        assertThat(countInView(clientId)).isEqualTo(1);

        // Now read it with NO tenant context at all.
        assertThat(countInViewWithNoTenant())
                .as("the view must return ZERO rows with no tenant context — not every row, "
                        + "and not an error")
                .isEqualTo(0);
    }

    // -------------------------------------------------------------------------
    //  7. Filters and pagination
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the filters narrow the list")
    void theFiltersNarrowTheList() {
        UUID clientId = UUID.randomUUID();

        UUID abandoned = insertSession(clientId, "CUST-FILTER-ABANDONED", "ABANDONED", null);
        insertSession(clientId, "CUST-FILTER-FAILED", "FAILED", null);

        List<KycRecord> byReference = recordService.list(clientId,
                new RecordService.Query("CUST-FILTER-ABANDONED", null, null, null, null, null),
                0, 20).records();

        assertThat(byReference).hasSize(1);
        assertThat(byReference.get(0).sessionId()).isEqualTo(abandoned);

        List<KycRecord> byStatus = recordService.list(clientId,
                new RecordService.Query(null, "FAILED", null, null, null, null), 0, 20).records();

        assertThat(byStatus).hasSize(1);
        assertThat(byStatus.get(0).status()).isEqualTo(KycApplication.Status.FAILED);
    }

    @Test
    @DisplayName("the pagination reports the total, and the page size is capped")
    void thePaginationReportsTheTotalAndThePageSizeIsCapped() {
        UUID clientId = UUID.randomUUID();

        for (int index = 0; index < 5; index++) {
            insertSession(clientId, "CUST-PAGE-" + index, "FAILED", null);
        }

        RecordService.RecordPage first = recordService.list(clientId,
                new RecordService.Query(null, null, null, null, null, null), 0, 2);

        assertThat(first.records()).hasSize(2);
        assertThat(first.page().total())
                .as("the total counts the records matching the filters, across all pages")
                .isEqualTo(5);
        assertThat(first.page().page()).isZero();
        assertThat(first.page().size()).isEqualTo(2);
        assertThat(first.page().totalPages()).isEqualTo(3);

        RecordService.RecordPage huge = recordService.list(clientId,
                new RecordService.Query(null, null, null, null, null, null), 0, 100000);

        assertThat(huge.page().size())
                .as("a page size is not a suggestion — an unbounded one would let a caller "
                        + "ask for a million rows")
                .isEqualTo(RecordService.MAX_PAGE_SIZE);
    }

    @Test
    @DisplayName("the phone is masked, and only the masked form is served")
    void thePhoneIsMaskedAndOnlyTheMaskedFormIsServed() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = insertSession(clientId, "CUST-PHONE", "FAILED", "***4517");

        KycRecord record = recordService.find(clientId, sessionId).orElseThrow();

        assertThat(record.phoneMasked())
                .as("the phone shows its LAST FOUR DIGITS ONLY")
                .isEqualTo("***4517");
    }

    // -------------------------------------------------------------------------
    //  Helpers for the catalogue assertions
    // -------------------------------------------------------------------------

    private boolean viewExists(String schema, String name) {
        return queryBoolean("""
                SELECT EXISTS (
                    SELECT 1 FROM pg_views
                    WHERE schemaname = ? AND viewname = ?
                )
                """, schema, name);
    }

    private boolean viewRunsAsInvoker(String schema, String name) {
        // `pg_class.reloptions` is where the flag lives: `{security_invoker=true}`.
        // It is not in `pg_views` and not in `pg_get_viewdef` — both of which show a
        // view that runs as its owner perfectly ordinarily.
        return queryBoolean("""
                SELECT COALESCE(
                    (SELECT reloptions::text LIKE '%security_invoker=true%'
                     FROM pg_class c
                     JOIN pg_namespace n ON n.oid = c.relnamespace
                     WHERE n.nspname = ? AND c.relname = ?),
                    false)
                """, schema, name);
    }

    private boolean hasTablePrivilege(String role, String table, String privilege) {
        return queryBoolean("""
                SELECT has_table_privilege(?, ?, ?)
                """, role, table, privilege);
    }

    private int countInView(UUID clientId) {
        Integer count = recordScope.inScope(clientId, () -> recordTemplate.queryForObject(
                "SELECT count(*) FROM workflow.kyc_record_view", Integer.class));
        return count == null ? 0 : count;
    }

    private int countInViewWithNoTenant() {
        Integer count = recordTemplate.queryForObject(
                "SELECT count(*) FROM workflow.kyc_record_view", Integer.class);
        return count == null ? 0 : count;
    }

    private boolean queryBoolean(String sql, Object... arguments) {
        Boolean result = ownerTemplate.queryForObject(sql, Boolean.class, arguments);
        return Boolean.TRUE.equals(result);
    }

    /**
     * Captures the WARN lines a piece of code logs.
     *
     * <p><strong>THE APPENDER IS ATTACHED FOR THE DURATION OF THE CALL ONLY.</strong> A
     * test that left a capturing appender on the root logger would swallow every other
     * test's log output, and the suite's logs are how a real failure is diagnosed.
     *
     * @param action the code whose logging is being observed
     * @return the captured WARN messages
     */
    private List<String> captureWarnings(Runnable action) {
        LoggerContext loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
        Logger logger = loggerContext.getLogger(RecordService.class);

        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.setContext(loggerContext);
        captured.start();
        logger.addAppender(captured);

        try {
            action.run();
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }

        return captured.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    /**
     * Serialises a value the way the wire does.
     *
     * <p><strong>THE HOUSE MAPPER IS USED, NOT A HAND-ROLLED ONE.</strong> A bare
     * {@code ObjectMapper} cannot write a {@code java.time.Instant} — Jackson 2 needs the
     * jsr310 module for that — so a hand-rolled mapper would fail on every timestamped
     * field. {@code ContractMapper} is the platform's own configured mapper, and using it
     * here means the JSON the assertions read is the JSON a bank would actually receive.
     */
    private String serialise(Object value) {
        try {
            return com.ekyc.contracts.ContractMapper.mapper().writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    /**
     * A tiny holder so the verdict can be passed to the response builder.
     */
    private record FinalVerdictHolder(
            com.ekyc.api.workflow.model.FinalVerdict verdict) {
    }
}
