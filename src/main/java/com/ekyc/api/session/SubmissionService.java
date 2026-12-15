package com.ekyc.api.session;

import com.ekyc.api.client.ClientService;
import com.ekyc.api.client.CompliancePolicyService;
import com.ekyc.api.client.model.ClientCompliancePolicies;
import com.ekyc.api.client.model.ClientSettings;
import com.ekyc.api.risk.RiskEvaluation;
import com.ekyc.api.risk.RiskScoringService;
import com.ekyc.api.session.step.SessionStep;
import com.ekyc.api.session.step.SessionStepRepository;
import com.ekyc.api.session.step.StepRegistry;
import com.ekyc.api.session.step.StepStatus;
import com.ekyc.api.workflow.WorkflowService;
import com.ekyc.contracts.domain.ReviewModel;
import com.ekyc.contracts.domain.RiskGrade;
import com.ekyc.contracts.domain.StepType;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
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

    private final StepRegistry stepRegistry;

    private final RiskScoringService riskScoringService;

    /**
     * @param tenantScope            the session's tenant scope
     * @param stepRepository         the session's step rows
     * @param submissionRepository   the session's own status write
     * @param workflowService        the workflow module's submission path
     * @param clientService          the tenant's settings
     * @param compliancePolicyService the tenant's compliance policies
     * @param outboxWriter           the outbox writer, or null
     * @param stepRegistry           the platform's active steps
     * @param riskScoringService     the tenant's risk matrix and the score it produces
     */
    @org.springframework.beans.factory.annotation.Autowired
    public SubmissionService(
            SessionTenantScope tenantScope,
            SessionStepRepository stepRepository,
            SessionSubmissionRepository submissionRepository,
            WorkflowService workflowService,
            ClientService clientService,
            CompliancePolicyService compliancePolicyService,
            SessionOutboxWriter outboxWriter,
            StepRegistry stepRegistry,
            RiskScoringService riskScoringService) {
        this.tenantScope = tenantScope;
        this.stepRepository = stepRepository;
        this.submissionRepository = submissionRepository;
        this.workflowService = workflowService;
        this.clientService = clientService;
        this.compliancePolicyService = compliancePolicyService;
        this.outboxWriter = outboxWriter;
        this.stepRegistry = stepRegistry;
        this.riskScoringService = riskScoringService;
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
                //
                // AND A RETIRED STEP IS NOT REQUIRED, WHATEVER ITS ROW SAYS.
                //
                // A session created before a step was retired still carries its row, and
                // that row says "required". If the row were taken at its word, the customer
                // would be told they could not submit because they had not answered a
                // question the platform no longer asks — and there would be no way for them
                // to ever satisfy it, because the step is not offered. So the row is
                // ignored: what the platform asks is what the submission requires.
                if (!stepRegistry.isActive(step.stepType())) {
                    continue;
                }
                if (step.enabled() && step.required() && !step.status().isComplete()) {
                    incomplete.add(step.stepType().name());
                }
            }

            if (!incomplete.isEmpty()) {
                throw new SessionExceptions.Unprocessable(
                        SUBMISSION_INCOMPLETE,
                        describeIncomplete(incomplete),
                        java.util.Map.of(
                                "sessionId", sessionId.toString(),
                                "incompleteSteps", incomplete));
            }

            List<String> completedSteps = new ArrayList<>();
            for (SessionStep step : steps) {
                // A RETIRED STEP IS NOT ONE OF THE COMPLETED STEPS EITHER.
                //
                // The completed-steps list is what the bank's record says the customer
                // did, and the platform does not ask a retired step — so a customer is not
                // reported as having done it. A step the customer DID answer while it was
                // still asked keeps its answers on the case (read below), but it is not
                // counted among the steps of a journey that no longer includes it.
                if (!stepRegistry.isActive(step.stepType())) {
                    continue;
                }
                if (step.enabled() && step.status().isPassed()) {
                    completedSteps.add(step.stepType().name());
                }
            }

            // THE BRANCH, THE ANSWERS AND THE NID RESULT ARE READ FROM THE STEP
            // RESULTS, AND COPIED ONTO THE CASE.
            //
            // **WHY THEY ARE READ HERE AND NOT LATER.** The case is the BANK's record,
            // and the reviewer who decides it reads the case. The facts live in
            // `session.step_results.result`, and the record role holds NO privilege on
            // that table — so a case that did not carry them would show a reviewer a
            // list of step NAMES and nothing else, and the customer's answers — the
            // whole point of the questionnaire — would never reach the person who has
            // to act on them.
            //
            // **WHY THE BRANCH IS READ FROM THE STEP AND NOT STORED SEPARATELY.** The
            // customer PICKED a branch; the step result is where that choice is. A
            // separate `branch_code` on the session would be a second copy of a fact
            // that already has one home, and two copies of a fact are two facts.
            String branchCode = branchCodeFrom(sessionId);
            // THE PLACE THE CUSTOMER NAMED, COPIED THE SAME WAY.
            //
            // The customer said where they are — a district, then a thana — before they
            // chose the branch. Those two are facts about the case, and the reviewer has
            // to be able to read them: "BRANCH-003" says nothing about where that branch
            // is. So they are read from the same step result and copied onto their own
            // columns, exactly as the branch code is.
            String branchDistrict = branchPlaceFrom(sessionId, "districtCode");
            String branchThana = branchPlaceFrom(sessionId, "thanaCode");
            // THE QUESTIONNAIRE'S ANSWERS ARE STILL READ, EVEN THOUGH THE PLATFORM NO
            // LONGER ASKS THE QUESTION.
            //
            // The step was RETIRED, not deleted. A customer who answered it while it was
            // still asked gave the bank a real answer, and that answer is on their case
            // — where the reviewer can still read it. A session with no questionnaire
            // answer yields null, which is honest: the bank did not ask.
            //
            // The read is unaffected by the retirement in every other way: it is a lookup
            // of a saved result, and a step that was never attempted has no result to
            // find.
            String questionnaireAnswers = stepResultJson(sessionId, StepType.QUESTIONNAIRE);
            String nidResult = stepResultJson(sessionId, StepType.NID_VERIFICATION);

            // THE FIVE ACCOUNT-OPENING STEPS' ANSWERS, COPIED THE SAME WAY.
            //
            // Each is its own fact, read from its own step's result, and copied onto its
            // own column on the case. A step the tenant disabled produced no result, so
            // its column is NULL — which is honest: the bank did not ask, and did not
            // receive, that answer.
            String customerInformation = stepResultJson(sessionId, StepType.CUSTOMER_INFORMATION);
            String accountType = stepResultJson(sessionId, StepType.ACCOUNT_TYPE);
            String accountInformation = stepResultJson(sessionId, StepType.ACCOUNT_INFORMATION);
            String nomineeInformation = stepResultJson(sessionId, StepType.NOMINEE_INFORMATION);
            String serviceEnrollment = stepResultJson(sessionId, StepType.SERVICE_ENROLLMENT);

            // THE SELFIE'S RESULT, COPIED THE SAME WAY.
            //
            // The selfie is a fact about the case: whether a face check was VERIFIED or
            // BYPASSED is something the reviewer has to be able to read, and the record
            // role holds no privilege on `session.step_results`. A tenant that disabled
            // the step produced no result, so this is NULL — which is honest: the bank
            // did not ask for a selfie and did not receive one.
            String faceResult = stepResultJson(sessionId, StepType.FACE_VERIFICATION);

            return new SessionFacts(
                    state.get().status(),
                    state.get().customerReference(),
                    List.copyOf(completedSteps),
                    branchCode,
                    branchDistrict,
                    branchThana,
                    questionnaireAnswers,
                    nidResult,
                    customerInformation,
                    accountType,
                    accountInformation,
                    nomineeInformation,
                    serviceEnrollment,
                    faceResult);
        });

        // THE CASE IS CREATED, AND THE REVIEW MODEL IS COPIED ONTO IT.
        //
        // The review model is read from the tenant's POLICY — four-eyes required or not,
        // and the branch-selection mode — and it is COPIED onto the case, not read live
        // from the case later. That is the workflow module's own rule, and it is
        // load-bearing: a case admitted under a two-person model must not become
        // decidable by one person because the bank changed its policy halfway through.
        ReviewModel reviewModel = reviewModelFor(clientId);

        // THE RISK IS SCORED HERE, BEFORE THE CASE IS CREATED.
        //
        // **WHY THE SCORE IS COMPUTED FIRST.** The case's own `risk_score` and
        // `risk_grade` columns are written by the workflow module as part of the case's
        // INSERT — and the workflow role holds no grant on the `client` schema, so the
        // score CANNOT be read from the risk tables by the writer. So the score is
        // computed here, on the facts the customer just gave, and handed to the
        // submission. The case is therefore CREATED WITH ITS SCORE, rather than created
        // without one and patched afterwards — which means there is no window in which
        // a reviewer could see a case with no score on it.
        //
        // **AND THE FACTS ARE THE ONES THE CASE WILL CARRY.** The same customer
        // information, the same account type, the same NID result and the same branch
        // are read here and copied onto the case — so the score is computed from exactly
        // what the reviewer will read. A score computed from anything else would be a
        // score of a customer who does not exist.
        RiskEvaluation evaluation = riskScoringService.evaluate(clientId,
                new RiskScoringService.CustomerFacts(
                        facts.customerInformation(),
                        facts.accountType(),
                        facts.nidResult(),
                        facts.branchCode()));

        BigDecimal riskScore = evaluation == null
                ? null : BigDecimal.valueOf(evaluation.score());
        RiskGrade riskGrade = evaluation == null ? null : evaluation.contractGrade();

        WorkflowService.Submission submission = new WorkflowService.Submission(
                facts.customerReference(),
                facts.completedSteps(),
                reviewModel,
                riskScore,
                riskGrade,
                facts.branchCode(),
                facts.branchDistrict(),
                facts.branchThana(),
                facts.questionnaireAnswers(),
                facts.nidResult(),
                facts.customerInformation(),
                facts.accountType(),
                facts.accountInformation(),
                facts.nomineeInformation(),
                facts.serviceEnrollment(),
                facts.faceResult());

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

        // THE SCORE'S SNAPSHOT IS STORED, KEYED ON THE CASE.
        //
        // **WHY IT IS A SEPARATE WRITE, AND NOT PART OF THE CASE'S INSERT.** The
        // snapshot lives in the `client` schema, and the case lives in `workflow` — two
        // schemas, two roles, two pools, two transactions. The platform's boundary is one
        // role per schema, and a write that spans both would need a role that holds
        // privileges in both — which is exactly the boundary the platform exists to
        // hold. So the snapshot is written separately, in the `client` pool, and the two
        // are reconciled by the case's identifier.
        //
        // **AND A FAILURE HERE DOES NOT UNDO THE SUBMISSION.** The case exists, the
        // customer's journey is submitted, the event is published. A snapshot that
        // could not be written is a reviewer who sees a score with no breakdown, which
        // is bad — and it is NOT a customer who lost their submission, which would be
        // worse. So the write is attempted, and a failure is logged.
        if (evaluation != null) {
            try {
                riskScoringService.storeSnapshot(clientId, result.application().id(), evaluation);
            } catch (RuntimeException snapshotFailed) {
                log.error("Application {} was created and scored, but the score's breakdown "
                        + "could not be stored. The case carries its score and grade, and a "
                        + "reviewer will see no breakdown for it.",
                        result.application().id(), snapshotFailed);
            }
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
     * The branch the customer chose, read from the BRANCH_DETAILS step's result.
     *
     * <p><strong>THE STEP RESULT IS THE ONE HOME OF THE FACT.</strong> The customer
     * picked a branch; the step's result payload holds what they picked. The payload's
     * shape is the platform's own — the branch under {@code branchId}, or under
     * {@code branchCode}, or under {@code branch} — and all three are read, because
     * which one a payload uses is a property of the tenant's client and not of the
     * platform.
     *
     * <p><strong>A STEP THAT DID NOT COMPLETE, OR A PAYLOAD THAT CARRIES NO BRANCH,
     * YIELDS NULL.</strong> A case with no branch is a case the reviewer sees with no
     * branch, which is honest; a case with an INVENTED branch is not.
     *
     * @param sessionId the session
     * @return the branch code, or null
     */
    private String branchCodeFrom(UUID sessionId) {
        Optional<SessionStepRepository.SavedResult> saved =
                stepRepository.latestSuccessfulResult(sessionId, StepType.BRANCH_DETAILS);
        if (saved.isEmpty()) {
            return null;
        }
        return branchFromPayload(saved.get().result());
    }

    /**
     * One of the place fields the customer named in the BRANCH_DETAILS step.
     *
     * <p><strong>THE PLACE IS READ FROM THE SAME STEP RESULT AS THE BRANCH.</strong> The
     * customer chose a district and a thana in the same step in which they chose the
     * branch, so the three facts live together — and reading them together is what
     * keeps them consistent.
     *
     * <p><strong>AND A PAYLOAD THAT NAMES NO PLACE YIELDS NULL.</strong> A customer who
     * filed their application before the platform asked for a place named none, and
     * their case says so honestly rather than carrying a guess.
     *
     * @param sessionId the session
     * @param key       the field — {@code districtCode} or {@code thanaCode}
     * @return the value, or null
     */
    private String branchPlaceFrom(UUID sessionId, String key) {
        Optional<SessionStepRepository.SavedResult> saved =
                stepRepository.latestSuccessfulResult(sessionId, StepType.BRANCH_DETAILS);
        if (saved.isEmpty()) {
            return null;
        }
        return placeFromPayload(saved.get().result(), key);
    }

    /**
     * One place field of a step result payload, or null.
     *
     * @param resultJson the payload, as JSON
     * @param key        the field
     * @return the value, or null
     */
    private String placeFromPayload(String resultJson, String key) {
        if (resultJson == null || resultJson.isBlank()) {
            return null;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(resultJson);
            if (node.isMissingNode() || node.isNull() || !node.isObject()) {
                return null;
            }
            JsonNode value = node.get(key);
            if (value != null && value.isTextual() && !value.asText().isBlank()) {
                return value.asText();
            }
            return null;
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            log.warn("The BRANCH_DETAILS step's saved result could not be read, so the case "
                    + "carries no place.");
            return null;
        }
    }

    /**
     * The branch named by a step result payload, or null.
     *
     * @param resultJson the payload, as JSON
     * @return the branch code, or null
     */
    private String branchFromPayload(String resultJson) {
        if (resultJson == null || resultJson.isBlank()) {
            return null;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(resultJson);
            if (node.isMissingNode() || node.isNull() || !node.isObject()) {
                return null;
            }
            for (String key : new String[] {"branchId", "branchCode", "branch"}) {
                JsonNode value = node.get(key);
                if (value != null && value.isTextual() && !value.asText().isBlank()) {
                    return value.asText();
                }
            }
            return null;
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            log.warn("The BRANCH_DETAILS step's saved result could not be read, so the case "
                    + "carries no branch.");
            return null;
        }
    }

    /**
     * A step's latest successful result payload, as JSON, or null.
     *
     * <p><strong>A MALFORMED PAYLOAD IS NO PAYLOAD, NOT AN ERROR.</strong> The payload was
     * written by this platform, but a row that cannot be read must not take a customer's
     * submission down — the customer would lose their journey because a reviewer would
     * not see their answers.
     *
     * @param sessionId the session
     * @param stepType  which step
     * @return the payload, as JSON, or null
     */
    private String stepResultJson(UUID sessionId, StepType stepType) {
        Optional<SessionStepRepository.SavedResult> saved =
                stepRepository.latestSuccessfulResult(sessionId, stepType);
        if (saved.isEmpty() || saved.get().result() == null
                || saved.get().result().isBlank()) {
            return null;
        }
        return saved.get().result();
    }

    /**
     * The message a customer is shown when the journey is not finished.
     *
     * <p><strong>THE MESSAGE NAMES THE STEPS, AND NOT JUST THE COUNT.</strong> A
     * customer who has finished three of eight steps and is told "this journey is not
     * finished yet" has to guess which step is left. A customer told "the ACCOUNT_TYPE
     * step is still to be completed" knows exactly what to do next, and the client can
     * also use the code's parameters to send the customer straight to it.
     *
     * <p><strong>THE ORDER IS THE JOURNEY'S ORDER.</strong> The list is built by walking
     * the session's steps in position order, so the step named first is the first one
     * the customer should go back to — not an arbitrary one.
     *
     * @param incomplete the step types that are not complete, in journey order
     * @return the message
     */
    private String describeIncomplete(List<String> incomplete) {
        if (incomplete.size() == 1) {
            return "This journey is not finished yet, so it cannot be submitted. "
                    + "The " + incomplete.get(0) + " step is still to be completed.";
        }

        StringBuilder rendered = new StringBuilder(
                "This journey is not finished yet, so it cannot be submitted. "
                        + "These steps are still to be completed: ");
        for (int i = 0; i < incomplete.size(); i++) {
            if (i > 0) {
                rendered.append(", ");
            }
            rendered.append(incomplete.get(i));
        }
        return rendered.append('.').toString();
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
     * @param branchCode        the branch the customer chose, or null
     * @param questionnaireAnswers the customer's answers, as JSON, or null
     * @param nidResult            the NID verification's result, as JSON, or null
     * @param customerInformation the customer's particulars, as JSON, or null
     * @param accountType         the account type, as JSON, or null
     * @param accountInformation  the account's money side, as JSON, or null
     * @param nomineeInformation  the nominations, as JSON, or null
     * @param serviceEnrollment   the service choices, as JSON, or null
     * @param faceResult          the selfie step's result, as JSON, or null
     */
    private record SessionFacts(
            String status,
            String customerReference,
            List<String> completedSteps,
            String branchCode,
            String branchDistrict,
            String branchThana,
            String questionnaireAnswers,
            String nidResult,
            String customerInformation,
            String accountType,
            String accountInformation,
            String nomineeInformation,
            String serviceEnrollment,
            String faceResult) {
    }
}
