package com.ekyc.api.session.step;

import com.ekyc.contracts.domain.StepType;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One row of {@code session.session_steps} — one step of one session.
 *
 * <p><strong>THIS IS THE SESSION'S PINNED PLAN.</strong> The rows are copied from the
 * tenant's configuration at session creation, and they are what the step engine enforces
 * against. The bank's configuration may be republished at any time; these rows are the
 * answer to "what rules was this customer judged by?", and they do not change.
 *
 * @param sessionId       the session
 * @param stepType        which step
 * @param position        the step's zero-based position in the pinned order
 * @param required        whether the journey cannot complete without this step
 * @param enabled         whether this step runs at all
 * @param status          the step's status
 * @param dependsOn       the steps that must have PASSED before this one
 * @param attempts        how many times the step has been attempted
 * @param startedAt       when the first attempt began
 * @param completedAt     when the step reached a completed status
 */
public record SessionStep(
        UUID sessionId,
        StepType stepType,
        int position,
        boolean required,
        boolean enabled,
        StepStatus status,
        List<StepType> dependsOn,
        int attempts,
        Instant startedAt,
        Instant completedAt) {

    public SessionStep {
        dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
    }
}
