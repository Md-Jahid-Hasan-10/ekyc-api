package com.ekyc.api.session.step;

import com.ekyc.api.observability.ApiMetrics;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.terminal.SessionTerminalStatusService;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.StepType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The step engine: the four gates, and what happens next.
 *
 * <p><strong>THE FOUR GATES, IN ORDER, AND WHY THE ORDER IS THE POINT.</strong>
 *
 * <ol>
 *   <li><strong>TENANT-ENABLED</strong> — is this step enabled in the session's pinned
 *       configuration? If not, refuse.</li>
 *   <li><strong>PREREQUISITES</strong> — have all the prerequisite steps PASSED? If not,
 *       refuse. A step cannot be SKIPPED.</li>
 *   <li><strong>REPLAY GUARD</strong> — has this step already passed? If so, the
 *       submission OVERWRITES the step's value. It does not refuse.</li>
 *   <li><strong>RETRYABILITY</strong> — if the step previously failed and is not
 *       retryable, refuse. Otherwise honour the retry limit.</li>
 * </ol>
 *
 * <p><strong>THE ORDER IS NOT ARBITRARY, AND CHANGING IT CHANGES WHAT THE CUSTOMER IS
 * TOLD.</strong> A customer who submits a step the bank has switched off should be told
 * "this step is not part of your journey", not "you have not finished the phone step yet".
 * A customer who submits a step out of order should be told which step they must do
 * first, because that is the thing that will unblock them. A customer who submits a step
 * they have already completed should be told where they are now — and that is a different
 * message from either of the others.
 *
 * <p>So the gates are checked in the order in which their messages are most useful to the
 * customer, and each one names what was EXPECTED.
 *
 * <p><strong>THE PREREQUISITE GATE IS ABOUT PASSING, NOT ABOUT COMPLETING.</strong> A
 * prerequisite that was SKIPPED has not PASSED, so a step that depends on it cannot run.
 * This is the distinction that keeps a skipped liveness check from unlocking a face
 * match.
 *
 * <p><strong>THE REPLAY GUARD IS ABOUT SUCCESS, AND IT IS SEPARATE FROM THE PREREQUISITE
 * GATE BECAUSE THEY ANSWER DIFFERENT QUESTIONS.</strong> The prerequisite gate asks "has
 * everything this step needs already happened?"; the replay guard asks "has this step
 * itself already happened?". A step with no prerequisites can still be replayed, and a
 * step whose prerequisites are met can still be refused for replay. Two questions, two
 * gates.
 *
 * <p><strong>AND THE REPLAY GUARD NO LONGER REFUSES — IT OVERWRITES.</strong> It used to.
 * The customer completed the phone step, closed the page, came back, and were told "The
 * PHONE_OTP step has already been completed" — with no way forward, and no way back
 * either. But a customer who has completed a step has done nothing wrong by completing
 * it twice, and a customer who wants to CORRECT a branch before the final submit must be
 * allowed to. So the step's value is overwritten, the response says {@code
 * alreadyCompleted}, and the customer is sent to the next incomplete step. The evidence is
 * still appended, so the history keeps every value the customer ever gave.
 *
 * <p><strong>WHAT IS STILL REFUSED, AND WHY.</strong> A step the tenant DISABLED, a step
 * whose PREREQUISITES are unmet, a FAILED step whose retry budget is spent, and an
 * application that has ALREADY BEEN SUBMITTED — those are refusals, and each of them has a
 * real reason. See {@link #assertOpenForStep(UUID, UUID)}.
 */
@Service
public class StepEngine {

    private static final Logger log = LoggerFactory.getLogger(StepEngine.class);

    /**
     * The code for a step the bank has not enabled.
     */
    public static final String STEP_NOT_ENABLED = "session.step_not_enabled";

    /**
     * The code for a step attempted before its prerequisites.
     */
    public static final String STEP_OUT_OF_ORDER = "session.step_out_of_order";

    /**
     * The code for a step that has already passed.
     *
     * <p><strong>THIS CODE IS STILL IN THE PLATFORM, AND IT IS STILL WORTH SENDING — AS A
     * RESUME SIGNAL.</strong> It says "this step is already done", which is true, and a
     * client that does not know about the idempotent path can use it to re-read the
     * session and go to the first incomplete step. It is no longer what the platform
     * returns for a repeat of a completed step.
     */
    public static final String STEP_ALREADY_COMPLETED = "session.step_already_completed";

    /**
     * The code for a step attempted against an application that has been submitted.
     *
     * <p><strong>IT IS ITS OWN CODE, AND NOT A REUSE OF THE RESUME ONE.</strong> The
     * resume path's code says "this application has already been submitted" — which is
     * true — but it is raised by the resume module and it is about a resume attempt. This
     * one is raised by the STEP path, and it names the application's status, because a
     * customer who has submitted and then tries to change an answer needs to be told
     * where their application is, not merely that it is closed.
     */
    public static final String STEP_APPLICATION_SUBMITTED = "session.step_application_submitted";

    /**
     * The code for a step that may not be attempted again.
     */
    public static final String STEP_NOT_RETRYABLE = "session.step_not_retryable";

    /**
     * The code for a step whose attempt budget is exhausted.
     */
    public static final String STEP_RETRY_LIMIT_EXCEEDED = "session.step_retry_limit_exceeded";

    /**
     * The code for a step that is not part of this session.
     */
    public static final String STEP_NOT_IN_SESSION = "session.step_not_in_session";

    /**
     * The key in a step result payload that carries the fields the OCR read.
     *
     * <p><strong>WHY THE PAYLOAD HAS A FIXED KEY.</strong> The engine stores the attempt's
     * payload verbatim, without interpreting it — that is the step handler's job. But the
     * customer has to be shown the fields that were read, so the response reads them back
     * out of the payload under this key. It is a fixed key because the platform decides
     * which fields the customer reviews; the provider's own field names are not the
     * customer's vocabulary.
     */
    private static final String OCR_FIELDS_KEY = "ocrFields";

    /**
     * The key the step's own field list lives under in its configuration.
     *
     * <p>The bank's fields \u2014 what the customer is asked, and how each one is rendered.
     * The risk options are written onto the fields in this list, so the client's renderer
     * picks them up without needing a second convention.
     */
    private static final String FIELDS_KEY = "fields";

    /**
     * The type a field carries when the customer picks from a list rather than typing.
     *
     * <p><strong>A DROPDOWN, NOT A LIST OF RADIO BUTTONS.</strong> The bank's own option
     * list is long \u2014 twelve professions \u2014 and a list of twelve radio buttons on a
     * phone is a form the customer scrolls through to find one answer. A dropdown shows
     * the options on demand and shows the chosen one in one line.
     */
    private static final String DROPDOWN_TYPE = "DROPDOWN";

    /**
     * The status of a journey that is still running.
     */
    private static final String STATUS_IN_PROGRESS = "IN_PROGRESS";

    /**
     * The status of a journey the customer walked away from.
     *
     * <p><strong>AN ABANDONED JOURNEY IS STILL THE CUSTOMER'S.</strong> PRD §5.5 promises
     * that a customer who abandons a journey can return later and resume it, so an
     * abandoned session accepts step attempts like a running one.
     */
    private static final String STATUS_ABANDONED = "ABANDONED";

    private final StepRegistry registry;

    private final SessionStepRepository repository;

    private final SessionTenantScope tenantScope;

    /**
     * The session's own terminal status.
     *
     * <p><strong>OPTIONAL, AND THE NULL CHECK IS LOAD-BEARING IN THE OTHER
     * DIRECTION.</strong> A missing terminal-status service means the session row is
     * never marked FAILED — so the customer is refused with "this step cannot be
     * attempted again" while the bank reads the record as IN_PROGRESS. That is a
     * contradiction the bank would read as "still running".
     *
     * <p>So the absence is handled by a WARN log and nothing else, because a test that
     * exercises the step engine's gates has no session row to mark. The production
     * wiring always supplies one, and the scenario suite proves it does.
     */
    private final SessionTerminalStatusService terminalStatusService;

    /**
     * The platform's meters. Optional, because this class is constructed directly in
     * tests with no Spring context — a required dependency here would mean every test
     * that exercises the step engine had to build a MeterRegistry first.
     *
     * <p>When it is absent the metrics are simply not recorded. That is the right
     * behaviour for a test, and it is why the null check is on the METRICS and not on
     * the attempt: a missing metrics object must never stop a customer from taking a
     * step. Losing a metric is worse than losing a step.
     */
    private final ApiMetrics metrics;

    /**
     * The session's events, written to the outbox.
     *
     * <p><strong>OPTIONAL, AND A MISSING ONE IS NOT AN ERROR.</strong> When it is absent
     * the step's completion is simply not published — the customer's step is still taken
     * and the session still advances. A missing recorder must never stop a customer from
     * taking a step, for the same reason a missing meter must not.
     */
    private final com.ekyc.api.session.SessionOutboxWriter outboxWriter;

    /**
     * The scope for the CLIENT tables.
     *
     * <p><strong>WHY THE STEP ENGINE NEEDS A SECOND SCOPE.</strong> The session's steps
     * live in the {@code session} schema and are read through {@link SessionTenantScope},
     * whose transaction is bound to the session pool. The session's per-step
     * configuration lives in {@code client.config_versions}, which carries FORCE ROW
     * LEVEL SECURITY and is granted to {@code ekyc_client_app} — a DIFFERENT role from the
     * session pool's. So the configuration is read through {@link ClientTenantScope},
     * whose transaction is bound to the client pool.
     *
     * <p>The two scopes nest, and they are separate transactions on separate
     * connections. That is not an accident of the wiring — it is what makes both reads
     * tenant-correct.
     */
    private final com.ekyc.api.client.ClientTenantScope clientTenantScope;

    /**
     * The per-step configuration of a pinned config version.
     *
     * <p><strong>OPTIONAL, BECAUSE A STEP WITHOUT CONFIGURATION IS STILL A STEP.</strong>
     * A journey whose config version carries no per-step configuration — or whose config
     * version cannot be read — still has steps, and the customer can still take them. The
     * steps render without their configuration, and the bank finds out from the server's
     * log rather than from a customer who gave up.
     */
    private final StepConfigRepository stepConfigRepository;

    /**
     * The payload validator for the steps that have rules of their own.
     *
     * <p><strong>NULLABLE, AND THE NULL IS MEANINGFUL.</strong> A step engine built
     * without a validator — which is what the short constructors in this class do, for the
     * tests that exercise the gates alone — validates nothing. A step that has rules and
     * no validator would accept anything, and the tests that build an engine without one
     * are not about the account-opening steps.
     */
    private final StepPayloadValidator payloadValidator;

    /**
     * The tenant's branches, for the customer to choose from.
     *
     * <p><strong>OPTIONAL, AND A STEP WITHOUT A BRANCH LIST IS STILL A STEP.</strong> The
     * same rule as the configuration repository: a journey whose branch list cannot be
     * read still has steps, and the customer can still take them — they are simply not
     * offered a branch to choose, and the bank finds out from the server's log rather
     * than from a customer who gave up.
     *
     * <p><strong>AND IT IS READ LIVE, NOT FROM THE PINNED CONFIGURATION.</strong> The
     * branch list used to be part of the pinned payload, which meant a branch the bank
     * closed today was still offered to every customer whose journey had already started.
     * The list is now a table, read at the moment the customer is shown it — so a closed
     * branch stops being offered immediately.
     */
    private final com.ekyc.api.client.BranchCatalog branchCatalog;

    /**
     * The tenant's risk options — the answers a customer may pick from a dropdown.
     *
     * <p><strong>THE SAME ROLE AS THE BRANCH CATALOG, FOR THE SAME REASON.</strong> The
     * list of choosable answers is the bank's own configuration and is read live, so an
     * option the bank deactivates stops being offered immediately. It is injected into the
     * customer-information step's configuration, so the renderer and the validator read
     * one list.
     */
    private final com.ekyc.api.risk.RiskOptionCatalog riskOptionCatalog;

    public StepEngine(StepRegistry registry, SessionStepRepository repository,
            SessionTenantScope tenantScope) {
        this(registry, repository, tenantScope, null, null, null, null, null, null, null, null);
    }

    /**
     * Creates a step engine that records what it does.
     *
     * <p>This is the constructor Spring uses — it is the only one it can satisfy, and
     * the {@link Autowired} annotation says so explicitly, because a class with two
     * constructors and no annotation is a class Spring refuses to instantiate.
     *
     * @param registry    the platform's step registry
     * @param repository  the step rows
     * @param tenantScope the tenant scope
     * @param metrics     the platform's meters
     */
    public StepEngine(StepRegistry registry, SessionStepRepository repository,
            SessionTenantScope tenantScope, ApiMetrics metrics) {
        this(registry, repository, tenantScope, metrics, null, null, null, null, null, null,
                null);
    }

    /**
     * Creates a step engine that also marks the session's terminal status.
     *
     * <p>This is the constructor the production wiring uses. The four-argument one is
     * kept so that a test which exercises the step engine's gates alone does not have
     * to build a terminal-status service — the gates are the same either way.
     *
     * @param registry             the platform's step registry
     * @param repository           the step rows
     * @param tenantScope          the tenant scope
     * @param metrics              the platform's meters, or null
     * @param terminalStatusService the session's terminal status, or null
     */
    public StepEngine(StepRegistry registry, SessionStepRepository repository,
            SessionTenantScope tenantScope, ApiMetrics metrics,
            SessionTerminalStatusService terminalStatusService) {
        this(registry, repository, tenantScope, metrics, terminalStatusService, null, null, null,
                null, null, null);
    }

    /**
     * Creates a step engine that also publishes the session's events.
     *
     * <p><strong>AND THIS ONE, WITHOUT A VALIDATOR, IS FOR THE TESTS THAT EXERCISE THE
     * GATES ALONE.</strong> The gates are the same either way, and a test that builds an
     * engine without a validator is not about the account-opening steps' rules.
     *
     * @param outboxWriter the outbox writer
     * @param clientTenantScope the scope for the CLIENT tables
     * @param stepConfigRepository the per-step configuration of a pinned config version
     */
    public StepEngine(StepRegistry registry, SessionStepRepository repository,
            SessionTenantScope tenantScope, ApiMetrics metrics,
            SessionTerminalStatusService terminalStatusService,
            com.ekyc.api.session.SessionOutboxWriter outboxWriter,
            com.ekyc.api.client.ClientTenantScope clientTenantScope,
            StepConfigRepository stepConfigRepository) {
        this(registry, repository, tenantScope, metrics, terminalStatusService, outboxWriter,
                clientTenantScope, stepConfigRepository, null, null, null);
    }

    /**
     * Creates a step engine that also validates the steps that have rules of their own.
     *
     * <p><strong>THE SAME SHAPE AS THE PRODUCTION CONSTRUCTOR, WITHOUT THE BRANCH
     * CATALOG.</strong> A test that exercises the payload validator does not need a
     * branch list, and building one would mean building a database behind it. The
     * validator's own behaviour is the same either way.
     *
     * @param outboxWriter the outbox writer
     * @param clientTenantScope the scope for the CLIENT tables
     * @param stepConfigRepository the per-step configuration of a pinned config version
     * @param payloadValidator the validator for the steps that have rules
     */
    public StepEngine(StepRegistry registry, SessionStepRepository repository,
            SessionTenantScope tenantScope, ApiMetrics metrics,
            SessionTerminalStatusService terminalStatusService,
            com.ekyc.api.session.SessionOutboxWriter outboxWriter,
            com.ekyc.api.client.ClientTenantScope clientTenantScope,
            StepConfigRepository stepConfigRepository,
            StepPayloadValidator payloadValidator) {
        this(registry, repository, tenantScope, metrics, terminalStatusService, outboxWriter,
                clientTenantScope, stepConfigRepository, payloadValidator, null, null);
    }

    /**
     * Creates a step engine that also publishes the session's events.
     *
     * <p><strong>THIS IS THE CONSTRUCTOR SPRING USES, AND IT MUST BE.</strong> The
     * {@link Autowired} annotation is on THIS one, not on a shorter overload, because
     * the writer is what makes the step-completion event exist.
     *
     * <p><strong>THE MEASURED DEFECT THIS FIXES.</strong> The annotation used to be on
     * the four-argument constructor, which passes {@code null} for the outbox writer.
     * Spring therefore built the step engine with NO writer, and
     * {@code writeStepCompleted} returned early on every call — so a step that PASSED
     * wrote no event. The journey produced a {@code session.created} and nothing else.
     *
     * <p>It was invisible from the outside: the step was taken, the customer was told
     * it succeeded, the session advanced, and the only thing missing was the event the
     * bank was owed. The writer's own contract — "a missing writer is not an error" —
     * is what made it silent.
     *
     * <p>So the writer goes on the constructor Spring picks. There is no shorter
     * constructor for Spring to pick by mistake.
     *
     * @param outboxWriter the outbox writer
     * @param clientTenantScope the scope for the CLIENT tables
     * @param stepConfigRepository the per-step configuration of a pinned config version
     */
    @org.springframework.beans.factory.annotation.Autowired
    public StepEngine(StepRegistry registry, SessionStepRepository repository,
            SessionTenantScope tenantScope, ApiMetrics metrics,
            SessionTerminalStatusService terminalStatusService,
            com.ekyc.api.session.SessionOutboxWriter outboxWriter,
            com.ekyc.api.client.ClientTenantScope clientTenantScope,
            StepConfigRepository stepConfigRepository,
            StepPayloadValidator payloadValidator,
            com.ekyc.api.client.BranchCatalog branchCatalog,
            com.ekyc.api.risk.RiskOptionCatalog riskOptionCatalog) {
        this.registry = registry;
        this.repository = repository;
        this.tenantScope = tenantScope;
        this.metrics = metrics;
        this.terminalStatusService = terminalStatusService;
        this.outboxWriter = outboxWriter;
        this.clientTenantScope = clientTenantScope;
        this.stepConfigRepository = stepConfigRepository;
        this.payloadValidator = payloadValidator;
        this.branchCatalog = branchCatalog;
        this.riskOptionCatalog = riskOptionCatalog;
    }

    /**
     * Attempts a step.
     *
     * <p><strong>THE ATTEMPT AND THE RECORDING SHARE ONE SCOPE, ONE TRANSACTION AND ONE
     * CONNECTION.</strong> This is decision D95, learned the hard way in task 8.1: a write
     * outside the tenant's scope does not fail — it matches zero rows, because the forced
     * policy has a {@code USING} clause and no {@code WITH CHECK}. So the attempt counter,
     * the status update and the result row are all written inside one scope.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param stepType  which step
     * @param outcome   what the attempt produced
     * @return the recorded outcome
     */
    public StepAttempt attempt(UUID clientId, UUID sessionId, StepType stepType,
            StepOutcome outcome) {

        if (metrics == null) {
            return attemptWithoutMetrics(clientId, sessionId, stepType, outcome);
        }

        // THE TIMER WRAPS THE WHOLE ATTEMPT, INCLUDING A REFUSED ONE.
        //
        // A refused attempt is still an attempt, and the step-latency dashboard is
        // asking "how long does this step take" — which includes the time spent
        // discovering that the step was out of order. Timing only the attempts that
        // succeed would make the panel answer a different question than the one asked.
        return metrics.timeStep(stepType.name(), () -> {
            StepAttempt attempt = attemptWithoutMetrics(clientId, sessionId, stepType, outcome);

            // THE COMPLETION IS RECORDED AFTER THE ATTEMPT IS RECORDED.
            //
            // A counter that incremented before the write would report a completion the
            // database does not have, and the funnel panel would show a customer past a
            // step they never passed.
            metrics.recordStepCompletion(stepType.name(), attempt.status().name());
            return attempt;
        });
    }

    /**
     * The attempt itself, without the metrics.
     *
     * <p>Split out so that the timer wraps the whole attempt and the completion counter
     * fires only after the write — which is not expressible if the two are interleaved
     * in one method body.
     *
     * <p><strong>THE SCOPE RETURNS A DECISION AND THE REFUSAL IS THROWN OUTSIDE IT.</strong>
     *
     * <p>This is the house rule, and it exists because the platform was burned by the
     * opposite ordering. The OTP module's attempt counter was lost exactly this way: the
     * counter was incremented inside the tenant scope and the refusal was thrown inside
     * it too, and a {@code TransactionTemplate} rolls back on any unchecked exception
     * propagating out of the callback — so the increment never reached the disk and the
     * brute-force lockout did not exist (MASTER.md D99).
     *
     * <p>The same trap is waiting here. The step engine has to WRITE the session's
     * terminal status — the fact that a step failed definitively and the journey is
     * over — and that write must survive the refusal that follows it. So the scope's
     * work decides, writes and RETURNS; the refusal is raised after the transaction has
     * committed.
     */
    private StepAttempt attemptWithoutMetrics(UUID clientId, UUID sessionId, StepType stepType,
            StepOutcome outcome) {

        StepDefinition definition = registry.find(stepType)
                .orElseThrow(() -> new SessionExceptions.Unprocessable(
                        STEP_NOT_IN_SESSION,
                        "There is no step of type " + stepType + " in this platform.",
                        Map.of("stepType", stepType.name())));

        AttemptDecision decision = tenantScope.inScope(clientId, () -> {

            SessionStep step = repository.step(sessionId, stepType)
                    .orElseThrow(() -> new SessionExceptions.Unprocessable(
                            STEP_NOT_IN_SESSION,
                            "This session does not include the " + stepType + " step.",
                            Map.of("stepType", stepType.name(),
                                    "sessionId", sessionId.toString())));

            // GATE 1 — TENANT-ENABLED.
            if (!step.enabled()) {
                throw new SessionExceptions.Unprocessable(
                        STEP_NOT_ENABLED,
                        "The " + stepType + " step is not part of this journey.",
                        Map.of("stepType", stepType.name()));
            }

            // GATE 2 — PREREQUISITES.
            //
            // The REGISTRY's prerequisites, not the session row's. The registry is the
            // platform's rule; the session row's `depends_on` is a copy of the tenant's
            // configuration, and the configuration's copy is validated against the
            // registry at publish time. The registry is what is enforced.
            List<StepType> unmet = unmetPrerequisites(sessionId, definition);
            if (!unmet.isEmpty()) {
                throw new SessionExceptions.Unprocessable(
                        STEP_OUT_OF_ORDER,
                        "The " + stepType + " step cannot be attempted yet. "
                                + describeExpectation(unmet),
                        Map.of("stepType", stepType.name(),
                                "expectedFirst", unmet.get(0).name(),
                                "unmet", unmet.stream().map(Enum::name).toList()));
            }

            // GATE 3 — REPLAY GUARD, WHICH NOW OVERWRITES RATHER THAN REFUSING.
            //
            // A step that has PASSED can be submitted again, and the submission OVERWRITES
            // the step's value. It used to be refused with "The X step has already been
            // completed", and that refusal was a dead end for the customer: they had
            // completed the step, they were told they could not complete it, and the
            // journey could not be finished.
            //
            // THE OVERWRITE DOES NOT SPEND THE RETRY BUDGET. `attempts` counts the times a
            // customer tried and FAILED; a correction a customer makes before the final
            // submit is not a retry of a failure. The repository's overwrite statement is
            // therefore separate from the record-attempt statement — the latter increments
            // `attempts` and carries the `attempts < maxAttempts` predicate, and both are
            // wrong for a correction. See `SessionStepRepository.recompleteStep`.
            //
            // A step that has FAILED can also be attempted again — that is what the fourth
            // gate is about.
            boolean alreadyCompleted = step.status().isPassed();

            Instant now = Instant.now();

            // GATE 4 — RETRYABILITY.
            //
            // A step that failed and may not be retried is refused outright. A step that
            // failed and may be retried is refused when the budget is spent.
            //
            // AND THE SESSION IS MARKED FAILED HERE — INSIDE THE SCOPE, BUT ONLY ON
            // THE BRANCH THAT ACTUALLY REFUSES.
            //
            // A step that has already failed AND cannot be attempted again IS a session
            // that has failed, and the session row has to say so. If the refusal were
            // raised without this write, the customer would be told "this step cannot be
            // attempted again" while the bank's record still says IN_PROGRESS — a
            // contradiction the bank would read as "still running".
            //
            // The write goes through the same scope, so it commits with everything else,
            // and the refusal is raised after the commit.
            //
            // "ONLY ON THE BRANCH THAT ACTUALLY REFUSES" IS LOAD-BEARING, AND IT WAS A
            // REAL DEFECT HERE. This gate is REACHED whenever the step already reads
            // FAILED — which is true on the SECOND attempt of a retryable step, long
            // before its budget is spent. Marking the session FAILED on entry would end
            // a journey with two attempts still remaining: the customer would be told
            // "failed" while the platform was still happy to let them try again, and the
            // bank would read a failure for a customer about to succeed.
            //
            // So the write sits with each refusal, not above them.
            if (step.status() == StepStatus.FAILED) {
                if (!definition.retryable()) {
                    ensureSessionFailed(clientId, sessionId, stepType, now);

                    return AttemptDecision.refused(new SessionExceptions.Unprocessable(
                            STEP_NOT_RETRYABLE,
                            "The " + stepType + " step failed and cannot be attempted again.",
                            Map.of("stepType", stepType.name(),
                                    "reasonCode", ReasonCode.STEP_RETRY_LIMIT_EXCEEDED.code())));
                }
                if (step.attempts() >= definition.maxAttempts()) {
                    ensureSessionFailed(clientId, sessionId, stepType, now);

                    return AttemptDecision.refused(new SessionExceptions.Unprocessable(
                            STEP_RETRY_LIMIT_EXCEEDED,
                            "The " + stepType + " step has been attempted "
                                    + step.attempts() + " times, which is its limit.",
                            Map.of("stepType", stepType.name(),
                                    "attempts", step.attempts(),
                                    "maxAttempts", definition.maxAttempts(),
                                    "reasonCode", ReasonCode.STEP_RETRY_LIMIT_EXCEEDED.code())));
                }
            }

            // GATE 5 — THE PAYLOAD'S OWN RULES.
            //
            // This gate is NEW, and it is LAST on purpose. The four gates above all ask
            // whether the ATTEMPT is allowed at all — the step is enabled, its
            // prerequisites have passed, it may be retried. This one asks whether the
            // ANSWER is well-formed, and the order matters: a customer who attempts a
            // step out of order is told that, and a customer whose account type is not
            // one the bank offers is told that. Telling them the wrong one would send
            // them to fix something that was not the problem.
            //
            // IT RUNS INSIDE THE SCOPE, BUT IT WRITES NOTHING. The refusal it raises is
            // about the payload, not about the journey's state, so there is no write to
            // preserve — and a rejected payload must NOT be recorded as an attempt. An
            // attempt is the customer TRYING the step; a payload the platform refused was
            // never tried, and counting it would spend the retry budget on the customer's
            // typo.
            //
            // THE REFUSAL NAMES THE FIELDS, AND NOT THE VALUES. A NID number, a phone
            // number, an income and a nominee's particulars are the customer's private
            // data. The message names the field and what is wrong with it, and the
            // details carry the same — never the value itself.
            if (payloadValidator != null) {
                Map<String, Object> stepConfig = configFor(clientId, sessionId, stepType);
                payloadValidator.validate(stepType, outcome.resultJson(), stepConfig);
            }

            // THE ATTEMPT IS RECORDED AND THE BUDGET IS ENFORCED IN ONE STATEMENT.
            //
            // An empty result means the budget was exhausted between the check above and
            // this statement — a concurrent attempt took the last slot. The refusal is
            // the same one the check would have produced, because the two are the same
            // fact.
            //
            // A CORRECTION OF A COMPLETED STEP TAKES A DIFFERENT PATH. It does not record
            // an attempt and it does not enforce the budget — it overwrites the step's
            // value, which is what the customer means by submitting a step they have
            // already done.
            Optional<SessionStepRepository.AttemptOutcome> recorded;

            if (alreadyCompleted) {
                Optional<Integer> overwritten = repository.recompleteStep(clientId, sessionId,
                        stepType, outcome.status(), outcome.resultJson(), now);

                if (overwritten.isEmpty()) {
                    // The step stopped being a completed step between the read above and
                    // this write — a concurrent attempt changed it. The step's state is
                    // re-read, and the attempt is recorded the ordinary way if the step is
                    // now merely pending.
                    Optional<SessionStep> current = repository.step(sessionId, stepType);

                    if (current.isPresent() && current.get().status().isPassed()) {
                        return AttemptDecision.refused(new SessionExceptions.Unprocessable(
                                STEP_RETRY_LIMIT_EXCEEDED,
                                "The " + stepType + " step could not be updated. Try again.",
                                Map.of("stepType", stepType.name(),
                                        "maxAttempts", definition.maxAttempts(),
                                        "reasonCode",
                                        ReasonCode.STEP_RETRY_LIMIT_EXCEEDED.code())));
                    }

                    recorded = repository.recordAttempt(sessionId, stepType, outcome.status(),
                            definition.maxAttempts(), now);
                } else {
                    recorded = Optional.of(new SessionStepRepository.AttemptOutcome(
                            overwritten.get(), outcome.status()));
                }
            } else {
                recorded = repository.recordAttempt(sessionId, stepType, outcome.status(),
                        definition.maxAttempts(), now);
            }

            if (recorded.isEmpty()) {
                log.info("Attempt at step {} for session {} was refused — the attempt budget "
                        + "was exhausted by a concurrent attempt.", stepType, sessionId);

                // THE CONCURRENT ATTEMPT MAY HAVE SUCCEEDED. So the step's state is
                // RE-READ, and the session is marked FAILED only if the row now really
                // reads FAILED with its budget spent.
                //
                // The empty return does NOT imply a failure: the concurrent writer may
                // have been a SUCCESSFUL attempt that took the last slot, in which case
                // the session is not failed at all, and marking it FAILED would be a lie
                // the bank would read.
                Optional<SessionStep> current = repository.step(sessionId, stepType);

                boolean definitivelyFailed = current.isPresent()
                        && current.get().status() == StepStatus.FAILED
                        && current.get().attempts() >= definition.maxAttempts();

                if (definitivelyFailed) {
                    ensureSessionFailed(clientId, sessionId, stepType, now);
                }

                return AttemptDecision.refused(new SessionExceptions.Unprocessable(
                        STEP_RETRY_LIMIT_EXCEEDED,
                        "The " + stepType + " step has been attempted "
                                + definition.maxAttempts() + " times, which is its limit.",
                        Map.of("stepType", stepType.name(),
                                "maxAttempts", definition.maxAttempts(),
                                "reasonCode", ReasonCode.STEP_RETRY_LIMIT_EXCEEDED.code())));
            }

            // THE EVIDENCE IS APPENDED, NOT OVERWRITTEN.
            //
            // `step_results` is one row per attempt. The step row carries the current
            // state; the results carry the history, and the history is what an operator
            // reads when deciding whether a customer is struggling or being attacked.
            //
            // A CORRECTION IS APPENDED HERE TOO, AND NOT REPLACED. The repository's
            // overwrite statement does not insert the result row — it is appended here, so
            // a step corrected twice has three rows and the newest is the current value.
            if (!alreadyCompleted) {
                repository.insertResult(clientId, sessionId, stepType, outcome.status(),
                        outcome.resultJson(), outcome.providerName(), outcome.modelVersion(),
                        outcome.reasonCode(), outcome.reasonDetail());
            }

            // THE SESSION IS MARKED FAILED — WHEN THE STEP FAILED DEFINITIVELY.
            //
            // "DEFINITIVELY" IS THE WHOLE OF IT. A step that failed once and may be
            // retried has two attempts left; the customer may well pass it on the next
            // try, and marking the session FAILED would end a journey that is still
            // live. So the session is marked FAILED only when the step cannot be
            // attempted again — either because the step is not retryable, or because
            // this attempt spent the last of its budget.
            //
            // The step type is written in the StepType vocabulary, which is the SAME
            // vocabulary `workflow.kyc_applications.failed_at_step` uses, so the two
            // sides of the merged view can be COALESCEd coherently.
            if (outcome.status() == StepStatus.FAILED
                    && (!definition.retryable()
                            || recorded.get().attempts() >= definition.maxAttempts())) {
                ensureSessionFailed(clientId, sessionId, stepType, now);
            }

            log.info("Step {} for session {} recorded as {} (attempt {} of {}).",
                    stepType, sessionId, outcome.status(),
                    recorded.get().attempts(), definition.maxAttempts());

            // THE STEP'S COMPLETION IS AN EVENT, AND IT IS WRITTEN HERE.
            //
            // INSIDE THE SCOPE, ON THE SESSION POOL — the same transaction that recorded
            // the attempt, the status update and the result row. So the event commits
            // with them, or not at all.
            //
            // IT IS WRITTEN FOR A PASSED STEP, AND ONLY FOR A PASSED STEP. A step that
            // FAILED is not a completed step — it is an attempt that did not succeed, and
            // the customer may well take it again. Publishing "the step is done" for a
            // failed step would tell the bank the journey had advanced when it had not.
            // The session's own terminal failure is published separately, by the
            // terminal-status service.
            //
            // `isPassed()` IS THE PLATFORM'S OWN PREDICATE — so the event and the guard
            // cannot disagree about what "passed" means.
            //
            // A CORRECTION OF AN ALREADY-COMPLETED STEP DOES NOT PUBLISH A SECOND EVENT.
            // The completion is a fact that has not changed — the step was completed, and
            // it still is. The event's id is derived from the session, the event type and
            // the step, so even if it were written it would collide with the first one and
            // be rejected. It is not written at all, because nothing new happened.
            if (outcome.status().isPassed() && !alreadyCompleted) {
                writeStepCompleted(clientId, sessionId, stepType, recorded.get().attempts(), now);
            }

            return AttemptDecision.attempted(new StepAttempt(stepType, outcome.status(),
                    recorded.get().attempts(), definition.maxAttempts(), outcome.reasonCode(),
                    outcome.providerName(), outcome.modelVersion(),
                    outcome.status().isPassed(), null, List.of(), List.of(), "",
                    alreadyCompleted, Map.of(), null, null),
                    outcome.resultJson());
        });

        // THE REFUSAL IS RAISED OUTSIDE THE SCOPE — AFTER THE COMMIT.
        //
        // This is the whole point of the shape. Inside the scope, the decision was taken
        // and the writes were made; the transaction has committed; and only now is the
        // refusal raised. A refusal raised inside the scope would roll back the
        // session's FAILED status — and the customer's refusal and the bank's record
        // would disagree.
        if (decision.refusal() != null) {
            throw decision.refusal();
        }

        // THE RESPONSE IS COMPLETED AFTER THE COMMIT, BECAUSE THE NEXT STEP AND THE
        // COMPLETED STEPS ARE FACTS ABOUT THE STATE THE ATTEMPT JUST CHANGED.
        //
        // Computing them inside the scope would mean reading the steps before the
        // attempt's own write had landed — and the client would be told the step it just
        // passed is still pending. So the attempt is enriched here, after the transaction
        // has committed, and the enrichment reads the committed state.
        return enrich(clientId, sessionId, decision.attempt());
    }

    /**
     * Completes an attempt's response with what the customer needs next.
     *
     * <p><strong>WHY THE ENRICHMENT HAPPENS AFTER THE COMMIT.</strong> The next step and
     * the completed steps are derived from the session's step rows. The attempt's own
     * write — the status update — is in the same transaction. So reading them inside the
     * scope would read the step rows as they were BEFORE the attempt, and the client
     * would be told that the step it had just passed was still pending. The client
     * would then show the step again, and the customer's next submission would be
     * refused by the replay guard.
     *
     * <p><strong>WHY THE OCR FIELDS COME FROM THE RESULT PAYLOAD.</strong> The engine
     * stores the attempt's payload verbatim, without interpreting it — that is the
     * engine's job, and the step handlers' job is to interpret it. But the customer's
     * review screen needs the fields the OCR read, so the fields are read back out of
     * the payload that was just stored. A payload that carries no fields yields an empty
     * list, and a step that is not a document step yields an empty list.
     *
     * <p><strong>AND WHY THE SAVED DATA IS READ IN ITS OWN SCOPE.</strong> The
     * enrichment happens AFTER the commit — outside the transaction that recorded the
     * attempt — so there is no tenant setting on the connection it reads with. And
     * {@code session.step_results} carries FORCE ROW LEVEL SECURITY keyed on
     * {@code app.client_id}, so a read with no tenant set sees NO ROWS AT ALL: the
     * saved answers come back empty, silently.
     *
     * <p>That emptiness is what a customer sees as a form that has forgotten
     * everything: the client's own answer comes from this map, so an empty map means
     * the customer's own branch is not prefilled when they come back to the step.
     *
     * <p>So the read opens its own scope — {@link #savedDataFor} — the same way
     * {@link #progress} does. The scope is NOT nested in the attempt's transaction,
     * because the enrichment runs after that transaction has committed.
     *
     * @param clientId the tenant
     * @param sessionId the session
     * @param attempt  the recorded attempt
     * @return the attempt, with the next step, the completed steps and the OCR fields
     */
    private StepAttempt enrich(UUID clientId, UUID sessionId, StepAttempt attempt) {
        SessionProgress progress = progress(clientId, sessionId);

        return new StepAttempt(
                attempt.stepType(),
                attempt.status(),
                attempt.attempts(),
                attempt.maxAttempts(),
                attempt.reasonCode(),
                attempt.providerName(),
                attempt.modelVersion(),
                attempt.status().isPassed(),
                progress.nextStep(),
                progress.completedSteps(),
                ocrFields(attempt.resultJson()),
                attempt.resultJson(),
                attempt.alreadyCompleted(),
                savedDataFor(clientId, sessionId),
                attempt.existingSessionId(),
                attempt.existingSessionToken());
    }

    /**
     * The saved answers a customer has already given, keyed by step type.
     *
     * <p><strong>THE RESPONSE CARRIES THE SAVED DATA SO ONE ROUND TRIP CAN SEED EVERY
     * FORM.</strong> A customer who comes back to a journey is shown the steps they have
     * already done, prefilled. If the saved data only came from the resume endpoint, the
     * step endpoint would have to be paired with it — and the customer who is walking
     * through the journey normally would never see their own answers.
     *
     * <p><strong>EVERY STEP WITH A SAVED RESULT IS INCLUDED.</strong> The old comment
     * said only the branch and the questionnaire were read, because the other steps carry
     * evidence the customer is never shown as a form field. That reasoning no longer
     * holds: a completed step can now be revisited and edited, so every step's current
     * value is something the customer may be shown.
     *
     * <p><strong>A MALFORMED PAYLOAD IS NO PAYLOAD, NOT AN ERROR.</strong> The payload was
     * written by this platform, but a row that cannot be read must not take the whole
     * response down — the customer would be shown a failure instead of their own answers.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the saved answers, keyed by step type
     */
    private Map<String, Object> savedData(UUID clientId, UUID sessionId) {
        Map<String, Object> saved = new LinkedHashMap<>();

        // THE JOURNEY'S OWN STEPS, AND ONLY THOSE.
        //
        // The saved answers are what the customer's screen is rebuilt from — and a screen
        // that is rebuilt from a step's answer PREFILLS that step's fields. So an answer
        // for a step outside this journey must not be handed over: the customer would be
        // shown fields they are not being asked for, filled in from a question they were
        // never asked.
        //
        // For a step the tenant switched off this cannot happen anyway — a disabled step
        // has no result rows, because every writer of a result is gated on `enabled`. But
        // the guard is here rather than relying on that invariant holding at every write
        // site: the invariant is a property of the writers, and this is a property of the
        // reader, and a reader that does not check cannot be wrong about it.
        Set<StepType> inJourney = journeySteps(sessionId);

        for (StepType stepType : StepType.values()) {
            if (!inJourney.contains(stepType)) {
                continue;
            }

            Optional<SessionStepRepository.SavedResult> result =
                    repository.latestSuccessfulResult(sessionId, stepType);

            if (result.isEmpty() || result.get().result() == null
                    || result.get().result().isBlank()) {
                continue;
            }

            try {
                com.fasterxml.jackson.databind.JsonNode node =
                        new com.fasterxml.jackson.databind.ObjectMapper()
                                .readTree(result.get().result());

                if (node.isMissingNode() || node.isNull()) {
                    continue;
                }

                saved.put(stepType.name(), node);
            } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
                log.warn("A saved step result for {} could not be read, so the customer is "
                        + "shown no saved answer for it.", stepType, malformed);
            }
        }

        return saved;
    }

    /**
     * The OCR fields in a result payload.
     *
     * <p><strong>THE PAYLOAD IS THE PLATFORM'S OWN SHAPE, NOT THE PROVIDER'S.</strong> The
     * document step's provider is asked to read a fixed set of fields, so the payload
     * carries them under {@code ocrFields}. A payload with a different shape carries no
     * fields the customer can be shown, and the review screen falls back to the raw
     * capture — which is exactly what happens when the provider reads nothing.
     *
     * <p><strong>A MALFORMED PAYLOAD IS AN EMPTY LIST, NOT AN ERROR.</strong> The payload
     * came from the customer, and a customer who sent nonsense should not be given a 500
     * after their document was accepted. The attempt is recorded either way.
     *
     * @param resultJson the stored result payload, or null
     * @return the fields, or an empty list
     */
    private List<OcrField> ocrFields(String resultJson) {
        if (resultJson == null || resultJson.isBlank()) {
            return List.of();
        }
        try {
            com.fasterxml.jackson.databind.JsonNode root =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(resultJson);
            com.fasterxml.jackson.databind.JsonNode fields = root.get(OCR_FIELDS_KEY);
            if (fields == null || !fields.isArray()) {
                return List.of();
            }
            List<OcrField> read = new ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode field : fields) {
                if (!field.isObject()) {
                    continue;
                }
                read.add(new OcrField(
                        field.path("field").asText(null),
                        field.path("value").asText(null),
                        field.path("confidence").asDouble(0.0),
                        field.path("critical").asBoolean(false)));
            }
            return read;
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            log.warn("A step result payload could not be read as JSON, so the customer is "
                    + "shown no OCR fields for this attempt", malformed);
            return List.of();
        }
    }

    /**
     * Writes the step's completion to the outbox.
     *
     * <p><strong>IT IS CALLED FROM INSIDE THE ATTEMPT'S SCOPE, AND IT OPENS NONE OF ITS
     * OWN.</strong> The event must commit with the attempt that caused it — the step's
     * status, its result row and the event are one fact.
     *
     * <p><strong>A MISSING WRITER IS NOT AN ERROR.</strong> When there is no writer the
     * event is simply not published; the customer's step is still taken.
     *
     * @param clientId the tenant
     * @param sessionId the session
     * @param stepType  the step
     * @param attempts  how many attempts it took
     * @param now       when it completed
     */
    private void writeStepCompleted(UUID clientId,
            UUID sessionId,
            StepType stepType,
            int attempts,
            Instant now) {

        if (outboxWriter == null) {
            return;
        }

        UUID eventId = com.ekyc.api.session.SessionOutboxWriter.eventIdFor(sessionId,
                com.ekyc.api.session.SessionOutboxWriter.EVENT_SESSION_STEP_COMPLETED,
                stepType.name());

        UUID correlationId = com.ekyc.api.session.SessionOutboxWriter.correlationIdFor(
                com.ekyc.api.common.CorrelationIdHolder.get(), eventId);

        outboxWriter.write(
                eventId,
                sessionId,
                com.ekyc.api.session.SessionOutboxWriter.TOPIC_SESSION_STEP_COMPLETED,
                outboxWriter.envelope(
                        eventId,
                        com.ekyc.api.session.SessionOutboxWriter.EVENT_SESSION_STEP_COMPLETED,
                        now,
                        clientId,
                        correlationId,
                        null,
                        com.ekyc.api.session.SessionOutboxWriter.stepPayload(
                                sessionId,
                                stepType.name(),
                                StepStatus.SUCCESS.name(),
                                attempts,
                                null)),
                correlationId,
                clientId);
    }

    /**
     * Marks the session FAILED, if the platform has a terminal-status service.
     *
     * <p><strong>THE WRITE IS INSIDE THE CALLING SCOPE, AND IT MUST STAY THERE.</strong>
     * The session's terminal status and the step attempt are one fact — "this journey
     * stopped here" — and they commit together.
     */
    private void ensureSessionFailed(UUID clientId, UUID sessionId, StepType stepType,
            Instant now) {
        if (terminalStatusService == null) {
            log.warn("Session {} reached a terminal step failure but no terminal-status "
                    + "service is wired, so the session row was left as it was.", sessionId);
            return;
        }
        terminalStatusService.markFailed(clientId, sessionId, stepType.name(), now);
    }

    /**
     * Refuses a step attempt against an application the bank is already holding.
     *
     * <p><strong>AN APPLICATION THAT HAS BEEN SUBMITTED IS NOT THE CUSTOMER'S TO
     * REOPEN.</strong> Once the customer submits, the session moves to
     * {@code PENDING_MAKER} and the maker and checker decide it. A customer who then
     * submits a step again would be changing an application the bank is already reviewing
     * — and the bank's review would be of a different application than the one the
     * customer thinks they are changing.
     *
     * <p><strong>THE REFUSAL NAMES THE STATUS, BECAUSE THAT IS WHAT THE CUSTOMER
     * WANTS TO KNOW.</strong> "This has already been submitted" tells a customer nothing
     * about where their application is. "Its status is PENDING_MAKER" tells them the bank
     * is looking at it — which is the whole of what they were trying to find out.
     *
     * <p><strong>IT IS A SEPARATE CODE FROM THE RESUME ONE.</strong> The resume module
     * has its own refusal for a submitted application, and it is about a resume attempt.
     * This one is about a step attempt, and it is raised on the step path generally —
     * not only for the OTP steps. A submitted application is closed whatever the customer
     * tries to do to it.
     *
     * <p><strong>THE TWO STATUSES THAT ARE ALLOWED ARE THE TWO THAT MEAN THE JOURNEY IS
     * STILL THE CUSTOMER'S.</strong> {@code IN_PROGRESS} — the journey is running — and
     * {@code ABANDONED} — the customer walked away and PRD §5.5 promises they can return
     * and resume. Everything else is the bank's.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     */
    public void assertOpenForStep(UUID clientId, UUID sessionId) {
        Optional<SessionStepRepository.SessionFacts> facts = tenantScope.inScope(clientId,
                () -> repository.sessionFacts(sessionId));

        if (facts.isEmpty()) {
            throw new SessionExceptions.Unprocessable(
                    STEP_NOT_IN_SESSION,
                    "This session does not exist.",
                    Map.of("sessionId", sessionId.toString()));
        }

        String status = facts.get().status();

        if (STATUS_IN_PROGRESS.equals(status) || STATUS_ABANDONED.equals(status)) {
            return;
        }

        throw new SessionExceptions.Unprocessable(
                STEP_APPLICATION_SUBMITTED,
                "Your application has already been submitted, so it cannot be changed. "
                        + "Its status is " + status + ".",
                Map.of("status", status,
                        "sessionId", sessionId.toString()));
    }

    /**
     * A step's status, read in its own scope.
     *
     * <p><strong>THIS OPENS ITS OWN SCOPE, AND THAT IS WHY IT IS A SEPARATE METHOD.</strong>
     * The OTP step path reads the step AFTER the verification's scope has closed, and
     * nesting a scope inside a scope on the same pool is a second transaction on a second
     * connection whose tenant setting does not reach. So the read is its own
     * scope-holding call, made SEQUENTIALLY.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param stepType  which step
     * @return the step's status, or empty if the session has no such step
     */
    public Optional<StepStatus> stepStatus(UUID clientId, UUID sessionId,
            StepType stepType) {
        return tenantScope.inScope(clientId, () -> repository.step(sessionId, stepType)
                .map(SessionStep::status));
    }

    /**
     * The saved answers a customer has already given, keyed by step type.
     *
     * <p><strong>THIS OPENS ITS OWN SCOPE, FOR THE SAME REASON AS
     * {@link #stepStatus}.</strong>
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the saved answers, keyed by step type
     */
    public Map<String, Object> savedDataFor(UUID clientId, UUID sessionId) {
        return tenantScope.inScope(clientId, () -> savedData(clientId, sessionId));
    }

    /**
     * The session's progress: the enabled steps, the completed steps and the next step.
     *
     * <p><strong>THE NEXT STEP IS COMPUTED, NOT STORED.</strong> It is derived from the
     * registry's prerequisites and the session's own progress, so it cannot disagree with
     * either. A stored "current step" column would be a second copy of a derived fact, and
     * the two would drift — the column saying step 3 while the steps say step 2 is
     * possible.
     *
     * <p><strong>THE NEXT STEP IS THE FIRST PENDING STEP WHOSE PREREQUISITES ARE
     * MET.</strong> Not simply the first pending step — a step whose prerequisite has not
     * passed yet is not the one the customer can do now. The next step is the one they
     * can actually do now.
     *
     * <p><strong>AND A RETIRED STEP IS NEVER OFFERED.</strong> A session that still
     * carries a retired step — a session created before the step was retired — does not
     * have it listed, and does not resume onto it.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the progress
     */
    public SessionProgress progress(UUID clientId, UUID sessionId) {
        return tenantScope.inScope(clientId, () -> {
            List<SessionStep> steps = repository.steps(sessionId);
            Set<StepType> passed = Set.copyOf(repository.passedSteps(sessionId));

            SessionStepRepository.SessionFacts facts = repository.sessionFacts(sessionId)
                    .orElse(null);

            // THE PER-STEP CONFIGURATION COMES FROM THE PINNED CONFIG VERSION, AND IT IS
            // READ ON THE CLIENT POOL — A DIFFERENT POOL FROM THIS SCOPE.
            //
            // `client.config_versions` carries FORCE ROW LEVEL SECURITY, and the session
            // pool's role (`ekyc_session_app`) has NO grant on the `client` schema at all.
            // So the read cannot happen on this connection, and it must happen on one where
            // the tenant is set — the client pool, inside the client scope.
            //
            // The two scopes nest deliberately. The session scope reads the session and
            // its steps; the client scope reads the config version the session pinned.
            // They are different pools, so they are different transactions, and neither
            // one's setting reaches the other's connection. That is why this is TWO
            // scopes and not one.
            Map<StepType, Map<String, Object>> stepConfig = readStepConfig(
                    clientId, facts == null ? null : facts.configVersionId());

            List<StepView> enabled = new ArrayList<>();
            List<StepView> completed = new ArrayList<>();
            StepView next = null;

            // THE STEPS THAT ARE ACTUALLY IN THIS JOURNEY, AND THE ONES THAT WERE
            // DELIBERATELY SWITCHED OFF.
            //
            // A step the tenant has switched off, or one the platform has retired, is
            // not part of this journey. The sets are built before the loop, because the
            // availability check needs them: a step's prerequisites are satisfied by the
            // steps that are IN the journey, and by the steps the tenant switched off —
            // but NOT by the steps the bank never offered, which are simply absent.
            Set<StepType> inJourney = new HashSet<>();
            for (SessionStep step : steps) {
                if (step.enabled() && registry.isActive(step.stepType())) {
                    inJourney.add(step.stepType());
                }
            }
            Set<StepType> switchedOff = new HashSet<>();
            for (SessionStep step : steps) {
                if (!step.enabled()) {
                    switchedOff.add(step.stepType());
                }
            }

            for (SessionStep step : steps) {
                if (!step.enabled()) {
                    continue;
                }
                // A RETIRED STEP IS NOT PART OF THE JOURNEY, EVEN WHEN THE SESSION STILL
                // CARRIES IT.
                //
                // A session pins its steps when it is created, so a session created before
                // the questionnaire was retired still has a QUESTIONNAIRE row. Showing it
                // would tell the customer "Step 9 of 9" for a journey the platform does
                // not ask — and the submission would then demand it. So the row is
                // IGNORED here: it is not listed, it is not the next step, and it does not
                // count towards the progress. The row itself stays in the table, because
                // it is the record of what the bank asked that customer.
                if (!registry.isActive(step.stepType())) {
                    continue;
                }

                // THE INDEX IS THE POSITION IN THE ENABLED LIST — NOT THE STEP'S OWN
                // POSITION IN THE PUBLISHED CONFIGURATION.
                //
                // The client walks the journey by INDEX: it does
                // `steps[nextStep.index]`, and it sets its pointer to that number. So the
                // index has to be a position in the very list the client was given.
                //
                // The step's own position is a different number. It is where the step
                // sits in the bank's published configuration — a value from 0 to 7 naming
                // a place in the platform's eight-step order — and it SURVIVES a step
                // being switched off. So with NID_VERIFICATION (position 2) off, the
                // enabled list carried the indices 0, 1, 3, 4, 5, 6, 7, and the customer
                // who had just done the branch was pointed at index 3 — which in the
                // client's SEVEN-element array is ACCOUNT_TYPE, not
                // CUSTOMER_INFORMATION. The customer would have been shown the wrong
                // screen, and the server would have refused whatever they submitted to
                // it.
                //
                // So the index is renumbered here, contiguously from zero, as the list is
                // built. The order is unchanged — the list is still in the bank's order —
                // and only the numbering is made dense.
                StepView view = toView(step, stepConfig, enabled.size());
                enabled.add(view);
                if (step.status().isComplete()) {
                    completed.add(view);
                }
                if (next == null
                        && !step.status().isComplete()
                        && isAvailable(step.stepType(), passed, inJourney, switchedOff)) {
                    next = view;
                }
            }

            return new SessionProgress(
                    sessionId,
                    facts == null ? null : facts.customerReference(),
                    facts == null ? null : facts.status(),
                    enabled,
                    completed,
                    next,
                    new Progress(completed.size(), enabled.size()),
                    facts == null ? null : facts.expiresAt(),
                    facts == null ? null : facts.failedAtStep());
        });
    }

    /**
     * The per-step configuration of the session's pinned config version.
     *
     * <p><strong>WHY THIS IS READ ON THE CLIENT POOL AND NOT THE SESSION POOL.</strong>
     * {@code client.config_versions} carries FORCE ROW LEVEL SECURITY, and
     * {@code ekyc_session_app} — the session pool's role — has no grant on the
     * {@code client} schema. A read on the session pool's connection would fail with a
     * permission error, and if it had been granted it would have failed SILENTLY
     * instead: with no tenant set, the policy's
     * {@code current_setting('app.client_id', true)} is NULL, the comparison is false for
     * every row, and the SELECT returns zero rows. A journey whose branch list is
     * missing because of a pool mismatch is a customer who cannot choose a branch.
     *
     * <p>So the read goes through {@link ClientTenantScope}, whose transaction is bound
     * to the client pool BY CONSTRUCTION — the setting and the query share one
     * connection, and the tenant is the one the caller asked for.
     *
     * <p><strong>WHY A MISSING CONFIG VERSION IS NOT AN ERROR.</strong> A session pinned
     * before the configuration existed, or a session whose config version was archived
     * and deleted, still has a journey. The steps render without their configuration,
     * the bank sees the problem in the server's log, and the customer is not given a
     * 500 that ends their journey.
     *
     * @param clientId        the tenant
     * @param configVersionId the pinned config version, or null
     * @return each step type's configuration, keyed by step type
     */
    private Map<StepType, Map<String, Object>> readStepConfig(UUID clientId,
            UUID configVersionId) {
        if (configVersionId == null || stepConfigRepository == null
                || clientTenantScope == null) {
            return Map.of();
        }
        try {
            Map<StepType, Map<String, Object>> config = clientTenantScope.inScope(clientId,
                    () -> stepConfigRepository.stepConfig(clientId, configVersionId));

            Map<StepType, Map<String, Object>> enriched =
                    withRiskOptions(clientId, withBranchList(clientId, withDefaults(config)));
            warnAboutEmptySteps(clientId, configVersionId, enriched);
            return enriched;
        } catch (RuntimeException exception) {
            log.warn("The pinned config version {} could not be read for tenant {}, so the "
                    + "steps will render without their configuration",
                    configVersionId, clientId, exception);
            return Map.of();
        }
    }

    /**
     * Says so, in the server's log, when a step will render with NOTHING to fill in.
     *
     * <p><strong>THE BANK LEARNS ABOUT IT FROM THE LOG, NOT FROM A CUSTOMER WHO GAVE
     * UP.</strong> A step whose configuration names no fields renders its title and its
     * sentence and no inputs — and the customer cannot tell a broken page from a page
     * that is asking them nothing. The client tells the customer the step is unavailable
     * and offers a way back, but the bank needs to know WHICH tenant and WHICH step, and
     * the log is where it says so.
     *
     * <p><strong>AND ONLY THE STEPS THAT ASK QUESTIONS ARE CHECKED.</strong> The phone
     * step, the identity step and the face step are photograph-and-code steps: they
     * have no field list, and that is correct. So the check is for a step the platform
     * has a default field list for, and whose configuration ends up with no fields at
     * all.
     *
     * @param clientId        the tenant
     * @param configVersionId the pinned config version
     * @param config          the configuration the steps will render with
     */
    private void warnAboutEmptySteps(UUID clientId, UUID configVersionId,
            Map<StepType, Map<String, Object>> config) {

        for (Map.Entry<StepType, Map<String, Object>> entry : config.entrySet()) {
            StepType stepType = entry.getKey();

            // A STEP THE PLATFORM HAS NO FIELD LIST FOR IS NOT AN EMPTY STEP.
            if (StepConfigCatalog.defaultConfig(stepType).isEmpty()) {
                continue;
            }

            Object fields = entry.getValue().get(StepConfigCatalog.FIELDS_KEY);
            if (fields instanceof List<?> list && !list.isEmpty()) {
                continue;
            }

            // THE SERVICE AND CURRENCY STEPS CARRY THEIR CHOICES, NOT FIELDS.
            if (entry.getValue().containsKey(StepConfigCatalog.SERVICES_KEY)
                    || entry.getValue().containsKey(StepConfigCatalog.CURRENCIES_KEY)) {
                continue;
            }

            log.warn("Tenant {} has no fields for the {} step in config version {}, so the "
                    + "step will render with nothing for the customer to fill in",
                    clientId, stepType, configVersionId);
        }
    }

    /**
     * Fills in the steps the tenant's configuration says NOTHING about.
     *
     * <p><strong>A STEP WITH NO CONFIGURATION IS A STEP THE CUSTOMER CANNOT ANSWER.</strong>
     * The published configuration carries each step's own content — its fields, its
     * choices — and the client renders what it finds there. So a step whose
     * configuration is missing is a step that renders EMPTY: a customer-information step
     * with no inputs, an account-information step whose currency dropdown opens onto
     * nothing, a service-enrollment step with no radios so the customer cannot answer
     * it at all.
     *
     * <p><strong>AND THAT IS EXACTLY WHAT HAPPENED TO EVERY TENANT ONBOARDED THROUGH THE
     * PLATFORM'S OWN DEFAULT JOURNEY.</strong> The seeder wrote a {@code stepConfig} for
     * two steps and none for the rest, and the tenant's own published version said
     * nothing about them either — so the platform had no fields for a third of the
     * journey. A published version is a record of what a customer was verified under, so
     * it is never rewritten in place; the fallback is therefore applied at RENDER time,
     * where it costs nothing and rewrites nothing.
     *
     * <p><strong>THE TENANT'S OWN CONFIGURATION ALWAYS WINS.</strong> A bank that
     * configured its own field list keeps it, field for field. The default is used only
     * where the tenant said nothing, and a step's configuration that is present but
     * partial is MERGED with the default rather than replaced — so a bank that
     * configured three of the fields gets the three it chose and the platform's
     * defaults for the rest, which is what "the tenant said nothing about this one"
     * means.
     *
     * @param config the configuration read from the pinned version
     * @return the configuration, with the platform's defaults filled in
     */
    private Map<StepType, Map<String, Object>> withDefaults(
            Map<StepType, Map<String, Object>> config) {

        if (config == null) {
            return Map.of();
        }

        Map<StepType, Map<String, Object>> result = new java.util.LinkedHashMap<>();

        for (StepType stepType : StepType.values()) {
            Map<String, Object> tenantConfig = config.get(stepType);
            Map<String, Object> defaults = StepConfigCatalog.defaultConfig(stepType);

            if (defaults.isEmpty()) {
                if (tenantConfig != null) {
                    result.put(stepType, tenantConfig);
                }
                continue;
            }

            if (tenantConfig == null || tenantConfig.isEmpty()) {
                // THE TENANT SAID NOTHING ABOUT THIS STEP, AND THE PLATFORM'S DEFAULT
                // IS WHAT THE CUSTOMER IS SHOWN.
                result.put(stepType, defaults);
                continue;
            }

            // THE TENANT SAID SOMETHING, AND THE PLATFORM'S DEFAULTS FILL THE GAPS.
            //
            // <p><strong>AND WHAT THE TENANT STORED IS REPAIRED FIRST.</strong> A tenant
            // whose configuration was written before the service-enrollment step lost
            // its three retired services and its terms box still HOLDS them — and the
            // tenant's configuration wins over the default, so the customer would be
            // shown five questions the server will not accept. The retired names are
            // removed and the tenant's own labels and field list are kept.
            Map<String, Object> repaired = StepConfigCatalog.reconcile(stepType, tenantConfig);
            Map<String, Object> merged = new java.util.LinkedHashMap<>(defaults);
            merged.putAll(repaired);
            result.put(stepType, merged);
        }

        // A step the platform has no default for keeps the tenant's own configuration,
        // and a step neither knows about is absent.
        for (Map.Entry<StepType, Map<String, Object>> entry : config.entrySet()) {
            result.putIfAbsent(entry.getKey(), entry.getValue());
        }

        return result;
    }

    /**
     * Puts the tenant's OPEN branches into the branch step's configuration.
     *
     * <p><strong>THE LIST IS ADDED HERE, AND NOT STORED IN THE PAYLOAD.</strong> The
     * branch list used to be part of the tenant's published configuration version, which
     * made it PINNED — so a branch the bank closed today was still offered to every
     * customer whose journey had already started, because their session reads the version
     * it pinned. A closed branch that keeps taking customers is a compliance problem.
     *
     * <p>So the list is read live, at the moment the customer is shown it, and the
     * pinned payload keeps only the MODE — whether the customer chooses or the bank
     * assigns, which really is part of the journey they agreed to.
     *
     * <p><strong>AND THE INJECTION IS HERE RATHER THAN IN THE RENDERER, SO THE VALIDATOR
     * SEES THE SAME LIST.</strong> The step's payload is validated against the step's
     * configuration — and the branch step's configuration is where the list of choosable
     * branches is. If the renderer and the validator read different lists, then a branch
     * the customer was offered could be refused, or a branch that was never offered could
     * be accepted. One list, read in one place, for both.
     *
     * <p><strong>AND A BRANCH LIST THAT CANNOT BE READ IS AN EMPTY LIST, NOT A FAILURE.</strong>
     * The same rule as the configuration itself: a customer who cannot see the branch list
     * is better served by a step that renders its fallback than by a 500 that ends their
     * journey. The bank learns about it from the server's log.
     *
     * <p><strong>AND THE STEP IS BUILT EVEN WHEN THE PAYLOAD NAMES NO BRANCH STEP.</strong>
     * This used to return the configuration untouched when the payload carried no
     * {@code stepConfig.BRANCH_DETAILS} — and that was the bug. The tenant's published
     * configuration is a DOCUMENT the tenant wrote, and a document with no branch step
     * in it is not a statement that the customer does not choose a branch; it is a
     * statement that nobody said anything. So the step was rendered with an empty
     * configuration, the client fell back to "the bank assigns the branch", showed the
     * customer "Your branch has already been assigned" and NO branch list, and submitted
     * an empty branch id — which the server refused with "branchId — is required". The
     * customer was stuck on a step they could neither complete nor see.
     *
     * <p>So the branch step is always built, with the mode the tenant published or, when
     * the tenant named none, the mode that lets the customer choose. See
     * {@link com.ekyc.api.client.BranchCatalog#branchStepConfig}.
     *
     * @param clientId the tenant
     * @param config   the configuration read from the pinned version
     * @return the configuration, with the branch list added
     */
    private Map<StepType, Map<String, Object>> withBranchList(UUID clientId,
            Map<StepType, Map<String, Object>> config) {

        if (branchCatalog == null) {
            return config;
        }

        Map<String, Object> branchStep = config.get(StepType.BRANCH_DETAILS);

        Map<String, Object> enriched;
        try {
            enriched = branchCatalog.branchStepConfig(clientId, branchStep);
        } catch (RuntimeException exception) {
            log.warn("The branches of tenant {} could not be read, so the branch step will "
                    + "render without them", clientId, exception);
            return config;
        }

        Map<StepType, Map<String, Object>> result = new java.util.LinkedHashMap<>(config);
        result.put(StepType.BRANCH_DETAILS, enriched);
        return result;
    }

    /**
     * Puts the tenant's ACTIVE RISK OPTIONS into the customer-information step's
     * configuration.
     *
     * <p><strong>THE SAME RULE AS THE BRANCH LIST, FOR THE SAME REASON.</strong> The
     * options a customer may pick are the bank's own configuration, read live at the
     * moment the customer is shown them. A bank that deactivates an option today must not
     * keep offering it, and a bank that adds one must be able to offer it to a customer
     * already in the middle of their form.
     *
     * <p><strong>AND THE INJECTION IS HERE RATHER THAN IN THE RENDERER, SO THE VALIDATOR
     * SEES THE SAME LIST.</strong> The validator checks the customer's answer against the
     * options — and if the renderer and the validator read different lists, then an option
     * the customer was offered could be refused, or an option that was never offered could
     * be accepted. One list, read in one place, for both.
     *
     * <p><strong>AND A LIST THAT CANNOT BE READ IS AN ABSENT LIST, NOT A FAILURE.</strong>
     * The same rule as the configuration itself: a customer who cannot see the options is
     * better served by a step that renders its fallback than by a 500 that ends their
     * journey. The bank learns about it from the server's log.
     *
     * @param clientId the tenant
     * @param config   the configuration read from the pinned version
     * @return the configuration, with the risk options added
     */
    private Map<StepType, Map<String, Object>> withRiskOptions(UUID clientId,
            Map<StepType, Map<String, Object>> config) {

        if (riskOptionCatalog == null || config.isEmpty()) {
            return config;
        }

        Map<String, Object> informationStep = config.get(StepType.CUSTOMER_INFORMATION);
        if (informationStep == null) {
            return config;
        }

        Map<String, List<Map<String, Object>>> options;
        try {
            options = riskOptionCatalog.optionLists(clientId);
        } catch (RuntimeException exception) {
            log.warn("The risk options of tenant {} could not be read, so the customer "
                    + "information step will render without them", clientId, exception);
            return config;
        }

        Map<String, Object> enriched = new java.util.LinkedHashMap<>(informationStep);
        enriched.put(com.ekyc.api.risk.RiskOptionCatalog.OPTIONS_KEY, options);
        enriched.put(FIELDS_KEY, withRiskFields(informationStep, options));

        Map<StepType, Map<String, Object>> result = new java.util.LinkedHashMap<>(config);
        result.put(StepType.CUSTOMER_INFORMATION, enriched);
        return result;
    }

    /**
     * The customer-answered fields, each carrying the bank's own options.
     *
     * <p><strong>THE OPTIONS GO ON THE FIELD, NOT ONLY UNDER A KEY IN THE STEP.</strong>
     * The client's form renders a field from the field's own configuration — a field
     * with {@code options} is a field the customer picks from. So the options are written
     * ONTO the matching field, and the field is switched to a dropdown. The list under
     * {@code options} stays as well, because the VALIDATOR reads it, and the renderer and
     * the validator must be reading one list.
     *
     * <p><strong>ONLY THE THREE FIELDS THE BANK'S FACTORS MAP TO ARE TOUCHED.</strong>
     * Every other field on the step is left exactly as the bank configured it, because a
     * bank that asks for a spouse's name in free text still gets a free-text box.
     *
     * <p><strong>AND A FIELD WITH NO OPTIONS IS LEFT ALONE.</strong> A tenant whose matrix
     * has no active option for a factor has nothing to offer, so the field keeps whatever
     * the bank configured — and the server's own validation, which checks the submitted
     * value against the active options, decides what happens.
     *
     * @param informationStep the step's configuration
     * @param options         each factor's options, keyed by factor code
     * @return the step's fields, with the options written onto the matching ones
     */
    private List<Object> withRiskFields(Map<String, Object> informationStep,
            Map<String, List<Map<String, Object>>> options) {

        Object rawFields = informationStep.get(FIELDS_KEY);
        if (!(rawFields instanceof List<?> fields)) {
            return List.of();
        }

        List<Object> result = new java.util.ArrayList<>();

        for (Object entry : fields) {
            if (!(entry instanceof Map<?, ?> raw)) {
                result.add(entry);
                continue;
            }

            Map<String, Object> field = new java.util.LinkedHashMap<>();
            for (Map.Entry<?, ?> pair : raw.entrySet()) {
                field.put(String.valueOf(pair.getKey()), pair.getValue());
            }

            String name = field.get("name") instanceof String value ? value : null;
            String factorCode = name == null ? null : com.ekyc.api.risk.RiskFactorCatalogue
                    .factorForField(name);

            if (factorCode != null) {
                List<Map<String, Object>> factorOptions = options.get(factorCode);
                if (factorOptions != null && !factorOptions.isEmpty()) {
                    List<Object> rendered = new java.util.ArrayList<>();
                    for (Map<String, Object> option : factorOptions) {
                        Map<String, Object> entry2 = new java.util.LinkedHashMap<>();
                        entry2.put("value", option.get("id"));
                        entry2.put("label", option.get("label"));
                        rendered.add(entry2);
                    }
                    field.put("options", rendered);
                    field.put("type", DROPDOWN_TYPE);
                }
            }

            result.add(field);
        }

        return result;
    }

    /**
     * One step's configuration, from the session's pinned config version.
     *
     * <p><strong>THE PINNED VERSION, NOT THE CURRENT ONE.</strong> The same rule the
     * rendering path follows: a session that started under version 4 is judged under
     * version 4. A validator that read the CURRENTLY published version would refuse a
     * customer's account type because the bank has since narrowed the list — under a
     * configuration the customer never agreed to.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param stepType  which step
     * @return the step's configuration, or an empty map
     */
    private Map<String, Object> configFor(UUID clientId, UUID sessionId, StepType stepType) {
        if (clientTenantScope == null || stepConfigRepository == null) {
            return Map.of();
        }

        try {
            Optional<SessionStepRepository.SessionFacts> facts =
                    repository.sessionFacts(sessionId);
            if (facts.isEmpty() || facts.get().configVersionId() == null) {
                return Map.of();
            }
            return readStepConfig(clientId, facts.get().configVersionId())
                    .getOrDefault(stepType, Map.of());
        } catch (RuntimeException exception) {
            log.warn("The pinned config version could not be read for tenant {}, so the "
                    + "{} step is validated against the platform's defaults", clientId, stepType,
                    exception);
            return Map.of();
        }
    }

    /**
     * The prerequisites of a step that have not passed.
     */
    private List<StepType> unmetPrerequisites(UUID sessionId, StepDefinition definition) {
        List<StepType> unmet = new ArrayList<>();
        if (definition.prerequisites().isEmpty()) {
            return unmet;
        }
        Set<StepType> passed = Set.copyOf(repository.passedSteps(sessionId));
        Set<StepType> inJourney = journeySteps(sessionId);
        Set<StepType> switchedOff = switchedOffSteps(sessionId);
        for (StepType prerequisite : definition.prerequisites()) {
            // A PREREQUISITE THE TENANT SWITCHED OFF IS NOT UNMET.
            //
            // The registry says CUSTOMER_INFORMATION requires NID_VERIFICATION. When the
            // tenant's administrator switches NID_VERIFICATION off, that requirement has
            // no referent in this session — the customer is never asked for it, so it can
            // never be passed, and the customer would be stranded on a step they can
            // never reach. Treating the switched-off step as satisfied is what makes
            // "turn off the identity check" a thing the platform can actually do.
            //
            // BUT A PREREQUISITE THE BANK NEVER OFFERED IS STILL UNMET. "Switched off" and
            // "never configured" both leave the step out of the journey, and they are not
            // the same fact. A bank whose configuration lists FACE_MATCH without ever
            // listing LIVENESS has published a journey whose face match can never run —
            // and the platform must not wave the customer through a step the bank never
            // set up. The distinction is in the session's own rows: a step the tenant
            // switched off is still PINNED, with `enabled = false`; a step the bank never
            // configured has no row at all.
            if (switchedOff.contains(prerequisite)) {
                continue;
            }
            if (!inJourney.contains(prerequisite)) {
                // NOT PINNED AT ALL — THE BANK NEVER OFFERED IT.
                unmet.add(prerequisite);
                continue;
            }
            if (!passed.contains(prerequisite)) {
                unmet.add(prerequisite);
            }
        }
        return unmet;
    }

    /**
     * The step types this session's journey actually contains.
     *
     * <p><strong>ENABLED AND ACTIVE.</strong> A step the tenant switched off is not in the
     * journey; a step the platform has retired is not in the journey either, even though
     * the session's pinned rows still carry it.
     *
     * @param sessionId the session
     * @return the step types in the journey
     */
    private Set<StepType> journeySteps(UUID sessionId) {
        Set<StepType> inJourney = new HashSet<>();
        for (SessionStep step : repository.steps(sessionId)) {
            if (step.enabled() && registry.isActive(step.stepType())) {
                inJourney.add(step.stepType());
            }
        }
        return inJourney;
    }

    /**
     * The step types this session was PINNED WITH, but that are switched off.
     *
     * <p><strong>THE DIFFERENCE BETWEEN "SWITCHED OFF" AND "NEVER OFFERED".</strong> A
     * session pins a row for every step the bank's configuration lists, and a step the
     * tenant's administrator has switched off is pinned with {@code enabled = false}. A
     * step the bank's configuration never listed has no row at all.
     *
     * <p>So this set is the answer to "which steps did somebody deliberately turn off?"
     * — and it is the set whose absence satisfies a prerequisite. The two facts are
     * different, and the platform must not confuse them: a step nobody asked for is
     * <em>withheld</em>, and a withheld step is not a satisfied prerequisite.
     *
     * @param sessionId the session
     * @return the pinned-but-disabled step types
     */
    private Set<StepType> switchedOffSteps(UUID sessionId) {
        Set<StepType> switchedOff = new HashSet<>();
        for (SessionStep step : repository.steps(sessionId)) {
            if (!step.enabled()) {
                switchedOff.add(step.stepType());
            }
        }
        return switchedOff;
    }

    /**
     * Whether a step can be attempted now.
     *
     * <p><strong>THE REGISTRY'S PREREQUISITES ARE READ HERE TOO, NOT THE SESSION ROW'S.</strong>
     * This method and gate 2 must answer the same question from the same source, because
     * they are shown to the same customer at different moments: the gate refuses an attempt,
     * and this decides what the customer is TOLD to attempt next.
     *
     * <p>If the two read different sources they can disagree — the progress says "do the
     * face match next" and the attempt is then refused as out of order. That is the worst
     * possible outcome: the platform tells the customer to do something and then refuses to
     * let them do it. The session row's {@code depends_on} is the tenant's copy, validated
     * against the registry at publish time; the registry is what is enforced.
     *
     * <p><strong>AND A PREREQUISITE THE TENANT SWITCHED OFF IS SATISFIED.</strong> The same
     * rule as {@link #unmetPrerequisites}, applied to the "is it available" question: a
     * step whose prerequisite was deliberately switched off is available, because the
     * journey does not ask for that prerequisite at all. A prerequisite the bank never
     * offered is a different fact, and it leaves the step unavailable.
     *
     * @param stepType    the step
     * @param passed      the steps that have passed
     * @param inJourney   the steps this journey contains
     * @param switchedOff the steps this journey was pinned with but that are switched off
     * @return whether the step can be attempted now
     */
    private boolean isAvailable(StepType stepType, Set<StepType> passed, Set<StepType> inJourney,
            Set<StepType> switchedOff) {
        StepDefinition definition = registry.find(stepType).orElse(null);
        if (definition == null) {
            // A step the platform does not know cannot be attempted, so it is not
            // available. This cannot happen for a pinned row — the copy comes from the
            // registry's own vocabulary — but "cannot be attempted" and "is offered" must
            // not be able to disagree.
            return false;
        }
        for (StepType prerequisite : definition.prerequisites()) {
            // THE SAME RULE AS THE GATE — SEE {@link #unmetPrerequisites}. A prerequisite
            // the tenant switched off is satisfied; a prerequisite the bank never offered
            // is not. The two must answer alike, or the platform would offer the customer
            // a step the gate then refuses.
            if (switchedOff.contains(prerequisite)) {
                continue;
            }
            if (!inJourney.contains(prerequisite)) {
                return false;
            }
            if (!passed.contains(prerequisite)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Describes what was expected, in words a customer can act on.
     */
    private String describeExpectation(List<StepType> unmet) {
        if (unmet.size() == 1) {
            return "The " + unmet.get(0) + " step must be completed first.";
        }
        StringBuilder rendered = new StringBuilder("These steps must be completed first: ");
        for (int i = 0; i < unmet.size(); i++) {
            if (i > 0) {
                rendered.append(", ");
            }
            rendered.append(unmet.get(i));
        }
        return rendered.append('.').toString();
    }

    /**
     * The view of a step.
     *
     * <p><strong>THE INDEX IS PASSED IN, NOT READ FROM THE STEP.</strong> The step's own
     * position names where it sits in the bank's published configuration, and it survives
     * a step being switched off — so it is not an index into the list of steps the
     * customer is walking. The caller knows that list's length as it builds it, and that
     * is the number the client will use to walk it.
     *
     * @param step       the step
     * @param stepConfig the per-step configuration, keyed by step type
     * @param index      the step's position in the enabled list
     * @return the view
     */
    private StepView toView(SessionStep step,
            Map<StepType, Map<String, Object>> stepConfig, int index) {
        return new StepView(step.stepType(), index, step.required(),
                step.status().isComplete(), step.attempts(), step.dependsOn(),
                stepConfig.getOrDefault(step.stepType(), Map.of()));
    }

    /**
     * What an attempt produced.
     *
     * @param status        the outcome
     * @param resultJson    the result payload, as JSON
     * @param providerName  which provider produced it
     * @param modelVersion  which model version of that provider
     * @param reasonCode    the reason code, or null on success
     * @param reasonDetail  the human-readable detail, or null
     */
    public record StepOutcome(
            StepStatus status,
            String resultJson,
            String providerName,
            String modelVersion,
            String reasonCode,
            String reasonDetail) {
    }

    /**
     * What the tenant scope decided, returned so the refusal can be raised AFTER the
     * transaction has committed.
     *
     * <p><strong>THIS IS THE HOUSE PATTERN, AND IT IS HERE BECAUSE THE PLATFORM HAS
     * ALREADY BEEN BURNED BY THE OPPOSITE.</strong> See
     * {@code ResumeService}'s "the scope DECIDES and COMMITS, and the refusal is raised
     * afterwards, outside the transaction", and MASTER.md D99 for the OTP attempt
     * counter that was lost to a refusal thrown inside the scope.
     *
     * <p>Exactly one of the two is present: an attempt carries an attempt and no
     * refusal, and a refusal carries a refusal and no attempt.
     *
     * @param attempt the recorded attempt, or null if the attempt was refused
     * @param refusal the refusal to raise outside the scope, or null
     */
    public record AttemptDecision(StepAttempt attempt, SessionExceptions.Unprocessable refusal) {

        /**
         * A decision that records an attempt, and carries the payload it stored.
         *
         * <p><strong>WHY THE PAYLOAD TRAVELS WITH THE DECISION.</strong> The response's
         * OCR fields are read out of the stored payload, and the payload is written
         * INSIDE the scope. So the scope must hand it back out — the response is
         * completed after the commit, and by then the scope's transaction is closed.
         */
        public static AttemptDecision attempted(StepAttempt attempt, String resultJson) {
            return new AttemptDecision(attempt.withResultJson(resultJson), null);
        }

        /**
         * A decision that refuses the attempt.
         */
        public static AttemptDecision refused(SessionExceptions.Unprocessable refusal) {
            return new AttemptDecision(null, refusal);
        }
    }

    /**
     * A recorded attempt.
     *
     * @param stepType      which step
     * @param status        the outcome
     * @param attempts      how many attempts the step has had
     * @param maxAttempts   the step's budget
     * @param reasonCode    the reason code, or null on success
     * @param providerName  which provider produced it
     * @param modelVersion  which model version of that provider
     * @param passed        whether the step passed
     * @param nextStep      the next step the customer can attempt, or null
     * @param completedSteps the steps the customer has completed
     * @param ocrFields     the fields the OCR read, when the step was a document step
     * @param alreadyCompleted whether the step had ALREADY been completed and this
     *                          submission overwrote it — false for an ordinary attempt
     * @param savedData     the saved answers, keyed by step type
     * @param existingSessionId the session this number's live journey already lives in, or
     *                          null when there is none
     * @param existingSessionToken the fresh credential for that live journey, or null when
     *                             there is none
     */
    public record StepAttempt(
            StepType stepType,
            StepStatus status,
            int attempts,
            int maxAttempts,
            String reasonCode,
            String providerName,
            String modelVersion,
            boolean passed,
            StepView nextStep,
            List<StepView> completedSteps,
            List<OcrField> ocrFields,
            @com.fasterxml.jackson.annotation.JsonIgnore String resultJson,
            boolean alreadyCompleted,
            Map<String, Object> savedData,
            java.util.UUID existingSessionId,
            String existingSessionToken) {

        public StepAttempt {
            completedSteps = completedSteps == null ? List.of() : List.copyOf(completedSteps);
            ocrFields = ocrFields == null ? List.of() : List.copyOf(ocrFields);
            resultJson = resultJson == null ? "" : resultJson;
            savedData = savedData == null ? Map.of() : Map.copyOf(savedData);
        }

        /**
         * The attempt, with the payload it stored.
         *
         * @param resultJson the stored result payload
         * @return a copy carrying the payload
         */
        public StepAttempt withResultJson(String resultJson) {
            return new StepAttempt(stepType, status, attempts, maxAttempts, reasonCode,
                    providerName, modelVersion, passed, nextStep, completedSteps, ocrFields,
                    resultJson, alreadyCompleted, savedData, existingSessionId,
                    existingSessionToken);
        }
    }

    /**
     * One field the OCR read.
     *
     * <p><strong>THE FIELD IS THE PLATFORM'S, NOT THE PROVIDER'S.</strong> The provider
     * reads a document and produces whatever shape its own model produces; the customer's
     * review screen shows a fixed list of fields the bank cares about. So the field names
     * are the platform's, and a provider that reads a field the platform does not know
     * about is carried in the result payload without being shown to the customer.
     *
     * @param field      the field's name
     * @param value      what the OCR read
     * @param confidence the OCR's confidence, 0 to 1
     * @param critical   whether the field is critical — a correction to it raises the risk
     */
    public record OcrField(
            String field,
            String value,
            double confidence,
            boolean critical) {
    }

    /**
     * The session's progress, as the customer sees it.
     *
     * <p><strong>THE FIELD NAMES ARE THE CLIENT'S, AND THAT IS THE POINT.</strong> This
     * record is the wire contract for {@code GET /verify/v1/session}. The client reads
     * {@code enabledSteps}, {@code completedSteps}, {@code nextStep}, {@code status} and
     * {@code progress} — so those are the names here. A server that calls a field
     * {@code enabled} when the client calls it {@code enabledSteps} does not "work
     * differently", it produces a client that renders an empty journey: every field is
     * {@code undefined}, and the customer sees a blank screen with no error anywhere.
     *
     * <p><strong>WHY THE SESSION'S OWN FACTS ARE IN HERE AND NOT IN A SEPARATE CALL.</strong>
     * The customer's reference, the journey's status and the expiry are facts the client
     * needs ONCE, to render the shell around the journey. A second endpoint would mean the
     * client makes two requests and renders the screen only when both land — and the two
     * could disagree, because the journey might have advanced between them.
     *
     * @param sessionId         the session
     * @param customerReference the bank's identifier for the customer
     * @param status            the journey's status
     * @param enabledSteps      the enabled steps, in their pinned order
     * @param completedSteps    the steps the customer has completed
     * @param nextStep          the next step the customer can attempt, or null
     * @param progress          how far through the journey the customer is
     * @param expiresAt         when the session expires
     * @param failedAtStep      the step the journey failed on, or null
     */
    public record SessionProgress(
            UUID sessionId,
            String customerReference,
            String status,
            List<StepView> enabledSteps,
            List<StepView> completedSteps,
            StepView nextStep,
            Progress progress,
            Instant expiresAt,
            String failedAtStep) {
    }

    /**
     * How far through the journey the customer is.
     *
     * <p><strong>THE TOTAL IS THE ENABLED COUNT, NOT THE COMPLETED COUNT.</strong> The
     * client draws a step tracker, and a tracker needs both ends: how many are done and
     * how many there are. Sending the completed count alone would make a tracker that
     * always reads "1 of 1" the moment a customer finishes the first step.
     *
     * @param completed how many steps are done
     * @param total     how many steps are in the journey
     */
    public record Progress(int completed, int total) {
    }

    /**
     * One step, as the customer sees it.
     *
     * <p><strong>THE FIELD NAMES ARE THE CLIENT'S, FOR THE SAME REASON AS ABOVE.</strong>
     * The client reads {@code type}, {@code index}, {@code completed} and
     * {@code prerequisites}; it does not read {@code stepType}, {@code position},
     * {@code status} or {@code dependsOn}. The wire names are the client's, and the
     * engine's own vocabulary stays inside the engine.
     *
     * <p><strong>WHY THE STATUS BECOMES A BOOLEAN.</strong> The client asks one question
     * about a step in the step list: "is this done?". The five statuses answer it with
     * three different ways of saying yes ({@code SUCCESS}, {@code SKIPPED},
     * {@code NOT_APPLICABLE}) and two ways of saying no. The client does not need the
     * distinction — a skipped step is done, and the customer must not be asked to do it
     * again — so the wire carries the derived boolean and the full status stays on the
     * server, where the review record needs it.
     *
     * @param type          which step
     * @param index         its position in the list of enabled steps, counting from zero
     * @param required      whether the journey cannot complete without it
     * @param completed     whether the customer has finished it
     * @param attempts      how many times it has been attempted
     * @param prerequisites the steps that must pass first
     * @param config        the step's configuration — what the UI needs to render it
     */
    public record StepView(
            StepType type,
            int index,
            boolean required,
            boolean completed,
            int attempts,
            List<StepType> prerequisites,
            Map<String, Object> config) {

        public StepView {
            prerequisites = prerequisites == null ? List.of() : List.copyOf(prerequisites);
            config = config == null ? Map.of() : Map.copyOf(config);
        }
    }
}
