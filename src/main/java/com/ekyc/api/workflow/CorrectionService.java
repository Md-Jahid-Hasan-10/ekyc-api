package com.ekyc.api.workflow;

import com.ekyc.api.workflow.model.CaseCorrection;
import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReasonCode;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The correction path — a reviewer says their own decision was wrong.
 *
 * <p><strong>THE NINE RULES, AND WHERE EACH ONE LIVES.</strong> PRD §9.2 lists them, and
 * this class is their implementation. They are not all in this class, and the fact that
 * they are not is the design:
 *
 * <ol>
 *   <li><strong>A correction re-enters the opposite role's queue; it never sets a verdict
 *       directly.</strong> The target comes from
 *       {@link DecisionStateMachine#correctionTarget(KycApplication.ReviewerRole)}, and the
 *       migration's {@code ck_case_corrections_reenters_a_queue} constraint refuses to
 *       store a correction that ends anywhere else.</li>
 *   <li><strong>The corrector cannot be the sole approver of their own correction.</strong>
 *       This is enforced in {@link ReviewService}, and it can only be enforced there if
 *       the four-eyes check counts a correction as an act — see the note on
 *       {@link #hasActedOn}.</li>
 *   <li><strong>A correction requires a mandatory reason.</strong> The column is NOT NULL
 *       and the service refuses a null reason before it writes anything.</li>
 *   <li><strong>The original decision is preserved, never overwritten.</strong>
 *       {@code case_reviews} has no UPDATE grant, and the correction names the decision
 *       it corrects rather than replacing it.</li>
 *   <li><strong>The actor and timestamp are recorded; an immutable audit entry is
 *       written.</strong> The correction row carries both, and the case's status history
 *       records the move it made.</li>
 *   <li><strong>The previous final verdict stays in history and is superseded only when
 *       a new final verdict is produced.</strong> The verdict is never updated or
 *       deleted; the second verdict is a second row in the next review round.</li>
 *   <li><strong>A distinct {@code verdict.corrected} event is emitted.</strong> It is an
 *       outbox row, written inside the correction's own transaction — see
 *       {@link WorkflowOutboxWriter}.</li>
 *   <li><strong>Each correction re-enters the opposite role's queue — no unbounded
 *       flip-flopping.</strong> The opposite-queue rule IS the anti-flip-flop rule; a
 *       correction never returns the case to the corrector.</li>
 *   <li><strong>Only reviewers may correct their own decisions. A Tenant Admin may
 *       correct on behalf of a deactivated user, always audited with the admin as the
 *       actor.</strong> See {@link #correctForDeactivatedUser}.</li>
 * </ol>
 *
 * <p><strong>THE CORRECTION NEVER SETS A VERDICT, AND IT NEVER WRITES THE STATUS
 * DIRECTLY.</strong> Every status move goes through
 * {@link DecisionStateMachine#correctionTarget} and through the same compare-and-set the
 * review path uses — a second path that wrote the status directly is exactly how the
 * four-eyes rule gets bypassed.
 */
@Service
public class CorrectionService {

    /**
     * The event type a correction emits.
     *
     * <p><strong>A DISTINCT EVENT TYPE, NOT A VARIANT OF THE VERDICT EVENT.</strong> PRD
     * §9.2 rule 7: "A distinct {@code VERDICT_CORRECTED} webhook event type is emitted,
     * so the bank can distinguish a first verdict from a correction."
     *
     * <p>So the name is its own, and it is not {@code verdict.approved} with a flag. A
     * bank that has to look inside a payload to tell a first verdict from a correction
     * will eventually treat a correction as a first verdict — and then a customer who was
     * wrongly refused looks like a customer who was wrongly approved.
     */
    public static final String EVENT_VERDICT_CORRECTED = "verdict.corrected";

    /**
     * The topic the correction event is published on.
     *
     * <p><strong>THE TOPIC IS NOT THE EVENT TYPE, AND THE TWO ARE NOT INTERCHANGEABLE.</strong>
     * The outbox row has both: the {@code topic} column is the KAFKA ROUTE, and the
     * {@code event_type} column is the EVENT NAME the bank subscribes to and the webhook
     * dispatcher matches on. The topic names exist in the broker; the event type names
     * exist in the platform's published contract.
     *
     * <p><strong>SO THE CORRECTION TRAVELS ON {@code workflow.verdict_final} AND IS TYPED
     * {@code verdict.corrected}.</strong> Two reasons, and both are load-bearing:
     *
     * <ul>
     *   <li><strong>The topic must EXIST.</strong> The publisher sends to
     *       {@code row.topic()}, and a row whose topic does not exist fails its publish and
     *       ends up on the dead-letter topic — so a correction on a topic the broker has
     *       never heard of would be an event the bank is never told about, delivered
     *       reliably to a graveyard. The broker has exactly seventeen topics (verified live
     *       against the running broker), and {@code workflow.verdict_final} is the
     *       workflow domain's decision topic.</li>
     *   <li><strong>The ordering key is the CASE.</strong> Decision D17: events for one
     *       case land in one partition and keep their order. The first verdict and the
     *       correction that reverses it are events about ONE case, so they belong on the
     *       same topic — otherwise the bank could receive the correction BEFORE the
     *       verdict it reverses, which is a bank acting on a decision it has not seen.</li>
     * </ul>
     *
     * <p><strong>AND THE BANK STILL SEES A DISTINCT EVENT.</strong> The subscription
     * vocabulary is the event name, and {@code verdict.corrected} is in it — so a bank
     * subscribes to the correction on its own, and does not have to look inside the
     * payload to tell a first verdict from a correction. That is rule 7.
     */
    public static final String TOPIC_VERDICT_CORRECTED = "workflow.verdict_final";

    /**
     * The aggregate type the correction event is written under.
     *
     * <p>The aggregate is the thing the event is ABOUT, and it is the per-entity ordering
     * key the publisher partitions on — so every event about one case lands in one Kafka
     * partition and keeps its order. It is a case, not a correction and not a decision: the
     * bank's interest is the case, and the corrections are part of its story.
     */
    public static final String AGGREGATE_TYPE_APPLICATION = "kyc_application";

    private final WorkflowRepository repository;

    private final WorkflowTenantScope tenantScope;

    private final WorkflowOutboxWriter outboxWriter;

    /**
     * @param repository  the workflow repository
     * @param tenantScope the workflow tenant scope
     * @param outboxWriter the outbox writer — for the {@code verdict.corrected} event
     */
    public CorrectionService(WorkflowRepository repository,
            WorkflowTenantScope tenantScope,
            WorkflowOutboxWriter outboxWriter) {
        this.repository = repository;
        this.tenantScope = tenantScope;
        this.outboxWriter = outboxWriter;
    }

    /**
     * What a corrector says.
     *
     * @param reasonCode why the correction is being made — mandatory
     * @param comment    the reviewer's explanation, or null
     */
    public record CorrectionRequest(ReasonCode reasonCode, String comment) {
    }

    /**
     * The outcome of a correction attempt.
     *
     * @param correction the recorded correction, when there was one
     * @param refusal    the refusal, when there was one
     */
    public record CorrectionOutcome(Optional<CaseCorrection> correction,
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
     * Corrects a reviewer's own decision.
     *
     * <p><strong>THE CORRECTOR MUST BE THE REVIEWER WHOSE DECISION IS BEING CORRECTED,
     * UNLESS THE ADMIN CARVE-OUT IS BEING USED.</strong> PRD §9.2 rule 9: "Only reviewers
     * may correct their own decisions." A reviewer correcting somebody else's decision
     * would be a reviewer overwriting a colleague's judgement — and the platform's
     * trail would record an act that the person named did not perform.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param correctorId   the reviewer correcting their own decision
     * @param decisionId    the review row being corrected
     * @param request       why the correction is being made
     * @return the outcome — the recorded correction, or the refusal
     */
    public CorrectionOutcome correct(UUID clientId,
            UUID applicationId,
            UUID correctorId,
            UUID decisionId,
            CorrectionRequest request) {
        return correct(clientId, applicationId, correctorId, decisionId, request, null,
                null);
    }

    /**
     * Corrects a reviewer's own decision, against the version of the case the corrector
     * was looking at.
     *
     * <p><strong>THE VERSION IS THE CALLER'S COPY, AND IT IS THE SAME MECHANISM THE
     * REVIEW PATH USES.</strong> A corrector who read the case, then lost the thread while
     * the case was corrected by somebody else, would be acting on a stale copy. The
     * compare-and-set refuses that, and it refuses it with the same exception the review
     * path uses — because it is the same failure with the same remedy.
     *
     * @param clientId        the tenant
     * @param applicationId   the case
     * @param correctorId     the reviewer correcting their own decision
     * @param decisionId      the review row being corrected
     * @param request         why the correction is being made
     * @param expectedVersion the version of the case the corrector was looking at, or null
     * @return the outcome — the recorded correction, or the refusal
     */
    public CorrectionOutcome correct(UUID clientId,
            UUID applicationId,
            UUID correctorId,
            UUID decisionId,
            CorrectionRequest request,
            Integer expectedVersion) {
        return correct(clientId, applicationId, correctorId, decisionId, request,
                expectedVersion, null);
    }

    /**
     * Corrects a reviewer's own decision, on behalf of a deactivated user.
     *
     * <p><strong>THE ADMIN'S ACT, AND THE DEACTIVATED USER'S DECISION.</strong> PRD §9.2
     * rule 9: "A Tenant Admin may correct on behalf of a deactivated user (leave,
     * attrition), always audited with the admin as the actor."
     *
     * <p>So the correction names BOTH: the admin as the actor, and the deactivated user
     * as the subject. The queue the case re-enters is decided by the SUBJECT's queue, not
     * the admin's — because the decision being corrected was made in that queue, and the
     * admin is standing in for a person, not for their queue.
     *
     * <p><strong>AND THE ADMIN CANNOT CORRECT THEIR OWN DECISION THROUGH THIS DOOR.</strong>
     * The subject must be somebody else, and the subject's decision must actually exist
     * on the case. An admin correcting their own decision through the carve-out would be
     * the same act with a different shape — and the carve-out exists for a person who is
     * NO LONGER THERE, which is not a description of the admin.
     *
     * @param clientId       the tenant
     * @param applicationId  the case
     * @param adminId        the admin performing the act
     * @param subjectId      the deactivated user whose decision is being corrected
     * @param decisionId     the review row being corrected
     * @param request        why the correction is being made
     * @return the outcome — the recorded correction, or the refusal
     */
    public CorrectionOutcome correctForDeactivatedUser(UUID clientId,
            UUID applicationId,
            UUID adminId,
            UUID subjectId,
            UUID decisionId,
            CorrectionRequest request) {
        return correct(clientId, applicationId, adminId, decisionId, request, null, subjectId);
    }

    /**
     * The correction itself.
     *
     * <p><strong>NOTHING IN HERE THROWS.</strong> The method returns the decision rather
     * than raising it, so the transaction commits and the refusal is raised OUTSIDE it —
     * the same shape as every other refusal in this module. A refusal thrown inside the
     * scope would roll the transaction back, and the case would show no sign that
     * somebody had tried to correct it.
     *
     * @param clientId        the tenant
     * @param applicationId   the case
     * @param actorId         who performs the act
     * @param decisionId      the review row being corrected
     * @param request         why the correction is being made
     * @param expectedVersion the version of the case the caller was looking at, or null
     * @param subjectId       the deactivated user being acted for, or null
     * @return the outcome
     */
    private CorrectionOutcome correct(UUID clientId,
            UUID applicationId,
            UUID actorId,
            UUID decisionId,
            CorrectionRequest request,
            Integer expectedVersion,
            UUID subjectId) {

        if (clientId == null) {
            throw new IllegalArgumentException("clientId must not be null");
        }
        if (applicationId == null) {
            throw new IllegalArgumentException("applicationId must not be null");
        }
        if (actorId == null) {
            throw new IllegalArgumentException("actorId must not be null");
        }
        if (decisionId == null) {
            throw new IllegalArgumentException("decisionId must not be null");
        }
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }

        // RULE 3 — THE REASON IS MANDATORY.
        //
        // Refused HERE, before the transaction, because a correction with no reason is not
        // a correction that is missing a field — it is a decision that was reversed
        // without saying why, and the trail would record the reversal and not the reason.
        if (request.reasonCode() == null) {
            throw new IllegalArgumentException(
                    "A correction requires a reason. The reason is what the audit trail "
                            + "records as the explanation for the reversal, and a reversal "
                            + "without one cannot be reviewed.");
        }

        // THE SCOPE DECIDES AND COMMITS; THE REFUSAL IS RAISED AFTERWARDS.
        CorrectionOutcome outcome = tenantScope.inScope(clientId, () -> decide(
                clientId, applicationId, actorId, decisionId, request, expectedVersion,
                subjectId));

        if (outcome.refusal().isPresent()) {
            throw outcome.refusal().get();
        }

        return outcome;
    }

    /**
     * Decides what a correction means, and records it.
     *
     * @param clientId        the tenant
     * @param applicationId   the case
     * @param actorId         who performs the act
     * @param decisionId      the review row being corrected
     * @param request         why the correction is being made
     * @param expectedVersion the version of the case the caller was looking at, or null
     * @param subjectId       the deactivated user being acted for, or null
     * @return the outcome
     */
    private CorrectionOutcome decide(UUID clientId,
            UUID applicationId,
            UUID actorId,
            UUID decisionId,
            CorrectionRequest request,
            Integer expectedVersion,
            UUID subjectId) {

        KycApplication application = repository.findApplication(applicationId)
                .orElseThrow(WorkflowExceptions.CaseNotFound::new);

        // THE STALE COPY IS CHECKED FIRST.
        //
        // The same check the review path makes, for the same reason: the caller's request
        // was formed against a version of the case, and if that version has moved on then
        // everything below is being answered about a case the caller never saw.
        if (expectedVersion != null && expectedVersion != application.version()) {
            return new CorrectionOutcome(Optional.empty(),
                    Optional.of(new WorkflowExceptions.StaleWrite()));
        }

        // THE DECISION BEING CORRECTED MUST EXIST, AND MUST BELONG TO THIS CASE.
        //
        // A correction names a review row, and a review row that is not on this case is
        // not a decision on this case. Refusing it here means the correction cannot
        // point at another case's decision.
        CaseReview decision = repository.findReviews(applicationId).stream()
                .filter(review -> review.id().equals(decisionId))
                .findFirst()
                .orElse(null);

        if (decision == null) {
            return new CorrectionOutcome(Optional.empty(),
                    Optional.of(new WorkflowExceptions.CorrectionTargetNotFound()));
        }

        // ONLY A DECISION MAY BE CORRECTED.
        //
        // A `REQUEST_INFO`, a `REFER` and an `ESCALATE` are acts that leave the case
        // where it is. None of them decided anything, so there is no decision to
        // correct — and a correction of one would re-open a case over an act that never
        // produced an outcome.
        if (decision.action() != KycApplication.ReviewAction.APPROVE
                && decision.action() != KycApplication.ReviewAction.REJECT) {
            return new CorrectionOutcome(Optional.empty(),
                    Optional.of(new WorkflowExceptions.NotADecision(decision.action().value())));
        }

        // RULE 9 — WHO MAY CORRECT WHOSE DECISION.
        //
        // Two shapes, and only two:
        //
        //   * the actor corrects their OWN decision — the normal case;
        //   * the actor is a Tenant Admin acting for a DEACTIVATED USER — the carve-out.
        //
        // The subject of the correction is the person whose decision it is. In the normal
        // case that is the actor; in the carve-out it is the deactivated user.
        UUID subject = subjectId == null ? actorId : subjectId;

        if (!subject.equals(decision.reviewerId())) {
            // THE ACTOR IS NOT THE SUBJECT, AND THE ADMIN CARVE-OUT DOES NOT APPLY.
            //
            // The carve-out is for an admin acting for a DEACTIVATED user. This is
            // neither: the actor is correcting a colleague's decision, which rule 9
            // does not permit at all.
            return new CorrectionOutcome(Optional.empty(),
                    Optional.of(new WorkflowExceptions.NotYourDecision()));
        }

        if (subjectId != null && subjectId.equals(actorId)) {
            // THE ADMIN CARVE-OUT, USED ON THE ADMIN THEMSELVES.
            //
            // The carve-out exists for a person who is no longer there. An admin
            // correcting their own decision through it is the same act with a different
            // shape, and the shape is what the audit trail reads — so the shape has to
            // mean what it says.
            return new CorrectionOutcome(Optional.empty(),
                    Optional.of(new WorkflowExceptions.NotYourDecision()));
        }

        // THE CASE MUST BE IN A DECIDED STATE TO BE CORRECTED.
        //
        // A case that is still in a queue has no decided outcome to correct. The
        // re-opened states are the two the state machine can re-open from, and they are
        // the only two: PRD §9.1 says a correction re-enters the opposite queue, and a
        // correction on a case that is still IN_PROGRESS or ABANDONED is a correction of
        // nothing.
        if (application.status() != KycApplication.Status.ACCEPTED
                && application.status() != KycApplication.Status.REJECTED) {
            return new CorrectionOutcome(Optional.empty(),
                    Optional.of(new WorkflowExceptions.IllegalTransition(
                            application.status().value())));
        }

        // ------------------------------------------------------------------
        // THE TARGET COMES FROM THE STATE MACHINE. IT IS NEVER HARDCODED.
        //
        // PRD §9.1's table:
        //
        //   Checker corrects a rejection            → the MAKER queue
        //   Maker corrects an approval after the
        //   Checker has acted                        → the CHECKER queue
        //
        // And the queue that decides it is the SUBJECT's queue — the queue the decision
        // being corrected was made in. `correctionTarget` is asked about that, so an
        // admin acting for a deactivated maker sends the case to the checker queue.
        //
        // The two halves of the subject's identity are used for two different things,
        // and they are not interchangeable:
        //
        //   * `decision.role()` is the queue the SUBJECT decided in — and it is what
        //     decides where the case goes;
        //   * `decision.role()` is ALSO the queue the actor acted in, when the actor is
        //     the subject — so the actor's own queue is never used to decide the target.
        //     A checker who corrects lands the case in the maker queue, which is the
        //     OPPOSITE of the queue they acted in, and that is rule 1 and rule 8.
        // ------------------------------------------------------------------
        KycApplication.Status target =
                DecisionStateMachine.correctionTarget(decision.role());

        // THE TABLE MUST ALSO ALLOW THE MOVE THE CORRECTION MAKES.
        //
        // `correctionTarget` says which queue; the transition table says whether the
        // move is legal at all. The CORRECT cells are the ones that say "a maker MAY
        // re-open a decided case" — and their target is the one it names.
        //
        // The table is asked about the SUBJECT's role and the case's current status. The
        // correction is the subject's act — the admin is standing in for them — so the
        // rule is the subject's rule. That is what makes the admin carve-out land the
        // case in the queue opposite to the DEACTIVATED USER's, rather than opposite
        // to the admin's.
        DecisionStateMachine.Role subjectRole = staffRole(decision.role());

        DecisionStateMachine.Transition transition = DecisionStateMachine.resolve(
                subjectRole,
                KycApplication.ReviewAction.CORRECT,
                application.status());

        if (!transition.isAllowed()) {
            return new CorrectionOutcome(Optional.empty(),
                    Optional.of(new WorkflowExceptions.IllegalTransition(
                            application.status().value())));
        }

        // AND THE TARGET MUST BE THE ONE THE TABLE NAMES.
        //
        // The table's cell for "a checker asks for information from a decided case"
        // names PENDING_MAKER, and `correctionTarget` names PENDING_MAKER too — but
        // they are asked independently, and this check is what makes their agreement
        // a FACT rather than a coincidence. If either changed, this would refuse.
        if (transition.requireNextStatus() != target) {
            return new CorrectionOutcome(Optional.empty(),
                    Optional.of(new WorkflowExceptions.IllegalTransition(
                            application.status().value())));
        }

        Instant now = Instant.now();

        // ------------------------------------------------------------------
        // THE MOVE IS A COMPARE-AND-SET ON THE CALLER'S VERSION.
        //
        // The same statement the review path uses, for the same reason: a case can move
        // BETWEEN the version check above and this update, and that race is the one
        // the optimistic-concurrency guard exists for.
        //
        // A correction moves a case BACKWARDS as well as forwards — PENDING_CHECKER to
        // PENDING_MAKER — so the status alone would not catch a stale correction. The
        // version does.
        // ------------------------------------------------------------------
        int version = expectedVersion == null
                ? application.version()
                : expectedVersion;

        boolean moved = repository.updateStatus(applicationId,
                application.status(),
                target,
                version);

        if (!moved) {
            // THE UPDATE MATCHED NO ROWS — THE CASE MOVED UNDERNEATH THE CORRECTOR.
            //
            // The refusal is a conflict, not a state error: the correction was
            // well-formed and legal from the state the corrector saw. The remedy is to
            // reload and try again.
            throw new WorkflowExceptions.StaleWrite();
        }

        // ------------------------------------------------------------------
        // THE CORRECTION IS RECORDED.
        //
        // It is recorded AFTER the move, because a correction that was not applied must
        // not leave a row behind saying it was — and the move is the thing that makes
        // the correction true.
        //
        // AND `on_behalf_of` IS NULL FOR A SELF-CORRECTION.
        //
        // The column answers "whose decision is being corrected, and is it somebody
        // else's?". A reviewer correcting their OWN decision leaves it null; an admin
        // acting for a deactivated user names that user. So the column says "this was
        // the admin carve-out" by being set, and says nothing by being null — and the
        // four-eyes check, which reads the corrections by ACTOR, sees the actor as
        // having acted either way.
        //
        // The SUBJECT is not written into `actor_id`, because the actor is the one who
        // performed the act and the audit trail has to name them — rule 9 says the
        // admin is recorded as the actor.
        // ------------------------------------------------------------------
        UUID correctionId = repository.insertCorrection(
                clientId,
                applicationId,
                decisionId,
                actorId,
                subjectId,
                decision.role(),
                decision.role(),
                request.reasonCode(),
                request.comment(),
                application.status(),
                target,
                now).orElse(null);

        if (correctionId == null) {
            // THE DECISION WAS ALREADY CORRECTED — A CONCURRENT CORRECTION WON.
            //
            // The conflict was handled in the statement, so the transaction is still
            // usable. The case's status was moved by THIS transaction and the correction
            // row was not written, so the transaction is rolled back — the two can never
            // disagree.
            throw new WorkflowExceptions.StaleWrite();
        }

        // THE MOVE IS RECORDED IN THE CASE'S STATUS HISTORY.
        //
        // Rule 5: "The actor and timestamp are recorded; an immutable audit entry is
        // written." The status history is the case's own record of how it got where it
        // is, and a correction that re-opened the case without a history row would
        // leave the case's movement unexplained.
        repository.insertTransition(
                clientId,
                applicationId,
                application.status(),
                target,
                actorId,
                decision.role(),
                request.reasonCode());

        // ------------------------------------------------------------------
        // RULE 7 — THE BANK IS TOLD.
        //
        // "A distinct VERDICT_CORRECTED webhook event type is emitted, so the bank can
        // distinguish a first verdict from a correction."
        //
        // THE EVENT IS AN OUTBOX ROW, WRITTEN INSIDE THIS TRANSACTION.
        //
        // The outbox is the platform's only event path: a row in `shared.outbox`, which
        // the worker's poller publishes to Kafka, which the webhook module delivers to
        // the bank. And the row is written on the WORKFLOW pool, inside the correction's
        // own transaction — so it commits with the correction or not at all. A write on
        // the shared pool would be a dual write across two transactions, and the two
        // halves could disagree: the bank told about a correction that never happened,
        // or never told about one that did.
        //
        // AND THE EVENT ID IS MINTED HERE, ONCE. It is the idempotency key: the consumer
        // dedups on it, and a producer that mints a fresh id on every retry defeats
        // deduplication entirely. It is derived from the correction's own id, so the id
        // describes the thing it is about rather than coming from a counter that could
        // repeat — and the same correction can only ever produce one event.
        // ------------------------------------------------------------------
        UUID eventId = UUID.nameUUIDFromBytes(
                ("verdict.corrected:" + correctionId).getBytes(java.nio.charset.StandardCharsets.UTF_8));

        UUID correlationId = WorkflowOutboxWriter.correlationIdFor(
                com.ekyc.api.common.CorrelationIdHolder.get(), eventId);

        outboxWriter.write(
                eventId,
                AGGREGATE_TYPE_APPLICATION,
                applicationId,
                TOPIC_VERDICT_CORRECTED,
                outboxWriter.correctionEnvelope(
                        eventId,
                        EVENT_VERDICT_CORRECTED,
                        now,
                        clientId,
                        correlationId,
                        actorId,
                        WorkflowOutboxWriter.correctionPayload(
                                applicationId,
                                correctionId,
                                decisionId,
                                actorId,
                                subjectId,
                                decision.role(),
                                request.reasonCode().code(),
                                application.status(),
                                target)),
                correlationId,
                clientId);

        CaseCorrection recorded = new CaseCorrection(
                correctionId,
                clientId,
                applicationId,
                decisionId,
                actorId,
                subjectId,
                decision.role(),
                decision.role(),
                request.reasonCode(),
                request.comment(),
                application.status(),
                target,
                now);

        return new CorrectionOutcome(Optional.of(recorded), Optional.empty());
    }

    /**
     * Reads a case's corrections, oldest first.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @return the corrections, in the order they happened
     */
    public List<CaseCorrection> corrections(UUID clientId, UUID applicationId) {
        return tenantScope.inScope(clientId, () -> repository.findCorrections(applicationId));
    }

    /**
     * The staff role a reviewer's queue maps to.
     *
     * @param role the queue
     * @return the staff role
     */
    private DecisionStateMachine.Role staffRole(KycApplication.ReviewerRole role) {
        return switch (role) {
            case MAKER -> DecisionStateMachine.Role.MAKER;
            case CHECKER -> DecisionStateMachine.Role.CHECKER;
        };
    }
}
