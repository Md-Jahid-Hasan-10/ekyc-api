package com.ekyc.api.auth;

import com.ekyc.api.gateway.ConflictException;
import com.ekyc.api.gateway.UnprocessableEntityException;
import java.util.Map;

/**
 * The auth module's failures.
 *
 * <p><strong>WHY THESE ARE TYPED RATHER THAN ONE GENERIC EXCEPTION.</strong> Each of them maps
 * to a DIFFERENT answer, and the answer is the security-relevant part:
 *
 * <ul>
 *   <li>{@link InvalidCredentials} → 401. The caller presented something that did not work.
 *       This is the answer for a wrong password, a locked account, a deactivated user, an
 *       unknown user, a revoked refresh token and an expired reset token — ALL of them.</li>
 *   <li>{@link WeakPassword} → 422. The caller is authenticated; the request is fine; the
 *       PASSWORD is not acceptable. This one is safe to be specific about, because the
 *       caller already proved who they are.</li>
 *   <li>{@link InvalidInvitation} and {@link InvalidResetToken} → 401. A credential that
 *       did not work, same category as the invalid-credentials failure, so the same
 *       answer.</li>
 * </ul>
 *
 * <p><strong>WHY EVERY LOGIN FAILURE IS ONE 401.</strong> The caller cannot distinguish
 * "no such user" from "wrong password" from "account deactivated" from "account locked". Any
 * of those distinctions is an oracle: "wrong password" tells the attacker the address is
 * real, and a list of real addresses at one bank is a list of that bank's staff. The reason
 * goes to the LOG, where the operator needs it and the attacker cannot read it.
 *
 * <p><strong>WHY A LOCKED ACCOUNT IS NOT REPORTED DISTINCTLY, EITHER.</strong> It would be
 * useful — the account holder needs to know how long to wait. But the lockout is checked
 * BEFORE the password, so that a locked account is not a password oracle, and at that point
 * nobody knows whether the caller holds the account. Reporting "locked" only when the
 * password was correct would mean verifying the password first, which undoes the ordering
 * that makes the lockout worth having.
 *
 * <p>So the lockout is a 401 like every other failure, and the OPERATOR learns why from the
 * log. The cost is that a locked-out user has to wait rather than being told why. That is
 * the deliberate trade: the alternative tells an attacker which addresses at a bank have
 * accounts, and that list is worth more than the convenience.
 */
public final class AuthExceptions {

    private AuthExceptions() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The base of the auth failures.
     */
    public abstract static class AuthException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        protected AuthException(String message) {
            super(message);
        }
    }

    /**
     * The credentials presented are not valid.
     *
     * <p><strong>ONE MESSAGE FOR EVERY CAUSE.</strong> The cause is in the log, never in the
     * response. See the class javadoc.
     */
    public static class InvalidCredentials extends AuthException {

        private static final long serialVersionUID = 1L;

        /**
         * The message every invalid-credential failure carries.
         *
         * <p>The same string the gateway's own filters use, so there is one answer to
         * "your credentials are not valid" in the whole system.
         */
        public static final String MESSAGE = "The credentials presented are not valid.";

        public InvalidCredentials() {
            super(MESSAGE);
        }

        public InvalidCredentials(String logReason) {
            super(logReason);
        }
    }

    /**
     * The password does not satisfy the platform's policy.
     *
     * <p>422 rather than 400, because the request is well-formed — it is the PASSWORD that
     * is unacceptable, and the caller is authenticated, so the reason can be specific.
     */
    public static class WeakPassword extends AuthException {

        private static final long serialVersionUID = 1L;

        private final String violation;

        public WeakPassword(String violation) {
            super("The password does not satisfy the platform's password policy.");
            this.violation = violation;
        }

        /**
         * The specific policy problem.
         *
         * @return the violation, for the error details
         */
        public String violation() {
            return violation;
        }
    }

    /**
     * The CURRENT password presented at the change-password endpoint was wrong.
     *
     * <p><strong>THIS IS NOT AN ENUMERATION ORACLE, BECAUSE THE CALLER IS ALREADY
     * AUTHENTICATED.</strong> The rule that makes every login failure one indistinguishable
     * 401 is that the caller must not learn whether an ADDRESS exists. Here the caller has
     * already proved who they are — they hold a valid access token for a real account — so
     * telling them "the current password you typed is wrong" discloses nothing they did
     * not already know: they know their own address exists, and they know the string they
     * typed does not match it.
     *
     * <p><strong>AND IT IS A DIFFERENT FAILURE FROM THE OTHERS.</strong> The change-password
     * endpoint's other 401 — a revoked or expired token — means "sign in again". This one
     * means "type your old password again". A client that branches on one code cannot
     * branch on the other, and a user who is told to sign in again for a typo is sent to
     * a page they do not need to be on.
     *
     * <p>So this is its own type, and it carries its own code. The status is still 401,
     * because the request carried a credential that did not work.
     */
    public static class WrongCurrentPassword extends AuthException {

        private static final long serialVersionUID = 1L;

        /**
         * The message this failure carries.
         *
         * <p>The same string the client shows, so the operator's log and the user's screen
         * say the same thing.
         */
        public static final String MESSAGE = "The current password is incorrect.";

        public WrongCurrentPassword() {
            super(MESSAGE);
        }
    }

    /**
     * The new password and its confirmation were not the same string.
     *
     * <p><strong>422, AND NOT 400.</strong> The request is well-formed — the caller is
     * authenticated, the current password was right, and both fields carry a value. What
     * is unacceptable is that the two fields DISAGREE, and the caller is told so
     * specifically.
     *
     * <p><strong>AND THE PASSWORD IS NOT QUOTED BACK.</strong> The message names the
     * problem and nothing else. Echoing either value into the response would put a
     * password — or a hash of one — into a log line and a browser's network tab.
     */
    public static class PasswordConfirmationMismatch extends AuthException {

        private static final long serialVersionUID = 1L;

        /**
         * The message this failure carries.
         */
        public static final String MESSAGE =
                "The new password and its confirmation do not match.";

        public PasswordConfirmationMismatch() {
            super(MESSAGE);
        }
    }

    /**
     * The invitation token is not usable.
     *
     * <p>Unknown, already accepted, or expired — all one answer, for the same reason the
     * invalid-credentials failures share one answer.
     */
    public static class InvalidInvitation extends AuthException {

        private static final long serialVersionUID = 1L;

        public InvalidInvitation() {
            super("The invitation token is not valid.");
        }
    }

    /**
     * The reset token is not usable.
     *
     * <p>Unknown, already used, or expired — all one answer.
     */
    public static class InvalidResetToken extends AuthException {

        private static final long serialVersionUID = 1L;

        public InvalidResetToken() {
            super("The reset token is not valid.");
        }
    }

    /**
     * The request is well-formed but breaks a rule.
     *
     * <p>A thin wrapper over the gateway's own {@link UnprocessableEntityException}, so the
     * auth module's failures travel through the same envelope as every other failure in the
     * system — one shape, one code path.
     */
    public static class Unprocessable extends UnprocessableEntityException {

        private static final long serialVersionUID = 1L;

        public Unprocessable(String code, String message, Map<String, Object> details) {
            super(code, message, details);
        }
    }

    /**
     * The caller is known and may not do this.
     *
     * <p><strong>THIS IS A 403 AND NOT A 401.</strong> The caller proved who they are — the
     * token was valid, the user is active and the session is good. What they are not allowed
     * to do is this one thing. A 401 would tell them to present their credentials again,
     * which would not help, because the credentials are fine.
     *
     * <p><strong>IT IS ITS OWN TYPE AND NOT SPRING'S {@code AccessDeniedException}, AND
     * THAT MATTERS.</strong> The review module's advice maps {@code AccessDeniedException}
     * to a specific code, and the gateway's catch-all maps it to a general one. A third
     * meaning for the same exception type is a reason to have a type of our own — and the
     * auth advice is scoped to {@code AuthController}, so it would not reach a review
     * refusal anyway.
     */
    public static class Forbidden extends AuthException {

        private static final long serialVersionUID = 1L;

        public Forbidden(String message) {
            super(message);
        }
    }

    /**
     * The address is already in use by another staff member.
     *
     * <p><strong>THE MESSAGE SAYS NOTHING ABOUT WHO OWNS THE ADDRESS, AND THAT IS THE
     * POINT.</strong> "This email is already in use" tells the person typing the form that
     * they need a different address. "This email is already in use at Test Bank by a maker"
     * tells them something else entirely: it is a way of discovering which addresses exist
     * at which bank, and who holds them. An authenticated administrator would be able to
     * enumerate the staff of every bank in the platform, one guess at a time.
     *
     * <p>So the message names the problem and the remedy, and nothing else. The bank and
     * the role that hold the address are in the OPERATOR'S LOG, where they belong — the log
     * says who was refused and why, and the caller hears only what it needs to fix.
     *
     * <p><strong>THE ADDRESS ITSELF IS NOT IN THE DETAILS EITHER.</strong> The details
     * carry the field name, so the form can put the message next to the email input. The
     * value is already in the form the person is looking at; echoing it into a log line
     * would write a personal identifier into the log for no reason.
     */
    public static class DuplicateEmail extends ConflictException {

        private static final long serialVersionUID = 1L;

        /**
         * The message every duplicate-address failure carries.
         *
         * <p>The same string for every caller and every bank, because the answer is the same
         * for all of them: this address is taken.
         */
        public static final String MESSAGE =
                "This email is already in use. Use a different email.";

        public DuplicateEmail() {
            super("auth.duplicate_email", MESSAGE, java.util.Map.of("field", "email"));
        }
    }
}
