package com.ekyc.api.workflow;

import com.ekyc.api.gateway.UnprocessableEntityException;
import java.util.Map;

/**
 * The workflow module's failures.
 *
 * <p><strong>THE CUSTOMER-FACING REFUSAL NEVER CARRIES AN INTERNAL DETAIL.</strong>
 * MASTER.md task 9.1: "Never expose an internal detail through a customer-facing or
 * bank-facing response. The thresholds and scores are internal. The bank gets the verdict
 * and the reason code; the customer gets a sanitized message." Every message below is
 * written for the BANK (a reviewer, a compliance officer), and the customer-facing
 * sanitisation happens where the customer-facing response is built — not here, because
 * this module has no customer-facing endpoint.
 */
public final class WorkflowExceptions {

    private WorkflowExceptions() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The base of the workflow module's failures.
     */
    public abstract static class WorkflowException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        protected WorkflowException(String message) {
            super(message);
        }
    }

    /**
     * The case does not exist, or is not this tenant's case.
     *
     * <p><strong>THE TWO ARE ONE MESSAGE ON PURPOSE.</strong> A caller that could tell "this
     * case is not yours" from "this case does not exist" could probe for the existence of
     * another tenant's cases. The row-level security policy already makes the second case
     * invisible, so the service cannot see a case it does not own; and the service answers
     * the two the same way so that a caller who reaches a case by another route learns
     * nothing from the difference.
     */
    public static class CaseNotFound extends WorkflowException {

        private static final long serialVersionUID = 1L;

        public static final String MESSAGE =
                "That case does not exist, or it does not belong to this tenant.";

        public CaseNotFound() {
            super(MESSAGE);
        }
    }

    /**
     * The requested action is not legal from the case's current state.
     *
     * <p><strong>THIS IS THE STATE MACHINE'S REFUSAL, AND IT IS A REFUSAL WITH NO
     * EXPLANATION OF THE RULE.</strong> The rule itself is task 9.2's transition table, and
     * it is a table because the answer to "what may a checker do here?" must be the same
     * answer everywhere. This exception says the action is not allowed from here; the
     * caller does not get the table.
     *
     * <p>The details carry the case's current state, because a reviewer whose action was
     * refused needs to know where the case actually is — that is not an internal detail,
     * it is the reviewer's own case.
     */
    public static class IllegalTransition extends WorkflowException {

        private static final long serialVersionUID = 1L;

        private final String fromStatus;

        public IllegalTransition(String fromStatus) {
            super("That action is not allowed while the case is " + fromStatus + ".");
            this.fromStatus = fromStatus;
        }

        /** The status the case was in when the action was refused. */
        public String fromStatus() {
            return fromStatus;
        }
    }

    /**
     * The same user has already acted on this case.
     *
     * <p><strong>THE FOUR-EYES RULE IS ABOUT PEOPLE, NOT ABOUT ROLES.</strong> One person
     * who holds both roles is still one person, so a single reviewer cannot make and check
     * the same decision. The rule is enforced here, in code, because the rule is about the
     * SEQUENCE of two acts on one case and a database CHECK constraint can only look at
     * one row — a constraint could say "maker_id &lt;&gt; checker_id" on a verdict row, but
     * it could not stop the same person making two review rows, which is the failure the
     * rule exists to prevent.
     *
     * <p><strong>THE SAME USER MAY NOT ACT TWICE IN THE SAME ROLE EITHER.</strong> The
     * rule is about the review model requiring two distinct people; a user who clicks
     * approve twice has not provided a second pair of eyes either.
     */
    public static class FourEyesViolation extends WorkflowException {

        private static final long serialVersionUID = 1L;

        public static final String MESSAGE =
                "This case has already been decided by the same person. A case that requires two "
                        + "reviewers must be decided by two different people.";

        public FourEyesViolation() {
            super(MESSAGE);
        }
    }

    /**
     * The case is locked by another reviewer.
     *
     * <p><strong>THE LOCK IS AN EXPIRY, NOT A BAN.</strong> The message says the case is
     * busy, not that the other reviewer owns it — the holder's identity is not the
     * caller's business, and a lock that names its holder would let a reviewer learn who
     * else is working the queue.
     */
    public static class CaseLocked extends WorkflowException {

        private static final long serialVersionUID = 1L;

        public CaseLocked() {
            super("This case is being worked by another reviewer. Try again once it is "
                    + "released.");
        }
    }

    /**
     * The case requires a human review, so no automated decision may be made.
     *
     * <p><strong>A HIGH-RISK CASE IS NEVER AUTO-APPROVED AND NEVER AUTO-REJECTED.</strong>
     * MASTER.md task 9.1, scenario #8: "a HIGH risk case ALWAYS requires a human review.
     * It is NEVER auto-approved. and NEVER auto-rejected — a screening hit goes to a human,
     * always."
     *
     * <p>The rule is a REFUSAL rather than a branch, because a branch has two sides and one
     * of them is "go ahead anyway". A refusal has one meaning.
     */
    public static class HumanReviewRequired extends WorkflowException {

        private static final long serialVersionUID = 1L;

        public HumanReviewRequired() {
            super("This case needs a human decision. It cannot be decided automatically.");
        }
    }

    /**
     * A request that breaks a rule the platform enforces.
     *
     * <p>A thin wrapper over the gateway's own {@link UnprocessableEntityException}, so
     * the workflow module's failures travel through the same envelope as every other
     * failure in the system — one shape, one code path.
     */
    public static class Unprocessable extends UnprocessableEntityException {

        private static final long serialVersionUID = 1L;

        public Unprocessable(String code, String message, Map<String, Object> details) {
            super(code, message, details);
        }
    }
}
