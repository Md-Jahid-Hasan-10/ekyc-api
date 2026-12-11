package com.ekyc.api.session.step;

import com.ekyc.contracts.domain.StepType;
import java.util.List;
import java.util.Objects;

/**
 * One step's definition, as the registry holds it.
 *
 * <p><strong>WHAT THE REGISTRY IS, AND WHY IT IS DECLARATIVE RATHER THAN A SWITCH
 * STATEMENT.</strong> The platform has a set of end-user step types, and for each of them the
 * platform must know six things: what input it accepts, what output it produces, what must
 * have happened before it, how it is executed, whether a customer may retry it, and whether
 * it is mandatory for every journey.
 *
 * <p>Those six facts could live in a {@code switch} statement. They live here instead,
 * because a switch statement has three properties this design cannot afford:
 *
 * <ol>
 *   <li><strong>It cannot be enumerated.</strong> "Which steps does the platform know about?"
 *       is a question the registry answers by being a collection. A switch statement answers
 *       it by being read, and the answer changes the moment somebody adds a branch.</li>
 *   <li><strong>It cannot be tested.</strong> A test that asserts "FACE_MATCH requires
 *       LIVENESS <em>and</em> ID_VERIFICATION" against a switch statement has to invoke the
 *       branch and observe what it does. Against a registry it reads a field.</li>
 *   <li><strong>It cannot be extended safely.</strong> Adding a step type means adding a
 *       branch, and forgetting the branch is a runtime failure in the middle of a customer's
 *       journey. Adding a definition is a compile-time failure.</li>
 * </ol>
 *
 * <p><strong>THE DEPENDENCY GRAPH IS NOT TENANT-CONFIGURABLE.</strong> The prerequisites
 * here are the PRD's, and a tenant cannot change them. A tenant configures WHICH steps run
 * ({@code enabled}) and whether a step may be skipped ({@code required}) — never the order
 * the platform enforces. If a tenant could configure the order, then "the order is enforced,
 * not configured" would be a sentence the platform says about its own configuration rather
 * than about the customer's journey.
 *
 * <p><strong>WHY THE PREREQUISITES ARE ON THE STEP AND NOT ON THE SESSION'S STEP ROWS.</strong>
 * The session's rows are the PINNED copy (task 8.14's {@code session_steps}); they record
 * what this session will do. The prerequisites here are the RULE. The two are recorded
 * separately on purpose: a session's pinned rows are a fact about one journey, and the
 * registry is a fact about the platform, and a fact about the platform does not change
 * because a bank published a new configuration.
 *
 * @param stepType       which step this is
 * @param prerequisites  the steps that must have PASSED before this one may run
 * @param retryable      whether the customer may attempt this step again after a failure
 * @param maxAttempts    the attempt budget, counting the first attempt
 * @param producesFinding whether a successful pass produces a finding for the review model
 * @param alwaysEnabled  whether a tenant may switch this step off
 * @param inputSchema    the shape the step accepts
 * @param outputShape    the shape the step produces
 */
public record StepDefinition(
        StepType stepType,
        List<StepType> prerequisites,
        boolean retryable,
        int maxAttempts,
        boolean producesFinding,
        boolean alwaysEnabled,
        String inputSchema,
        String outputShape) {

    public StepDefinition {
        Objects.requireNonNull(stepType, "stepType is required");
        prerequisites = prerequisites == null ? List.of() : List.copyOf(prerequisites);
        if (maxAttempts < 1) {
            throw new IllegalArgumentException(
                    "maxAttempts must be at least 1, was: " + maxAttempts
                            + ". A step with no attempts can never be attempted.");
        }
    }

    /**
     * A definition for a step the customer may retry, up to three attempts.
     *
     * @param stepType      which step
     * @param prerequisites what must have passed first
     */
    public static StepDefinition retryable(StepType stepType, List<StepType> prerequisites) {
        return new StepDefinition(stepType, prerequisites, true, 3, false, false,
                "object", "object");
    }

    /**
     * A definition for a step that may be attempted once.
     *
     * @param stepType      which step
     * @param prerequisites what must have passed first
     */
    public static StepDefinition once(StepType stepType, List<StepType> prerequisites) {
        return new StepDefinition(stepType, prerequisites, false, 1, false, false,
                "object", "object");
    }

    /**
     * Whether this step may be attempted again after a failure.
     *
     * <p><strong>THE BUDGET AND THE FLAG ARE SEPARATE, AND BOTH ARE NEEDED.</strong> The
     * flag says whether retrying is permitted AT ALL; the budget says how many times. A step
     * that is not retryable has a budget of one, and a step that is retryable has a budget
     * greater than one. Stating both means neither has to be inferred from the other, and
     * the two cannot disagree.
     */
    public boolean mayAttemptAgain() {
        return retryable && maxAttempts > 1;
    }
}
