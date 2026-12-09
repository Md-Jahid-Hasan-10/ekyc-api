package com.ekyc.api.session.step;

import com.ekyc.api.observability.ApiMetrics;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.terminal.SessionTerminalStatusService;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.StepType;
import java.time.Instant;
import java.util.ArrayList;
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
 *   <li><strong>REPLAY GUARD</strong> — has this step already passed? If so, refuse. A step
 *       cannot be REPLAYED.</li>
 *   <li><strong>RETRYABILITY</strong> — if the step previously failed and is not
 *       retryable, refuse. Otherwise honour the retry limit.</li>
 * </ol>
 *
 * <p><strong>THE ORDER IS NOT ARBITRARY, AND CHANGING IT CHANGES WHAT THE CUSTOMER IS
 * TOLD.</strong> A customer who submits a step the bank has switched off should be told
 * "this step is not part of your journey", not "you have not finished the phone step yet".
 * A customer who submits a step out of order should be told which step they must do
 * first, because that is the thing that will unblock them. A customer who replays a passed
 * step should be told it has already been done — and that is a different message from
 * either of the others.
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
     */
    public static final String STEP_ALREADY_COMPLETED = "session.step_already_completed";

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

    public StepEngine(StepRegistry registry, SessionStepRepository repository,
            SessionTenantScope tenantScope) {
        this(registry, repository, tenantScope, null, null, null);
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
        this(registry, repository, tenantScope, metrics, null, null);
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
        this(registry, repository, tenantScope, metrics, terminalStatusService, null);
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
     */
    @org.springframework.beans.factory.annotation.Autowired
    public StepEngine(StepRegistry registry, SessionStepRepository repository,
            SessionTenantScope tenantScope, ApiMetrics metrics,
            SessionTerminalStatusService terminalStatusService,
            com.ekyc.api.session.SessionOutboxWriter outboxWriter) {
        this.registry = registry;
        this.repository = repository;
        this.tenantScope = tenantScope;
        this.metrics = metrics;
        this.terminalStatusService = terminalStatusService;
        this.outboxWriter = outboxWriter;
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

            // GATE 3 — REPLAY GUARD.
            //
            // A step that has PASSED cannot be attempted again. A step that has FAILED
            // can be — that is what the fourth gate is about.
            if (step.status().isPassed()) {
                throw new SessionExceptions.Unprocessable(
                        STEP_ALREADY_COMPLETED,
                        "The " + stepType + " step has already been completed.",
                        Map.of("stepType", stepType.name(),
                                "completedAt", String.valueOf(step.completedAt())));
            }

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

            // THE ATTEMPT IS RECORDED AND THE BUDGET IS ENFORCED IN ONE STATEMENT.
            //
            // An empty result means the budget was exhausted between the check above and
            // this statement — a concurrent attempt took the last slot. The refusal is
            // the same one the check would have produced, because the two are the same
            // fact.
            var recorded = repository.recordAttempt(sessionId, stepType, outcome.status(),
                    definition.maxAttempts(), now);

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
            repository.insertResult(clientId, sessionId, stepType, outcome.status(),
                    outcome.resultJson(), outcome.providerName(), outcome.modelVersion(),
                    outcome.reasonCode(), outcome.reasonDetail());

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
            // `isPassed()` IS THE PLATFORM'S OWN PREDICATE — it is what the replay guard
            // uses to decide a step may not be taken again — so the event and the guard
            // cannot disagree about what "passed" means.
            if (outcome.status().isPassed()) {
                writeStepCompleted(clientId, sessionId, stepType, recorded.get().attempts(), now);
            }

            return AttemptDecision.attempted(new StepAttempt(stepType, outcome.status(),
                    recorded.get().attempts(), definition.maxAttempts(), outcome.reasonCode(),
                    outcome.providerName(), outcome.modelVersion()));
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

        return decision.attempt();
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
     * The session's progress: the enabled steps, the completed steps and the next step.
     *
     * <p><strong>THE NEXT STEP IS COMPUTED, NOT STORED.</strong> It is derived from the
     * registry's prerequisites and the session's own progress, so it cannot disagree with
     * either. A stored "current step" column would be a second copy of a derived fact, and
     * the two would drift — the column saying step 3 while the steps say step 2 is
     * possible.
     *
     * <p><strong>THE NEXT STEP IS THE FIRST PENDING STEP WHOSE PREREQUISITES ARE
     * MET.</strong> Not simply the first pending step — a customer whose QUESTIONNAIRE
     * comes before their PHONE_OTP in the configuration is not blocked on the
     * questionnaire, because the questionnaire needs nothing. The next step is the one
     * they can actually do now.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the progress
     */
    public SessionProgress progress(UUID clientId, UUID sessionId) {
        return tenantScope.inScope(clientId, () -> {
            List<SessionStep> steps = repository.steps(sessionId);
            Set<StepType> passed = Set.copyOf(repository.passedSteps(sessionId));

            List<StepView> enabled = new ArrayList<>();
            List<StepView> completed = new ArrayList<>();
            StepView next = null;

            for (SessionStep step : steps) {
                if (!step.enabled()) {
                    continue;
                }
                StepView view = toView(step);
                enabled.add(view);
                if (step.status().isComplete()) {
                    completed.add(view);
                }
                if (next == null
                        && !step.status().isComplete()
                        && isAvailable(step.stepType(), passed)) {
                    next = view;
                }
            }

            return new SessionProgress(sessionId, enabled, completed, next);
        });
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
        for (StepType prerequisite : definition.prerequisites()) {
            if (!passed.contains(prerequisite)) {
                unmet.add(prerequisite);
            }
        }
        return unmet;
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
     */
    private boolean isAvailable(StepType stepType, Set<StepType> passed) {
        StepDefinition definition = registry.find(stepType).orElse(null);
        if (definition == null) {
            // A step the platform does not know cannot be attempted, so it is not
            // available. This cannot happen for a pinned row — the copy comes from the
            // registry's own vocabulary — but "cannot be attempted" and "is offered" must
            // not be able to disagree.
            return false;
        }
        for (StepType prerequisite : definition.prerequisites()) {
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
     */
    private StepView toView(SessionStep step) {
        return new StepView(step.stepType(), step.position(), step.required(),
                step.status(), step.attempts(), step.dependsOn());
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
         * A decision that records an attempt.
         */
        public static AttemptDecision attempted(StepAttempt attempt) {
            return new AttemptDecision(attempt, null);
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
     */
    public record StepAttempt(
            StepType stepType,
            StepStatus status,
            int attempts,
            int maxAttempts,
            String reasonCode,
            String providerName,
            String modelVersion) {
    }

    /**
     * The session's progress.
     *
     * @param sessionId the session
     * @param enabled   the enabled steps, in their pinned order
     * @param completed the completed steps
     * @param next      the next step the customer can attempt, or null
     */
    public record SessionProgress(
            UUID sessionId,
            List<StepView> enabled,
            List<StepView> completed,
            StepView next) {
    }

    /**
     * One step, as the customer sees it.
     *
     * @param stepType  which step
     * @param position  its position in the pinned order
     * @param required  whether the journey cannot complete without it
     * @param status    its status
     * @param attempts  how many times it has been attempted
     * @param dependsOn the steps that must pass first
     */
    public record StepView(
            StepType stepType,
            int position,
            boolean required,
            StepStatus status,
            int attempts,
            List<StepType> dependsOn) {
    }
}
