package com.ekyc.api.auth;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.contracts.api.ApiError;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps the auth module's failures to HTTP statuses.
 *
 * <p><strong>WHY THIS EXISTS, AND WHY IT IS NOT A {@code @ExceptionHandler} ON THE
 * GATEWAY'S ADVICE.</strong>
 *
 * <p>This class was written AFTER the auth module's exceptions were, and the gap it closes
 * was found by RUNNING the service — not by reading it.
 *
 * <p>{@link AuthExceptions.AuthException} extends {@code RuntimeException}, not Spring's
 * {@code AuthenticationException}. So a wrong password did not reach the gateway's
 * {@code @ExceptionHandler(AuthenticationException.class)}; it fell through to the
 * catch-all {@code @ExceptionHandler(Exception.class)} and came back as a
 * <strong>500 {@code internal.error}</strong>.
 *
 * <p>That is not a cosmetic difference:
 *
 * <ul>
 *   <li>A 500 says "the platform is broken". A 401 says "your password is wrong". The
 *       caller — and every operator watching the error rate — needs the second.</li>
 *   <li>A 500 gets logged as an ERROR with a stack trace and pages somebody. A wrong
 *       password is not an incident; it is the endpoint working.</li>
 *   <li>And the whole point of the auth module is that a wrong password is a 401. A
 *       platform whose login returns 500 for a bad password is a platform whose clients
 *       cannot tell "wrong password" from "try again later".</li>
 * </ul>
 *
 * <p><strong>WHY A SEPARATE ADVICE RATHER THAN ADDING TO THE GATEWAY'S.</strong> The gateway
 * advice is about the gateway — the filters, the envelope, the rate limiter. The auth module
 * has its own failures with their own statuses, and it should own the mapping rather than
 * asking the gateway to know about six auth exception classes. Spring picks the most
 * specific handler across all advices, so the two coexist without ambiguity.
 *
 * <p><strong>WHY THE STATUSES ARE WHAT THEY ARE.</strong>
 *
 * <ul>
 *   <li>{@link AuthExceptions.InvalidCredentials} → 401. One answer for every cause —
 *       unknown user, wrong password, deactivated account, locked account, revoked refresh
 *       token, expired reset token. The reason goes to the log.</li>
 *   <li>{@link AuthExceptions.WeakPassword} → 422. The caller is authenticated and the
 *       request is well-formed; it is the PASSWORD that is unacceptable, so the reason can
 *       be specific and useful.</li>
 *   <li>{@link AuthExceptions.InvalidInvitation} and
 *       {@link AuthExceptions.InvalidResetToken} → 401. These are the same category as
 *       invalid credentials — a credential that did not work — so they get the same status
 *       and the same one-message answer.</li>
 * </ul>

 * <p><strong>WHY THIS ADVICE CARRIES AN EXPLICIT ORDER (D148).</strong> Spring's
 * {@code ExceptionHandlerExceptionResolver} walks the {@code @RestControllerAdvice} beans in
 * {@code @Order} order and <strong>the first advice with a matching method wins</strong>.
 * The specificity of the exception type is consulted <em>within</em> one advice and
 * <strong>not</strong> across advice beans.
 *
 * <p>The global {@code GatewayExceptionHandler} holds an
 * {@code @ExceptionHandler(Exception.class)}, which matches <strong>every</strong>
 * exception, and it declares no {@code assignableTypes} — so it applies to this module's
 * controller too. Without an explicit order the two tie, and the tie-break is by bean
 * name, which is arbitrary and has put the catch-all first.
 *
 * <p>So the order here is explicit, and it puts this advice <strong>before</strong> the
 * global one. Without it, a designed refusal that this module has already named — a
 * a bad password — would be swallowed by the catch-all and answered
 * {@code 500 internal.error}, telling the caller the platform had an internal fault when
 * the truth was that the caller's password was wrong. That was not hypothetical: it was measured by the task 10.6
 * scan, and the integration test that proves it goes through the dispatcher
 * ({@code ErrorMappingIT}) — a unit test of the handler methods could not have caught it,
 * because it proves the handler BUILDS a response and proves nothing about whether the
 * handler is ever REACHED.
 */
@RestControllerAdvice(assignableTypes = AuthController.class)
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class AuthExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(AuthExceptionHandler.class);

    /**
     * The code the bank branches on for "your credentials did not work".
     *
     * <p><strong>THE SAME CODE THE GATEWAY'S FILTERS USE.</strong> The API key filter and the
     * JWT filter already answer with {@code auth.invalid_credentials}, so a caller that
     * handles one handles the other without a second branch. One code for one meaning, across
     * the whole platform.
     */
    public static final String INVALID_CREDENTIALS_CODE = "auth.invalid_credentials";

    /**
     * The code for a password that does not satisfy the policy.
     *
     * <p>Distinct from {@code auth.invalid_credentials} because the answer is different: the
     * caller proved who they are, and the problem is the value they proposed.
     */
    public static final String WEAK_PASSWORD_CODE = "auth.weak_password";

    /**
     * The code for "the current password you typed is wrong".
     *
     * <p><strong>DISTINCT FROM {@code auth.invalid_credentials}, AND IT IS SAFE TO BE.</strong>
     * The rule that makes every LOGIN failure one indistinguishable 401 is that the caller
     * must not learn whether an ADDRESS exists. This endpoint's caller has already proved
     * who they are — they hold a valid access token for a real account — so telling them
     * that the string they typed does not match their own stored hash discloses nothing
     * they did not already know.
     *
     * <p>And the two failures need different answers. A revoked token means "sign in
     * again"; a wrong current password means "type your old password again". A client
     * that branches on one code cannot branch on the other, and a user who is told to sign
     * in again for a typo is sent to a page they do not need to be on.
     */
    public static final String WRONG_CURRENT_PASSWORD_CODE = "auth.wrong_current_password";

    /**
     * The code for "the new password and its confirmation do not match".
     *
     * <p>Distinct from {@code auth.weak_password} because the problem is different: the
     * password may be perfectly acceptable, and it is the PAIR that is inconsistent. A
     * client that branches on one of those two codes cannot branch on the other.
     */
    public static final String PASSWORD_CONFIRMATION_MISMATCH_CODE =
            "auth.password_confirmation_mismatch";

    /**
     * The code for "you are known and may not do this".
     *
     * <p>Distinct from the gateway's {@code auth.forbidden} for the reason given on the
     * handler: this one names a specific administrative refusal that an operator has to
     * route differently.
     */
    public static final String FORBIDDEN_CODE = "auth.forbidden_role";

    /**
     * The credentials presented did not work.
     */
    @ExceptionHandler(AuthExceptions.InvalidCredentials.class)
    public ResponseEntity<ApiResponse<Void>> handleInvalidCredentials(
            AuthExceptions.InvalidCredentials exception, HttpServletRequest request) {

        // The REASON goes to the log; the caller gets one answer. The distinction between
        // "no such user" and "wrong password" is an account enumeration oracle, so it must
        // not appear in the response.
        log.info("Authentication failed on {} {}: {}",
                request.getMethod(), request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNAUTHORIZED, INVALID_CREDENTIALS_CODE,
                AuthExceptions.InvalidCredentials.MESSAGE);
    }

    /**
     * The current password presented at the change-password endpoint was wrong.
     *
     * <p><strong>A 401 WITH ITS OWN CODE, AND THAT IS THE POINT.</strong> The status is
     * 401 because a credential in the request did not work. The CODE is specific because
     * the caller has already proved who they are, and the remedy is different: type your
     * old password again, rather than sign in again.
     *
     * <p>The reason is NOT logged with the address, for the same reason the other refusals
     * keep the reason out of the response — the request that was refused carried the
     * address, and the operator has the request.
     */
    @ExceptionHandler(AuthExceptions.WrongCurrentPassword.class)
    public ResponseEntity<ApiResponse<Void>> handleWrongCurrentPassword(
            AuthExceptions.WrongCurrentPassword exception, HttpServletRequest request) {

        log.info("Password change refused on {} {}: the current password did not match",
                request.getMethod(), request.getRequestURI());

        return error(HttpStatus.UNAUTHORIZED, WRONG_CURRENT_PASSWORD_CODE,
                AuthExceptions.WrongCurrentPassword.MESSAGE);
    }

    /**
     * The password does not satisfy the platform's policy.
     *
     * <p>422 rather than 400, and the violation IS reported. The caller is already
     * authenticated — this is the change-password endpoint — so telling them "the password
     * must be at least 12 characters" is not a disclosure to an attacker; it is the
     * endpoint doing its job.
     */
    @ExceptionHandler(AuthExceptions.WeakPassword.class)
    public ResponseEntity<ApiResponse<Void>> handleWeakPassword(
            AuthExceptions.WeakPassword exception, HttpServletRequest request) {

        return error(HttpStatus.UNPROCESSABLE_ENTITY, WEAK_PASSWORD_CODE,
                "The password does not satisfy the platform's password policy.",
                Map.of("violation", exception.violation()));
    }

    /**
     * The new password and its confirmation did not match.
     *
     * <p>422, and the same reasoning as the weak-password refusal: the caller is
     * authenticated, the request is well-formed, and the answer is actionable — type the
     * same password twice.
     *
     * <p>Neither password is echoed. The refusal names the problem and nothing else.
     */
    @ExceptionHandler(AuthExceptions.PasswordConfirmationMismatch.class)
    public ResponseEntity<ApiResponse<Void>> handlePasswordConfirmationMismatch(
            AuthExceptions.PasswordConfirmationMismatch exception, HttpServletRequest request) {

        log.info("Password change refused on {} {}: the new password and its confirmation "
                + "did not match", request.getMethod(), request.getRequestURI());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, PASSWORD_CONFIRMATION_MISMATCH_CODE,
                AuthExceptions.PasswordConfirmationMismatch.MESSAGE);
    }

    /**
     * The invitation token did not work.
     */
    @ExceptionHandler(AuthExceptions.InvalidInvitation.class)
    public ResponseEntity<ApiResponse<Void>> handleInvalidInvitation(
            AuthExceptions.InvalidInvitation exception, HttpServletRequest request) {

        log.info("Invitation rejected on {} {}: {}",
                request.getMethod(), request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNAUTHORIZED, INVALID_CREDENTIALS_CODE,
                "The invitation token is not valid.");
    }

    /**
     * The reset token did not work.
     */
    @ExceptionHandler(AuthExceptions.InvalidResetToken.class)
    public ResponseEntity<ApiResponse<Void>> handleInvalidResetToken(
            AuthExceptions.InvalidResetToken exception, HttpServletRequest request) {

        log.info("Password reset rejected on {} {}: {}",
                request.getMethod(), request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNAUTHORIZED, INVALID_CREDENTIALS_CODE,
                "The reset token is not valid.");
    }

    /**
     * The caller is known and may not do this.
     *
     * <p><strong>THE CODE IS SPECIFIC, AND IT IS NOT THE GATEWAY'S {@code auth.forbidden}.</strong>
     * The gateway's code is the general "you are not allowed to do this", and it is right for
     * a general authorisation failure. This one is the tenant administrator declining to
     * invite staff — which is not secret, is not a permission problem, and is something the
     * pilot operator needs to be able to tell apart from a session problem. The pilot
     * staffing procedure turns on the difference: one of them is retried, and the other is
     * escalated to somebody who holds the admin role.
     */
    @ExceptionHandler(AuthExceptions.Forbidden.class)
    public ResponseEntity<ApiResponse<Void>> handleForbidden(
            AuthExceptions.Forbidden exception, HttpServletRequest request) {

        log.info("Forbidden on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.FORBIDDEN, FORBIDDEN_CODE, exception.getMessage());
    }

    /**
     * The request is well-formed but breaks a rule the platform enforces.
     *
     * <p><strong>THIS ADVICE HAS TO CARRY IT, BECAUSE THE GATEWAY'S HANDLER CANNOT
     * REACH IT.</strong> The gateway's advice is a bare {@code @RestControllerAdvice} with
     * no {@code assignableTypes}, so it applies everywhere — but this one is scoped to
     * {@code AuthController}, and Spring skips an advice whose types do not match the
     * controller. So an {@code AuthExceptions.Unprocessable} raised by the auth controller
     * finds no handler in this advice and falls through to the catch-all, which would
     * answer {@code 500 internal.error} for a request that broke a rule.
     *
     * <p>The code is the one the thrower chose — an unknown role, a rejected invitation —
     * and the details are what make the answer actionable.
     */
    @ExceptionHandler(AuthExceptions.Unprocessable.class)
    public ResponseEntity<ApiResponse<Void>> handleUnprocessable(
            AuthExceptions.Unprocessable exception, HttpServletRequest request) {

        log.info("Unprocessable request on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, exception.getCode(),
                exception.getMessage(), exception.getDetails());
    }

    /**
     * The address is already in use by another staff member.
     *
     * <p><strong>A 409, AND THE SAME ANSWER FROM EVERY ROUTE THAT CAN RAISE IT.</strong> The
     * invitation can be issued from {@code /api/v1/auth/invitations} and from
     * {@code /dashboard/v1/platform/tenants/{id}/staff/invitations}, and both must answer
     * identically — a caller that handles one has to handle the other.
     *
     * <p><strong>THE RESPONSE SAYS NOTHING ABOUT WHO HOLDS THE ADDRESS.</strong> See the
     * exception's own javadoc: naming the owning bank and role would turn this endpoint
     * into a way of discovering the staff of every bank in the platform.
     */
    @ExceptionHandler(AuthExceptions.DuplicateEmail.class)
    public ResponseEntity<ApiResponse<Void>> handleDuplicateEmail(
            AuthExceptions.DuplicateEmail exception, HttpServletRequest request) {

        // The refusal is logged — the operator needs to know which address was refused —
        // but the address is NOT written to the log, because the log does not need it: the
        // request that was refused carried it, and the operator has the request.
        log.info("Refused a staff invitation on {} {}: the address is already in use",
                request.getMethod(), request.getRequestURI());

        return error(HttpStatus.CONFLICT, "auth.duplicate_email",
                AuthExceptions.DuplicateEmail.MESSAGE, exception.getDetails());
    }

    /**
     * Builds the error response in the platform's one envelope.
     *
     * <p>Uses {@link CorrelationIdHolder} directly rather than the gateway's private helper,
     * because this advice is a separate class and the helper is not visible to it.
     */
    private ResponseEntity<ApiResponse<Void>> error(HttpStatus status, String code,
            String message) {
        return error(status, code, message, Map.of());
    }

    private ResponseEntity<ApiResponse<Void>> error(HttpStatus status, String code,
            String message, Map<String, Object> details) {

        ApiResponse<Void> body = ApiResponse.failure(
                ApiError.of(code, message, details),
                CorrelationIdHolder.getOrCreate());

        return ResponseEntity.status(status).body(body);
    }
}
