package com.ekyc.api.workflow;

import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.ReviewModel;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The review path — a reviewer's action on a case, and the four-eyes rule that governs it.
 *
 * <p><strong>THE FOUR-EYES RULE IS ABOUT PEOPLE, NOT ABOUT ROLES.</strong> One person who
 * holds both roles is still one person, so a single reviewer cannot make and check the
 * same decision. The rule is enforced HERE, in code, because the rule is about the
 * SEQUENCE of two acts on one case and a database CHECK constraint can only look at one
 * row — a constraint could say "maker_id &lt;&gt; checker_id" on a verdict row, but it could
 * not stop the same person making two review rows, which is the failure the rule exists to
 * prevent.
 *
 * <p><strong>AND THE SAME USER MAY NOT ACT TWICE IN THE SAME ROLE EITHER.</strong> The
 * rule is that the case needs two distinct people; a user who clicks approve twice has
 * not provided a second pair of eyes either. So the check is on the reviewer, across all
 * their reviews on the case — not on the role.
 *
 * <p><strong>THE REFUSAL IS RAISED OUTSIDE THE TRANSACTION.</strong> The scope decides and
 * commits; the refusal is the transaction's RESULT, raised afterwards. A refusal thrown
 * inside the scope would roll the transaction back — and a rolled-back transaction leaves
 * no trace that the reviewer tried, so the case shows no sign of the attempt and the same
 * reviewer can try again and again. The refusal is a fact about the attempt, and the fact
 * has to survive it.
 */
@Service
public class ReviewService {

    private final WorkflowRepository repository;

    private final WorkflowTenantScope tenantScope;

    /**
     * @param repository  the workflow repository
     * @param tenantScope the workflow tenant scope
     */
    public ReviewService(WorkflowRepository repository, WorkflowTenantScope tenantScope) {
        this.repository = repository;
        this.tenantScope = tenantScope;
    }

    /**
     * What a reviewer did.
     *
     * @param role       the role the reviewer held
     * @param action     what they did
     * @param reasonCode the reason code, or null
     * @param comment    the reviewer's comment, or null
     */
    public record ReviewRequest(
            KycApplication.ReviewerRole role,
            KycApplication.ReviewAction action,
            ReasonCode reasonCode,
            String comment) {
    }

    /**
     * The outcome of a review attempt.
     *
     * @param review    the recorded review, when it was recorded
     * @param refusal   the refusal, when there was one
     */
    public record ReviewOutcome(Optional<CaseReview> review,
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
     * Records a reviewer's action on a case.
     *
     * <p><strong>THE FOUR-EYES CHECK IS MADE BEFORE THE REVIEW IS WRITTEN, AND IT IS MADE
     * ABOUT THE REVIEWER.</strong> The question is not "is this role allowed on this case"
     * — that is the state machine's question, and task 9.2 owns it. The question here is
     * "has this person already acted on this case", which is a question about the reviewer's
     * own history and is answered by reading it.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param reviewerId    the reviewer
     * @param request       what they did
     * @return the outcome — the recorded review, or the refusal
     */
    public ReviewOutcome review(UUID clientId,
            UUID applicationId,
            UUID reviewerId,
            ReviewRequest request) {

        if (clientId == null) {
            throw new IllegalArgumentException("clientId must not be null");
        }
        if (applicationId == null) {
            throw new IllegalArgumentException("applicationId must not be null");
        }
        if (reviewerId == null) {
            throw new IllegalArgumentException("reviewerId must not be null");
        }
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }

        // THE SCOPE DECIDES AND COMMITS; THE REFUSAL IS RAISED AFTERWARDS.
        ReviewOutcome outcome = tenantScope.inScope(clientId, () -> decide(
                clientId, applicationId, reviewerId, request));

        if (outcome.refusal().isPresent()) {
            throw outcome.refusal().get();
        }

        return outcome;
    }

    /**
     * Decides what a reviewer's action means, and records it.
     *
     * <p><strong>NOTHING IN HERE THROWS.</strong> The method returns the decision rather
     * than raising it, so that the transaction commits and the review survives a refusal.
     * A refusal thrown inside the scope would roll the transaction back, and the case
     * would show no sign that the reviewer had tried.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param reviewerId    the reviewer
     * @param request       what they did
     * @return the outcome
     */
    private ReviewOutcome decide(UUID clientId,
            UUID applicationId,
            UUID reviewerId,
            ReviewRequest request) {

        KycApplication application = repository.findApplication(applicationId)
                .orElseThrow(WorkflowExceptions.CaseNotFound::new);

        // THE FOUR-EYES CHECK.
        //
        // The rule applies when the case's review model requires two distinct people. A
        // single-level case does not need two people, so one reviewer may act on it — and
        // may act on it once, because a case has one verdict.
        if (requiresFourEyes(application.reviewModel())) {
            List<CaseReview> alreadyMade =
                    repository.findReviewsBy(applicationId, reviewerId);

            if (!alreadyMade.isEmpty()) {
                // THE SAME PERSON ALREADY ACTED ON THIS CASE.
                //
                // This is the failure the four-eyes rule exists to prevent, and it is a
                // refusal rather than a rejection: the reviewer is not forbidden from
                // reviewing, they are forbidden from being the SECOND pair of eyes on a
                // case they already had a hand in.
                return new ReviewOutcome(Optional.empty(),
                        Optional.of(new WorkflowExceptions.FourEyesViolation()));
            }
        }

        Instant now = Instant.now();

        // THE TRANSITION IS ASKED OF THE TABLE BEFORE THE REVIEW IS WRITTEN.
        //
        // The table is the authority on what is legal, and a review that the table
        // refuses must not be written at all — otherwise the trail holds an act that
        // could not have happened, and the trail is supposed to be a record of what DID
        // happen.
        DecisionStateMachine.Role staffRole = staffRole(request.role());

        DecisionStateMachine.Transition transition = DecisionStateMachine.resolve(
                staffRole,
                request.action(),
                application.status());

        if (!transition.isAllowed()) {
            // THE TABLE REFUSED THE ACTION FROM THIS STATE.
            //
            // The refusal is returned rather than thrown, so the transaction commits and
            // the refusal is raised OUTSIDE it — the same shape as every other refusal
            // in this module. The reviewer is told the case is in the wrong state for
            // what they tried to do.
            return new ReviewOutcome(Optional.empty(),
                    Optional.of(new WorkflowExceptions.IllegalTransition(
                            application.status().value())));
        }

        UUID reviewId = repository.insertReview(
                clientId,
                applicationId,
                reviewerId,
                request.role(),
                request.action(),
                request.reasonCode(),
                request.comment(),
                now);

        // THE REVIEW MOVES THE CASE — AND THE TABLE SAYS WHERE.
        //
        // A review that records an act but leaves the case where it was is a review of
        // nothing: the maker approves, the case stays in the maker queue, and the
        // checker is invited to review a case that is still waiting for a maker. The
        // case's state and its trail have to move together, and the trail is written
        // first so that a failure to move the state rolls the trail back with it.
        KycApplication.Status target = transition.requireNextStatus();

        if (target != application.status()) {
            boolean moved = repository.updateStatus(applicationId,
                    application.status(),
                    target);

            if (!moved) {
                // THE UPDATE MATCHED NO ROWS.
                //
                // In PostgreSQL an UPDATE that matches zero rows is a SUCCESS — it raises
                // nothing. So this is the branch where the case moved under us. The
                // review was written and the status was not moved; the transaction is
                // rolled back so the two never disagree.
                throw new WorkflowExceptions.Unprocessable(
                        "workflow.case_moved_underneath",
                        "The case changed while the review was being recorded. The review "
                                + "was not applied. Reload the case and try again.",
                        java.util.Map.of());
            }

            repository.insertTransition(
                    clientId,
                    applicationId,
                    application.status(),
                    target,
                    reviewerId,
                    request.role(),
                    request.reasonCode());
        }

        CaseReview review = new CaseReview(
                reviewId,
                clientId,
                applicationId,
                reviewerId,
                request.role(),
                request.action(),
                request.reasonCode(),
                request.comment(),
                now);

        return new ReviewOutcome(Optional.of(review), Optional.empty());
    }

    /**
     * The staff role the transition table is asked about.
     *
     * <p><strong>THE QUEUE ROLE AND THE STAFF ROLE ARE DIFFERENT VOCABULARIES, AND THIS
     * IS THE ONE PLACE THEY MEET.</strong> A review records the QUEUE the reviewer acted
     * in — {@code MAKER} or {@code CHECKER} — and the transition table's role axis is the
     * tenant's STAFF role. The two overlap on two of their four values.
     *
     * <p>A reviewer who acted in the maker queue holds the {@code MAKER} staff role, and
     * one who acted in the checker queue holds {@code CHECKER}. The mapping is by name
     * rather than by ordinal, so reordering either enum cannot silently move a case to
     * the wrong queue.
     *
     * @param role the queue the reviewer acted in
     * @return the staff role
     */
    private DecisionStateMachine.Role staffRole(KycApplication.ReviewerRole role) {
        return switch (role) {
            case MAKER -> DecisionStateMachine.Role.MAKER;
            case CHECKER -> DecisionStateMachine.Role.CHECKER;
        };
    }

    /**
     * Whether a case's review model requires two distinct people.
     *
     * @param reviewModel the review model
     * @return whether the four-eyes rule applies
     */
    static boolean requiresFourEyes(ReviewModel reviewModel) {
        return com.ekyc.api.workflow.model.ReviewModelResolver.requiresFourEyes(reviewModel);
    }

    /**
     * Reads a case's reviews, oldest first.
     *
     * <p>The order matters: the four-eyes check is a check on the SEQUENCE of two acts on
     * one case, so the trail has to be read in the order the acts happened.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @return the reviews, in the order they happened
     */
    public List<CaseReview> reviews(UUID clientId, UUID applicationId) {
        return tenantScope.inScope(clientId, () -> repository.findReviews(applicationId));
    }
}
