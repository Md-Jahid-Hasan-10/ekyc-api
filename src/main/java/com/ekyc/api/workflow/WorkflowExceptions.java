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
     * The reviewer may not act in the queue the case is in.
     *
     * <p><strong>THIS IS A DIFFERENT REFUSAL FROM THE FOUR-EYES ONE, AND IT SAYS SO.</strong>
     * The four-eyes rule says "you have already had a hand in this case". This one says
     * "this is not your queue" — the reviewer has touched nothing, they simply hold the
     * wrong staff role for the queue the case is sitting in. A reviewer who confuses the
     * two would conclude the platform thinks they acted on the case, which is a different
     * accusation and a different remedy.
     *
     * <p><strong>WHY THE QUEUE IS A SEPARATION OF DUTIES AND NOT A CONVENIENCE.</strong>
     * {@code MAKER_CHECKER_BANK} is a two-pair-of-eyes model: the maker is the first pair
     * and the checker is the second. If the checker could take the maker's approval, then
     * the case would reach the checker queue having had NO maker's eyes on it at all — the
     * checker would be doing the maker's work and then the checker's work, and the
     * four-eyes rule (which counts ACTS, and sees two of them) would be satisfied while the
     * control it exists to implement was not. The four-eyes rule asks "are these two
     * different people?"; it cannot ask "did each of them do their own job?", because it
     * counts rows and the row records the QUEUE. So the queue has to be bound to the
     * reviewer's role BEFORE the row is written, or the trail records a maker's approval
     * that no maker ever gave.
     *
     * <p><strong>THE DETAILS NAME BOTH SIDES, BECAUSE THE REVIEWER NEEDS BOTH.</strong> The
     * reviewer needs to know which queue the case is in (so they know which queue to work)
     * and which queue their own role covers (so they know why they were refused). The
     * message names the queue the case is in; the details carry the role the reviewer
     * would need.
     */
    public static class WrongQueue extends WorkflowException {

        private static final long serialVersionUID = 1L;

        public static final String MESSAGE =
                "This case is in the wrong queue for your role.";

        private final String requiredRole;

        private final String actualQueue;

        /**
         * @param requiredRole the staff role the queue demands — {@code MAKER} or
         *                     {@code CHECKER}
         * @param actualQueue  the queue the case is in — {@code PENDING_MAKER} or
         *                     {@code PENDING_CHECKER}
         */
        public WrongQueue(String requiredRole, String actualQueue) {
            super(MESSAGE + " The case is in the " + actualQueue
                    + " queue, which is worked by a " + requiredRole + ".");
            this.requiredRole = requiredRole;
            this.actualQueue = actualQueue;
        }

        /** The staff role the case's queue demands. */
        public String requiredRole() {
            return requiredRole;
        }

        /** The queue the case is actually in. */
        public String actualQueue() {
            return actualQueue;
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
     * The write was made against a copy of the case that has since changed.
     *
     * <p><strong>THIS IS A CONFLICT, AND THE REMEDY IS DIFFERENT FROM EVERY OTHER
     * REFUSAL'S.</strong> The reviewer's request was well-formed and their action was legal
     * from the state they saw. What failed is that the state they saw is no longer the
     * state the case is in. The remedy is to reload the case and act again — not to wait
     * for a lock to be released, and not to try a different action.
     *
     * <p><strong>WHY THIS IS NOT {@link IllegalTransition}.</strong> The case's status may
     * be EXACTLY what the reviewer read — the same {@code PENDING_MAKER} — and the write
     * is still refused, because the case's VERSION moved. Telling the reviewer *"that
     * action is not allowed while the case is PENDING_MAKER"* would be a lie: the action
     * IS allowed from {@code PENDING_MAKER}. A case's status is not monotonic either —
     * the correction path sends a case backwards, from {@code PENDING_CHECKER} to
     * {@code PENDING_MAKER} — so a reviewer can be working from a copy that is stale in
     * every way except the one the status predicate would have noticed.
     *
     * <p><strong>WHY THIS IS NOT {@link CaseLocked}.</strong> The lock is a different
     * mechanism with a different remedy. {@code CaseLocked} means *"somebody else holds
     * the case; wait for the release."* This means *"your copy is old."* A reviewer can
     * hold the lock and still be holding a stale copy — they took the lock, read the
     * case, and something else moved it.
     *
     * <p><strong>AND IT IS NOT A 422.</strong> The house's {@link Unprocessable} carries
     * 422 semantics — *"your request was well-formed but the state does not allow it"* —
     * which is the wrong code for *"somebody else got there first"*. Task 9.3 asks for a
     * clean 409, and this is the exception that carries those semantics. The workflow
     * module has no HTTP controller of its own, so the mapping to the status code is the
     * controller's job when one exists; what lives here is the MEANING.
     */
    public static class StaleWrite extends WorkflowException {

        private static final long serialVersionUID = 1L;

        public static final String MESSAGE =
                "This case was changed by someone else while you were working on it. "
                        + "Reload the case and try again.";

        public StaleWrite() {
            super(MESSAGE);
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
     * The decision being corrected is not on this case.
     *
     * <p><strong>THE CORRECTION NAMED SOMETHING THAT IS NOT THERE.</strong> A correction
     * points at a review row. If that row is not on this case — because it never was, or
     * because it belongs to another case — then there is nothing here to correct, and
     * the refusal says so rather than naming a decision the caller cannot see.
     *
     * <p><strong>IT IS A CASE-LEVEL REFUSAL, NOT A TENANT-LEVEL ONE.</strong> The case
     * exists and the caller may see it; it is the DECISION that is not here. So this is
     * not {@link CaseNotFound}, and the two must not be collapsed — a caller that could
     * tell "the decision is not on this case" from "the case is not yours" would learn
     * about the other tenant's case.
     */
    public static class CorrectionTargetNotFound extends WorkflowException {

        private static final long serialVersionUID = 1L;

        public static final String MESSAGE =
                "That decision is not part of this case, so there is nothing to correct.";

        public CorrectionTargetNotFound() {
            super(MESSAGE);
        }
    }

    /**
     * The act being corrected never decided anything.
     *
     * <p><strong>A {@code REQUEST_INFO}, A {@code REFER} AND AN {@code ESCALATE} ARE NOT
     * DECISIONS.</strong> They are acts that leave the case where it is. Correcting one
     * would re-open a case over an act that never produced an outcome — and the case
     * would come back to a queue for a reason nobody could name.
     *
     * <p>The message names the action, because the caller knows which action they
     * pointed at, and "that action was not a decision" is more useful than a generic
     * refusal.
     */
    public static class NotADecision extends WorkflowException {

        private static final long serialVersionUID = 1L;

        private final String action;

        public NotADecision(String action) {
            super("A " + action + " is not a decision, so there is nothing to correct. "
                    + "Only an approval or a rejection can be corrected.");
            this.action = action;
        }

        /** The action that was pointed at. */
        public String action() {
            return action;
        }
    }

    /**
     * The caller may not correct this decision.
     *
     * <p><strong>PRD §9.2 RULE 9: "Only reviewers may correct their own decisions."</strong>
     * The Tenant Admin's carve-out is for correcting ON BEHALF OF A DEACTIVATED USER — so
     * the subject of the correction is somebody else, and their decision has to actually
     * be on the case.
     *
     * <p><strong>AND THE ADMIN CANNOT USE THE CARVE-OUT ON THEMSELVES.</strong> The
     * carve-out exists for a person who is no longer there. An admin correcting their own
     * decision through it is the same act with a different shape, and the shape is what
     * the audit trail reads — so the shape has to mean what it says.
     */
    public static class NotYourDecision extends WorkflowException {

        private static final long serialVersionUID = 1L;

        public static final String MESSAGE =
                "You can only correct your own decision. A Tenant Admin may correct on "
                        + "behalf of a deactivated user, and the correction is recorded "
                        + "with the admin as the actor.";

        public NotYourDecision() {
            super(MESSAGE);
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
