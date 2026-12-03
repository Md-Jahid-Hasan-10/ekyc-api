package com.ekyc.api.workflow;

import static org.assertj.core.api.Assertions.assertThat;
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
import com.ekyc.api.workflow.model.FinalVerdict;
import com.ekyc.api.workflow.model.KycApplication;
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
        verdictService = new VerdictService(repository, tenantScope);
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
        // Not four-eyes → one reviewer, no second pair of eyes.
        assertThat(workflowService.reviewModelFor(false, "CUSTOMER_SELECT"))
                .isEqualTo(ReviewModel.SINGLE_LEVEL);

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
    @DisplayName("a SINGLE_LEVEL case may be acted on by ONE person")
    void aSingleLevelCaseMayBeActedOnByOnePerson() {
        UUID tenant = UUID.randomUUID();
        UUID reviewer = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-5", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        // A single-level case does not need two people, so one reviewer may act on it.
        reviewService.review(tenant, application.application().id(), reviewer,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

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

        reviewService.review(tenant, application.application().id(), UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        VerdictService.VerdictOutcome outcome = verdictService.decide(tenant,
                application.application().id(), KycApplication.Verdict.APPROVE, null,
                Instant.now());

        assertThat(outcome.verdict()).isPresent();
        assertThat(outcome.verdict().orElseThrow().decisionSource())
                .isEqualTo(KycApplication.DecisionSource.MAKER);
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

        reviewService.review(tenant, application.application().id(), reviewer,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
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
        // customer-facing response.
        List<CaseReview> reviews = reviewService.reviews(tenant, application.application().id());
        assertThat(reviews.get(0).comment())
                .isEqualTo("An internal note the customer must never see");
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
