package com.ekyc.api.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.workflow.model.CaseCorrection;
import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.CaseStatusTransition;
import com.ekyc.api.workflow.model.FinalVerdict;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.ReviewModel;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves task 9.9: the nine rules of PRD §9.2, against the real database.
 *
 * <p><strong>WHY EVERY RULE IS TESTED HERE AND NOT ONLY IN THE SERVICE.</strong> Seven of
 * the nine rules are about what the DATABASE accepts. Rule 4 — "the original decision is
 * preserved, never overwritten" — is enforced by a GRANT: {@code case_reviews} has no
 * UPDATE, and {@code final_verdicts} has none either. A test that inspected the Java would
 * not see that. And rule 1 — the correction re-enters the OPPOSITE queue — is enforced by
 * a CHECK constraint on {@code case_corrections} and by the transition table, and a
 * correction that ended anywhere else would be refused by the database itself.
 *
 * <p><strong>WHY THE APP ROLE.</strong> {@code ekyc_workflow_app} is NOSUPERUSER and
 * NOBYPASSRLS. The superuser would see every row regardless of the policy, so testing as
 * the superuser would prove nothing about the tenant boundary.
 *
 * <p><strong>AND WHY THE OUTBOX IS MIGRATED HERE TOO.</strong> The correction writes its
 * event into {@code shared.outbox}, and the writer needs INSERT on a table the workflow
 * role does not own. So the {@code shared} schema is migrated here as well, and the
 * workflow role's grant on the outbox is applied by the API's own V12 — the same path
 * production takes.
 */
@Testcontainers
class CorrectionFlowIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE = "ekyc_workflow_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    private static WorkflowRepository repository;

    private static WorkflowTenantScope tenantScope;

    private static WorkflowService workflowService;

    private static ReviewService reviewService;

    private static VerdictService verdictService;

    private static CorrectionService correctionService;

    private static JdbcTemplate workflowTemplate;

    private static JdbcTemplate sharedTemplate;

    @BeforeAll
    static void wire() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "workflow", POSTGRES.getUsername(),
                "shared", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "workflow", POSTGRES.getPassword(),
                "shared", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        Map<String, Flyway> flyways =
                new FlywayFactory().schemaFlyways(ownerDataSources, properties);

        // THE SHARED SCHEMA IS MIGRATED FIRST.
        //
        // The workflow's V12 grants the workflow role INSERT on `shared.outbox`, and a
        // GRANT on a table that does not exist FAILS. So the shared schema must exist
        // before the workflow schema is migrated — the same order production takes,
        // because the shared schema owns the outbox.
        flyways.get("shared").migrate();
        flyways.get("workflow").migrate();

        // THE SERVICES ARE BUILT OVER THE APP ROLE'S OWN POOL — NOT THE OWNER'S.
        SchemaDataSourceProperties appProperties = new SchemaDataSourceProperties();
        appProperties.setUrl(POSTGRES.getJdbcUrl());
        appProperties.setOwnerUsername(APP_ROLE);
        appProperties.setOwnerPassword(APP_ROLE_PASSWORD);
        appProperties.setOwnerUsernames(Map.of("workflow", APP_ROLE));
        appProperties.setOwnerPasswords(Map.of("workflow", APP_ROLE_PASSWORD));

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(appProperties);

        workflowTemplate = new JdbcTemplate(appDataSources.get("workflow"));

        // THE OUTBOX IS READ BACK THROUGH THE SHARED OWNER.
        //
        // The workflow role holds INSERT on `shared.outbox` and NOTHING else — the narrow
        // grant that V12 makes. That is the correct production posture: the workflow
        // module enqueues events, it does not read the queue back and it does not mark
        // its own rows published.
        //
        // So the test reads the outbox the way PRODUCTION reads it — as the publisher's
        // role, `ekyc_shared_owner`, which owns the table and holds UPDATE on it. And
        // because the outbox carries RLS and the tenant setting, the read is scoped to
        // the tenant exactly as the publisher's is.
        sharedTemplate = new JdbcTemplate(ownerDataSources.get("shared"));

        repository = new WorkflowRepository(workflowTemplate);
        tenantScope = new WorkflowTenantScope(workflowTemplate, gatewayProperties());
        workflowService = new WorkflowService(repository, tenantScope);
        reviewService = new ReviewService(repository, tenantScope);
        verdictService = new VerdictService(repository, tenantScope,
                new AcceptedEventWriter(
                        new WorkflowOutboxWriter(workflowTemplate, gatewayProperties()),
                        gatewayProperties()),
                new AcceptedEventPayloadBuilder(workflowTemplate));
        correctionService = new CorrectionService(repository, tenantScope,
                new WorkflowOutboxWriter(workflowTemplate, gatewayProperties()));
    }

    private static com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        var properties = new com.ekyc.api.gateway.GatewayProperties();
        properties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return properties;
    }

    // -------------------------------------------------------------------------
    //  THE FIXTURE
    // -------------------------------------------------------------------------

    /**
     * Reads the tenant's outbox rows of one event type, on one topic.
     *
     * <p><strong>THE READ IS SCOPED, AND IT IS SCOPED THE SAME WAY THE PUBLISHER'S IS.</strong>
     * The outbox carries {@code client_id} and an RLS policy, so a read that does not
     * establish the tenant sees nothing — which is the fail-closed behaviour the whole
     * platform depends on. The setting is applied to the SHARED pool's connection here,
     * because the outbox lives in the shared schema and the workflow pool's connection
     * does not carry the setting.
     *
     * <p><strong>THE TOPIC IS PART OF THE KEY, AND THAT IS NOT A DETAIL.</strong> One event
     * is written on TWO topics — its own, and {@code audit.event} — because the audit
     * consumer subscribes to {@code audit.event} and nothing else, and the webhook consumer
     * subscribes to {@code session.submitted} and {@code workflow.verdict_final} and
     * nothing else. So a read by event type alone would return BOTH rows, and every
     * "exactly one event" assertion would count the audit copy as a second event.
     *
     * <p>The topic is therefore part of the key here too — and the assertions that follow
     * are about the event the BANK receives, which is the one on the bank's topic.
     *
     * @param tenant    the tenant
     * @param eventType the event name
     * @return the rows, oldest first
     */
    private static List<Map<String, Object>> outboxEvents(UUID tenant, String eventType) {
        return outboxEventsOnTopic(tenant, eventType,
                CorrectionService.TOPIC_VERDICT_CORRECTED);
    }

    /**
     * Reads the tenant's outbox rows of one event type, on one named topic.
     *
     * @param tenant    the tenant
     * @param eventType the event name
     * @param topic     the topic the event is published on
     * @return the rows, oldest first
     */
    private static List<Map<String, Object>> outboxEventsOnTopic(UUID tenant,
            String eventType,
            String topic) {
        return sharedTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<
                List<Map<String, Object>>>) connection -> {
            try (java.sql.Statement setting = connection.createStatement()) {
                setting.execute("SELECT set_config('app.client_id', '" + tenant + "', true)");
            }
            java.util.List<Map<String, Object>> rows = new java.util.ArrayList<>();
            try (java.sql.PreparedStatement statement = connection.prepareStatement("""
                    SELECT event_id, topic, event_type, aggregate_id, payload
                    FROM shared.outbox
                    WHERE client_id = ? AND event_type = ? AND topic = ?
                    ORDER BY created_at
                    """)) {
                statement.setObject(1, tenant);
                statement.setString(2, eventType);
                statement.setString(3, topic);
                try (java.sql.ResultSet results = statement.executeQuery()) {
                    while (results.next()) {
                        Map<String, Object> row = new java.util.LinkedHashMap<>();
                        row.put("event_id", results.getObject("event_id", UUID.class));
                        row.put("topic", results.getString("topic"));
                        row.put("event_type", results.getString("event_type"));
                        row.put("aggregate_id", results.getObject("aggregate_id", UUID.class));
                        row.put("payload", results.getString("payload"));
                        rows.add(row);
                    }
                }
            }
            return rows;
        });
    }

    /**
     * A case that has been decided — approved by a maker and by a checker.
     *
     * <p><strong>THE VERDICT IS WRITTEN, NOT JUST THE TWO REVIEWS.</strong> A case whose
     * reviews are done but whose verdict row does not exist is a case in
     * {@code PENDING_CHECKER} — the state machine only reaches {@code ACCEPTED} when the
     * verdict is recorded. So the fixture calls {@code decide}, and without that call the
     * case would not be "decided" at all and rule 4 ("the original verdict is preserved")
     * would have nothing to preserve.
     *
     * @param tenant the tenant
     * @return the case's id, and the two reviewers' ids
     */
    private static UUID[] decidedCase(UUID tenant) {
        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-CORR", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        UUID makerId = UUID.randomUUID();
        UUID checkerId = UUID.randomUUID();

        reviewService.review(tenant, application.application().id(), makerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));
        reviewService.review(tenant, application.application().id(), checkerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        verdictService.decide(tenant, application.application().id(),
                KycApplication.Verdict.APPROVE, null, Instant.now());

        return new UUID[] {application.application().id(), makerId, checkerId};
    }

    /**
     * The review row a corrector names.
     *
     * @param tenant the tenant
     * @param applicationId the case
     * @param role the queue the review was made in
     * @return the review
     */
    private static CaseReview reviewBy(UUID tenant, UUID applicationId,
            KycApplication.ReviewerRole role) {
        return reviewService.reviews(tenant, applicationId).stream()
                .filter(review -> review.role() == role)
                .findFirst()
                .orElseThrow();
    }

    // -------------------------------------------------------------------------
    //  RULE 1 — A CORRECTION RE-ENTERS THE OPPOSITE ROLE'S QUEUE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("RULE 1: a CHECKER's correction re-enters the MAKER's queue")
    void aCheckersCorrectionReEntersTheMakersQueue() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        correctionService.correct(tenant, applicationId, checkerId,
                checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA,
                        "the checker's evidence was wrong"));

        assertThat(workflowService.require(tenant, applicationId).status())
                .as("a checker's correction must re-enter the MAKER queue — the opposite "
                        + "of the queue the corrector acted in")
                .isEqualTo(KycApplication.Status.PENDING_MAKER);
    }

    @Test
    @DisplayName("RULE 1: a MAKER's correction re-enters the CHECKER's queue")
    void aMakersCorrectionReEntersTheCheckersQueue() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID makerId = fixture[1];

        CaseReview makerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.MAKER);

        correctionService.correct(tenant, applicationId, makerId,
                makerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA,
                        "the maker misread the document"));

        assertThat(workflowService.require(tenant, applicationId).status())
                .as("a maker's correction must re-enter the CHECKER queue — the opposite "
                        + "of the queue the corrector acted in")
                .isEqualTo(KycApplication.Status.PENDING_CHECKER);
    }

    @Test
    @DisplayName("RULE 1: a correction NEVER sets a verdict directly")
    void aCorrectionNeverSetsAVerdictDirectly() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        correctionService.correct(tenant, applicationId, checkerId,
                checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null));

        // THE VERDICT IS UNCHANGED — the original one, not a new one.
        List<FinalVerdict> verdicts = tenantScope.inScope(tenant,
                () -> repository.findVerdictHistory(applicationId));

        assertThat(verdicts).hasSize(1);
        assertThat(verdicts.get(0).verdict())
                .isEqualTo(KycApplication.Verdict.APPROVE);

        // AND THE CASE IS IN A QUEUE, NOT DECIDED.
        assertThat(workflowService.require(tenant, applicationId).status())
                .isIn(KycApplication.Status.PENDING_MAKER, KycApplication.Status.PENDING_CHECKER);
    }

    // -------------------------------------------------------------------------
    //  RULE 2 — THE CORRECTOR CANNOT BE THE SOLE APPROVER
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("RULE 2: the CORRECTOR cannot approve the case they corrected")
    void theCorrectorCannotApproveTheCaseTheyCorrected() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        // THE CHECKER CORRECTS THEIR OWN APPROVAL — the case goes back to the MAKER queue.
        correctionService.correct(tenant, applicationId, checkerId,
                checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null));

        assertThat(workflowService.require(tenant, applicationId).status())
                .isEqualTo(KycApplication.Status.PENDING_MAKER);

        // AND NOW THE SAME CHECKER ACTS IN THE MAKER QUEUE.
        //
        // This is the route by which the four-eyes control would be defeated: one person
        // decides, decides again, and the case ends up with a decision nobody else made.
        // The correction IS an act, so the four-eyes check counts it — and the check is
        // what refuses this.
        assertThatThrownBy(() -> reviewService.review(tenant, applicationId, checkerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null)))
                .as("a corrector must not be able to act again on the case they corrected")
                .isInstanceOf(WorkflowExceptions.FourEyesViolation.class);
    }

    @Test
    @DisplayName("RULE 2: the CORRECTION half of the four-eyes check is what refuses a "
            + "person who has ONLY corrected")
    void theCorrectionHalfAloneRefusesSomebodyWhoHasOnlyCorrected() {
        // THIS IS THE TEST THAT PROVES THE CORRECTION HALF EXISTS.
        //
        // The check has two halves: "has this person REVIEWED this case" and "has this
        // person CORRECTED this case". A checker who reviewed AND corrected is refused by
        // the FIRST half — so a test that only exercises that path proves nothing about
        // the second.
        //
        // The Tenant Admin carve-out (rule 9) is the way to reach the second half alone:
        // the admin has NEVER reviewed the case, so `findReviewsBy` is empty for them,
        // and the ONLY thing that can refuse them is the correction half. If that half
        // were removed, this test would go red — the admin would be let through to
        // approve a correction they made themselves, which is exactly the defeat PRD
        // §9.2 warns about.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID makerId = fixture[1];

        CaseReview makerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.MAKER);

        // THE ADMIN, WHO HAS NEVER REVIEWED THIS CASE, CORRECTS THE MAKER'S DECISION.
        UUID adminId = UUID.randomUUID();

        correctionService.correctForDeactivatedUser(tenant, applicationId, adminId, makerId,
                makerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA,
                        "the maker has been deactivated"));

        // THE MAKER'S DECISION WAS A MAKER'S, SO THE CASE GOES TO THE CHECKER QUEUE.
        assertThat(workflowService.require(tenant, applicationId).status())
                .isEqualTo(KycApplication.Status.PENDING_CHECKER);

        // AND THE ADMIN — WHO HAS NO REVIEW ROW ON THIS CASE — CANNOT ACT.
        //
        // The refusal cannot be the review half: the admin has never reviewed.
        assertThat(reviewService.reviews(tenant, applicationId))
                .as("the admin has not reviewed this case, so the refusal cannot be the "
                        + "review half of the four-eyes check")
                .noneMatch(review -> review.reviewerId().equals(adminId));

        assertThatThrownBy(() -> reviewService.review(tenant, applicationId, adminId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null)))
                .as("a correction IS an act, so the person who corrected cannot be the "
                        + "second pair of eyes on the case they corrected")
                .isInstanceOf(WorkflowExceptions.FourEyesViolation.class);
    }

    @Test
    @DisplayName("RULE 2: a DIFFERENT person CAN act on the corrected case")
    void aDifferentPersonCanActOnTheCorrectedCase() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        correctionService.correct(tenant, applicationId, checkerId,
                checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null));

        // A MAKER WHO IS NOT THE CORRECTOR acts, and is allowed to.
        assertThatCode(() -> reviewService.review(tenant, applicationId, UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null)))
                .doesNotThrowAnyException();

        assertThat(workflowService.require(tenant, applicationId).status())
                .isEqualTo(KycApplication.Status.PENDING_CHECKER);
    }

    // -------------------------------------------------------------------------
    //  RULE 3 — A CORRECTION REQUIRES A REASON
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("RULE 3: a correction with NO reason is REFUSED")
    void aCorrectionWithNoReasonIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        assertThatThrownBy(() -> correctionService.correct(tenant, applicationId, checkerId,
                checkerReview.id(),
                new CorrectionService.CorrectionRequest(null, "no reason code")))
                .as("a correction with no reason is not a correction with a missing field")
                .isInstanceOf(IllegalArgumentException.class);

        // AND NOTHING WAS WRITTEN — the case did not move.
        assertThat(workflowService.require(tenant, applicationId).status())
                .isEqualTo(KycApplication.Status.ACCEPTED);
    }

    @Test
    @DisplayName("RULE 3: the DATABASE refuses a correction with no reason too")
    void theDatabaseRefusesACorrectionWithNoReason() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        // THE COLUMN IS NOT NULL, so the constraint is the second half of the rule — and it
        // is the half that holds even if the service's check is removed.
        assertThatThrownBy(() -> tenantScope.inScope(tenant, () ->
                workflowTemplate.update("""
                        INSERT INTO workflow.case_corrections
                            (client_id, application_id, corrected_decision_id, actor_id,
                             role, corrected_role, reason_code, from_status, to_status)
                        VALUES (?, ?, ?, ?, 'CHECKER', 'CHECKER', NULL, 'ACCEPTED',
                                'PENDING_MAKER')
                        """,
                        tenant, applicationId, checkerReview.id(), checkerId)))
                .as("the reason code column is NOT NULL — the rule is in the schema too")
                .hasMessageContaining("reason_code");
    }

    // -------------------------------------------------------------------------
    //  RULE 4 — THE ORIGINAL DECISION IS PRESERVED
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("RULE 4: the original REVIEWS are still there after the correction")
    void theOriginalReviewsAreStillThereAfterTheCorrection() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        correctionService.correct(tenant, applicationId, checkerId,
                checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null));

        List<CaseReview> reviews = reviewService.reviews(tenant, applicationId);

        assertThat(reviews)
                .as("the correction must not remove the reviews it corrects — the history "
                        + "shows the original AND the correction")
                .hasSize(2);
        assertThat(reviews).extracting(CaseReview::id)
                .contains(checkerReview.id());
        assertThat(reviews).extracting(CaseReview::action)
                .containsOnly(KycApplication.ReviewAction.APPROVE);
    }

    @Test
    @DisplayName("RULE 4: the DATABASE has no UPDATE on case_reviews")
    void theDatabaseHasNoUpdateOnCaseReviews() {
        // THE GRANT IS THE RULE.
        //
        // "The original decision is preserved, never overwritten" is not a promise the code
        // keeps — it is a privilege the code does not have. A reviewer row cannot be
        // edited, by anyone, through this role.
        boolean canUpdate = canUpdate("workflow", "case_reviews", "ekyc_workflow_app");
        boolean canDelete = canDelete("workflow", "case_reviews", "ekyc_workflow_app");

        assertThat(canUpdate)
                .as("the workflow role must NOT be able to update a review — that is how "
                        + "'never overwritten' is enforced")
                .isFalse();
        assertThat(canDelete)
                .as("the workflow role must NOT be able to delete a review either")
                .isFalse();
    }

    @Test
    @DisplayName("RULE 4: the DATABASE has no UPDATE on final_verdicts")
    void theDatabaseHasNoUpdateOnFinalVerdicts() {
        assertThat(canUpdate("workflow", "final_verdicts", "ekyc_workflow_app"))
                .as("a verdict cannot be edited — a corrected case gets a SECOND verdict "
                        + "in the next round, not an edited one")
                .isFalse();
    }

    // -------------------------------------------------------------------------
    //  RULE 5 — THE ACTOR AND TIMESTAMP ARE RECORDED
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("RULE 5: the correction records its actor, its time and its before/after")
    void theCorrectionRecordsItsActorItsTimeAndItsBeforeAfter() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        Instant before = Instant.now().minusSeconds(1);

        CorrectionService.CorrectionOutcome outcome = correctionService.correct(tenant,
                applicationId, checkerId, checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA,
                        "the checker's evidence was wrong"));

        CaseCorrection recorded = outcome.correction().orElseThrow();

        assertThat(recorded.actorId()).isEqualTo(checkerId);
        assertThat(recorded.correctedAt()).isAfter(before);
        assertThat(recorded.fromStatus()).isEqualTo(KycApplication.Status.ACCEPTED);
        assertThat(recorded.toStatus()).isEqualTo(KycApplication.Status.PENDING_MAKER);
        assertThat(recorded.reasonCode()).isEqualTo(ReasonCode.INCONSISTENT_DATA);

        // AND THE CASE'S OWN TRAIL RECORDS THE MOVE, WITH THE ACTOR ON IT.
        List<CaseStatusTransition> transitions = tenantScope.inScope(tenant,
                () -> repository.findTransitions(applicationId));

        CaseStatusTransition correctionMove = transitions.get(transitions.size() - 1);

        assertThat(correctionMove.fromStatus()).isEqualTo(KycApplication.Status.ACCEPTED);
        assertThat(correctionMove.toStatus()).isEqualTo(KycApplication.Status.PENDING_MAKER);
        assertThat(correctionMove.actorId()).isEqualTo(checkerId);
        assertThat(correctionMove.actorRole())
                .isEqualTo(KycApplication.ReviewerRole.CHECKER);
    }

    // -------------------------------------------------------------------------
    //  RULE 6 — THE PREVIOUS VERDICT STAYS IN HISTORY
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("RULE 6: the previous verdict STAYS, and a NEW one supersedes it")
    void thePreviousVerdictStaysAndANewOneSupersedesIt() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        correctionService.correct(tenant, applicationId, checkerId,
                checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null));

        // THE CORRECTION ITSELF PRODUCES NO VERDICT.
        List<FinalVerdict> afterCorrection = tenantScope.inScope(tenant,
                () -> repository.findVerdictHistory(applicationId));

        assertThat(afterCorrection)
                .as("the previous verdict is superseded only when a NEW one is produced — "
                        + "and the correction produces none")
                .hasSize(1);

        // NOW A SECOND ROUND: a maker approves and a DIFFERENT checker rejects.
        UUID newMaker = UUID.randomUUID();
        UUID newChecker = UUID.randomUUID();

        reviewService.review(tenant, applicationId, newMaker,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));
        reviewService.review(tenant, applicationId, newChecker,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.REJECT, ReasonCode.SANCTIONS_HIT, null));

        verdictService.decide(tenant, applicationId, KycApplication.Verdict.REJECT,
                ReasonCode.SANCTIONS_HIT, Instant.now());

        List<FinalVerdict> history = tenantScope.inScope(tenant,
                () -> repository.findVerdictHistory(applicationId));

        assertThat(history)
                .as("the history must show the original AND the correction's verdict")
                .hasSize(2);
        assertThat(history.get(0).round()).isEqualTo(1);
        assertThat(history.get(0).verdict()).isEqualTo(KycApplication.Verdict.APPROVE);
        assertThat(history.get(1).round()).isEqualTo(2);
        assertThat(history.get(1).verdict()).isEqualTo(KycApplication.Verdict.REJECT);

        // AND EACH VERDICT NAMES THE PEOPLE OF ITS OWN ROUND.
        //
        // The first verdict was made by the original maker and checker; the second by
        // the new ones. A verdict that named the ORIGINAL maker would be pairing a
        // round-1 maker with a round-2 checker — two people who never looked at the
        // same state of the case, which is not two pairs of eyes but one pair of eyes
        // and a bystander.
        assertThat(history.get(0).makerId()).isEqualTo(fixture[1]);
        assertThat(history.get(0).checkerId()).isEqualTo(checkerId);
        assertThat(history.get(1).makerId()).isEqualTo(newMaker);
        assertThat(history.get(1).checkerId()).isEqualTo(newChecker);

        // AND THE CURRENT VERDICT IS THE LATEST ROUND.
        assertThat(tenantScope.inScope(tenant, () -> repository.findVerdict(applicationId))
                .orElseThrow().verdict())
                .isEqualTo(KycApplication.Verdict.REJECT);
    }

    // -------------------------------------------------------------------------
    //  RULE 7 — THE EVENT IS EMITTED
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("RULE 7: a correction writes a verdict.corrected event to the OUTBOX")
    void aCorrectionWritesAVerdictCorrectedEventToTheOutbox()
            throws com.fasterxml.jackson.core.JsonProcessingException {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        correctionService.correct(tenant, applicationId, checkerId,
                checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA,
                        "the checker's evidence was wrong"));

        List<Map<String, Object>> events = outboxEvents(tenant,
                CorrectionService.EVENT_VERDICT_CORRECTED);

        assertThat(events)
                .as("the bank must be told its first verdict was wrong — and the only way "
                        + "it is told is through the outbox")
                .hasSize(1);

        Map<String, Object> event = events.get(0);

        assertThat(event.get("event_type")).isEqualTo("verdict.corrected");

        // THE TOPIC IS THE LITERAL, NOT THE CONSTANT.
        //
        // Comparing the row's topic against `CorrectionService.TOPIC_VERDICT_CORRECTED`
        // would be a tautology: the constant is what wrote the row, so it would match
        // whatever the constant said — including a topic that does not exist on the
        // broker, which would fail its publish and land on the dead-letter topic.
        //
        // So the name is spelled out here. `workflow.verdict_final` is one of the
        // platform's seventeen topics (ekyc-platform-infra/kafka/03-kafka-topics.sh), and
        // it is the RIGHT one: the correction reverses a verdict, and a bank that reads
        // the two in order must see the correction AFTER the verdict it reverses. The
        // ordering key is the case (D17), so both travel on the same topic and land in
        // the same partition.
        assertThat(event.get("topic"))
                .as("the correction must travel on a topic that EXISTS, and on the SAME "
                        + "topic as the verdict it reverses so the two stay in order")
                .isEqualTo("workflow.verdict_final");

        assertThat(event.get("aggregate_id")).isEqualTo(applicationId);

        // AND THE PAYLOAD IS THE WHOLE ENVELOPE — the platform's contract for what an
        // outbox row carries.
        //
        // THE JSON IS PARSED, NOT MATCHED AS TEXT. The envelope's nine fields are what
        // matters; the mapper's whitespace between a key and its value is not part of the
        // contract, and a text match would make this test fail the day the mapper is
        // reconfigured to write compact JSON. So the test reads the fields.
        com.fasterxml.jackson.databind.JsonNode envelope =
                com.ekyc.contracts.ContractMapper.mapper()
                        .readTree(String.valueOf(event.get("payload")));

        assertThat(envelope.fieldNames())
                .as("the payload column holds the ENVELOPE, not just the envelope's "
                        + "payload field — hand-off H6 says the trace is carried by it")
                .toIterable()
                .containsExactlyInAnyOrder(
                        "eventId", "eventType", "version", "occurredAt", "clientId",
                        "environment", "correlationId", "actor", "payload");

        assertThat(envelope.get("eventType").asText()).isEqualTo("verdict.corrected");
        assertThat(envelope.get("clientId").asText()).isEqualTo(tenant.toString());
        assertThat(envelope.get("actor").get("id").asText()).isEqualTo(checkerId.toString());
        assertThat(envelope.get("actor").get("type").asText()).isEqualTo("USER");

        // AND THE ENVELOPE'S OWN PAYLOAD IS THE SANITISED CORRECTION BODY — with the
        // reason code and the from/to statuses, and WITHOUT the reviewer's comment.
        com.fasterxml.jackson.databind.JsonNode body = envelope.get("payload");

        assertThat(body.get("applicationId").asText()).isEqualTo(applicationId.toString());
        assertThat(body.get("fromStatus").asText()).isEqualTo("ACCEPTED");
        assertThat(body.get("toStatus").asText()).isEqualTo("PENDING_MAKER");
        assertThat(body.get("reasonCode").asText()).isEqualTo("INCONSISTENT_DATA");
        assertThat(body.has("comment"))
                .as("a reviewer's comment is internal — PRD §15 puts it on the list of "
                        + "things that are never sent out")
                .isFalse();
    }

    @Test
    @DisplayName("the correction is ALSO written on audit.event, so the audit trail sees it")
    void theCorrectionIsAlsoWrittenOnTheAuditTopic() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        correctionService.correct(tenant, applicationId, checkerId,
                checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA,
                        "the checker's evidence was wrong"));

        // THE AUDIT TRAIL IS A COMPLIANCE RECORD, AND A CORRECTION IS A FACT IT MUST HOLD.
        //
        // The audit consumer subscribes to `audit.event` and NOTHING else. The webhook
        // consumer subscribes to `workflow.verdict_final` and nothing else. So a
        // correction written only on the verdict topic reaches the BANK and never reaches
        // the AUDIT TRAIL — and the trail, which is the tamper-evident record of
        // everything that happened, has no row saying a verdict was reversed.
        //
        // That is invisible from the outside. The bank is told; the response is right; and
        // the compliance record is missing the one entry a compliance officer would ask
        // for.
        List<Map<String, Object>> auditEvents = outboxEventsOnTopic(tenant,
                CorrectionService.EVENT_VERDICT_CORRECTED, "audit.event");

        assertThat(auditEvents)
                .as("the correction MUST be on audit.event — the audit consumer reads "
                        + "that topic and nothing else, so a correction published only on "
                        + "the verdict topic leaves no trace in the audit trail at all")
                .hasSize(1);

        // AND IT IS THE SAME EVENT, WITH THE SAME EVENT ID.
        //
        // The event id is the platform's idempotency key, and `shared.consumer_dedup` is
        // keyed on (consumer_name, event_id). If the audit copy carried a different id,
        // the two would be two facts about one correction — and the audit trail would
        // record something the webhook path never saw.
        List<Map<String, Object>> bankEvents = outboxEvents(tenant,
                CorrectionService.EVENT_VERDICT_CORRECTED);

        assertThat(bankEvents).hasSize(1);

        assertThat(auditEvents.get(0).get("event_id"))
                .as("the two publications are ONE event — the same event id, so the audit "
                        + "consumer's dedup recognises it as the same fact")
                .isEqualTo(bankEvents.get(0).get("event_id"));
    }

    @Test
    @DisplayName("RULE 7: the event is TYPED distinctly from the first verdict")
    void theEventIsTypedDistinctlyFromTheFirstVerdict() {
        // THE POINT OF RULE 7.
        //
        // "A distinct VERDICT_CORRECTED webhook event type is emitted, so the bank can
        // distinguish a first verdict from a correction." A bank that has to look INSIDE a
        // payload to tell them apart will eventually treat a correction as a first verdict
        // — and then a customer who was wrongly refused looks like a customer who was
        // wrongly approved.
        assertThat(CorrectionService.EVENT_VERDICT_CORRECTED)
                .isEqualTo("verdict.corrected");
        assertThat(CorrectionService.EVENT_VERDICT_CORRECTED)
                .as("the correction's event name must NOT be the verdict topic's name — a "
                        + "bank subscribing to one must not receive the other")
                .isNotEqualTo("workflow.verdict_final");
    }

    @Test
    @DisplayName("RULE 7: the correction's TOPIC is one of the platform's real topics")
    void theCorrectionsTopicIsOneOfThePlatformsRealTopics() {
        // THE SEVENTEEN TOPICS, SPELLED OUT.
        //
        // A row whose topic does not exist on the broker FAILS its publish and lands on
        // the dead-letter topic — so the event exists in the database and the bank never
        // hears about it. That is the worst kind of broken: the correction happened, the
        // outbox row says so, and the bank was never told.
        //
        // The list is the platform's seventeen topics exactly as
        // `ekyc-platform-infra/kafka/03-kafka-topics.sh` creates them. It is written out
        // here rather than read from the broker, because a test that reads the broker
        // proves nothing about what the broker SHOULD have — and because the infra repo
        // is not this repo's to change.
        List<String> platformTopics = List.of(
                "audit.event",
                "document.uploaded",
                "document.quality_checked",
                "ocr.completed",
                "face.liveness_completed",
                "face.match_completed",
                "screening.completed",
                "risk.evaluated",
                "notification.sent",
                "webhook.delivery_attempted",
                "webhook.delivery_failed",
                "session.created",
                "session.step_completed",
                "session.submitted",
                "session.abandoned",
                "workflow.application_created",
                "workflow.verdict_final");

        assertThat(platformTopics)
                .as("the platform has seventeen topics")
                .hasSize(17);

        assertThat(CorrectionService.TOPIC_VERDICT_CORRECTED)
                .as("the correction's topic must exist on the broker — a row on a topic "
                        + "that does not exist never reaches the bank")
                .isIn(platformTopics);
    }

    @Test
    @DisplayName("RULE 7: NO event is written when the correction is REFUSED")
    void noEventIsWrittenWhenTheCorrectionIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        // A REVIEWER CORRECTING SOMEBODY ELSE'S DECISION — refused by rule 9.
        assertThatThrownBy(() -> correctionService.correct(tenant, applicationId,
                UUID.randomUUID(), checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null)))
                .isInstanceOf(WorkflowExceptions.NotYourDecision.class);

        List<Map<String, Object>> events = outboxEvents(tenant,
                CorrectionService.EVENT_VERDICT_CORRECTED);

        assertThat(events)
                .as("a refused correction must not tell the bank about a correction that "
                        + "did not happen")
                .isEmpty();
    }

    // -------------------------------------------------------------------------
    //  RULE 8 — NO UNBOUNDED FLIP-FLOPPING
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("RULE 8: a correction NEVER returns the case to the CORRECTOR's own queue")
    void aCorrectionNeverReturnsTheCaseToTheCorrectorsOwnQueue() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID makerId = fixture[1];

        CaseReview makerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.MAKER);

        correctionService.correct(tenant, applicationId, makerId, makerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null));

        assertThat(workflowService.require(tenant, applicationId).status())
                .as("the case must land in the OPPOSITE queue, or a corrector and a "
                        + "colleague could flip the case between them for ever")
                .isEqualTo(KycApplication.Status.PENDING_CHECKER);
    }

    // -------------------------------------------------------------------------
    //  RULE 9 — ONLY REVIEWERS CORRECT THEIR OWN DECISIONS
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("RULE 9: a reviewer CORRECTING SOMEONE ELSE's decision is REFUSED")
    void aReviewerCorrectingSomeoneElsesDecisionIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        assertThatThrownBy(() -> correctionService.correct(tenant, applicationId,
                UUID.randomUUID(), checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null)))
                .as("a reviewer may correct only their OWN decision")
                .isInstanceOf(WorkflowExceptions.NotYourDecision.class);

        // AND THE CASE DID NOT MOVE.
        assertThat(workflowService.require(tenant, applicationId).status())
                .isEqualTo(KycApplication.Status.ACCEPTED);
    }

    @Test
    @DisplayName("RULE 9: an ADMIN correcting for a DEACTIVATED user is ALLOWED and AUDITED")
    void anAdminCorrectingForADeactivatedUserIsAllowedAndAudited() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];
        UUID adminId = UUID.randomUUID();

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        CorrectionService.CorrectionOutcome outcome = correctionService
                .correctForDeactivatedUser(tenant, applicationId, adminId, checkerId,
                        checkerReview.id(),
                        new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA,
                                "the reviewer has left the bank"));

        CaseCorrection recorded = outcome.correction().orElseThrow();

        // THE ADMIN IS THE ACTOR — rule 9 says "always audited with the admin as the
        // actor". The trail must name the person who PERFORMED the act.
        assertThat(recorded.actorId()).isEqualTo(adminId);

        // AND THE DEACTIVATED USER IS THE SUBJECT — the decision being corrected was
        // theirs.
        assertThat(recorded.onBehalfOf()).isEqualTo(checkerId);
        assertThat(recorded.isOnBehalfOfAnother()).isTrue();

        // AND THE CASE GOES TO THE SUBJECT'S OPPOSITE QUEUE — the deactivated CHECKER's
        // opposite is the MAKER queue, NOT the admin's.
        assertThat(workflowService.require(tenant, applicationId).status())
                .as("the queue is decided by the SUBJECT's queue, because the admin is "
                        + "standing in for a person, not for a queue")
                .isEqualTo(KycApplication.Status.PENDING_MAKER);
    }

    @Test
    @DisplayName("RULE 9: an ADMIN using the carve-out on THEMSELVES is REFUSED")
    void anAdminUsingTheCarveOutOnThemselvesIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        // THE ADMIN IS THE SUBJECT. The carve-out exists for a person who is NO LONGER
        // THERE, and an admin is not that.
        assertThatThrownBy(() -> correctionService.correctForDeactivatedUser(tenant,
                applicationId, checkerId, checkerId, checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null)))
                .as("the carve-out must not be a route for an admin to correct their own "
                        + "decision under a different shape")
                .isInstanceOf(WorkflowExceptions.NotYourDecision.class);
    }

    @Test
    @DisplayName("RULE 9: the DATABASE refuses an admin correcting on behalf of THEMSELVES")
    void theDatabaseRefusesAnAdminCorrectingOnBehalfOfThemselves() {
        // THE CONSTRAINT'S HALF, WITH NOTHING IN FRONT OF IT.
        //
        // The service refuses the admin-on-themselves case before it writes anything,
        // so the CONSTRAINT is never reached by that path — and a constraint that no
        // test ever reaches is a constraint that has never been proven to fire.
        //
        // So the row is written directly, and the database is asked.
        //
        // AND THE COMPARISON IS THE ONE THAT MATTERS. The constraint compares
        // `on_behalf_of` against `actor_id` — a person against a person. The first
        // draft compared it against `corrected_decision_id`, which is a REVIEW ROW's id,
        // so the comparison could never be true and the constraint was satisfied by
        // every row it was given.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        assertThatThrownBy(() -> tenantScope.inScope(tenant,
                () -> repository.insertCorrection(
                        tenant,
                        applicationId,
                        checkerReview.id(),
                        checkerId,
                        // THE ADMIN IS ALSO THE SUBJECT.
                        checkerId,
                        KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewerRole.CHECKER,
                        ReasonCode.INCONSISTENT_DATA,
                        null,
                        KycApplication.Status.ACCEPTED,
                        KycApplication.Status.PENDING_MAKER,
                        Instant.now())))
                .as("the carve-out is not a route for an admin to act for themselves")
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);

        // AND NOTHING WAS WRITTEN.
        assertThat(correctionService.corrections(tenant, applicationId)).isEmpty();
    }

    // -------------------------------------------------------------------------
    //  THE REFUSALS THAT ARE NOT ABOUT WHO
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a correction of a decision that is NOT ON THE CASE is REFUSED")
    void aCorrectionOfADecisionThatIsNotOnTheCaseIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        assertThatThrownBy(() -> correctionService.correct(tenant, applicationId, checkerId,
                UUID.randomUUID(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null)))
                .as("a correction names a review row, and a row that is not on this case "
                        + "is not a decision on this case")
                .isInstanceOf(WorkflowExceptions.CorrectionTargetNotFound.class);
    }

    @Test
    @DisplayName("a correction of a case that is STILL IN A QUEUE is REFUSED")
    void aCorrectionOfACaseThatIsStillInAQueueIsRefused() {
        UUID tenant = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-Q", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        UUID makerId = UUID.randomUUID();

        reviewService.review(tenant, application.application().id(), makerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        CaseReview makerReview = reviewBy(tenant, application.application().id(),
                KycApplication.ReviewerRole.MAKER);

        assertThatThrownBy(() -> correctionService.correct(tenant,
                application.application().id(), makerId, makerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null)))
                .as("a case in a queue has no decided outcome to correct")
                .isInstanceOf(WorkflowExceptions.IllegalTransition.class);
    }

    @Test
    @DisplayName("a correction of the SAME decision twice is REFUSED — and only one fires")
    void aCorrectionOfTheSameDecisionTwiceIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        correctionService.correct(tenant, applicationId, checkerId, checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null));

        // The case is now in the MAKER queue, so a second correction of the same decision
        // is refused on the state — AND the unique constraint would refuse it too.
        assertThatThrownBy(() -> correctionService.correct(tenant, applicationId, checkerId,
                checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null)))
                .isInstanceOf(WorkflowExceptions.IllegalTransition.class);

        // AND ONLY ONE CORRECTION WAS RECORDED.
        List<CaseCorrection> corrections = correctionService.corrections(tenant, applicationId);

        assertThat(corrections).hasSize(1);
    }

    @Test
    @DisplayName("a CONCURRENT double correction: one wins, one is refused, and the "
            + "loser does not abort the transaction")
    void aConcurrentDoubleCorrectionHasOneWinnerAndOneRefusal()
            throws InterruptedException {
        // THIS IS THE TEST THAT PROVES THE CORRECTION INSERT'S `ON CONFLICT`.
        //
        // The SEQUENTIAL double correction above is refused on the STATE — the case has
        // already left ACCEPTED, so the second correction never reaches the insert. The
        // unique constraint is therefore not exercised by that test at all, and removing
        // the `ON CONFLICT` from the statement would leave that test green.
        //
        // The constraint is only reachable when TWO corrections race: both threads read
        // the case while it is still ACCEPTED, both pass the state check, both reach the
        // insert — and the second one collides with the first.
        //
        // WITHOUT `ON CONFLICT ... DO NOTHING`, that collision raises a unique violation,
        // and in PostgreSQL a constraint violation ABORTS the whole transaction. The
        // loser would surface as a server error rather than as a refusal — and the
        // transaction it aborts is the one that made the case's move, so the case would
        // be left moved with no correction recorded.
        //
        // So the two threads are put inside the service at the same time with a
        // CyclicBarrier, exactly as the lock concurrency test does.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        java.util.concurrent.CyclicBarrier barrier =
                new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(2);

        List<Throwable> outcomes = java.util.Collections.synchronizedList(
                new java.util.ArrayList<>());

        Runnable attempt = () -> {
            try {
                barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                correctionService.correct(tenant, applicationId, checkerId,
                        checkerReview.id(),
                        new CorrectionService.CorrectionRequest(
                                ReasonCode.INCONSISTENT_DATA, null));
                outcomes.add(null);
            } catch (Throwable failure) {
                outcomes.add(failure);
            }
        };

        pool.submit(attempt);
        pool.submit(attempt);

        pool.shutdown();
        assertThat(pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS))
                .as("the two corrections must finish")
                .isTrue();

        // EXACTLY ONE WON.
        long winners = outcomes.stream().filter(java.util.Objects::isNull).count();

        assertThat(winners)
                .as("exactly one of the two concurrent corrections must succeed")
                .isEqualTo(1);

        // AND THE LOSER WAS REFUSED, NOT CRASHED.
        //
        // WHICH refusal depends on how far the loser got:
        //
        //   * `IllegalTransition` — the winner's transaction had already committed and
        //     moved the case to PENDING_MAKER, so the loser read a case that was no
        //     longer decided and was refused on the STATE;
        //   * `StaleWrite` — the loser got past the state check and its update matched
        //     no row, because the version had moved underneath it.
        //
        // Both are refusals. Neither is a crash. And the assertion that matters — the
        // one that distinguishes a refusal from a crash — is that the loser is NOT a
        // `DataIntegrityViolationException`. That is what a missing `ON CONFLICT`
        // produces: in PostgreSQL a unique violation ABORTS the transaction, so the
        // loser would take the case's move down with it.
        Throwable loser = outcomes.stream()
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .orElseThrow();

        assertThat(loser)
                .as("the loser must be REFUSED, not crash the transaction")
                .isInstanceOfAny(
                        WorkflowExceptions.StaleWrite.class,
                        WorkflowExceptions.IllegalTransition.class)
                .isNotInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);

        // AND THE DATABASE AGREES: ONE correction, and the case moved ONCE.
        assertThat(correctionService.corrections(tenant, applicationId)).hasSize(1);
        assertThat(workflowService.require(tenant, applicationId).status())
                .isEqualTo(KycApplication.Status.PENDING_MAKER);

        // AND EXACTLY ONE EVENT — the loser must not have told the bank about a
        // correction that did not happen.
        assertThat(outboxEvents(tenant, CorrectionService.EVENT_VERDICT_CORRECTED))
                .hasSize(1);
    }

    @Test
    @DisplayName("the correction insert handles the conflict ITSELF — and does not abort "
            + "the transaction")
    void theCorrectionInsertHandlesTheConflictItself() {
        // THIS TEST IS ABOUT THE STATEMENT, WITH NOTHING IN FRONT OF IT.
        //
        // The service checks the case's STATE before it inserts, so a second correction
        // is refused by that check and never reaches the insert's conflict path. The
        // `ON CONFLICT` clause would therefore be untested by every service-level test
        // in this file — and untested is unproven.
        //
        // The distinction matters because a constraint violation ABORTS the transaction
        // in PostgreSQL. Without the clause, the loser's insert would raise, take the
        // whole transaction down with it, and surface as a SERVER ERROR — and the
        // transaction it aborts is the one that moved the case, so the case would be left
        // moved with no correction recorded.
        //
        // This is the same shape as `WorkflowModuleIT`'s verdict-conflict test, and for
        // the same reason.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        // THE FIRST INSERT WINS.
        java.util.Optional<UUID> first = tenantScope.inScope(tenant,
                () -> repository.insertCorrection(
                        tenant,
                        applicationId,
                        checkerReview.id(),
                        checkerId,
                        null,
                        KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewerRole.CHECKER,
                        ReasonCode.INCONSISTENT_DATA,
                        null,
                        KycApplication.Status.ACCEPTED,
                        KycApplication.Status.PENDING_MAKER,
                        Instant.now()));

        assertThat(first)
                .as("the first correction is written")
                .isPresent();

        // THE SECOND INSERT LOSES — AND LOSES WITHOUT ABORTING THE TRANSACTION.
        java.util.Optional<UUID> second = tenantScope.inScope(tenant,
                () -> repository.insertCorrection(
                        tenant,
                        applicationId,
                        checkerReview.id(),
                        checkerId,
                        null,
                        KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewerRole.CHECKER,
                        ReasonCode.INCONSISTENT_DATA,
                        null,
                        KycApplication.Status.ACCEPTED,
                        KycApplication.Status.PENDING_MAKER,
                        Instant.now()));

        assertThat(second)
                .as("the second correction of the same decision returns no row rather "
                        + "than raising — the conflict is handled in the statement")
                .isEmpty();

        // AND THE TRANSACTION IS STILL USABLE — the scope committed, so a query after
        // the losing insert works and sees the winner's row.
        assertThat(correctionService.corrections(tenant, applicationId))
                .as("the transaction that lost the insert was not aborted")
                .hasSize(1);
    }

    @Test
    @DisplayName("a STALE correction is REFUSED — and it leaves NO row behind")
    void aStaleCorrectionIsRefusedAndLeavesNoRowBehind() {
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        // The corrector read the case at version 0 — but it is now at version 2.
        int staleVersion = 0;

        assertThatThrownBy(() -> correctionService.correct(tenant, applicationId, checkerId,
                checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null),
                staleVersion))
                .as("a corrector working from a stale copy must be refused")
                .isInstanceOf(WorkflowExceptions.StaleWrite.class);

        // AND NOTHING WAS WRITTEN — no correction, no move, no event.
        assertThat(correctionService.corrections(tenant, applicationId)).isEmpty();
        assertThat(workflowService.require(tenant, applicationId).status())
                .isEqualTo(KycApplication.Status.ACCEPTED);

        List<Map<String, Object>> events = outboxEvents(tenant,
                CorrectionService.EVENT_VERDICT_CORRECTED);

        assertThat(events).isEmpty();
    }

    @Test
    @DisplayName("the correction re-enters the queue through the SAME compare-and-set")
    void theCorrectionReEntersTheQueueThroughTheSameCompareAndSet() {
        // THE CORRECTION MOVES THE CASE BACKWARDS, AND THE VERSION IS WHAT CATCHES IT.
        //
        // A case's status is not monotonic: the correction path sends a case from
        // PENDING_CHECKER back to PENDING_MAKER. So a reviewer who read a case at
        // PENDING_MAKER, who was slow, and who acts after a correction put it back at
        // PENDING_MAKER, has a stale copy — and the STATUS predicate alone would wave
        // them through. The version is the second guard.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant);
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        int versionBefore = workflowService.require(tenant, applicationId).version();

        correctionService.correct(tenant, applicationId, checkerId, checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA, null));

        int versionAfter = workflowService.require(tenant, applicationId).version();

        assertThat(versionAfter)
                .as("the correction moves the case, so it must advance the version — the "
                        + "same statement that moves the status advances the counter")
                .isEqualTo(versionBefore + 1);
    }

    // -------------------------------------------------------------------------
    //  THE HELPERS
    // -------------------------------------------------------------------------

    private static boolean canUpdate(String schema, String table, String role) {
        return hasPrivilege(role, schema, table, "UPDATE");
    }

    private static boolean canDelete(String schema, String table, String role) {
        return hasPrivilege(role, schema, table, "DELETE");
    }

    private static boolean hasPrivilege(String role, String schema, String table,
            String privilege) {
        List<Boolean> rows = workflowTemplate.queryForList("""
                SELECT has_table_privilege(?, ?, ?) AS permitted
                """, Boolean.class, role, schema + "." + table, privilege);
        return !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0));
    }
}
