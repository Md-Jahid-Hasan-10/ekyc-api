package com.ekyc.api.workflow;

import com.ekyc.api.workflow.model.FinalVerdict;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.RiskGrade;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The verdict path — the outcome of a case's review, and the rules about who may produce
 * one.
 *
 * <p><strong>A VERDICT IS THE OUTCOME; THE REVIEWS ARE THE ACTS THAT PRODUCED IT.</strong>
 * They are two tables because they answer different questions and have different shapes.
 * A case where the maker approved and the checker rejected is a real and important state —
 * the verdict is REJECTED, and the two review rows explain why.
 *
 * <p><strong>A HIGH-RISK CASE IS NEVER AUTO-APPROVED AND NEVER AUTO-REJECTED.</strong>
 * MASTER.md task 9.1, scenario #8: "a HIGH risk case ALWAYS requires a human review. It
 * is NEVER auto-approved. and NEVER auto-rejected — a screening hit goes to a human,
 * always."
 *
 * <p>The rule is a REFUSAL rather than a branch, and that is deliberate. A branch has two
 * sides, and one of them is "go ahead anyway" — a branch that says "auto-approve unless
 * HIGH" has a path through which a HIGH case is auto-approved, and that path is where the
 * defect lives. A refusal has one meaning.
 */
@Service
public class VerdictService {

    private final WorkflowRepository repository;

    private final WorkflowTenantScope tenantScope;

    /**
     * @param repository  the workflow repository
     * @param tenantScope the workflow tenant scope
     */
    public VerdictService(WorkflowRepository repository, WorkflowTenantScope tenantScope) {
        this.repository = repository;
        this.tenantScope = tenantScope;
    }

    /**
     * The outcome of a verdict attempt.
     *
     * @param verdict the recorded verdict, when it was recorded
     * @param refusal the refusal, when there was one
     */
    public record VerdictOutcome(Optional<FinalVerdict> verdict,
            Optional<WorkflowExceptions.WorkflowException> refusal) {

        /**
         * The refusal, if there is one.
         *
         * @return the refusal
         */
        public WorkflowExceptions.WorkflowException refusalOrThrow() {
            return refusal.orElseThrow();
        }
    }

    /**
     * Records the outcome of a case's review.
     *
     * <p><strong>THE FOUR-EYES RULE IS CHECKED AGAINST THE REVIEWS, NOT AGAINST THE
     * VERDICT.</strong> The verdict names a maker and a checker; the rule is that they are
     * DIFFERENT people, and the evidence of that is the pair of review rows — two acts by
     * two people. A verdict that names two ids without two reviews behind them is a claim
     * that there was a second pair of eyes when there was not, and that is precisely the
     * claim the rule exists to make true.
     *
     * <p><strong>AND A FOUR-EYES VERDICT MUST HAVE BOTH PARTIES.</strong> A verdict whose
     * source says FOUR_EYES but which names only one of them is refused.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param verdict       APPROVE or REJECT
     * @param reasonCode    the reason code, or null
     * @param decidedAt     when the decision was made
     * @return the outcome — the recorded verdict, or the refusal
     */
    public VerdictOutcome decide(UUID clientId,
            UUID applicationId,
            KycApplication.Verdict verdict,
            ReasonCode reasonCode,
            Instant decidedAt) {

        if (clientId == null) {
            throw new IllegalArgumentException("clientId must not be null");
        }
        if (applicationId == null) {
            throw new IllegalArgumentException("applicationId must not be null");
        }
        if (verdict == null) {
            throw new IllegalArgumentException("verdict must not be null");
        }

        // THE SCOPE DECIDES AND COMMITS; THE REFUSAL IS RAISED AFTERWARDS.
        VerdictOutcome outcome = tenantScope.inScope(clientId, () -> {
            KycApplication application = repository.findApplication(applicationId)
                    .orElseThrow(WorkflowExceptions.CaseNotFound::new);

            // A CASE THAT HAS ALREADY BEEN DECIDED CANNOT BE DECIDED AGAIN.
            //
            // The unique constraint on application_id is the database's half of this rule.
            // The check here is the code's half, and it exists so the refusal says
            // something useful rather than surfacing a constraint violation.
            Optional<FinalVerdict> existing = repository.findVerdict(applicationId);
            if (existing.isPresent()) {
                return new VerdictOutcome(Optional.empty(),
                        Optional.of(new WorkflowExceptions.IllegalTransition(
                                application.status().value())));
            }

            List<com.ekyc.api.workflow.model.CaseReview> reviews =
                    repository.findReviews(applicationId);

            // THE HIGH-RISK RULE, AND IT IS CHECKED BEFORE THE OTHER REFUSALS.
            //
            // A HIGH risk case always requires a human review, so no automated decision
            // may be recorded on one. And the rule is symmetric: it is not a gate on
            // approval alone.
            //
            // THE ORDER MATTERS, AND THE ORDER IS THE POINT. A HIGH case with no review
            // behind it is refused for TWO reasons — it is a HIGH case needing a human,
            // and it has no trail — and the caller must be told the FIRST one, because
            // "this case needs a human decision" is the actionable refusal and "that
            // action is not allowed while the case is PENDING_MAKER" sends the reader
            // looking for a state problem that is not the problem. The high-risk rule
            // comes first because it is the more specific fact about the case.
            KycApplication.DecisionSource source =
                    requestedSource(application, reviews);

            if (application.riskGrade() == RiskGrade.HIGH
                    && source == KycApplication.DecisionSource.AUTOMATED) {
                return new VerdictOutcome(Optional.empty(),
                        Optional.of(new WorkflowExceptions.HumanReviewRequired()));
            }

            if (reviews.isEmpty()) {
                // A VERDICT WITH NO REVIEW BEHIND IT HAS NO TRAIL.
                //
                // The verdict says who decided; the review says what they did. A verdict
                // with no review is an outcome nobody can be shown to have produced.
                return new VerdictOutcome(Optional.empty(),
                        Optional.of(new WorkflowExceptions.IllegalTransition(
                                application.status().value())));
            }

            UUID makerId = null;
            UUID checkerId = null;
            for (com.ekyc.api.workflow.model.CaseReview review : reviews) {
                if (review.role() == KycApplication.ReviewerRole.MAKER) {
                    makerId = review.reviewerId();
                } else if (review.role() == KycApplication.ReviewerRole.CHECKER) {
                    checkerId = review.reviewerId();
                }
            }

            // THE FOUR-EYES RULE, CHECKED AGAINST THE EVIDENCE.
            //
            // A case admitted under a two-person model must be decided by two DISTINCT
            // people. The review rows are the evidence, so that is what is checked: one
            // review is not enough, and a maker who is also the checker is not enough.
            if (ReviewService.requiresFourEyes(application.reviewModel())) {
                if (makerId == null || checkerId == null) {
                    return new VerdictOutcome(Optional.empty(),
                            Optional.of(new WorkflowExceptions.FourEyesViolation()));
                }
                if (makerId.equals(checkerId)) {
                    return new VerdictOutcome(Optional.empty(),
                            Optional.of(new WorkflowExceptions.FourEyesViolation()));
                }
            }

            Instant decided = decidedAt == null ? Instant.now() : decidedAt;

            Optional<UUID> verdictId = repository.insertVerdict(
                    clientId,
                    applicationId,
                    verdict,
                    source,
                    makerId,
                    checkerId,
                    reasonCode,
                    decided);

            if (verdictId.isEmpty()) {
                // THE UNIQUE CONSTRAINT REFUSED THE VERDICT — A CONCURRENT DECISION WON.
                //
                // The conflict was handled in the statement, so the transaction is still
                // usable, and this read finds the winner's verdict.
                return new VerdictOutcome(repository.findVerdict(applicationId),
                        Optional.of(new WorkflowExceptions.IllegalTransition(
                                application.status().value())));
            }

            // THE CASE'S STATUS MOVES TO THE OUTCOME.
            //
            // The UPDATE is guarded by the status it is moving FROM, so two reviewers
            // acting at once cannot both move the case: the first one's UPDATE matches a
            // row and the second one's matches none.
            KycApplication.Status target = verdict == KycApplication.Verdict.APPROVE
                    ? KycApplication.Status.ACCEPTED
                    : KycApplication.Status.REJECTED;

            boolean moved = repository.updateStatus(applicationId,
                    application.status(), target);

            if (!moved) {
                // THE UPDATE MATCHED NO ROWS.
                //
                // In PostgreSQL an UPDATE that matches zero rows is a SUCCESS — it raises
                // nothing. So this is the branch where the case moved under us, and it
                // must be checked rather than assumed. The verdict was written and the
                // status was not moved; the caller is told, and the transaction is
                // rolled back so the two never disagree.
                throw new WorkflowExceptions.Unprocessable(
                        "workflow.case_moved_underneath",
                        "The case changed while the decision was being recorded. The decision "
                                + "was not applied. Reload the case and try again.",
                        java.util.Map.of());
            }

            repository.insertTransition(
                    clientId,
                    applicationId,
                    application.status(),
                    target,
                    makerId,
                    KycApplication.ReviewerRole.MAKER,
                    reasonCode);

            FinalVerdict recorded = new FinalVerdict(
                    verdictId.get(),
                    clientId,
                    applicationId,
                    verdict,
                    source,
                    makerId,
                    checkerId,
                    reasonCode,
                    decided);

            return new VerdictOutcome(Optional.of(recorded), Optional.empty());
        });

        if (outcome.refusal().isPresent()) {
            throw outcome.refusal().get();
        }

        return outcome;
    }

    /**
     * The decision source a case's reviews imply.
     *
     * <p><strong>THE SOURCE IS DERIVED FROM THE REVIEWS, NOT CHOSEN BY THE CALLER.</strong>
     * A caller that named the source could name a FOUR_EYES verdict for a case with one
     * review — and the verdict would then claim a second pair of eyes it did not have. The
     * source is a fact about what happened, so it is read from what happened.
     *
     * @param application the case
     * @param reviews     the reviews
     * @return the decision source
     */
    private KycApplication.DecisionSource requestedSource(KycApplication application,
            List<com.ekyc.api.workflow.model.CaseReview> reviews) {

        boolean hasMaker = reviews.stream()
                .anyMatch(review -> review.role() == KycApplication.ReviewerRole.MAKER);
        boolean hasChecker = reviews.stream()
                .anyMatch(review -> review.role() == KycApplication.ReviewerRole.CHECKER);

        if (hasMaker && hasChecker) {
            return KycApplication.DecisionSource.FOUR_EYES;
        }
        if (hasChecker) {
            return KycApplication.DecisionSource.CHECKER;
        }
        if (hasMaker) {
            return KycApplication.DecisionSource.MAKER;
        }
        return KycApplication.DecisionSource.AUTOMATED;
    }

    /**
     * Reads a case's verdict.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @return the verdict, or empty if the case has none
     */
    public Optional<FinalVerdict> verdict(UUID clientId, UUID applicationId) {
        return tenantScope.inScope(clientId, () -> repository.findVerdict(applicationId));
    }
}
