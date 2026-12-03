package com.ekyc.api.session.step;

import com.ekyc.api.observability.ApiMetrics;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.StepType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

    public StepEngine(StepRegistry registry, SessionStepRepository repository,
            SessionTenantScope tenantScope) {
        this(registry, repository, tenantScope, null);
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
    @org.springframework.beans.factory.annotation.Autowired
    public StepEngine(StepRegistry registry, SessionStepRepository repository,
            SessionTenantScope tenantScope, ApiMetrics metrics) {
        this.registry = registry;
        this.repository = repository;
        this.tenantScope = tenantScope;
        this.metrics = metrics;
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
     */
    private StepAttempt attemptWithoutMetrics(UUID clientId, UUID sessionId, StepType stepType,
            StepOutcome outcome) {

        StepDefinition definition = registry.find(stepType)
                .orElseThrow(() -> new SessionExceptions.Unprocessable(
                        STEP_NOT_IN_SESSION,
                        "There is no step of type " + stepType + " in this platform.",
                        Map.of("stepType", stepType.name())));

        return tenantScope.inScope(clientId, () -> {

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

            // GATE 4 — RETRYABILITY.
            //
            // A step that failed and may not be retried is refused outright. A step that
            // failed and may be retried is refused when the budget is spent.
            if (step.status() == StepStatus.FAILED) {
                if (!definition.retryable()) {
                    throw new SessionExceptions.Unprocessable(
                            STEP_NOT_RETRYABLE,
                            "The " + stepType + " step failed and cannot be attempted again.",
                            Map.of("stepType", stepType.name(),
                                    "reasonCode", ReasonCode.STEP_RETRY_LIMIT_EXCEEDED.code()));
                }
                if (step.attempts() >= definition.maxAttempts()) {
                    throw new SessionExceptions.Unprocessable(
                            STEP_RETRY_LIMIT_EXCEEDED,
                            "The " + stepType + " step has been attempted "
                                    + step.attempts() + " times, which is its limit.",
                            Map.of("stepType", stepType.name(),
                                    "attempts", step.attempts(),
                                    "maxAttempts", definition.maxAttempts(),
                                    "reasonCode", ReasonCode.STEP_RETRY_LIMIT_EXCEEDED.code()));
                }
            }

            Instant now = Instant.now();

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
                throw new SessionExceptions.Unprocessable(
                        STEP_RETRY_LIMIT_EXCEEDED,
                        "The " + stepType + " step has been attempted "
                                + definition.maxAttempts() + " times, which is its limit.",
                        Map.of("stepType", stepType.name(),
                                "maxAttempts", definition.maxAttempts(),
                                "reasonCode", ReasonCode.STEP_RETRY_LIMIT_EXCEEDED.code()));
            }

            // THE EVIDENCE IS APPENDED, NOT OVERWRITTEN.
            //
            // `step_results` is one row per attempt. The step row carries the current
            // state; the results carry the history, and the history is what an operator
            // reads when deciding whether a customer is struggling or being attacked.
            repository.insertResult(clientId, sessionId, stepType, outcome.status(),
                    outcome.resultJson(), outcome.providerName(), outcome.modelVersion(),
                    outcome.reasonCode(), outcome.reasonDetail());

            log.info("Step {} for session {} recorded as {} (attempt {} of {}).",
                    stepType, sessionId, outcome.status(),
                    recorded.get().attempts(), definition.maxAttempts());

            return new StepAttempt(stepType, outcome.status(), recorded.get().attempts(),
                    definition.maxAttempts(), outcome.reasonCode(), outcome.providerName(),
                    outcome.modelVersion());
        });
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
