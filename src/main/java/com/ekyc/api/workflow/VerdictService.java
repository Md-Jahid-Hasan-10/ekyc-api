package com.ekyc.api.workflow;

import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.CaseStatusTransition;
import com.ekyc.api.workflow.model.FinalVerdict;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.RiskGrade;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    private static final Logger log = LoggerFactory.getLogger(VerdictService.class);

    private final WorkflowRepository repository;

    private final WorkflowTenantScope tenantScope;

    private final AcceptedEventWriter acceptedEventWriter;

    private final AcceptedEventPayloadBuilder payloadBuilder;

    /**
     * @param repository          the workflow repository
     * @param tenantScope         the workflow tenant scope
     * @param acceptedEventWriter the writer of the acceptance event
     * @param payloadBuilder      the builder of the acceptance payload
     */
    public VerdictService(WorkflowRepository repository,
            WorkflowTenantScope tenantScope,
            AcceptedEventWriter acceptedEventWriter,
            AcceptedEventPayloadBuilder payloadBuilder) {
        this.repository = repository;
        this.tenantScope = tenantScope;
        this.acceptedEventWriter = acceptedEventWriter;
        this.payloadBuilder = payloadBuilder;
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

            // A CASE THAT HAS ALREADY BEEN DECIDED IN THIS ROUND CANNOT BE DECIDED AGAIN.
            //
            // The unique constraint on (application_id, round) is the database's half of
            // this rule. The check here is the code's half, and it exists so the refusal
            // says something useful rather than surfacing a constraint violation.
            //
            // AND IT IS ROUND-AWARE, BECAUSE A CORRECTED CASE IS DECIDED TWICE.
            //
            // A case with no corrections is in round 1; a case that has been corrected
            // once is in round 2, and its FIRST verdict is in round 1. So the rule is not
            // "the case has a verdict" — it is "the case has a verdict IN THIS ROUND". A
            // check that ignored the round would refuse the second verdict of a corrected
            // case, and PRD §9.2 rule 6 says the previous verdict is superseded only when
            // a NEW one is produced — which requires the new one to be writable.
            int round = repository.countCorrections(applicationId) + 1;

            Optional<FinalVerdict> existing = repository.findVerdict(applicationId);
            if (existing.isPresent() && existing.get().round() == round) {
                return new VerdictOutcome(Optional.empty(),
                        Optional.of(new WorkflowExceptions.IllegalTransition(
                                application.status().value())));
            }

            List<CaseReview> reviews =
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
            for (CaseReview review : reviews) {
                if (review.role() == KycApplication.ReviewerRole.MAKER) {
                    makerId = review.reviewerId();
                } else if (review.role() == KycApplication.ReviewerRole.CHECKER) {
                    checkerId = review.reviewerId();
                }
            }

            Instant decided = decidedAt == null ? Instant.now() : decidedAt;

            // ------------------------------------------------------------------
            // THE VERDICT IS THE CHECKER'S OUTCOME, AND IT MUST AGREE WITH THE
            // REVIEWS.
            //
            // The caller says APPROVE; the reviews say what the reviewers actually
            // did. A verdict that disagrees with the trail is a verdict nobody made —
            // and recording it would put a decision into the case file that no human
            // ever made.
            //
            // AND IT IS THE CHECKER'S REVIEW THAT DECIDES — NOT THE MAKER'S.
            //
            // workflow.md §6.4 and §6.5 are the authority, and they are not
            // symmetrical:
            //
            //   §6.4  MAKER  → writes case_reviews + case_status_history, and
            //                     moves the case to PENDING_CHECKER. NO verdict.
            //   §6.5  CHECKER → writes case_reviews + final_verdicts, and moves
            //                     the case to ACCEPTED or REJECTED. THE verdict.
            //
            // So the verdict row is written by the checker's decision, and a maker's
            // rejection — which ends the case AT THE MAKER STAGE — leaves no verdict
            // at all. That is not a gap in the implementation; it is the shape the
            // specification describes. The verdict says "who approved this, and who
            // checked it", and a case the checker never saw has no answer to the
            // second half of that question.
            //
            // AND THIS CHECK COMES BEFORE THE FOUR-EYES CHECK, BECAUSE IT IS THE
            // MORE SPECIFIC FACT (D117).
            //
            // A trail with only the maker's review has two readings, and they call
            // for different answers:
            //
            //   * the maker APPROVED, so the case is in PENDING_CHECKER and the
            //     checker has simply not acted yet — the four-eyes rule refuses it,
            //     and the caller is told to wait for the second pair of eyes;
            //   * the maker REJECTED, so the case is REJECTED at the maker stage and
            //     will NEVER have a verdict — the four-eyes rule would be a true
            //     statement about a verdict that does not exist.
            //
            // The second is the more specific fact and the more actionable one, so
            // it is checked first.
            // ------------------------------------------------------------------
            CaseReview decidingReview = decidingReview(reviews);

            if (decidingReview == null) {
                // NO REVIEW CARRIED A DECISION — SO THE CASE HAS NO OUTCOME TO RECORD.
                //
                // The reviews are an act; the verdict is what the acts produced. With
                // no deciding review there is nothing to record, and the honest answer
                // is a refusal.
                return new VerdictOutcome(Optional.empty(),
                        Optional.of(new WorkflowExceptions.IllegalTransition(
                                application.status().value())));
            }

            if (decidingReview.role() != KycApplication.ReviewerRole.CHECKER) {
                // THE DECIDING REVIEW IS THE MAKER'S.
                //
                // Which refusal that is depends on WHERE THE CASE IS, and the case's
                // state says it:
                //
                //   * the case is REJECTED — the maker's rejection is TERMINAL AT THE
                //     MAKER STAGE (workflow.md §6.4: "reject → REJECTED (terminal at
                //     the Maker stage)"). The verdict is written by the checker's
                //     decision (§6.5), and the checker never saw this case, so there
                //     is no verdict to record — and writing one would put a two-party
                //     claim on an outcome that one person produced;
                //
                //   * the case is PENDING_CHECKER — the maker APPROVED, so the case IS
                //     at the checker stage and the checker simply has not acted yet.
                //     The four-eyes rule refuses it, and the caller is told to wait
                //     for the second pair of eyes.
                //
                // The first is a fact about the case's LAST chance; the second is a
                // fact about the case's NEXT one. The first is more specific, so it
                // is checked first (D117) — but the second is a REFUSAL ABOUT THE
                // FLOOR, and it is the four-eyes rule that refuses it.
                if (application.status() == KycApplication.Status.REJECTED) {
                    return new VerdictOutcome(Optional.empty(),
                            Optional.of(new WorkflowExceptions.IllegalTransition(
                                    application.status().value())));
                }
            }

            KycApplication.ReviewAction claimedAction =
                    verdict == KycApplication.Verdict.APPROVE
                            ? KycApplication.ReviewAction.APPROVE
                            : KycApplication.ReviewAction.REJECT;

            if (decidingReview.action() != claimedAction) {
                // THE CLAIMED VERDICT DISAGREES WITH WHAT THE REVIEWERS DID.
                //
                // A caller asking for an APPROVE on a case whose reviews say REJECT
                // is asking for a verdict nobody reached. The refusal names the case's
                // state, because that is what the reviewer needs to see.
                return new VerdictOutcome(Optional.empty(),
                        Optional.of(new WorkflowExceptions.IllegalTransition(
                                application.status().value())));
            }

            // ------------------------------------------------------------------
            // THE FOUR-EYES RULE, CHECKED AGAINST THE EVIDENCE.
            //
            // workflow.md §6.5 says it in as many words: "Four-eyes applies to all
            // three review models and to the correction path. A final verdict always
            // requires two distinct people. four_eyes_required is a policy floor that
            // a tenant cannot disable — the floor is enforced in application code, so
            // a misconfiguration cannot weaken it."
            //
            // So the floor is UNCONDITIONAL — and the review rows are the evidence, so
            // that is what is checked: one review is not enough, and a maker who is
            // also the checker is not enough.
            //
            // AND THE FLOOR IS NOT CONFIGURABLE, SO IT IS NOT ASKED OF A FLAG.
            // The tenant's `four_eyes_required` column may not be disabled (PRD §3 and
            // §21), and `CompliancePolicyService` already refuses such a policy at the
            // write — so a tenant cannot turn this off, and the review model cannot
            // either: SINGLE_LEVEL is weaker SEGREGATION, not fewer people.
            //
            // AND THE CHECKER'S REVIEW IS NOT ENOUGH ON ITS OWN — THE MAKER MUST
            // HAVE APPROVED. The maker's approval is what carried the case into the
            // checker's queue, so a verdict whose maker never approved names a maker
            // who had no hand in the decision at all.
            // ------------------------------------------------------------------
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

            // ------------------------------------------------------------------
            // THE DECIDING REVIEW'S OWN MOVE IS FOUND IN THE TRAIL.
            //
            // Everything below is checked against ONE transition — the one the
            // deciding review made. Not the trail's last transition, and not a
            // transition guessed from the case's current status: the deciding
            // review's own move.
            //
            // WHY THE DECIDING REVIEW'S OWN MOVE, AND NOT THE TRAIL'S LAST.
            //
            // The trail's last transition is the last thing that happened to the
            // case, which is not the same thing as the move the deciding review
            // made. A case that was decided and then re-opened by a correction has
            // a last transition that belongs to the correction, and the verdict —
            // which is about the decision — would be checked against the
            // correction's move instead of its own.
            //
            // And the two guards below need DIFFERENT facts about that move, so
            // they have to be told apart:
            //
            //   * "was the deciding review legal when it was made?" asks the
            //     TABLE, and is answered by the move's `from_status` — the state
            //     the case was in when the reviewer acted;
            //   * "is the case still where the deciding review left it?" asks the
            //     TRAIL, and is answered by the move's `to_status` — the state
            //     the review put it in.
            //
            // Reading both from the trail's LAST transition made them the same
            // check twice, and the second was unreachable.
            // ------------------------------------------------------------------
            CaseStatusTransition decidingMove = decidingMove(applicationId,
                    decidingReview);

            if (decidingMove == null) {
                // THE TRAIL DOES NOT CONTAIN THE DECIDING REVIEW'S MOVE.
                //
                // A review that decides a case moves it, and the move is
                // recorded. A trail with a deciding review and no move by that
                // reviewer is a trail that does not describe the case, and a
                // verdict checked against it would be checked against nothing.
                return new VerdictOutcome(Optional.empty(),
                        Optional.of(new WorkflowExceptions.IllegalTransition(
                                application.status().value())));
            }

            // ------------------------------------------------------------------
            // AND THE DECIDING REVIEW MUST HAVE BEEN LEGAL WHEN IT WAS MADE.
            //
            // The table is asked, not computed — so the answer to "may a checker
            // approve from here?" is the same answer here as in the correction path,
            // as in the reviewer UI, and as in the test that enumerates all 140 cells.
            //
            // AND IT IS ASKED ABOUT THE STATE THE REVIEW WAS MADE FROM — NOT THE
            // STATE THE CASE IS IN NOW.
            //
            // The case is in ACCEPTED now, because the checker's approval moved it
            // there (workflow.md §6.5). Asking the table about ACCEPTED would ask
            // "may a checker approve an already-accepted case?", which is a
            // different question and the wrong one. The question the verdict must
            // ask is "was the checker's approval of this case legal when they made
            // it?" — and the answer is in the move the review made, whose
            // `from_status` is the state the case was in at that moment.
            //
            // THE TABLE IS ASKED ABOUT THE REVIEW'S OWN ACTION — not the claimed
            // one. The claimed action was already checked against the trail above,
            // and it agreed; this asks whether the review that DID happen was legal,
            // which is a different question with a different answer.
            //
            // Asking the table about the claimed action instead would make the two
            // checks the same check twice: when the claimed action differs from the
            // review's, the table's target for the claimed action is a different
            // state from the one the review put the case in, and the "the case is
            // not where the review left it" check below would fire — so the
            // disagreement would be caught by the wrong rule, with the wrong
            // message, and the specific check would never be reached.
            // ------------------------------------------------------------------
            DecisionStateMachine.Role decidingRole = staffRole(decidingReview.role());

            DecisionStateMachine.Transition transition =
                    DecisionStateMachine.resolve(
                            decidingRole,
                            decidingReview.action(),
                            decidingMove.fromStatus());

            if (!transition.isAllowed()) {
                // THE TABLE REFUSED THE TRANSITION THE REVIEW MADE.
                //
                // The deciding review moved the case somewhere the table does not
                // allow. The refusal is returned rather than thrown, so the
                // transaction commits and the refusal is raised OUTSIDE it.
                return new VerdictOutcome(Optional.empty(),
                        Optional.of(new WorkflowExceptions.IllegalTransition(
                                application.status().value())));
            }

            // AND THE CASE MUST ACTUALLY BE WHERE THAT MOVE PUT IT.
            //
            // The review moved the case; the verdict confirms it landed where the
            // review said it would. A case that is somewhere else now — moved by a
            // concurrent reviewer, or by a correction — has no verdict to record
            // against the outcome the reviews produced.
            //
            // THIS IS A SEPARATE FACT FROM THE TABLE'S ANSWER, AND IT IS ASKED OF
            // THE TRAIL RATHER THAN OF THE TABLE. The table says where a review of
            // this kind SHOULD land the case; the trail says where this one DID.
            // A verdict that checked only the table's answer would be satisfied by
            // a case that had moved on — because the table's answer does not
            // change when the case does.
            KycApplication.Status target = transition.requireNextStatus();

            if (decidingMove.toStatus() != application.status()
                    || target != application.status()) {
                // THE CASE IS NOT WHERE THE DECIDING REVIEW LEFT IT.
                //
                // The deciding review says "APPROVE from PENDING_CHECKER", and the
                // trail says that landed it in ACCEPTED — but the case is in
                // ABANDONED. Something else moved it, and the outcome the reviews
                // produced is no longer the outcome the case is in.
                return new VerdictOutcome(Optional.empty(),
                        Optional.of(new WorkflowExceptions.IllegalTransition(
                                application.status().value())));
            }

            // ------------------------------------------------------------------
            // NOW THE VERDICT IS WRITTEN.
            //
            // THE CASE'S STATUS MOVED WHEN THE REVIEW HAPPENED — NOT HERE.
            //
            // This is the shape workflow.md §6.4 and §6.5 describe, and it is the
            // shape that 9.1 got wrong:
            //
            //   §6.4  MAKER approve  → writes case_reviews + case_status_history,
            //                           and moves the case to PENDING_CHECKER.
            //   §6.5  CHECKER approve → writes case_reviews + final_verdicts,
            //                           and moves the case to ACCEPTED.
            //
            // So the ACT that moves the case is the REVIEW, and the verdict is the
            // OUTCOME that the reviews produced. 9.1 had the verdict service move the
            // case and the review service record nothing but a row — which meant a
            // maker's approval left the case in the maker queue, and the checker was
            // invited to review a case that was still waiting for a maker. The
            // workflow could not progress past its first queue, and every test was
            // green because none of them asked whether it could (D119).
            //
            // So the verdict does not move the case. It RECORDS the outcome that the
            // reviews on the case already produced, and it refuses a verdict that
            // disagrees with them.
            //
            // ------------------------------------------------------------------
            // THE ROUND IS THE CASE'S CORRECTION COUNT, PLUS ONE.
            //
            // A case with no corrections is in round 1; a case that has been corrected
            // once is in round 2. PRD §9.2 rule 6 says the previous verdict stays in
            // history and is superseded only when a new one is produced — so the second
            // verdict is a SECOND ROW in a later round, and the first row is never
            // touched.
            //
            // The count is read from the correction rows rather than from a stored
            // counter, because a counter that drifts from the rows it counts would put
            // two verdicts in one round or skip a round, and either of those loses a
            // decision from the history.
            //
            // The round was computed at the top of this method, by the same read, and it
            // is computed ONCE — a round that could differ between the check and the
            // insert would let two verdicts land in the same round.
            // ------------------------------------------------------------------
            Optional<UUID> verdictId = repository.insertVerdict(
                    clientId,
                    applicationId,
                    verdict,
                    source,
                    makerId,
                    checkerId,
                    reasonCode,
                    decided,
                    round);

            if (verdictId.isEmpty()) {
                // THE UNIQUE CONSTRAINT REFUSED THE VERDICT — A CONCURRENT DECISION WON.
                //
                // The conflict was handled in the statement, so the transaction is still
                // usable, and this read finds the winner's verdict.
                //
                // AND THE REFUSAL IS A CONFLICT, NOT A STATE-ERROR. The case was not in
                // a state that forbids a verdict — it was decided by somebody else a
                // moment earlier, and this caller lost the race. That is a 409, and the
                // remedy is to read the winner's verdict rather than to try a different
                // action.
                return new VerdictOutcome(repository.findVerdict(applicationId),
                        Optional.of(new WorkflowExceptions.StaleWrite()));
            }

            // ------------------------------------------------------------------
            // THE ACCEPTANCE EVENT, AND ONLY FOR AN ACCEPTANCE.
            //
            // THIS IS WHERE THE BANK IS TOLD. A webhook that fires when the customer
            // submits, or when a maker reviews, or when a checker REFUSES, tells the
            // bank something it did not ask to be told — and a bank that receives an
            // acceptance-shaped event for a refused case will provision an account for
            // a customer who was refused. So the event is written on one condition:
            // the verdict is APPROVE.
            //
            // AND THE EVENT IS WRITTEN INSIDE THIS TRANSACTION, ON THE SAME POOL, SO
            // THAT THE VERDICT AND THE EVENT COMMIT TOGETHER OR NOT AT ALL. A webhook
            // that is published after the acceptance commits has a window in which the
            // bank has accepted a customer it was never told about; a webhook published
            // before the acceptance commits has a window in which it was told about an
            // acceptance that then rolled back. The outbox pattern exists precisely so
            // that neither window exists.
            //
            // AND A FAILURE TO WRITE THE EVENT DOES NOT FAIL THE ACCEPTANCE.
            //
            // The customer's case has been decided by two humans; refusing to record it
            // because a notification could not be queued would be a decision that
            // rewards a broken downstream for corrupting an upstream. So the write is
            // guarded, the failure is logged, and the acceptance stands. The bank finds
            // out from the delivery log that the event was not published, and can
            // recover from the case it can still see.
            // ------------------------------------------------------------------
            FinalVerdict recorded = new FinalVerdict(
                    verdictId.get(),
                    clientId,
                    applicationId,
                    verdict,
                    source,
                    makerId,
                    checkerId,
                    reasonCode,
                    decided,
                    round);

            if (verdict == KycApplication.Verdict.APPROVE) {
                publishAcceptance(clientId, application, recorded, round, reasonCode, decided);
            }

            return new VerdictOutcome(Optional.of(recorded), Optional.empty());
        });

        if (outcome.refusal().isPresent()) {
            throw outcome.refusal().get();
        }

        return outcome;
    }

    /**
     * Publishes the acceptance event for a case that has just been accepted.
     *
     * <p><strong>A FAILURE HERE IS LOGGED AND SWALLOWED, AND THAT IS THE WHOLE POINT.</strong>
     * The customer's case has been decided by two humans, and the verdict row is written.
     * If the outbox insert fails, the transaction would roll back — and the case would
     * be un-accepted, because a notification could not be queued. That is a decision
     * that rewards a broken downstream for corrupting an upstream: the bank's webhook
     * queue being full would un-decide a case that two reviewers reached by hand.
     *
     * <p>So the failure is caught, logged, and the acceptance stands. The bank can see
     * the missing event in the delivery log, and a human can republish it — which is a
     * recoverable position. A case that reverted to {@code PENDING_CHECKER} because a
     * row could not be inserted is not recoverable by anybody.
     *
     * <p><strong>AND THE CORRELATION ID FALLS BACK TO THE EVENT ID.</strong> The
     * ambient correlation id is a tracing label and is not always a UUID, and the
     * outbox's column is {@code uuid NOT NULL}. The event id is a UUID, it is the
     * idempotency key, and it is the one identifier guaranteed to exist.
     *
     * @param clientId      the tenant
     * @param application   the case
     * @param recorded      the verdict that was written
     * @param round         the case's correction round
     * @param reasonCode    the reason code, or null
     * @param decided       when the acceptance happened
     */
    private void publishAcceptance(UUID clientId,
            KycApplication application,
            FinalVerdict recorded,
            int round,
            ReasonCode reasonCode,
            Instant decided) {

        try {
            UUID eventId = AcceptedEventWriter.eventIdFor(application.id(), round);

            UUID correlationId = WorkflowOutboxWriter.correlationIdFor(
                    com.ekyc.api.common.CorrelationIdHolder.getOrCreate(), eventId);

            Map<String, Object> stepData = payloadBuilder.stepData(application.sessionId());

            List<String> completedSteps = payloadBuilder.completedStepNames(
                    application.sessionId());

            acceptedEventWriter.write(
                    clientId,
                    application.id(),
                    application.sessionId(),
                    round,
                    recorded.checkerId(),
                    decided,
                    reasonCode == null ? null : reasonCode.code(),
                    application.customerReference(),
                    application.branchCode(),
                    application.branchDistrict(),
                    application.branchThana(),
                    completedSteps,
                    stepData,
                    correlationId);

        } catch (RuntimeException exception) {
            // THE ACCEPTANCE STANDS. See the method's javadoc.
            log.error("The acceptance event for case {} could not be written. The "
                    + "acceptance is recorded; the bank will not have been told.",
                    application.id(), exception);
        }
    }

    /**
     * The review that decided the case.
     *
     * <p><strong>THE LAST DECIDING REVIEW WINS.</strong> The reviews are read oldest
     * first, and a case can carry more than one review that approves or rejects — a maker
     * who approves and a checker who rejects is a real trail, and the checker's rejection
     * is the case's outcome. So the deciding review is the LAST one that carried a
     * decision, not the first.
     *
     * <p><strong>AND A REVIEW THAT DID NOT DECIDE IS NOT A DECIDING REVIEW.</strong> A
     * {@code REQUEST_INFO}, a {@code REFER} and an {@code ESCALATE} are acts that leave the
     * case where it is; none of them produces an outcome, so none of them can decide one.
     *
     * @param reviews the case's reviews, oldest first
     * @return the deciding review, or null if none of them decided
     */
    private CaseReview decidingReview(List<CaseReview> reviews) {
        CaseReview deciding = null;

        for (CaseReview review : reviews) {
            if (review.action() == KycApplication.ReviewAction.APPROVE
                    || review.action() == KycApplication.ReviewAction.REJECT) {
                deciding = review;
            }
        }

        return deciding;
    }

    /**
     * The move the deciding review made.
     *
     * <p><strong>THE TRAIL IS THE EVIDENCE, AND THE TRAIL IS READ.</strong> A deciding
     * review moves the case, and the move is written to the status history with the
     * reviewer as its actor. So the deciding review's move is the trail's last transition
     * made BY THAT REVIEWER.
     *
     * <p><strong>AND IT IS THE REVIEWER'S MOVE, NOT THE TRAIL'S LAST MOVE.</strong> A
     * reviewer who acts more than once has more than one move, and only the move that
     * goes with the deciding review is the one the verdict is about. The trail's last
     * transition may belong to somebody else entirely — a correction, a platform
     * intervention — and asking about that would be asking about a different act.
     *
     * @param applicationId  the case
     * @param decidingReview the review that decided the case
     * @return the move the deciding review made, or null if the trail does not have one
     */
    private CaseStatusTransition decidingMove(UUID applicationId,
            CaseReview decidingReview) {

        List<CaseStatusTransition> transitions =
                repository.findTransitions(applicationId);

        CaseStatusTransition move = null;

        for (CaseStatusTransition transition : transitions) {
            if (decidingReview.reviewerId().equals(transition.actorId())) {
                move = transition;
            }
        }

        return move;
    }

    /**
     * The staff role a reviewer's queue maps to.
     *
     * <p><strong>THIS IS THE ONE PLACE THE QUEUE VOCABULARY MEETS THE STAFF
     * VOCABULARY.</strong> A review records the QUEUE the reviewer acted in, and the
     * transition table's role axis is the tenant's STAFF role. The mapping is by name
     * rather than by ordinal, so reordering either enum cannot silently move a case to
     * the wrong queue.
     *
     * <p><strong>AND THE MAPPING ITSELF LIVES IN THE TABLE, NOT HERE.</strong> This method
     * and {@link ReviewService}'s twin used to carry a private copy each. The table is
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
     * The decision source a case's reviews imply.
     *
     * <p><strong>THE SOURCE IS DERIVED FROM THE REVIEWS, NOT CHOSEN BY THE CALLER.</strong>
     * A caller that named the source could name a FOUR_EYES verdict for a case with one
     * review — and the verdict would then claim a second pair of eyes it did not have. The
     * source is a fact about what happened, so it is read from what happened.
     *
     * <p><strong>AND A HUMAN VERDICT IS ALWAYS FOUR_EYES.</strong> The verdict is written
     * by the checker's decision (workflow.md §6.5), and by the time it is written the maker
     * has approved and the checker has decided — so both parties are named and the source
     * is {@code FOUR_EYES}. The single-party sources are the vocabulary's other entries,
     * not the shape a human decision takes under the current corpus.
     *
     * @param application the case
     * @param reviews     the reviews
     * @return the decision source
     */
    private KycApplication.DecisionSource requestedSource(KycApplication application,
            List<CaseReview> reviews) {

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
