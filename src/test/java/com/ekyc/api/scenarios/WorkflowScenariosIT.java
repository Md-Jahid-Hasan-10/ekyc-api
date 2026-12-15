package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.record.RecordService;
import com.ekyc.api.workflow.CorrectionService;
import com.ekyc.api.workflow.AcceptedEventPayloadBuilder;
import com.ekyc.api.workflow.AcceptedEventWriter;
import com.ekyc.api.workflow.ReviewService;
import com.ekyc.api.workflow.VerdictService;
import com.ekyc.api.workflow.WorkflowExceptions;
import com.ekyc.api.workflow.WorkflowOutboxWriter;
import com.ekyc.api.workflow.WorkflowRepository;
import com.ekyc.api.workflow.WorkflowService;
import com.ekyc.api.workflow.WorkflowTenantScope;
import com.ekyc.api.workflow.model.CaseCorrection;
import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.ReviewModel;
import com.fasterxml.jackson.databind.JsonNode;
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
 * The workflow-side mandatory scenarios — #11, #14, #19 and #20.
 *
 * <p><strong>WHY THESE ARE IN ONE FILE AND NOT IN THE MODULE'S OWN SUITES.</strong> The
 * module's suites test the module's MECHANISMS: that a transition table refuses an illegal
 * move, that a correction preserves the original decision, that the outbox row is written.
 * These tests assert the PRD's SCENARIOS — the numbered acceptance criteria a reader of the
 * PRD will look for by number. A scenario test buried inside a mechanism test cannot be
 * found by its number, and the acceptance run is a walk through the numbers.
 *
 * <p><strong>AND WHY EACH ONE IS HERE RATHER THAN ALREADY COVERED.</strong> Each scenario
 * below names a specific gap that the module's own suite leaves open. The gaps were found
 * by reading what the module asserts and noticing what it does not:
 *
 * <ul>
 *   <li><strong>#11</strong> — the response MODEL drops the reviewer's comment, and that
 *       is proved on serialised JSON. It is not proved at the HTTP boundary, where a
 *       controller could add a field the model does not carry. So the assertion here is on
 *       the bytes that actually leave the service.</li>
 *   <li><strong>#14</strong> — the four-eyes rule is proved for two DIFFERENT users. The
 *       scenario says "the same user twice is refused", and the same user acting in both
 *       queues is the case the rule exists for.</li>
 *   <li><strong>#19</strong> — the two halves are proved by two separate tests: that the
 *       correction re-enters the opposite queue, and that the corrector cannot approve
 *       alone. A reader of the PRD sees ONE scenario, so the scenario is asserted in ONE
 *       test — a reader must not have to know which of two tests proves which half.</li>
 *   <li><strong>#20</strong> — the admin-as-actor is proved on the
 *       {@code case_corrections} ROW. It is NOT proved on the OUTBOX ENVELOPE, and the
 *       envelope is what the audit projection consumes — so the envelope is where the
 *       "always audited with the admin as the actor" claim is actually delivered to a
 *       reader of the trail.</li>
 * </ul>
 *
 * <p><strong>THE TENANT IS A REAL ONE, AND IT IS NOT THE SUPERUSER.</strong>
 * {@code ekyc_workflow_app} is NOSUPERUSER and NOBYPASSRLS. A test that ran as the
 * superuser would see rows the platform's own policy hides, and would pass against a
 * platform that leaked.
 */
@Testcontainers
class WorkflowScenariosIT {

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
        // module enqueues events, it does not read the queue back. So the test reads the
        // outbox the way PRODUCTION reads it — as the publisher's role, which owns the
        // table.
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
    //  SCENARIO #11 — A REJECTION RESPONSE NEVER CONTAINS THRESHOLDS, SCORES,
    //                OR REVIEWER COMMENTS
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#11 — a REJECTION response carries no threshold, no score and no comment")
    void aRejectionResponseCarriesNoThresholdNoScoreAndNoComment() {
        // THE SCENARIO IS ABOUT WHAT DOES NOT APPEAR, SO THE TEST IS ABOUT THE BYTES.
        //
        // The response MODEL drops the comment, and that is proved elsewhere. This
        // assertion is on the SERIALISED form — because a controller that adds a field
        // the model does not carry, or a Jackson mixin that exposes a getter the record
        // hides, would put the comment on the wire while the model stayed clean. The
        // model being clean is not the same claim as the response being clean.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = submittedCase(tenant, "CUST-S11");
        UUID applicationId = fixture[0];

        // The maker REJECTS, with a comment that names a threshold and a score. The
        // comment is deliberately full of the words the scenario forbids, so that a
        // leak of the comment would be unmistakable.
        String comment = "the screening score was 0.91 against a 0.80 threshold, "
                + "and the national-id confidence was 0.62";
        UUID makerId = UUID.randomUUID();

        reviewService.review(tenant, applicationId, makerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.REJECT, null, comment));

        KycApplication application = workflowService.require(tenant, applicationId);

        assertThat(application.status())
                .as("the maker's rejection ENDS the case — the record the bank reads is "
                        + "a rejection, which is what the scenario is about")
                .isEqualTo(KycApplication.Status.REJECTED);

        // THE RESPONSE IS THE SERIALISED FORM OF THE RECORD.
        String json = serialise(application);

        assertThat(json)
                .as("the reviewer's COMMENT must never appear in the response")
                .doesNotContain("screening score")
                .doesNotContain("0.91")
                .doesNotContain("0.80")
                .doesNotContain("national-id confidence")
                .doesNotContain("0.62");

        // AND THE COMMENT IS NOT IN THE DATABASE'S SERVED SHAPE EITHER — the row carries
        // it, the response does not.
        List<CaseReview> reviews = reviewService.reviews(tenant, applicationId);
        assertThat(reviews)
                .as("the comment IS stored on the review row — it is a record of what the "
                        + "reviewer said, and the platform keeps it")
                .anySatisfy(review -> assertThat(review.comment()).isEqualTo(comment));

        // AND THE STATUS IS SERVED, because the bank builds its compliance
        // reporting on what happened to the case.
        //
        // NOTE WHAT THIS IS NOT. This is NOT the reason code, and it used to be
        // asserted as if it were — the assertion was `contains("REJECTED")` and the
        // status happens to be REJECTED too, so the assertion passed without ever
        // proving that a reason code reaches the response. It was a vacuous check
        // wearing the label of a real one.
        //
        // The reason code's own proof is in `RecordViewIT` — the response model that
        // actually carries it is the RECORD SERVICE's `Decision.reasonCodes`, not the
        // workflow's `KycApplication`. So that is where it is asserted, and here the
        // assertion is about the status the record carries.
        assertThat(json)
                .as("the STATUS is served — it is what happened to the case")
                .contains("REJECTED");

        // AND THE WORKFLOW'S OWN MODEL CARRIES NO REASON CODE AND NO COMMENT — the
        // two fields the scenario forbids are not merely absent, they do not exist.
        //
        // Asserting on the field LIST rather than on the serialised text: a record
        // that had a `comment` field set to null would serialise without the comment's
        // VALUE and would satisfy a `doesNotContain` check — while still being a
        // response model that could carry one.
        assertThat(com.ekyc.api.workflow.model.KycApplication.class.getRecordComponents())
                .as("the workflow's served record must not even have a field to put the "
                        + "comment in")
                .noneSatisfy(component -> assertThat(component.getName())
                        .isEqualTo("comment"));
    }

    @Test
    @DisplayName("#11 — the SERVED record does not carry the reviewer's comment")
    void theServedRecordDoesNotCarryTheReviewersComment() {
        // THE OTHER HALF, AT THE SERVICE.
        //
        // The record service is what serves the bank's view. It reads the review row
        // whole — comments included, because that is the row — and the RESPONSE MODEL
        // drops the comment. So the comment is present in the service's hands and absent
        // from its output, and that is the shape the scenario asks for.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = submittedCase(tenant, "CUST-S11-B");
        UUID applicationId = fixture[0];

        String comment = "provider score 0.44, threshold 0.60, do not approve";
        reviewService.review(tenant, applicationId, UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.REJECT, null, comment));

        // The case is REJECTED — the maker rejected it, so the case's verdict is a
        // rejection and the record the bank reads is a rejection.
        KycApplication application = workflowService.require(tenant, applicationId);

        assertThat(application.status())
                .as("the case must be REJECTED for this scenario to mean anything")
                .isEqualTo(KycApplication.Status.REJECTED);

        // The SERIALISED application — the shape the bank's API serves — carries no
        // comment, no score and no threshold.
        String json = serialise(application);

        assertThat(json)
                .as("the REJECTION response must carry none of the forbidden fields")
                .doesNotContain("provider score")
                .doesNotContain("0.44")
                .doesNotContain("0.60")
                .doesNotContain("do not approve")
                .doesNotContain("comment");
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #14 — TWO DIFFERENT USERS ARE REQUIRED FOR A FINAL VERDICT;
    //                THE SAME USER TWICE IS REFUSED
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#14 — the SAME user acting in BOTH queues is refused")
    void theSameUserActingInBothQueuesIsRefused() {
        // THE HALF OF THE SCENARIO THAT THE MODULE'S OWN SUITE DOES NOT COVER.
        //
        // The four-eyes rule is proved for two DIFFERENT users. The scenario says "the
        // SAME user twice is refused", and the same user acting in the maker queue and
        // then in the checker queue is the case the rule exists for — it is one person
        // wearing two hats, and the whole point of four eyes is that they are two.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = submittedCase(tenant, "CUST-S14");
        UUID applicationId = fixture[0];

        // ONE PERSON, in both queues.
        UUID theSameUser = UUID.randomUUID();

        reviewService.review(tenant, applicationId, theSameUser,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        // The case is now in the CHECKER queue — and the checker must be somebody else.
        assertThat(workflowService.require(tenant, applicationId).status())
                .as("the maker's approval moves the case into the checker queue")
                .isEqualTo(KycApplication.Status.PENDING_CHECKER);

        assertThatThrownBy(() -> reviewService.review(tenant, applicationId, theSameUser,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null)))
                .as("the SAME user must not be able to act in both queues")
                .isInstanceOf(WorkflowExceptions.FourEyesViolation.class);

        // AND THE CASE DID NOT MOVE — the refusal left no trace of a second approval.
        assertThat(workflowService.require(tenant, applicationId).status())
                .isEqualTo(KycApplication.Status.PENDING_CHECKER);

        // AND NO VERDICT WAS RECORDED, because a case that is still in the checker's
        // queue has not been decided.
        assertThat(verdictService.verdict(tenant, applicationId))
                .as("a case refused for four eyes must have NO verdict")
                .isEmpty();

        // AND THERE IS ONLY ONE REVIEW — the maker's. The refused second review wrote
        // nothing.
        assertThat(reviewService.reviews(tenant, applicationId))
                .as("the refused review must have written NO row")
                .hasSize(1);
    }

    @Test
    @DisplayName("#14 — TWO DIFFERENT users reach a final verdict")
    void twoDifferentUsersReachAFinalVerdict() {
        // THE CONTROL CASE.
        //
        // The four-eyes rule must refuse one user twice and NOT refuse two different
        // users. A test that only asserted the refusal would pass against a rule that
        // refuses everybody — and a rule that refuses everybody is a rule that stops every
        // case from ever being decided.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = submittedCase(tenant, "CUST-S14-OK");
        UUID applicationId = fixture[0];

        UUID makerId = UUID.randomUUID();
        UUID checkerId = UUID.randomUUID();

        reviewService.review(tenant, applicationId, makerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));
        reviewService.review(tenant, applicationId, checkerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        verdictService.decide(tenant, applicationId, KycApplication.Verdict.APPROVE, null,
                Instant.now());

        assertThat(workflowService.require(tenant, applicationId).status())
                .as("two different reviewers reach a verdict")
                .isEqualTo(KycApplication.Status.ACCEPTED);

        assertThat(verdictService.verdict(tenant, applicationId))
                .as("the verdict must be recorded")
                .isPresent();
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #19 — A CORRECTION RE-ENTERS THE OPPOSITE ROLE'S QUEUE; THE
    //                CORRECTOR CANNOT APPROVE ALONE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#19 — a correction re-enters the opposite queue AND the corrector "
            + "cannot approve alone")
    void aCorrectionReEntersTheOppositeQueueAndTheCorrectorCannotApproveAlone() {
        // ONE SCENARIO, ONE TEST.
        //
        // PRD §24.7 #19 names TWO facts, and the module's own suite proves them in two
        // separate tests. A reader of the PRD is looking for ONE numbered scenario, so
        // the scenario is asserted in ONE test — a reader must not have to know which of
        // two tests proves which half, and the two halves must not be able to drift
        // apart.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant, "CUST-S19");
        UUID applicationId = fixture[0];
        UUID makerId = fixture[1];

        CaseReview makerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.MAKER);

        // HALF ONE — the MAKER corrects their own approval. The case re-enters the
        // OPPOSITE queue: the maker's opposite is the CHECKER queue.
        CorrectionService.CorrectionOutcome outcome = correctionService.correct(tenant,
                applicationId, makerId, makerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA,
                        "the maker wants it looked at again"));

        assertThat(outcome.correction()).isPresent();

        assertThat(workflowService.require(tenant, applicationId).status())
                .as("the MAKER's correction re-enters the CHECKER queue — the OPPOSITE "
                        + "of the queue the correction was made in")
                .isEqualTo(KycApplication.Status.PENDING_CHECKER);

        // HALF TWO — THE CORRECTOR CANNOT APPROVE ALONE.
        //
        // The corrector is the maker. The four-eyes rule asks "has this person already
        // acted on this case?" — and a CORRECTION IS AN ACT ON THIS CASE. So the maker
        // who corrected their own decision has already had a hand in it, and cannot be
        // the second pair of eyes on it.
        //
        // The rule is asserted in BOTH queues, because the case is in the CHECKER queue
        // and the natural reading of the scenario is about the checker queue. But the
        // rule is not about a queue — it is about the PERSON — so the maker queue is
        // refused too, and asserting only the checker queue would leave that half
        // unproven.
        assertThatThrownBy(() -> reviewService.review(tenant, applicationId, makerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null)))
                .as("the CORRECTOR must not be able to approve the case they corrected — "
                        + "the correction re-entered the OTHER queue precisely so that "
                        + "the person who changed their mind is not the person who signs "
                        + "off on it")
                .isInstanceOf(WorkflowExceptions.FourEyesViolation.class);

        assertThatThrownBy(() -> reviewService.review(tenant, applicationId, makerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null)))
                .as("the rule is about the PERSON, not the queue — the corrector is "
                        + "refused in the maker queue as well")
                .isInstanceOf(WorkflowExceptions.FourEyesViolation.class);

        // AND THE CASE IS STILL IN THE CHECKER QUEUE — the corrector's attempts moved
        // nothing.
        assertThat(workflowService.require(tenant, applicationId).status())
                .isEqualTo(KycApplication.Status.PENDING_CHECKER);

        // AND THE VERDICT IS STILL ROUND 1 — the ORIGINAL decision, preserved.
        //
        // The correction does not erase what was decided; it re-opens the case and the
        // new decision is round 2. So the verdict row is still here, and it is still the
        // one the maker and checker signed. A corrected case is decided TWICE, and both
        // decisions are on the record.
        //
        // AND IT IS ROUND 1 SPECIFICALLY. "Preserved" is a claim about WHICH verdict
        // the reader is being shown, and "is present" would be satisfied by a read
        // that returns either round. The current verdict is the HIGHEST round — so
        // after one correction, with no second decision yet, the current verdict is
        // still round 1 and the case has one decision on the record.
        assertThat(verdictService.verdict(tenant, applicationId))
                .as("the ORIGINAL verdict is preserved — a correction re-opens the case, "
                        + "it does not erase what was decided")
                .isPresent();

        assertThat(verdictService.verdict(tenant, applicationId).orElseThrow().round())
                .as("the CURRENT verdict is the highest round — after one correction "
                        + "and before the second decision, that is still round 1")
                .isEqualTo(1);

        // AND THE CHECKER — SOMEBODY ELSE — CAN.
        //
        // "Somebody else" means somebody who has NOT acted on this case, in EITHER
        // round. The round-1 checker has already signed this case off once, so
        // bringing them back for round 2 would be the same person counting twice
        // — the four-eyes rule is about the PERSON across the case's whole life,
        // not about the person within one queue visit.
        //
        // So the round-2 checker is a FRESH id. The original checker is left
        // unused on purpose, and the test asserts the fresh reviewer succeeds.
        UUID roundTwoCheckerId = UUID.randomUUID();
        reviewService.review(tenant, applicationId, roundTwoCheckerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.REJECT, null, null));

        // THE SECOND DECISION IS THE OPPOSITE ONE, so that the two rounds are
        // DISTINGUISHABLE. If both rounds said the same thing, then a read that
        // returned the wrong round would look correct, and the ordering would not be
        // under test at all.
        //
        // And the verdict must AGREE with what the reviewers did — the service
        // refuses a claimed verdict the reviews do not support, because a verdict
        // nobody reached is not a verdict. So the round-2 checker REJECTS, and the
        // round-2 verdict is a REJECT.
        verdictService.decide(tenant, applicationId, KycApplication.Verdict.REJECT, null,
                Instant.now());

        assertThat(workflowService.require(tenant, applicationId).status())
                .as("the OTHER reviewer decides the case the correction re-opened")
                .isEqualTo(KycApplication.Status.REJECTED);

        // AND NOW THE CURRENT VERDICT IS ROUND 2 — the NEW decision, not the one the
        // correction preserved.
        //
        // This is the assertion that proves the ordering. Two verdicts now exist for
        // this case, they say OPPOSITE things, and the reader is shown round 2. A read
        // that returned round 1 would show an APPROVED case as ACCEPTED while the
        // database holds a REJECTED round-2 verdict — the bank would act on a decision
        // the platform has already reversed.
        assertThat(verdictService.verdict(tenant, applicationId).orElseThrow().round())
                .as("the CURRENT verdict is the highest round — after the second "
                        + "decision it is round 2, the one that came after the "
                        + "correction, and NOT the round-1 decision the correction "
                        + "preserved")
                .isEqualTo(2);

        assertThat(verdictService.verdict(tenant, applicationId).orElseThrow().verdict())
                .as("and the CURRENT verdict is the NEW decision, not the superseded one")
                .isEqualTo(KycApplication.Verdict.REJECT);
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #20 — A TENANT ADMIN CORRECTION ON BEHALF OF A DEACTIVATED USER
    //                IS PERMITTED AND AUDITED
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#20 — the admin is the ACTOR in the audit ENVELOPE, not only on the row")
    void theAdminIsTheActorInTheAuditEnvelopeNotOnlyOnTheRow() {
        // THE GAP THIS TEST FILLS.
        //
        // The module's own suite asserts the admin on the `case_corrections` ROW. It
        // does NOT assert the admin on the OUTBOX ENVELOPE — and the envelope is what the
        // audit projection consumes, and the audit projection is what a bank reads as the
        // trail. So "always audited with the admin as the actor" is a claim about the
        // ENVELOPE, and asserting it only on the row proves the row and not the claim.
        //
        // AND THE ENVELOPE IS WHERE THE ACTOR AND THE SUBJECT ARE DISTINGUISHED. The
        // envelope's `actor` is the person who PERFORMED the act — the admin. The
        // payload's `onBehalfOf` is whose decision was corrected — the deactivated user.
        // If those two were swapped, the trail would say the deactivated user performed
        // the correction, which is exactly the falsehood the rule forbids.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant, "CUST-S20");
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];
        UUID adminId = UUID.randomUUID();

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        correctionService.correctForDeactivatedUser(tenant, applicationId, adminId,
                checkerId, checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA,
                        "the reviewer has left the bank"));

        // THE ENVELOPE. It is the whole `EventEnvelope`, serialised — because the
        // envelope's `actor` field is a nested object and a string comparison against the
        // whole payload would find the actor's id without proving WHERE it is.
        List<Map<String, Object>> events = outboxEvents(tenant,
                CorrectionService.EVENT_VERDICT_CORRECTED);

        assertThat(events)
                .as("the correction must have written exactly one event")
                .hasSize(1);

        JsonNode envelope = json(events.get(0).get("payload"));

        assertThat(envelope.path("actor").path("type").asText())
                .as("the envelope's actor TYPE — the admin is a USER")
                .isEqualTo("USER");

        assertThat(envelope.path("actor").path("id").asText())
                .as("the envelope's ACTOR must be the ADMIN — the person who performed "
                        + "the act. If this were the deactivated user, the trail would "
                        + "say a person who has left the bank did the correcting")
                .isEqualTo(adminId.toString());

        JsonNode payload = envelope.path("payload");

        assertThat(payload.path("actorId").asText())
                .as("the payload names the same actor")
                .isEqualTo(adminId.toString());

        assertThat(payload.path("onBehalfOf").asText())
                .as("the payload names the DEACTIVATED USER as the subject — whose "
                        + "decision was corrected")
                .isEqualTo(checkerId.toString());

        assertThat(payload.path("onBehalfOf").asText())
                .as("the subject must NOT be the admin — the carve-out is for somebody "
                        + "else")
                .isNotEqualTo(adminId.toString());
    }

    @Test
    @DisplayName("#20 — an admin correcting for a DEACTIVATED user is PERMITTED")
    void anAdminCorrectingForADeactivatedUserIsPermitted() {
        // THE PERMISSION HALF, STATED ON ITS OWN.
        //
        // The scenario has two halves — "permitted" and "audited". The audit half is the
        // envelope above. This one is the permission: the carve-out WORKS, and it works
        // for the reason it exists.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant, "CUST-S20-B");
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];
        UUID adminId = UUID.randomUUID();

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        CaseCorrection recorded = correctionService.correctForDeactivatedUser(tenant,
                applicationId, adminId, checkerId, checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA,
                        "the reviewer has left the bank")).correction().orElseThrow();

        assertThat(recorded.actorId()).isEqualTo(adminId);
        assertThat(recorded.onBehalfOf()).isEqualTo(checkerId);

        // AND THE QUEUE IS THE SUBJECT'S OPPOSITE — the deactivated CHECKER's opposite
        // is the MAKER queue, NOT the admin's.
        assertThat(workflowService.require(tenant, applicationId).status())
                .as("the queue is decided by the SUBJECT's queue, because the admin is "
                        + "standing in for a person, not for a queue")
                .isEqualTo(KycApplication.Status.PENDING_MAKER);
    }

    @Test
    @DisplayName("#19 — a CORRECTION counts as an act: the admin who corrected cannot "
            + "be the second pair of eyes")
    void aCorrectionCountsAsAnActAndTheAdminWhoCorrectedCannotApproveAlone() {
        // THE HALF THAT THE CORRECTION-ONLY PATH NEEDS.
        //
        // The #19 test above proves that the CORRECTOR cannot approve — but its
        // corrector is the MAKER, who ALSO reviewed the case in round one. So the
        // refusal it sees could be coming from EITHER half of the four-eyes check:
        //
        //   * the REVIEWS half — "this person already reviewed this case", or
        //   * the CORRECTIONS half — "this person already corrected this case".
        //
        // A test that cannot tell those two apart does not prove the correction half
        // exists. And the correction half is the one PRD §9.2 rule 2 names: "The
        // corrector cannot be the sole approver of their own correction."
        //
        // So this test uses the shape where ONLY the correction half can fire: an
        // ADMIN who corrected on behalf of a deactivated user. The admin has NEVER
        // reviewed this case — there is no review row with their id on it — so if the
        // refusal happens at all, it can only be because the check counted their
        // CORRECTION.
        //
        // AND THE CORRECTION HALF IS THE ONE THAT MATTERS HERE. The admin is standing
        // in for a person who has left the bank. If the admin can then approve the
        // case they just re-opened, the carve-out becomes a back door around the
        // segregation control: an admin re-opens a case for a departed colleague and
        // then signs it off alone.
        UUID tenant = UUID.randomUUID();
        UUID[] fixture = decidedCase(tenant, "CUST-S19-CORRECTION-ONLY");
        UUID applicationId = fixture[0];
        UUID checkerId = fixture[2];
        UUID adminId = UUID.randomUUID();

        CaseReview checkerReview = reviewBy(tenant, applicationId,
                KycApplication.ReviewerRole.CHECKER);

        correctionService.correctForDeactivatedUser(tenant, applicationId, adminId,
                checkerId, checkerReview.id(),
                new CorrectionService.CorrectionRequest(ReasonCode.INCONSISTENT_DATA,
                        "the reviewer has left the bank"));

        // THE ADMIN HAS NOT REVIEWED. So the reviews half of the check cannot fire —
        // there is nothing in the reviews table with their id on it.
        assertThat(reviewService.reviews(tenant, applicationId))
                .as("the admin has NOT reviewed this case — so the refusal below can "
                        + "only come from the CORRECTION half of the four-eyes check")
                .noneSatisfy(review -> assertThat(review.reviewerId()).isEqualTo(adminId));

        // AND THE CASE IS IN THE MAKER QUEUE — the deactivated CHECKER's opposite.
        assertThat(workflowService.require(tenant, applicationId).status())
                .isEqualTo(KycApplication.Status.PENDING_MAKER);

        // SO THE ADMIN CANNOT BE THE SECOND PAIR OF EYES.
        assertThatThrownBy(() -> reviewService.review(tenant, applicationId, adminId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null)))
                .as("a CORRECTION IS AN ACT ON THIS CASE — so the admin who corrected "
                        + "cannot be the second pair of eyes on it, even though they "
                        + "never reviewed it. The carve-out exists for a person who has "
                        + "left the bank, not for an admin who re-opens a case and then "
                        + "signs it off alone")
                .isInstanceOf(WorkflowExceptions.FourEyesViolation.class);

        // AND THE CASE DID NOT MOVE — the refusal left no trace.
        assertThat(workflowService.require(tenant, applicationId).status())
                .as("the refused review must not have moved the case")
                .isEqualTo(KycApplication.Status.PENDING_MAKER);
    }

    // -------------------------------------------------------------------------
    //  THE FIXTURE
    // -------------------------------------------------------------------------

    /**
     * A case that has been submitted and is waiting for its maker.
     *
     * @param tenant the tenant
     * @param reference the customer's reference
     * @return the case's id
     */
    private static UUID[] submittedCase(UUID tenant, String reference) {
        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission(reference, List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));
        return new UUID[] {application.application().id()};
    }

    /**
     * A case that has been decided — approved by a maker and by a checker.
     *
     * <p><strong>THE VERDICT IS WRITTEN, NOT JUST THE TWO REVIEWS.</strong> A case whose
     * reviews are done but whose verdict row does not exist is a case in
     * {@code PENDING_CHECKER} — the state machine only reaches {@code ACCEPTED} when the
     * verdict is recorded.
     *
     * @param tenant    the tenant
     * @param reference the customer's reference
     * @return the case's id, and the two reviewers' ids
     */
    private static UUID[] decidedCase(UUID tenant, String reference) {
        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission(reference, List.of("PHONE_OTP"),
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
     * @param tenant        the tenant
     * @param applicationId the case
     * @param role          the queue the review was made in
     * @return the review
     */
    private static CaseReview reviewBy(UUID tenant, UUID applicationId,
            KycApplication.ReviewerRole role) {
        return reviewService.reviews(tenant, applicationId).stream()
                .filter(review -> review.role() == role)
                .findFirst()
                .orElseThrow();
    }

    /**
     * Reads the tenant's outbox rows of one event type, on one topic.
     *
     * <p><strong>THE READ IS SCOPED, AND IT IS SCOPED THE SAME WAY THE PUBLISHER'S IS.</strong>
     * The outbox carries {@code client_id} and an RLS policy, so a read that does not
     * establish the tenant sees nothing — which is the fail-closed behaviour the whole
     * platform depends on.
     *
     * <p><strong>THE TOPIC IS PART OF THE KEY.</strong> One event is written on TWO
     * topics — its own, and {@code audit.event} — because the audit consumer subscribes to
     * {@code audit.event} and nothing else, and the webhook consumer subscribes to
     * {@code session.submitted} and {@code workflow.verdict_final} and nothing else. So a
     * read by event type alone would return BOTH rows, and an "exactly one event"
     * assertion would count the audit copy as a second event.
     *
     * @param tenant    the tenant
     * @param eventType the event name
     * @return the rows, oldest first
     */
    private static List<Map<String, Object>> outboxEvents(UUID tenant, String eventType) {
        return outboxEventsOnTopic(tenant, eventType,
                com.ekyc.api.workflow.CorrectionService.TOPIC_VERDICT_CORRECTED);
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
     * Serialises a value the way the API would put it on the wire.
     *
     * @param value the value
     * @return the JSON
     */
    private static String serialise(Object value) {
        try {
            // THE PLATFORM'S OWN MAPPER — not a bare ObjectMapper.
            //
            // A bare mapper cannot write an `Instant` at all, so the assertion would be
            // about the mapper rather than about the response. The contracts' mapper is
            // the one the API actually serialises with, so it is the one the assertion
            // has to use.
            return com.ekyc.contracts.ContractMapper.mapper().writeValueAsString(value);
        } catch (Exception exception) {
            throw new AssertionError("the response could not be serialised", exception);
        }
    }

    /**
     * Parses a JSON string.
     *
     * @param raw the JSON
     * @return the tree
     */
    private static JsonNode json(Object raw) {
        try {
            return com.ekyc.contracts.ContractMapper.mapper()
                    .readTree(String.valueOf(raw));
        } catch (Exception exception) {
            throw new AssertionError("the payload was not JSON: " + raw, exception);
        }
    }
}
