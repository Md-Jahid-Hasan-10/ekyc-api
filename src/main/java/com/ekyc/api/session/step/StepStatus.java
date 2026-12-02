package com.ekyc.api.session.step;

/**
 * The status of a step within a session.
 *
 * <p><strong>THIS IS THE `session_steps.status` COLUMN, AND THE FIVE VALUES ARE NOT
 * INTERCHANGEABLE.</strong>
 *
 * <ul>
 *   <li>{@link #PENDING} — not attempted yet.</li>
 *   <li>{@link #SUCCESS} — done, successfully.</li>
 *   <li>{@link #FAILED} — attempted and refused.</li>
 *   <li>{@link #SKIPPED} — the client DISABLED it, so it was not attempted. A skip is not
 *       a failure and must never be reported as one.</li>
 *   <li>{@link #NOT_APPLICABLE} — attempted and found to have nothing to do.</li>
 * </ul>
 *
 * <p>The distinction between {@code SKIPPED} and {@code NOT_APPLICABLE} is the difference
 * between "the bank chose not to ask" and "we asked and there was nothing to ask", and they
 * need different remedies.
 *
 * <p><strong>WHY IT IS AN ENUM HERE AND TEXT IN THE DATABASE.</strong> The stored value is
 * text, because an enum's ordinal is an implementation detail of the Java declaration and
 * reordering that declaration would silently rewrite every stored row. The enum is the
 * Java-side view of a fixed value set, and it exists so that a typo in the service cannot
 * produce a status the schema does not know.
 */
public enum StepStatus {

    /** Not attempted yet. */
    PENDING,

    /** Done, successfully. */
    SUCCESS,

    /** Attempted and refused. */
    FAILED,

    /** The client disabled it, so it was not attempted. */
    SKIPPED,

    /** Attempted and found to have nothing to do. */
    NOT_APPLICABLE;

    /**
     * Whether this status means the step has been completed.
     *
     * <p><strong>NOT_APPLICABLE COUNTS AS COMPLETED, AND THAT IS THE POINT.</strong> A
     * step that was attempted and found to have nothing to do IS done — the customer must
     * not be asked to do it again. A step that was SKIPPED is also done, for the same
     * reason.
     *
     * <p>Only {@link #PENDING} and {@link #FAILED} are not complete, and they are not
     * complete for different reasons: PENDING has not been tried, FAILED was tried and
     * refused.
     */
    public boolean isComplete() {
        return this == SUCCESS || this == SKIPPED || this == NOT_APPLICABLE;
    }

    /**
     * Whether this status means the step succeeded.
     *
     * <p><strong>ONLY {@link #SUCCESS} COUNTS AS PASSED.</strong> This is the predicate the
     * prerequisite gate uses, and it is deliberately narrower than
     * {@link #isComplete()}: a prerequisite that was SKIPPED has not PASSED, so a step
     * that depends on it cannot run. The distinction matters — a skipped liveness check
     * must not unlock a face match.
     */
    public boolean isPassed() {
        return this == SUCCESS;
    }

    /**
     * Reads a status from its stored text.
     *
     * @param value the stored value
     * @return the status
     * @throws IllegalArgumentException if the value is not one this version knows
     */
    public static StepStatus fromStored(String value) {
        for (StepStatus status : values()) {
            if (status.name().equals(value)) {
                return status;
            }
        }
        throw new IllegalArgumentException(
                "Unknown step status: " + value
                        + ". A stored status this version does not know must not be silently "
                        + "coerced into a known one.");
    }
}
