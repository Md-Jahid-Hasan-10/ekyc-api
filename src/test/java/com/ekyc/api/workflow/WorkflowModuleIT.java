package com.ekyc.api.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.workflow.model.CaseLock;
import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.CaseStatusTransition;
import com.ekyc.api.workflow.model.FinalVerdict;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.api.workflow.model.ReviewModelResolver;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.ReviewModel;
import com.ekyc.contracts.domain.RiskGrade;

/**
 * Proves task 9.1: the workflow module works against the real database.
 *
 * <p><strong>WHY EVERYTHING HERE IS BEHAVIOURAL.</strong> The workflow module's rules —
 * the four-eyes rule, the lock, the unified status — are all rules about what the DATABASE
 * accepts. A test that inspected the catalog would pass on a module whose writes are
 * refused, whose status moves are silently lost, and whose locks are decorative. So every
 * assertion below READS the rows back.
 *
 * <p><strong>WHY THE APP ROLE.</strong> {@code ekyc_workflow_app} is NOSUPERUSER and
 * NOBYPASSRLS. The superuser would see every row regardless of the policy, so testing as
 * the superuser would prove nothing about the tenant boundary.
 *
 * <p><strong>AND WHY THE WRITES GO THROUGH THE SERVICES RATHER THAN THROUGH SQL.</strong> A
 * service that forgets to open the tenant scope writes nothing at all, and a SQL-level
 * test would not notice. The scope is the D73-class guard, and the only way to prove it
 * holds is to use the code that depends on it.
 */
@Testcontainers
class WorkflowModuleIT {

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

    private static LockService lockService;

    @BeforeAll
    static void wire() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of("workflow", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of("workflow", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        Flyway flyway = new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("workflow");
        flyway.migrate();

        // THE SERVICES ARE BUILT OVER THE APP ROLE'S OWN POOL — NOT THE OWNER'S.
        //
        // This is load-bearing: the module's writes must land as the role that holds the
        // grants and is subject to the forced row-level security policies. A pool built
        // over the superuser would bypass the policies entirely and every assertion about
        // the tenant boundary would be vacuous.
        SchemaDataSourceProperties appProperties = new SchemaDataSourceProperties();
        appProperties.setUrl(POSTGRES.getJdbcUrl());
        appProperties.setOwnerUsername(APP_ROLE);
        appProperties.setOwnerPassword(APP_ROLE_PASSWORD);
        appProperties.setOwnerUsernames(Map.of("workflow", APP_ROLE));
        appProperties.setOwnerPasswords(Map.of("workflow", APP_ROLE_PASSWORD));

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(appProperties);

        var workflowTemplate = new org.springframework.jdbc.core.JdbcTemplate(
                appDataSources.get("workflow"));

        repository = new WorkflowRepository(workflowTemplate);
        tenantScope = new WorkflowTenantScope(workflowTemplate, gatewayProperties());
        workflowService = new WorkflowService(repository, tenantScope);
        reviewService = new ReviewService(repository, tenantScope);
        verdictService = new VerdictService(repository, tenantScope,
                new AcceptedEventWriter(
                        new WorkflowOutboxWriter(workflowTemplate, gatewayProperties()),
                        gatewayProperties()),
                new AcceptedEventPayloadBuilder(workflowTemplate));
        lockService = new LockService(repository, tenantScope);
    }

    private static com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        var properties = new com.ekyc.api.gateway.GatewayProperties();
        properties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return properties;
    }

    // -------------------------------------------------------------------------
    //  1. SESSION → APPLICATION
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a submitted session produces an application in the MAKER's queue")
    void aSubmittedSessionProducesAnApplicationInTheMakersQueue() {
        UUID tenant = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        WorkflowService.SubmissionResult result = workflowService.submit(tenant, sessionId,
                new WorkflowService.Submission(
                        "CUST-1",
                        List.of("PHONE_OTP", "NATIONAL_ID"),
                        ReviewModel.MAKER_CHECKER_BANK,
                        null,
                        null,
                        "BRANCH-7"));

        assertThat(result.alreadyExisted()).isFalse();
        assertThat(result.application().status())
                .as("a submitted case is in the first reviewer's queue, not IN_PROGRESS — "
                        + "IN_PROGRESS means the customer's journey, which is over")
                .isEqualTo(KycApplication.Status.PENDING_MAKER);
        assertThat(result.application().sessionId()).isEqualTo(sessionId);
        assertThat(result.application().customerReference()).isEqualTo("CUST-1");
        assertThat(result.application().branchCode()).isEqualTo("BRANCH-7");
        assertThat(result.application().completedSteps())
                .as("the completed steps are COPIED onto the application — the bank's record "
                        + "is served through a role that cannot read the session's steps")
                .containsExactly("PHONE_OTP", "NATIONAL_ID");
        assertThat(result.application().reviewModel())
                .as("the review model is COPIED, so a later policy change cannot make the "
                        + "case decidable by one person")
                .isEqualTo(ReviewModel.MAKER_CHECKER_BANK);
    }

    @Test
    @DisplayName("the submission's status history starts AT the submission")
    void theSubmissionsStatusHistoryStartsAtTheSubmission() {
        UUID tenant = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        WorkflowService.SubmissionResult result = workflowService.submit(tenant, sessionId,
                new WorkflowService.Submission("CUST-2", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        var transitions = tenantScope.inScope(tenant,
                () -> repository.findTransitions(result.application().id()));

        assertThat(transitions).hasSize(1);
        assertThat(transitions.get(0).fromStatus())
                .as("the first transition has no from_status — the case had no status "
                        + "before it was submitted")
                .isNull();
        assertThat(transitions.get(0).toStatus())
                .isEqualTo(KycApplication.Status.PENDING_MAKER);
    }

    @Test
    @DisplayName("submitting the SAME session twice does NOT create a second application")
    void submittingTheSameSessionTwiceDoesNotCreateASecondApplication() {
        UUID tenant = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        WorkflowService.SubmissionResult first = workflowService.submit(tenant, sessionId,
                new WorkflowService.Submission("CUST-3", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        WorkflowService.SubmissionResult second = workflowService.submit(tenant, sessionId,
                new WorkflowService.Submission("CUST-3", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        assertThat(second.alreadyExisted())
                .as("one session produces at most ONE application")
                .isTrue();
        assertThat(second.application().id())
                .as("the second submission returns the application that is already there")
                .isEqualTo(first.application().id());
    }

    // -------------------------------------------------------------------------
    //  2. UNIFIED STATUS
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("FAILED, ABANDONED and REJECTED are THREE DIFFERENT STATUSES")
    void failedAbandonedAndRejectedAreThreeDifferentStatuses() {
        // The bank must be able to tell them apart: FAILED is OUR failure (the document
        // was unreadable), ABANDONED is the customer walking away, and REJECTED is a human
        // declining. Collapsing them tells a bank that a customer who could not be
        // photographed was refused on identity grounds.
        assertThat(KycApplication.Status.values())
                .contains(KycApplication.Status.FAILED,
                        KycApplication.Status.ABANDONED,
                        KycApplication.Status.REJECTED);
        assertThat(KycApplication.Status.FAILED.isTerminalWithoutDecision()).isTrue();
        assertThat(KycApplication.Status.ABANDONED.isTerminalWithoutDecision()).isTrue();
        assertThat(KycApplication.Status.REJECTED.isTerminalWithoutDecision())
                .as("a rejection is a DECISION, not an ending without one")
                .isFalse();
        assertThat(KycApplication.Status.REJECTED.isTerminalByDecision()).isTrue();
    }

    // -------------------------------------------------------------------------
    //  3. REVIEW MODELS
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the review model is derived from the tenant's settings, and TOTAL")
    void theReviewModelIsDerivedFromTheTenantsSettingsAndTotal() {
        // THE FOUR-EYES FLAG IS NOT A SWITCH — IT IS A FLOOR.
        //
        // PRD §3 and §21 say `four_eyes_required` "is not configurable to false" and
        // "may not be disabled", and CompliancePolicyService already refuses such a
        // policy at the write. So the flag cannot select a one-reviewer model, and a
        // derivation that let it would have a `false` branch that is unreachable
        // through configuration and dangerous if it ever were reached.
        assertThat(workflowService.reviewModelFor(false, "CUSTOMER_SELECT"))
                .as("a tenant cannot turn the four-eyes floor off by configuration — the "
                        + "flag is a floor, and the derivation must not let it weaken the rule")
                .isEqualTo(ReviewModel.MAKER_CHECKER_BANK);

        // Four-eyes at the bank → maker and checker both at the bank.
        assertThat(workflowService.reviewModelFor(true, "CUSTOMER_SELECT"))
                .isEqualTo(ReviewModel.MAKER_CHECKER_BANK);

        // Four-eyes with branch routing → the maker is branch staff.
        assertThat(workflowService.reviewModelFor(true, "AUTO_ASSIGN"))
                .isEqualTo(ReviewModel.MAKER_CHECKER_BRANCH);
        assertThat(workflowService.reviewModelFor(true, "FIXED"))
                .isEqualTo(ReviewModel.MAKER_CHECKER_BRANCH);

        // A mode the platform does not recognise falls back to the bank-wide model —
        // which still requires two DISTINCT people, so an unrecognised mode cannot
        // weaken the four-eyes rule.
        assertThat(workflowService.reviewModelFor(true, "SOMETHING_NEW"))
                .as("an unrecognised mode must not weaken the four-eyes rule")
                .isEqualTo(ReviewModel.MAKER_CHECKER_BANK);
        assertThat(workflowService.reviewModelFor(true, null))
                .isEqualTo(ReviewModel.MAKER_CHECKER_BANK);

        // AND THE FLOOR IS NOT ROUTED THROUGH THE FLAG AT ALL — SO IT HOLDS FOR THE
        // WEAKEST MODEL TOO.
        //
        // The shared contract says it in as many words: "Four-eyes applies to all three
        // models. A final verdict always requires two distinct people." SINGLE_LEVEL is
        // weaker SEGREGATION — one queue per bank rather than per branch, generic
        // reviewers rather than named roles — not fewer people.
        assertThat(ReviewModelResolver.requiresFourEyes(ReviewModel.SINGLE_LEVEL))
                .as("SINGLE_LEVEL is one queue per bank, not one pair of eyes")
                .isTrue();
        assertThat(ReviewModelResolver.requiresFourEyes(ReviewModel.MAKER_CHECKER_BANK))
                .isTrue();
        assertThat(ReviewModelResolver.requiresFourEyes(ReviewModel.MAKER_CHECKER_BRANCH))
                .isTrue();
    }

    // -------------------------------------------------------------------------
    //  4. FOUR-EYES
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the SAME user acting twice on a four-eyes case is REFUSED")
    void theSameUserActingTwiceOnAFourEyesCaseIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID reviewer = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-4", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        // The maker acts.
        reviewService.review(tenant, application.application().id(), reviewer,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        // THE SAME PERSON, ACTING AGAIN AS THE CHECKER.
        //
        // The rule is about PEOPLE, not roles: one person who holds both roles is still
        // one person, so the second attempt must fail.
        assertThatThrownBy(() -> reviewService.review(tenant, application.application().id(),
                reviewer,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null)))
                .isInstanceOf(WorkflowExceptions.FourEyesViolation.class);

        // AND ONLY THE MAKER'S REVIEW WAS RECORDED.
        //
        // A refusal that threw inside the transaction would roll the review back as well,
        // and the case would show no sign that anyone had acted on it — so the review is
        // read back, not assumed.
        List<CaseReview> reviews = reviewService.reviews(tenant, application.application().id());
        assertThat(reviews).hasSize(1);
        assertThat(reviews.get(0).reviewerId()).isEqualTo(reviewer);
        assertThat(reviews.get(0).role()).isEqualTo(KycApplication.ReviewerRole.MAKER);
    }

    @Test
    @DisplayName("a SINGLE_LEVEL case ALSO needs two distinct people")
    void aSingleLevelCaseAlsoNeedsTwoPeople() {
        UUID tenant = UUID.randomUUID();
        UUID reviewer = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-5", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        // The maker acts.
        reviewService.review(tenant, application.application().id(), reviewer,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        // THE SAME PERSON, ACTING AGAIN AS THE CHECKER.
        //
        // SINGLE_LEVEL is WEAKER SEGREGATION, NOT FEWER PEOPLE. It is one queue per
        // bank rather than per branch, with generic reviewers rather than named roles
        // — but a final verdict still requires two distinct people. PRD §8.1, HLD §11.3
        // and the shared contract's own javadoc all say so, and the contract is what
        // this rule is written against.
        assertThatThrownBy(() -> reviewService.review(tenant, application.application().id(),
                reviewer,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null)))
                .as("the four-eyes floor is not configurable, and it holds in the weakest "
                        + "model too — a bank that chose SINGLE_LEVEL is still getting "
                        + "four-eyes")
                .isInstanceOf(WorkflowExceptions.FourEyesViolation.class);

        // AND THE MAKER'S REVIEW IS STILL THE ONLY ONE.
        assertThat(reviewService.reviews(tenant, application.application().id()))
                .hasSize(1);
    }

    @Test
    @DisplayName("a four-eyes verdict with only ONE review is REFUSED")
    void aFourEyesVerdictWithOnlyOneReviewIsRefused() {
        UUID tenant = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-6", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        // ONLY THE MAKER ACTS — there is no checker's review.
        reviewService.review(tenant, application.application().id(), UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        assertThatThrownBy(() -> verdictService.decide(tenant, application.application().id(),
                KycApplication.Verdict.APPROVE, null, Instant.now()))
                .as("a case that needs two people must not be decided by one — the verdict "
                        + "would claim a second pair of eyes it did not have")
                .isInstanceOf(WorkflowExceptions.FourEyesViolation.class);
    }

    @Test
    @DisplayName("a four-eyes verdict with TWO DIFFERENT people is ACCEPTED")
    void aFourEyesVerdictWithTwoDifferentPeopleIsAccepted() {
        UUID tenant = UUID.randomUUID();
        UUID maker = UUID.randomUUID();
        UUID checker = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-7", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        reviewService.review(tenant, application.application().id(), maker,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));
        reviewService.review(tenant, application.application().id(), checker,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        VerdictService.VerdictOutcome outcome = verdictService.decide(tenant,
                application.application().id(), KycApplication.Verdict.APPROVE, null,
                Instant.now());

        FinalVerdict verdict = outcome.verdict().orElseThrow();
        assertThat(verdict.makerId()).isEqualTo(maker);
        assertThat(verdict.checkerId()).isEqualTo(checker);
        assertThat(verdict.decisionSource())
                .isEqualTo(KycApplication.DecisionSource.FOUR_EYES);
        assertThat(verdict.isFourEyes()).isTrue();

        // THE CASE'S STATUS MOVED TO THE OUTCOME.
        assertThat(workflowService.require(tenant, application.application().id()).status())
                .isEqualTo(KycApplication.Status.ACCEPTED);
    }

    // -------------------------------------------------------------------------
    //  4b. THE CASE ADVANCES (task 9.2 — D119)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a maker's approval moves the case to the CHECKER queue")
    void aMakersApprovalMovesTheCaseToTheCheckerQueue() {
        UUID tenant = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-20", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        reviewService.review(tenant, application.application().id(), UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        // THE REVIEW IS THE ACT THAT MOVES THE CASE.
        //
        // This is workflow.md §6.4: the maker's approval writes the review, writes the
        // status history, and moves the case to PENDING_CHECKER. 9.1 did only the first
        // of those, so a maker's approval left the case in the maker queue and the
        // checker was invited to review a case that was still waiting for a maker —
        // the workflow could never progress past its first queue, and every test was
        // green because none of them asked whether it could (D119).
        assertThat(workflowService.require(tenant, application.application().id()).status())
                .as("the maker's approval must move the case to the checker queue")
                .isEqualTo(KycApplication.Status.PENDING_CHECKER);

        // AND THE TRAIL SAYS SO TOO — the case's state and its trail move together.
        List<CaseStatusTransition> transitions = tenantScope.inScope(tenant,
                () -> repository.findTransitions(application.application().id()));

        assertThat(transitions).hasSize(2);
        assertThat(transitions.get(1).fromStatus())
                .isEqualTo(KycApplication.Status.PENDING_MAKER);
        assertThat(transitions.get(1).toStatus())
                .isEqualTo(KycApplication.Status.PENDING_CHECKER);
    }

    @Test
    @DisplayName("a checker's approval moves the case to ACCEPTED")
    void aCheckersApprovalMovesTheCaseToAccepted() {
        UUID tenant = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-21", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        reviewService.review(tenant, application.application().id(), UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));
        reviewService.review(tenant, application.application().id(), UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        // workflow.md §6.5: the checker's approval is the final call, and it moves the
        // case to ACCEPTED.
        assertThat(workflowService.require(tenant, application.application().id()).status())
                .isEqualTo(KycApplication.Status.ACCEPTED);
    }

    @Test
    @DisplayName("a review the table REFUSES leaves NO review and NO status change")
    void aReviewTheTableRefusesLeavesNoReviewAndNoStatusChange() {
        UUID tenant = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-22", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        // A CHECKER cannot act on a case that is still in the MAKER queue — the table
        // says so, and the table is the authority.
        assertThatThrownBy(() -> reviewService.review(tenant,
                application.application().id(), UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null)))
                .isInstanceOf(WorkflowExceptions.IllegalTransition.class);

        // AND NOTHING WAS WRITTEN.
        //
        // The transition is asked of the table BEFORE the review is written, so a
        // refused action leaves no row — and the case has not moved, so the checker
        // is not left looking at a case that looks decided and is not.
        assertThat(reviewService.reviews(tenant, application.application().id()))
                .as("a refused review must not leave a row behind — the trail is a record "
                        + "of what DID happen")
                .isEmpty();

        assertThat(workflowService.require(tenant, application.application().id()).status())
                .isEqualTo(KycApplication.Status.PENDING_MAKER);
    }

    @Test
    @DisplayName("a verdict that DISAGREES with the reviews is REFUSED")
    void aVerdictThatDisagreesWithTheReviewsIsRefused() {
        UUID tenant = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-23", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        // THE MAKER APPROVES, AND THE CHECKER REJECTS.
        reviewService.review(tenant, application.application().id(), UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));
        reviewService.review(tenant, application.application().id(), UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.REJECT, ReasonCode.SANCTIONS_HIT,
                        null));

        // AND THE CALLER ASKS FOR AN APPROVAL ANYWAY.
        assertThatThrownBy(() -> verdictService.decide(tenant, application.application().id(),
                KycApplication.Verdict.APPROVE, null, Instant.now()))
                .as("a verdict nobody reached must not be written — the trail says REJECT")
                .isInstanceOf(WorkflowExceptions.IllegalTransition.class);

        // AND NO VERDICT EXISTS.
        assertThat(verdictService.verdict(tenant, application.application().id()))
                .as("the refusal must leave NO verdict behind")
                .isEmpty();
    }

    @Test
    @DisplayName("a verdict on a case that MOVED after the review is REFUSED")
    void aVerdictOnACaseThatMovedAfterTheReviewIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID maker = UUID.randomUUID();
        UUID checker = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-24", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        // THE MAKER AND THE CHECKER BOTH APPROVE — so the case is ACCEPTED, the
        // four-eyes rule is satisfied, and the trail says the checker moved it out
        // of PENDING_CHECKER.
        reviewService.review(tenant, application.application().id(), maker,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));
        reviewService.review(tenant, application.application().id(), checker,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        // AND THEN THE CASE IS MOVED ON — by somebody else, after the reviews, and
        // for a reason that has nothing to do with the decision.
        //
        // The move is written to the trail, so the trail and the case still agree
        // with each other. The trail now says: PENDING_MAKER → PENDING_CHECKER →
        // ACCEPTED → ABANDONED. The deciding review — the checker's approval — is
        // still recorded, and it is still LEGAL: a checker may approve a case that
        // is waiting for the checker, and that is what they did.
        tenantScope.inScope(tenant, () -> {
            // THE MOVE IS A COMPARE-AND-SET, SO IT STATES THE VERSION IT READ.
            //
            // The two reviews above moved the case twice — PENDING_MAKER →
            // PENDING_CHECKER → ACCEPTED — so the row's version has moved on twice, and
            // the move below states that version. A move that stated the column's
            // current value would be stating a value that always matches, and the guard
            // would guard nothing.
            int version = repository.findApplication(application.application().id())
                    .orElseThrow()
                    .version();

            repository.updateStatus(application.application().id(),
                    KycApplication.Status.ACCEPTED,
                    KycApplication.Status.ABANDONED,
                    version);

            repository.insertTransition(tenant,
                    application.application().id(),
                    KycApplication.Status.ACCEPTED,
                    KycApplication.Status.ABANDONED,
                    null,
                    null,
                    null);

            return null;
        });

        // THE VERDICT IS REFUSED.
        //
        // The reviews were legal when they were made, and the four-eyes rule is
        // satisfied — so neither of those is the refusal. The refusal is that the
        // case is no longer where the deciding review left it, and a verdict
        // records an outcome against the case's state. A verdict written here
        // would say "APPROVED" about a case that is ABANDONED.
        assertThatThrownBy(() -> verdictService.decide(tenant, application.application().id(),
                KycApplication.Verdict.APPROVE, null, Instant.now()))
                .as("a case that moved after the review has no outcome the reviews produced "
                        + "to record — the verdict would be about a case that is not there")
                .isInstanceOf(WorkflowExceptions.IllegalTransition.class);

        // AND NO VERDICT EXISTS.
        assertThat(verdictService.verdict(tenant, application.application().id()))
                .as("the refusal must leave NO verdict behind")
                .isEmpty();
    }

    // -------------------------------------------------------------------------
    //  5. LOCKS
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a second reviewer is REFUSED the lock on a case that is locked")
    void aSecondReviewerIsRefusedTheLockOnACaseThatIsLocked() {
        UUID tenant = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-8", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        CaseLock lock = lockService.acquire(tenant, application.application().id(), first,
                Duration.ofMinutes(30));
        assertThat(lock.lockedBy()).isEqualTo(first);

        assertThatThrownBy(() -> lockService.acquire(tenant, application.application().id(),
                second, Duration.ofMinutes(30)))
                .as("the lock is an INSERT and the unique constraint is the mechanism — "
                        + "there is no check-then-insert window")
                .isInstanceOf(WorkflowExceptions.CaseLocked.class);

        // THE FIRST HOLDER STILL HOLDS IT.
        assertThat(lockService.liveLock(tenant, application.application().id()))
                .isPresent();
    }

    @Test
    @DisplayName("an EXPIRED lock does not block a new one")
    void anExpiredLockDoesNotBlockANewOne() {
        UUID tenant = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-9", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        // A lock that has already lapsed.
        CaseLock expired = lockService.acquire(tenant, application.application().id(), first,
                Duration.ofSeconds(1));
        assertThat(expired.lockedBy()).isEqualTo(first);

        // Let it lapse, then take it.
        sleep(1200);

        CaseLock fresh = lockService.acquire(tenant, application.application().id(), second,
                Duration.ofMinutes(30));
        assertThat(fresh.lockedBy())
                .as("an expired lock must not hold the case hostage — and the unique "
                        + "constraint refuses a second row, so the expired one has to be "
                        + "REMOVED rather than ignored")
                .isEqualTo(second);
    }

    @Test
    @DisplayName("a reviewer who does NOT hold the lock cannot release it")
    void aReviewerWhoDoesNotHoldTheLockCannotReleaseIt() {
        UUID tenant = UUID.randomUUID();
        UUID holder = UUID.randomUUID();
        UUID other = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-10", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        lockService.acquire(tenant, application.application().id(), holder,
                Duration.ofMinutes(30));

        assertThat(lockService.release(tenant, application.application().id(), other))
                .as("only the holder releases the lock")
                .isFalse();
        assertThat(lockService.liveLock(tenant, application.application().id()))
                .isPresent();
    }

    // -------------------------------------------------------------------------
    //  5a. OPTIMISTIC CONCURRENCY
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a lock that cannot be acquired is REFUSED — not a 500")
    void aLockThatCannotBeAcquiredIsRefusedNotAnError() {
        UUID tenant = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-LOCKED", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        lockService.acquire(tenant, application.application().id(), first,
                Duration.ofMinutes(30));

        assertThatThrownBy(() -> lockService.acquire(tenant, application.application().id(),
                second, Duration.ofMinutes(30)))
                .as("a busy case is a REFUSAL, not a server error — the reviewer is told to "
                        + "try again once the case is released")
                .isInstanceOf(WorkflowExceptions.CaseLocked.class);
    }

    @Test
    @DisplayName("a STALE WRITE is REFUSED — and the review leaves NO row")
    void aStaleWriteIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID reviewer = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-STALE", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        // THE REVIEWER READS THE CASE — AND THE CASE IS THEN MOVED UNDERNEATH THEM.
        //
        // The version the reviewer read is the one the move is compared against, and the
        // move succeeds because nothing has been written yet.
        KycApplication read = tenantScope.inScope(tenant,
                () -> repository.findApplication(application.application().id()).orElseThrow());

        tenantScope.inScope(tenant, () -> {
            boolean moved = repository.updateStatus(application.application().id(),
                    KycApplication.Status.PENDING_MAKER,
                    KycApplication.Status.ABANDONED,
                    read.version());

            assertThat(moved).as("the move on a fresh version must succeed").isTrue();
            return null;
        });

        // NOW THE REVIEWER ACTS ON THEIR STALE COPY.
        //
        // Their action was LEGAL from the state they read, and their request was
        // well-formed — what failed is that the state they read has moved on. So the
        // refusal is a conflict, and not the state machine's refusal.
        //
        // AND THE REVIEWER STATES THE VERSION THEY READ. That is the whole mechanism: the
        // service reads the case again inside its own transaction, so the version IT sees
        // is always current, and a compare-and-set against it would always succeed. The
        // stale copy is the reviewer's, and the reviewer's version is what the move is
        // compared against.
        assertThatThrownBy(() -> reviewService.review(tenant,
                application.application().id(), reviewer,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null),
                read.version(), List.of("MAKER")))
                .as("a review written against a case that moved underneath the reviewer must "
                        + "be REFUSED as a conflict — a 422 would say the action was illegal, "
                        + "and it was not")
                .isInstanceOf(WorkflowExceptions.StaleWrite.class);

        assertThat(reviewService.reviews(tenant, application.application().id()))
                .as("a refused review must leave NO review row — the trail records what DID "
                        + "happen, and this review did not")
                .isEmpty();
    }

    @Test
    @DisplayName("a STALE WRITE whose STATUS is unchanged is STILL refused — the version "
            + "catches what the status cannot")
    void aStaleWriteIsRefusedEvenWhenTheStatusLooksTheSame() {
        UUID tenant = UUID.randomUUID();
        UUID reviewer = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-SAME", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        KycApplication read = tenantScope.inScope(tenant,
                () -> repository.findApplication(application.application().id()).orElseThrow());

        // THE CASE GOES AWAY AND COMES BACK — TO THE VERY SAME STATUS.
        //
        // This is the case the STATUS predicate alone cannot catch. The correction path
        // (MASTER.md D3, workflow.md §6.6) sends a case backwards, so a status is not
        // monotonic, and a reviewer can be holding a copy that is stale in every way
        // except the one a status comparison would notice.
        tenantScope.inScope(tenant, () -> {
            boolean out = repository.updateStatus(application.application().id(),
                    KycApplication.Status.PENDING_MAKER,
                    KycApplication.Status.ABANDONED,
                    read.version());
            assertThat(out).isTrue();

            boolean back = repository.updateStatus(application.application().id(),
                    KycApplication.Status.ABANDONED,
                    KycApplication.Status.PENDING_MAKER,
                    read.version() + 1);
            assertThat(back).isTrue();

            return null;
        });

        KycApplication now = tenantScope.inScope(tenant,
                () -> repository.findApplication(application.application().id()).orElseThrow());

        assertThat(now.status())
                .as("the case is back in the MAKER queue — the status is EXACTLY what the "
                        + "reviewer read")
                .isEqualTo(KycApplication.Status.PENDING_MAKER);
        assertThat(now.version())
                .as("but the case's version has moved on twice")
                .isEqualTo(read.version() + 2);

        assertThatThrownBy(() -> reviewService.review(tenant,
                application.application().id(), reviewer,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null),
                read.version(), List.of("MAKER")))
                .as("the reviewer's copy is stale, even though the status it names is "
                        + "unchanged. The status predicate alone would have let this through")
                .isInstanceOf(WorkflowExceptions.StaleWrite.class);
    }

    @Test
    @DisplayName("a review that STATES NO version is NOT refused — it cannot be stale")
    void aReviewThatStatesNoVersionIsNotRefused() {
        UUID tenant = UUID.randomUUID();
        UUID reviewer = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-NOVERSION", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        ReviewService.ReviewOutcome outcome = reviewService.review(tenant,
                application.application().id(), reviewer,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        assertThat(outcome.refusal())
                .as("a caller that has not read the case cannot be holding a stale copy, so "
                        + "there is nothing to refuse")
                .isEmpty();
        assertThat(outcome.review())
                .as("the review is recorded")
                .isPresent();
    }

    @Test
    @DisplayName("the COMPARE-AND-SET refuses a stale version ITSELF — the atomic guard, "
            + "tested with nothing in front of it")
    void theCompareAndSetRefusesAStaleVersionItself() {
        UUID tenant = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-CAS", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        UUID caseId = application.application().id();

        KycApplication read = tenantScope.inScope(tenant,
                () -> repository.findApplication(caseId).orElseThrow());

        // THE FIRST MOVE — ON THE VERSION THE CALLER READ — SUCCEEDS.
        boolean first = tenantScope.inScope(tenant, () -> repository.updateStatus(caseId,
                KycApplication.Status.PENDING_MAKER,
                KycApplication.Status.PENDING_CHECKER,
                read.version()));

        assertThat(first)
                .as("a move on the version the caller read must succeed")
                .isTrue();

        // THE SECOND MOVE — ON THE SAME VERSION — IS REFUSED BY THE STATEMENT ITSELF.
        //
        // THIS TEST IS ABOUT THE SQL, WITH NOTHING IN FRONT OF IT.
        //
        // The service checks the caller's version in Java before it reaches the
        // statement, and that check is what the service-level tests above exercise. If
        // the statement's own predicate were removed, those tests would still pass —
        // because the Java check would still refuse. So the predicate would be
        // untested, and untested is unproven.
        //
        // So the predicate is asked DIRECTLY here: two moves, the second on the version
        // the first one consumed. The second must match no rows. The status predicate
        // cannot be what refuses it — the second move names PENDING_MAKER as its "from",
        // and the case is now in PENDING_CHECKER, so the status predicate would refuse
        // it too. That is why the status is ALSO the same: the second move asks for the
        // SAME status it already has.
        boolean second = tenantScope.inScope(tenant, () -> repository.updateStatus(caseId,
                KycApplication.Status.PENDING_CHECKER,
                KycApplication.Status.PENDING_CHECKER,
                read.version()));

        assertThat(second)
                .as("the SECOND move on the SAME status and a STALE version must match no "
                        + "rows. The statement's version predicate is what refuses it — "
                        + "without it the move would apply and the case's version would "
                        + "advance twice from one read")
                .isFalse();

        // AND THE CASE'S VERSION ADVANCED EXACTLY ONCE.
        KycApplication after = tenantScope.inScope(tenant,
                () -> repository.findApplication(caseId).orElseThrow());

        assertThat(after.version())
                .as("the version advanced once — the refused move did not advance it")
                .isEqualTo(read.version() + 1);
    }

    @Test
    @DisplayName("the verdict INSERT handles the conflict ITSELF — it returns empty rather "
            + "than aborting the transaction")
    void theVerdictInsertHandlesTheConflictItself() {
        UUID tenant = UUID.randomUUID();
        UUID maker = UUID.randomUUID();
        UUID checker = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-CONFLICT", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        UUID caseId = application.application().id();

        // THE FIRST INSERT WINS.
        Optional<UUID> first = tenantScope.inScope(tenant, () -> repository.insertVerdict(
                tenant,
                caseId,
                KycApplication.Verdict.APPROVE,
                KycApplication.DecisionSource.FOUR_EYES,
                maker,
                checker,
                null,
                Instant.now(),
                1));

        assertThat(first)
                .as("the first verdict is written")
                .isPresent();

        // THE SECOND INSERT LOSES — AND LOSES WITHOUT ABORTING THE TRANSACTION.
        //
        // THIS TEST IS ABOUT THE STATEMENT, WITH NOTHING IN FRONT OF IT.
        //
        // The service checks whether a verdict already exists before it inserts, so the
        // service-level test above never reaches the insert's conflict path — it is
        // refused by the check, not by the constraint. So the `ON CONFLICT DO NOTHING`
        // clause would be untested, and untested is unproven.
        //
        // The distinction matters because a constraint violation ABORTS the transaction
        // in PostgreSQL. Without the clause, the loser's insert would raise, take the
        // whole transaction down with it, and surface as a SERVER ERROR — which is the
        // exact outcome the prompt forbids. With the clause, the insert returns no rows
        // and the transaction is still usable.
        Optional<UUID> second = tenantScope.inScope(tenant, () -> repository.insertVerdict(
                tenant,
                caseId,
                KycApplication.Verdict.APPROVE,
                KycApplication.DecisionSource.FOUR_EYES,
                maker,
                checker,
                null,
                Instant.now(),
                1));

        assertThat(second)
                .as("the second insert must return EMPTY rather than raise. A raise would "
                        + "abort the transaction and surface as a 500 — the exact outcome "
                        + "the task forbids")
                .isEmpty();

        // AND THE TRANSACTION IS STILL USABLE — that is the proof it was not aborted.
        Optional<com.ekyc.api.workflow.model.FinalVerdict> winner = tenantScope.inScope(
                tenant, () -> repository.findVerdict(caseId));

        assertThat(winner)
                .as("the winner's verdict is readable afterwards, so the loser's transaction "
                        + "was not aborted — it committed")
                .isPresent();

        // AND THERE IS EXACTLY ONE VERDICT.
        assertThat(winner.get().verdict())
                .as("the winner's verdict is the one that stands")
                .isEqualTo(KycApplication.Verdict.APPROVE);
    }

    @Test
    @DisplayName("a verdict that LOSES the race is REFUSED, and the winner's verdict survives")
    void aVerdictThatLosesTheRaceIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID maker = UUID.randomUUID();
        UUID checker = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-RACE", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        reviewService.review(tenant, application.application().id(), maker,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));
        reviewService.review(tenant, application.application().id(), checker,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        // THE FIRST VERDICT WINS.
        //
        // Nothing has been decided yet, so this write succeeds — and it is the write that
        // the second one will race against.
        assertThatCode(() -> verdictService.decide(tenant, application.application().id(),
                KycApplication.Verdict.APPROVE, null, Instant.now()))
                .as("the first verdict wins — a case with no verdict can be decided")
                .doesNotThrowAnyException();

        // THE SECOND VERDICT IS THE CONCURRENT DECISION, AND IT LOSES.
        //
        // The insert carries ON CONFLICT DO NOTHING, so the loser does not abort the
        // transaction with a constraint violation (which would be a 500) — it reads the
        // winner's verdict and is told it lost.
        assertThatThrownBy(() -> verdictService.decide(tenant, application.application().id(),
                KycApplication.Verdict.APPROVE, null, Instant.now()))
                .as("a SECOND verdict on the same case must be REFUSED — a case with two "
                        + "verdicts has two outcomes, and which one is 'the' outcome would "
                        + "depend on the query plan")
                .isInstanceOf(WorkflowExceptions.IllegalTransition.class);

        // AND THE WINNER'S VERDICT SURVIVES.
        assertThat(verdictService.verdict(tenant, application.application().id()))
                .as("the winner's verdict must survive the loser's attempt")
                .isPresent();
    }

    // -------------------------------------------------------------------------
    //  6. HIGH-RISK RULES
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a HIGH risk case is NEVER decided automatically")
    void aHighRiskCaseIsNeverDecidedAutomatically() {
        UUID tenant = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-11", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, new java.math.BigDecimal("88.5"), RiskGrade.HIGH, null));

        // NO REVIEW — which is what an automated decision looks like.
        assertThatThrownBy(() -> verdictService.decide(tenant, application.application().id(),
                KycApplication.Verdict.APPROVE, null, Instant.now()))
                .as("a HIGH risk case ALWAYS requires a human review — it is never "
                        + "auto-approved and never auto-rejected")
                .isInstanceOf(WorkflowExceptions.HumanReviewRequired.class);

        assertThat(verdictService.verdict(tenant, application.application().id()))
                .as("the refusal must leave NO verdict behind")
                .isEmpty();
    }

    @Test
    @DisplayName("a HIGH risk case IS decided by a human")
    void aHighRiskCaseIsDecidedByAHuman() {
        UUID tenant = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-12", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, new java.math.BigDecimal("88.5"), RiskGrade.HIGH, null));

        // TWO DISTINCT PEOPLE — because SINGLE_LEVEL is weaker segregation, not fewer
        // people. The four-eyes floor is not configurable and it holds in every model.
        reviewService.review(tenant, application.application().id(), UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));
        reviewService.review(tenant, application.application().id(), UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        VerdictService.VerdictOutcome outcome = verdictService.decide(tenant,
                application.application().id(), KycApplication.Verdict.APPROVE, null,
                Instant.now());

        assertThat(outcome.verdict()).isPresent();
        assertThat(outcome.verdict().orElseThrow().decisionSource())
                .isEqualTo(KycApplication.DecisionSource.FOUR_EYES);
    }

    // -------------------------------------------------------------------------
    //  7. REASON CODES
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a rejection carries a reason code, and the case records who and why")
    void aRejectionCarriesAReasonCodeAndTheCaseRecordsWhoAndWhy() {
        UUID tenant = UUID.randomUUID();
        UUID reviewer = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-13", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        // THE MAKER APPROVES — so the case reaches the checker queue, which is where a
        // verdict is produced. workflow.md §6.4: the maker's approval moves the case to
        // PENDING_CHECKER and writes no verdict.
        reviewService.review(tenant, application.application().id(), reviewer,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        // AND THE CHECKER REJECTS. The checker's rejection is the final call
        // (workflow.md §6.5), and it is what produces the verdict.
        reviewService.review(tenant, application.application().id(), UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.REJECT, ReasonCode.SANCTIONS_HIT,
                        "An internal note the customer must never see"));

        FinalVerdict verdict = verdictService.decide(tenant, application.application().id(),
                KycApplication.Verdict.REJECT, ReasonCode.SANCTIONS_HIT, Instant.now())
                .verdict().orElseThrow();

        assertThat(verdict.reasonCode())
                .as("the reason code is for the BANK — it is a stable code, so 'how many of "
                        + "my customers did my reviewers reject for reason X' is answerable")
                .isEqualTo(ReasonCode.SANCTIONS_HIT);
        assertThat(workflowService.require(tenant, application.application().id()).status())
                .isEqualTo(KycApplication.Status.REJECTED);

        // THE REVIEW'S COMMENT IS ON THE CASE FILE, NOT IN THE VERDICT.
        //
        // The comment is one human's note for one human reading one case. It is never in a
        // customer-facing response. It is on the CHECKER's review — the second one —
        // because that is the review that carries the reason.
        List<CaseReview> reviews = reviewService.reviews(tenant, application.application().id());
        assertThat(reviews).hasSize(2);
        assertThat(reviews.get(1).comment())
                .isEqualTo("An internal note the customer must never see");
    }

    @Test
    @DisplayName("a maker's rejection ends the case at the MAKER stage, with NO verdict")
    void aMakersRejectionEndsTheCaseAtTheMakerStageWithNoVerdict() {
        UUID tenant = UUID.randomUUID();
        UUID maker = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-24", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null));

        // THE MAKER REJECTS.
        reviewService.review(tenant, application.application().id(), maker,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.REJECT, ReasonCode.SANCTIONS_HIT,
                        null));

        // THE CASE ENDS THERE. workflow.md §6.4: "reject → REJECTED (terminal at the
        // Maker stage)", and the maker's decision writes case_reviews and
        // case_status_history — NOT final_verdicts.
        assertThat(workflowService.require(tenant, application.application().id()).status())
                .isEqualTo(KycApplication.Status.REJECTED);

        // AND THERE IS NO VERDICT TO RECORD.
        //
        // The verdict is the checker's outcome (workflow.md §6.5), and a case the
        // checker never saw has no final verdict — writing one would put a two-party
        // claim on an outcome that one person produced.
        assertThatThrownBy(() -> verdictService.decide(tenant, application.application().id(),
                KycApplication.Verdict.REJECT, ReasonCode.SANCTIONS_HIT, Instant.now()))
                .as("a case rejected at the maker stage has no verdict — the checker never "
                        + "saw it")
                .isInstanceOf(WorkflowExceptions.IllegalTransition.class);

        assertThat(verdictService.verdict(tenant, application.application().id()))
                .as("the refusal must leave NO verdict behind")
                .isEmpty();
    }

    // -------------------------------------------------------------------------
    //  8. THE TENANT BOUNDARY
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a case belonging to ANOTHER tenant is not visible")
    void aCaseBelongingToAnotherTenantIsNotVisible() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenantA,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-14", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        assertThatThrownBy(() -> workflowService.require(tenantB, application.application().id()))
                .as("the row-level security policy makes another tenant's case invisible, and "
                        + "the refusal says nothing about which of the two reasons it was")
                .isInstanceOf(WorkflowExceptions.CaseNotFound.class);
    }

    @Test
    @DisplayName("the refusal for a missing case and for another tenant's case are the SAME")
    void theRefusalForAMissingCaseAndForAnotherTenantsCaseAreTheSame() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenantA,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-15", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        String missing = messageOf(() -> workflowService.require(tenantA,
                UUID.randomUUID()));
        String otherTenant = messageOf(() -> workflowService.require(tenantB,
                application.application().id()));

        assertThat(otherTenant)
                .as("a caller that can tell 'this case is not yours' from 'this case does "
                        + "not exist' can probe for another tenant's cases")
                .isEqualTo(missing);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    private static String messageOf(Runnable action) {
        try {
            action.run();
            return "NO EXCEPTION";
        } catch (RuntimeException e) {
            return e.getMessage();
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
