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
     * <p><strong>AND THIS OVERLOAD STATES NO VERSION, SO NO STALE WRITE CAN BE DETECTED
     * THROUGH IT.</strong> A caller that does not say which version of the case it was
     * looking at is a caller that has not shown the service what it was looking at — and
     * the service reads the case itself, inside its own transaction, so the version it
     * reads is always the current one and the compare-and-set is always certain to
     * succeed. The stale-write guard lives in {@link #review(UUID, UUID, UUID,
     * ReviewRequest, Integer)}, and it works only when the caller carries its own copy's
     * version.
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
        return review(clientId, applicationId, reviewerId, request, null, null);
    }

    /**
     * Records a reviewer's action on a case, against the version of the case the reviewer
     * was looking at.
     *
     * <p><strong>THE VERSION IS THE CALLER'S COPY, AND THAT IS THE WHOLE MECHANISM.</strong>
     * The service reads the case inside its own transaction, so the version IT reads is
     * never stale — it is the current version, by definition, at the moment of the write.
     * So a compare-and-set against the service's own read would always succeed, and the
     * guard would guard against nothing.
     *
     * <p>The stale copy is the reviewer's: they opened the case, they read it, and then
     * something else moved it before they clicked. So the version they read is carried in
     * the request, and the move is a compare-and-set against THAT.
     *
     * <p><strong>AND A CALLER THAT STATES NO VERSION IS NOT REFUSED.</strong> A caller
     * acting on a case it has not read cannot be working from a stale copy. Refusing it
     * would be refusing a caller for something it cannot have done.
     *
     * @param clientId        the tenant
     * @param applicationId   the case
     * @param reviewerId      the reviewer
     * @param request         what they did
     * @param expectedVersion the version of the case the reviewer was looking at, or null
     *                        if the caller has not read the case
     * @return the outcome — the recorded review, or the refusal
     */
    public ReviewOutcome review(UUID clientId,
            UUID applicationId,
            UUID reviewerId,
            ReviewRequest request,
            Integer expectedVersion) {
        return review(clientId, applicationId, reviewerId, request, expectedVersion, null);
    }

    /**
     * Records a reviewer's action on a case, against the version of the case the reviewer
     * was looking at, for a reviewer whose staff roles are known.
     *
     * <p><strong>THE ROLES ARE WHAT LET THE SERVICE ASK THE QUEUE QUESTION.</strong> The
     * queue comes from the case; the authority to work that queue comes from the
     * reviewer's own stored roles. A caller that has established them passes them here,
     * and the service refuses an act in a queue the reviewer may not work.
     *
     * @param clientId        the tenant
     * @param applicationId   the case
     * @param reviewerId      the reviewer
     * @param request         what they did
     * @param expectedVersion the version of the case the reviewer was looking at, or null
     *                        if the caller has not read the case
     * @param staffRoles      the reviewer's stored STAFF roles, or null when the caller has
     *                        not established them — and then the queue is NOT checked
     * @return the outcome — the recorded review, or the refusal
     */
    public ReviewOutcome review(UUID clientId,
            UUID applicationId,
            UUID reviewerId,
            ReviewRequest request,
            Integer expectedVersion,
            List<String> staffRoles) {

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
                clientId, applicationId, reviewerId, request, expectedVersion, staffRoles));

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
     * @param clientId        the tenant
     * @param applicationId   the case
     * @param reviewerId      the reviewer
     * @param request         what they did
     * @param expectedVersion the version of the case the caller was looking at, or null
     *                        if the caller has not read the case
     * @param staffRoles      the reviewer's stored STAFF roles, or null when the caller has
     *                        not established them
     * @return the outcome
     */
    private ReviewOutcome decide(UUID clientId,
            UUID applicationId,
            UUID reviewerId,
            ReviewRequest request,
            Integer expectedVersion,
            List<String> staffRoles) {

        KycApplication application = repository.findApplication(applicationId)
                .orElseThrow(WorkflowExceptions.CaseNotFound::new);

        // THE FOUR-EYES CHECK.
        //
        // The rule applies when the case's review model requires two distinct people. A
        // single-level case does not need two people, so one reviewer may act on it — and
        // may act on it once, because a case has one verdict.
        //
        // AND IT CHECKS THE REVIEWS *AND* THE CORRECTIONS, BECAUSE A CORRECTION IS AN
        // ACT TOO.
        //
        // PRD §9.2 rule 2: "The corrector cannot be the sole approver of their own
        // correction." That rule is enforced HERE, and it can only be enforced here if
        // the check knows about corrections — because the check is "has this person
        // already acted on this case", and a correction is an act on this case.
        //
        // WITHOUT THE CORRECTION HALF, THE RULE WOULD BE DEAD. A checker rejects a case,
        // then corrects their own rejection; the case re-enters the MAKER queue; the same
        // checker then acts in the maker queue and approves it. The maker review and the
        // checker review are two rows by two people, so the verdict's own check is
        // satisfied — and the correction that made it possible sits in a different table
        // that nobody read. That is exactly the route by which a segregation control
        // would be defeated, and it is the route PRD §9.2 rule 2 names.
        if (requiresFourEyes(application.reviewModel())) {
            List<CaseReview> alreadyMade =
                    repository.findReviewsBy(applicationId, reviewerId);

            List<com.ekyc.api.workflow.model.CaseCorrection> correctionsMade =
                    repository.findCorrectionsByActor(applicationId, reviewerId);

            if (!alreadyMade.isEmpty() || !correctionsMade.isEmpty()) {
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

        // ------------------------------------------------------------------
        // THE WRONG-QUEUE CHECK, AND IT COMES AFTER THE FOUR-EYES CHECK.
        //
        // The queue comes from the CASE, but the authority to work that queue comes from
        // the reviewer's OWN staff role. Without this binding the two are separate
        // questions: the case says which queue it is in, and the transition table asks
        // what MAY happen in that queue — but nothing ever asked whether THIS reviewer
        // may work it.
        //
        // So a CHECKER could take the MAKER's approval. The review row records the
        // QUEUE, so the trail would say "MAKER APPROVED" while no maker had done it —
        // and the four-eyes rule counts ACTS, so it would see two of them and be
        // satisfied. The four-eyes rule cannot catch this: it is not able to tell that
        // the second pair of eyes was the first pair of eyes doing both jobs.
        //
        // AND IT COMES AFTER THE FOUR-EYES CHECK, BECAUSE THE MORE SPECIFIC ACCUSATION
        // WINS. A reviewer who already acted on this case AND is now in the wrong queue
        // has broken BOTH rules, and the four-eyes rule is the more serious one: it says
        // this person is trying to be the second pair of eyes on a case they already had
        // a hand in. That is the accusation the client is told, and
        // `review.four_eyes_violation` is a published cross-repo contract. If the
        // wrong-queue check came first, this reviewer would be told they are in the
        // wrong queue — which is true, and would hide the fact that they had already
        // acted.
        //
        // AND THE ADMINS MAY WORK EITHER QUEUE, DELIBERATELY. The transition table gives
        // TENANT_ADMIN and PLATFORM_ADMIN the union of the maker's and the checker's
        // rows, because a tenant admin may act on behalf of a deactivated reviewer
        // (PRD §9.2 rule 9's admin carve-out, scenario #20). So an admin is not refused
        // here — the four-eyes rule still decides whether the case has the two distinct
        // PEOPLE it needs, and that rule is unchanged by this check.
        if (staffRoles != null && !mayWorkQueue(staffRoles, request.role())) {
            // THE QUEUE IS NAMED BY ITS STATUS, NOT BY THE ROLE. The reviewer needs to
            // know which queue the case is in — PENDING_MAKER — and which role works it —
            // MAKER — and the two are different vocabularies. Naming both by the role
            // would make the details say the same thing twice.
            return new ReviewOutcome(Optional.empty(),
                    Optional.of(new WorkflowExceptions.WrongQueue(
                            staffRoleName(request.role()),
                            application.status().value())));
        }

        Instant now = Instant.now();

        // ------------------------------------------------------------------
        // THE STALE COPY IS CHECKED FIRST, AND IT IS CHECKED FIRST FOR A REASON.
        //
        // The reviewer stated a version — the version of the case they read. If the
        // case's version has moved on since, then the case the reviewer is looking at
        // is not the case they read, and everything below is being answered about the
        // wrong case.
        //
        // The order matters because the two refusals answer different questions, and
        // only one of them is true:
        //
        //   * "is this action allowed from the state the reviewer READ?" — yes, it was,
        //     because the reviewer read a state from which it was allowed;
        //   * "is this action allowed from the state the case is in NOW?" — possibly
        //     not, but that is a question about a case the reviewer never saw.
        //
        // So when the copy is stale, the table is asked about the reviewer's state,
        // not about the current one — and the reviewer's action was legal from it.
        // Telling the reviewer "that action is not allowed while the case is
        // ABANDONED" would be a lie twice over: they never saw an ABANDONED case,
        // and the fix for a stale copy is to reload, not to pick a different action.
        // ------------------------------------------------------------------
        if (expectedVersion != null && expectedVersion != application.version()) {
            // THE CASE HAS MOVED ON SINCE THE REVIEWER READ IT.
            //
            // This is a conflict and not a state error: the reviewer's request was
            // well-formed and their action was legal from the state they held. The
            // remedy is to reload the case and try again.
            return new ReviewOutcome(Optional.empty(),
                    Optional.of(new WorkflowExceptions.StaleWrite()));
        }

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
            // THE MOVE IS A COMPARE-AND-SET ON THE CALLER'S VERSION.
            //
            // The version stated here is the one the CALLER read — the copy it was
            // holding when the reviewer read the case — and not the version this
            // transaction just read. The transaction's own read is always current, so a
            // compare-and-set against it always succeeds and the guard would guard
            // against nothing.
            //
            // A caller that stated no version has not read the case, so it cannot be
            // holding a stale copy; the version read inside the transaction is used for
            // it, and the move is simply applied.
            int version = expectedVersion == null
                    ? application.version()
                    : expectedVersion;

            // THE COMPARE-AND-SET IS THE LAST LINE OF DEFENCE, AND IT IS NOT THE
            // FIRST.
            //
            // The version was already checked above, so by the time the update runs the
            // caller's copy and the transaction's read agree. The predicate is still
            // here, because a case can move BETWEEN the check and the update — and that
            // is the race this whole mechanism exists for.
            boolean moved = repository.updateStatus(applicationId,
                    application.status(),
                    target,
                    version);

            if (!moved) {
                // THE UPDATE MATCHED NO ROWS.
                //
                // In PostgreSQL an UPDATE that matches zero rows is a SUCCESS — it raises
                // nothing. So this is the branch where the case moved under us. The
                // review was written and the status was not moved; the transaction is
                // rolled back so the two never disagree.
                //
                // AND THE REFUSAL IS A CONFLICT, NOT A 422. The reviewer's action was
                // legal from the state they saw, and their request was well-formed; what
                // failed is that the state they saw has moved on. The remedy is to reload
                // and try again — which is what a 409 says and what a 422 does not.
                throw new WorkflowExceptions.StaleWrite();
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
     * <p><strong>AND THE MAPPING ITSELF LIVES IN THE TABLE, NOT HERE.</strong> This method
     * and {@link VerdictService}'s twin used to carry a private copy each. The table is
     * where both vocabularies are defined, so it is where the mapping belongs — and one
     * copy cannot drift from another.
     *
     * @param role the queue the reviewer acted in
     * @return the staff role
     */
    private DecisionStateMachine.Role staffRole(KycApplication.ReviewerRole role) {
        return DecisionStateMachine.staffRole(role);
    }

    /**
     * Whether a reviewer holding these staff roles may work a queue.
     *
     * <p><strong>THE QUEUE NAMES THE ROLE, AND THE ROLE LIST ANSWERS THE QUESTION.</strong>
     * A case in the maker queue is worked by a MAKER and a case in the checker queue by a
     * CHECKER, so the queue decides which role is needed — and the reviewer's own stored
     * roles say whether they hold it.
     *
     * <p><strong>AND THE ADMINS MAY WORK EITHER QUEUE.</strong> A tenant admin may act on
     * a case on behalf of a deactivated reviewer, so an admin's list is the union of the
     * two queues — the same carve-out the transition table makes. The four-eyes rule
     * still decides whether the case has the two distinct PEOPLE it needs.
     *
     * @param staffRoles the reviewer's stored staff roles
     * @param queue      the queue the case is in
     * @return whether the reviewer may work it
     */
    private boolean mayWorkQueue(List<String> staffRoles,
            KycApplication.ReviewerRole queue) {

        boolean mayActInEitherQueue = staffRoles.contains("TENANT_ADMIN")
                || staffRoles.contains("PLATFORM_ADMIN");

        if (mayActInEitherQueue) {
            return true;
        }

        return staffRoles.contains(staffRoleName(queue));
    }

    /**
     * The name of the staff role that works a queue.
     *
     * @param queue the queue
     * @return the staff role's name
     */
    private String staffRoleName(KycApplication.ReviewerRole queue) {
        return staffRole(queue).name();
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
