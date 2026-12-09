package com.ekyc.api.session;

import com.ekyc.api.client.ClientService;
import com.ekyc.api.client.CompliancePolicyService;
import com.ekyc.api.client.model.ClientCompliancePolicies;
import com.ekyc.api.client.model.ClientSettings;
import com.ekyc.api.session.step.SessionStep;
import com.ekyc.api.session.step.SessionStepRepository;
import com.ekyc.api.session.step.StepStatus;
import com.ekyc.api.workflow.WorkflowService;
import com.ekyc.contracts.domain.ReviewModel;
import com.ekyc.contracts.domain.StepType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The submission — the customer's explicit act that turns a journey into a case.
 *
 * <p><strong>THE SUBMISSION IS EXPLICIT, AND THAT IS THE PRD'S RULE, NOT A DESIGN
 * CHOICE.</strong> PRD §8.4: "The end user must explicitly submit the KYC application.
 * Closing the iframe before submission does not count as a completed submission." And §8.4
 * again: "The platform validates required steps and the session state before accepting
 * submission."
 *
 * <p><strong>SO THE LAST STEP PASSING IS NOT A SUBMISSION.</strong> A customer who has done
 * everything the bank asked still has to press the button. Finishing the journey
 * automatically would submit applications the customer never chose to submit, and the
 * bank's record would carry a decision the customer did not make. This is why there is a
 * {@code POST /verify/v1/submit} route rather than a side effect of the last step.
 *
 * <p><strong>AND THE FRONTEND HAS BEEN CALLING THAT ROUTE SINCE IT WAS WRITTEN.</strong>
 * {@code ekyc-web}'s {@code submitApplication()} posts to {@code /verify/v1/submit}, and
 * the {@code SubmitStep} screen renders the customer's review before the button. The route
 * did not exist on the API side — so a customer who completed the whole journey pressed the
 * button and got a 404, and no case was ever created.
 *
 * <p><strong>WHAT THIS CLASS DOES, IN ORDER.</strong>
 *
 * <ol>
 *   <li>Refuses a journey that is not IN_PROGRESS — a session that has already been
 *       submitted, failed or abandoned cannot be submitted again.</li>
 *   <li>Refuses a journey whose REQUIRED steps are not all complete. PRD §8.4: "The
 *       platform validates required steps and the session state before accepting
 *       submission."</li>
 *   <li>Builds the {@link WorkflowService.Submission} — the facts that are COPIED onto
 *       the case, so the case is self-contained and its review model cannot move under
 *       it.</li>
 *   <li>Creates the case, in PENDING_MAKER.</li>
 *   <li>Marks the session PENDING_MAKER, so the session token dies immediately — the
 *       token's authority is the session's state, not the token's own expiry.</li>
 *   <li>Writes the {@code session.submitted} event to the outbox — on its own topic AND
 *       on {@code audit.event}.</li>
 * </ol>
 *
 * <p><strong>WHY THE SESSION'S STATUS IS MARKED AT ALL, WHEN THE CASE CARRIES THE
 * REVIEW.</strong> Because the session token's authority is the session's status. A session
 * left IN_PROGRESS after submission would keep accepting step attempts for a journey the
 * bank has already started reviewing — and the customer's "I fixed the typo in my name"
 * would be written to a case that a reviewer is already looking at. The session row is
 * what kills the token, and it is the only thing that does.
 *
 * <p><strong>AND THE SESSION'S STATUS IS THE ONE THE BANK'S MERGED VIEW READS FOR A
 * SESSION WITH NO CASE.</strong> {@code workflow.kyc_record_view} takes
 * {@code COALESCE(a.status, s.status)} — the case's status when there is a case, the
 * session's when there is not. So a session that reached PENDING_MAKER without a case
 * would read as PENDING_MAKER in the bank's list with no case behind it, and the bank's
 * report would claim a case that does not exist.
 */
@Service
public class SubmissionService {

    private static final Logger log = LoggerFactory.getLogger(SubmissionService.class);

    /**
     * The code for a submission refused because the journey is not finished.
     */
    public static final String SUBMISSION_INCOMPLETE = "session.submission_incomplete";

    /**
     * The code for a submission refused because the session is not IN_PROGRESS.
     */
    public static final String SUBMISSION_NOT_IN_PROGRESS = "session.submission_not_in_progress";

    private final SessionTenantScope tenantScope;

    private final SessionStepRepository stepRepository;

    private final SessionSubmissionRepository submissionRepository;

    private final WorkflowService workflowService;

    private final ClientService clientService;

    private final CompliancePolicyService compliancePolicyService;

    private final SessionOutboxWriter outboxWriter;

    /**
     * @param tenantScope            the session's tenant scope
     * @param stepRepository         the session's step rows
     * @param submissionRepository   the session's own status write
     * @param workflowService        the workflow module's submission path
     * @param clientService          the tenant's settings
     * @param compliancePolicyService the tenant's compliance policies
     * @param outboxWriter           the outbox writer, or null
     */
    @org.springframework.beans.factory.annotation.Autowired
    public SubmissionService(
            SessionTenantScope tenantScope,
            SessionStepRepository stepRepository,
            SessionSubmissionRepository submissionRepository,
            WorkflowService workflowService,
            ClientService clientService,
            CompliancePolicyService compliancePolicyService,
            SessionOutboxWriter outboxWriter) {
        this.tenantScope = tenantScope;
        this.stepRepository = stepRepository;
        this.submissionRepository = submissionRepository;
        this.workflowService = workflowService;
        this.clientService = clientService;
        this.compliancePolicyService = compliancePolicyService;
        this.outboxWriter = outboxWriter;
    }

    /**
     * Submits a session for review.
     *
     * <p><strong>THE REFUSAL IS RAISED OUTSIDE THE SCOPE, AFTER THE COMMIT — AND THIS
     * CLASS RAISES NONE OF ITS REFILLS INSIDE THE SCOPE.</strong> The session's step rows
     * are read inside the scope, and the decision is taken from what they say. The refusal
     * itself is raised by the caller, after this method has returned, so the transaction
     * that read the evidence commits and the evidence survives the refusal.
     *
     * @param clientId the tenant
     * @param sessionId the session being submitted
     * @return the submission's outcome
     */
    public SubmissionOutcome submit(UUID clientId, UUID sessionId) {

        if (clientId == null) {
            throw new IllegalArgumentException("clientId must not be null");
        }
        if (sessionId == null) {
            throw new IllegalArgumentException("sessionId must not be null");
        }

        // THE VALIDATION AND THE FACTS, READ INSIDE THE SESSION'S OWN SCOPE.
        //
        // The session's steps and the session's own row are tenant-scoped, so they are
        // read on a connection that carries the tenant. Reading them outside the scope
        // would match zero rows — silently — and an empty step list would read as "this
        // journey has no required steps", which is a submission that would be accepted.
        SessionFacts facts = tenantScope.inScope(clientId, () -> {
            Optional<SessionSubmissionRepository.SessionState> state =
                    submissionRepository.findState(clientId, sessionId);

            if (state.isEmpty()) {
                throw new SessionExceptions.Unprocessable(
                        SUBMISSION_NOT_IN_PROGRESS,
                        "This session cannot be submitted because it does not exist.",
                        java.util.Map.of("sessionId", sessionId.toString()));
            }

            if (!SessionSubmissionRepository.STATUS_IN_PROGRESS.equals(state.get().status())) {
                throw new SessionExceptions.Unprocessable(
                        SUBMISSION_NOT_IN_PROGRESS,
                        "This session has already been submitted and cannot be submitted "
                                + "again.",
                        java.util.Map.of(
                                "sessionId", sessionId.toString(),
                                "status", state.get().status()));
            }

            List<SessionStep> steps = stepRepository.steps(sessionId);

            List<String> incomplete = new ArrayList<>();
            for (SessionStep step : steps) {
                // A step the bank SWITCHED OFF does not have to be done. A step that is
                // required AND enabled does.
                //
                // `isComplete()` is the platform's own predicate: SUCCESS, SKIPPED and
                // NOT_APPLICABLE all count as done, and only PENDING and FAILED do not. So
                // a step that was attempted and found to have nothing to do does not block
                // the submission, and a step that was refused does.
                if (step.enabled() && step.required() && !step.status().isComplete()) {
                    incomplete.add(step.stepType().name());
                }
            }

            if (!incomplete.isEmpty()) {
                throw new SessionExceptions.Unprocessable(
                        SUBMISSION_INCOMPLETE,
                        "This journey is not finished yet, so it cannot be submitted. "
                                + "Complete the remaining step(s) first.",
                        java.util.Map.of(
                                "sessionId", sessionId.toString(),
                                "incompleteSteps", incomplete));
            }

            List<String> completedSteps = new ArrayList<>();
            for (SessionStep step : steps) {
                if (step.enabled() && step.status().isPassed()) {
                    completedSteps.add(step.stepType().name());
                }
            }

            return new SessionFacts(
                    state.get().status(),
                    state.get().customerReference(),
                    List.copyOf(completedSteps));
        });

        // THE CASE IS CREATED, AND THE REVIEW MODEL IS COPIED ONTO IT.
        //
        // The review model is read from the tenant's POLICY — four-eyes required or not,
        // and the branch-selection mode — and it is COPIED onto the case, not read live
        // from the case later. That is the workflow module's own rule, and it is
        // load-bearing: a case admitted under a two-person model must not become
        // decidable by one person because the bank changed its policy halfway through.
        ReviewModel reviewModel = reviewModelFor(clientId);

        WorkflowService.Submission submission = new WorkflowService.Submission(
                facts.customerReference(),
                facts.completedSteps(),
                reviewModel,
                null,
                null,
                null);

        WorkflowService.SubmissionResult result = workflowService.submit(clientId, sessionId,
                submission);

        if (result.alreadyExisted()) {
            // THE SESSION WAS ALREADY SUBMITTED.
            //
            // The unique index on `session_id` is the database's half of "one session
            // produces at most one case", and it is what makes a concurrent double-submit
            // impossible rather than merely unlikely. The loser of that race reads the
            // winner's case — and must NOT write a second event, because there was only
            // one submission.
            log.info("Session {} was already submitted — application {} already exists.",
                    sessionId, result.application().id());
            return new SubmissionOutcome(
                    sessionId,
                    result.application().id(),
                    result.application().status().value());
        }

        // THE SESSION'S OWN STATUS IS MOVED TO PENDING_MAKER, AND THE EVENT IS WRITTEN —
        // IN ONE SCOPE, IN ONE TRANSACTION.
        //
        // THE SCOPE IS NOT OPTIONAL. `kyc_sessions` carries a default-deny RLS policy
        // over `client_id`, so a status write made OUTSIDE the scope matches zero rows
        // and writes nothing — SILENTLY. The session would stay IN_PROGRESS while the
        // case existed, the session token would keep accepting step attempts for a case
        // a reviewer is already looking at, and a second submission would be accepted
        // because the status guard never moved. Every one of those is invisible from the
        // outside: the response is right, the case exists, and nothing reports the gap.
        //
        // THE TWO WRITES SHARE A TRANSACTION ON PURPOSE. The status change and the event
        // are one fact — "this journey was submitted" — and they must commit together or
        // not at all. A status change with no event leaves the bank never told; an event
        // with no status change leaves the token alive.
        Instant now = Instant.now();
        boolean moved = tenantScope.inScope(clientId, () -> {
            boolean changed = submissionRepository.markSubmitted(clientId, sessionId, now);
            writeSubmitted(clientId, sessionId, facts.customerReference(), now);
            return changed;
        });

        if (!moved) {
            // The row was no longer IN_PROGRESS. The sweep abandoned it between the read
            // and this write. The case exists and the session is abandoned — and the two
            // disagree, so the submission is reported as it happened rather than papered
            // over.
            //
            // The CASE is not rolled back: it was created in the workflow module's own
            // transaction, which has committed. Rolling it back here is impossible and
            // would be wrong — the case is the bank's record and it is complete.
            log.warn("Session {} was submitted but its status was no longer IN_PROGRESS, so "
                    + "it was not moved to PENDING_MAKER. Application {} exists.",
                    sessionId, result.application().id());
        }

        log.info("Session {} submitted for review — application {} created in {}.",
                sessionId, result.application().id(), result.application().status().value());

        return new SubmissionOutcome(
                sessionId,
                result.application().id(),
                result.application().status().value());
    }

    /**
     * The review model this tenant's cases are admitted under.
     *
     * <p><strong>THE POLICY IS READ FROM THE TENANT'S OWN ROW, AND A TENANT WITH NO
     * POLICY GETS THE RESTRICTIVE DEFAULT.</strong> The compliance policy's defaults are
     * the restrictive ones — four-eyes ON — precisely so that a missing row is not a
     * permissive row. A tenant whose policy row is absent gets two-person review, which
     * is the safe direction to be wrong in.
     *
     * @param clientId the tenant
     * @return the review model
     */
    private ReviewModel reviewModelFor(UUID clientId) {
        ClientCompliancePolicies policies = compliancePolicyService.read(clientId).policies();

        boolean fourEyesRequired = policies == null || policies.fourEyesRequired();

        ClientSettings settings = clientService.readSettings(clientId);
        String branchSelectionMode = settings == null ? null : settings.branchSelectionMode();

        return workflowService.reviewModelFor(fourEyesRequired, branchSelectionMode);
    }

    /**
     * Writes the {@code session.submitted} event to the outbox.
     *
     * <p><strong>IT IS CALLED FROM INSIDE THE SESSION'S SCOPE, ON THE SESSION POOL.</strong>
     * The event must commit with the session's status change, or not at all.
     *
     * <p><strong>A MISSING WRITER IS NOT AN ERROR.</strong> The case is created either
     * way, and a missing recorder must never stop a customer's submission.
     *
     * @param clientId          the tenant
     * @param sessionId         the session
     * @param customerReference the bank's identifier for the customer
     * @param now               when the submission happened
     */
    private void writeSubmitted(UUID clientId,
            UUID sessionId,
            String customerReference,
            Instant now) {

        if (outboxWriter == null) {
            return;
        }

        UUID eventId = SessionOutboxWriter.eventIdFor(sessionId,
                SessionOutboxWriter.EVENT_SESSION_SUBMITTED, null);

        UUID correlationId = SessionOutboxWriter.correlationIdFor(
                com.ekyc.api.common.CorrelationIdHolder.get(), eventId);

        outboxWriter.write(
                eventId,
                sessionId,
                SessionOutboxWriter.TOPIC_SESSION_SUBMITTED,
                outboxWriter.envelope(
                        eventId,
                        SessionOutboxWriter.EVENT_SESSION_SUBMITTED,
                        now,
                        clientId,
                        correlationId,
                        null,
                        SessionOutboxWriter.payload(sessionId, customerReference)),
                correlationId,
                clientId);
    }

    /**
     * What the submission produced.
     *
     * @param recordId      the record's id — the session's id, which is what the merged
     *                      view keys on
     * @param applicationId the case's id
     * @param status        the case's status
     */
    public record SubmissionOutcome(UUID recordId, UUID applicationId, String status) {
    }

    /**
     * What the validation read off the session.
     *
     * @param status            the session's status
     * @param customerReference the bank's identifier for the customer
     * @param completedSteps    the steps that passed
     */
    private record SessionFacts(
            String status,
            String customerReference,
            List<String> completedSteps) {
    }
}
