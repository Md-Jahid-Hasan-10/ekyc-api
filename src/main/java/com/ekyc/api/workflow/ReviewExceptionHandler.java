package com.ekyc.api.workflow;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.contracts.api.ApiError;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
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
 * Maps the review module's failures to HTTP statuses.
 *
 * <p><strong>WHY A SEPARATE ADVICE, AND WHY IT MATTERS.</strong> The gateway's
 * {@code GatewayExceptionHandler} holds an {@code @ExceptionHandler(Exception.class)} that
 * matches every exception and answers {@code 500 internal.error}. A 500 says "the platform
 * is broken" and pages somebody; a 404 or a 422 says "your request breaks a rule" and does
 * not. Every failure this module produces is the second kind — a well-formed request that
 * breaks a rule — so every one of them is mapped here, explicitly.
 *
 * <p><strong>WHY THIS ADVICE CARRIES AN EXPLICIT ORDER (D148).</strong> Spring's
 * {@code ExceptionHandlerExceptionResolver} walks the {@code @RestControllerAdvice} beans
 * in {@code @Order} order and <strong>the first advice with a matching method wins</strong>
 * — the specificity of the exception type is consulted <em>within</em> one advice and
 * <strong>not</strong> across advice beans. The global catch-all matches everything, so
 * without an explicit order the two tie and the tie-break is by bean name, which is
 * arbitrary. The {@code workflow} package sorts after {@code gateway}, so an un-ordered
 * advice here would lose that tie-break and every designed refusal would come back as a
 * 500. The existing {@code ErrorMappingIT} test — *"every module advice is ordered ahead
 * of the global catch-all"* — fails if this order is removed.
 *
 * <p><strong>NOTHING HERE IS A 400.</strong> A 400 means "you sent me something
 * malformed"; every failure in this module is a well-formed request that breaks a rule.
 *
 * <p><strong>THE ERROR CODES ARE PREFIXED {@code review.}, AND ONE OF THEM IS ALREADY
 * PUBLISHED.</strong> The reviewer surfaces in {@code ekyc-web} carry a test fixture
 * asserting the code {@code review.four_eyes_violation}, so that exact string is a
 * cross-repo contract and this advice must emit it.
 */
@RestControllerAdvice(assignableTypes = ReviewController.class)
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class ReviewExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ReviewExceptionHandler.class);

    /** The code for a case that does not exist, or is not this tenant's. */
    public static final String CASE_NOT_FOUND_CODE = "review.case_not_found";

    /** The code for an action the case's current state does not allow. */
    public static final String ILLEGAL_TRANSITION_CODE = "review.illegal_transition";

    /**
     * The code for the same person acting twice on one case.
     *
     * <p><strong>THIS STRING IS PUBLISHED BY THE CLIENT.</strong> The reviewer surfaces'
     * test fixture names it, so it is a cross-repo contract and not a name this module
     * gets to choose.
     */
    public static final String FOUR_EYES_CODE = "review.four_eyes_violation";

    /** The code for a case that moved while the reviewer was working on it. */
    public static final String STALE_WRITE_CODE = "review.stale_write";

    /** The code for a case that is locked. */
    public static final String CASE_LOCKED_CODE = "review.case_locked";

    /** The code for a case that needs a human decision and cannot be decided automatically. */
    public static final String HUMAN_REVIEW_REQUIRED_CODE = "review.human_review_required";

    /** The code for a user who holds no role that may act on a case. */
    public static final String FORBIDDEN_ROLE_CODE = "review.forbidden_role";

    /**
     * The code for a reviewer acting in a queue their role does not cover.
     *
     * <p><strong>IT IS NOT THE FOUR-EYES CODE, AND THE DIFFERENCE IS THE POINT.</strong> The
     * four-eyes code says "you already acted on this case" — an accusation about what the
     * reviewer DID. This one says "this is not your queue" — a statement about where the
     * case is and what the reviewer's role is. A reviewer who was refused for working the
     * wrong queue has touched nothing, and a client that rendered the four-eyes message
     * would tell them they had already decided a case they never opened.
     */
    public static final String WRONG_QUEUE_CODE = "review.wrong_queue";

    /**
     * The case does not exist, or is not this tenant's.
     *
     * <p><strong>THE TWO ARE ONE ANSWER, AND THAT IS THE POINT.</strong> A caller that
     * could tell "this case is not yours" from "this case does not exist" could probe for
     * the existence of another tenant's cases. The row-level security policy already makes
     * the other tenant's case invisible, so the service cannot see it; and the service
     * answers the two the same way so that a caller who reaches a case by another route
     * learns nothing from the difference.
     */
    @ExceptionHandler(WorkflowExceptions.CaseNotFound.class)
    public ResponseEntity<ApiResponse<Void>> handleCaseNotFound(
            WorkflowExceptions.CaseNotFound exception, HttpServletRequest request) {

        log.info("Case not found on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.NOT_FOUND, CASE_NOT_FOUND_CODE, exception.getMessage());
    }

    /**
     * The action is not allowed from the case's current state.
     *
     * <p><strong>THE DETAILS CARRY THE STATUS THE CASE WAS IN.</strong> A reviewer who
     * clicked on a stale list needs to know what the case is now, so the refusal names it
     * rather than only saying "no".
     */
    @ExceptionHandler(WorkflowExceptions.IllegalTransition.class)
    public ResponseEntity<ApiResponse<Void>> handleIllegalTransition(
            WorkflowExceptions.IllegalTransition exception, HttpServletRequest request) {

        log.info("Illegal transition on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, ILLEGAL_TRANSITION_CODE,
                exception.getMessage(), Map.of("fromStatus", exception.fromStatus()));
    }

    /**
     * The reviewer may not work the queue the case is in.
     *
     * <p><strong>A 422, AND THE DETAILS CARRY BOTH SIDES.</strong> The reviewer needs to
     * know which queue the case is in and which role that queue needs, so the details
     * carry the required role and the actual queue rather than the refusal being a bare
     * "no". The client can then say "this case is waiting for a checker" instead of
     * "something went wrong".
     *
     * <p><strong>IT IS NOT THE FOUR-EYES REFUSAL, AND IT MUST NOT BE MAPPED TO IT.</strong>
     * See {@link #WRONG_QUEUE_CODE}.
     */
    @ExceptionHandler(WorkflowExceptions.WrongQueue.class)
    public ResponseEntity<ApiResponse<Void>> handleWrongQueue(
            WorkflowExceptions.WrongQueue exception, HttpServletRequest request) {

        log.info("Wrong queue on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("requiredRole", exception.requiredRole());
        details.put("actualQueue", exception.actualQueue());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, WRONG_QUEUE_CODE, exception.getMessage(),
                details);
    }

    /**
     * The same person has already acted on this case.
     *
     * <p><strong>A 422, NOT A 409.</strong> The remedy here is "a different person must
     * act" — not "reload and try again". Retrying the identical request will fail
     * identically, forever, and a 409 says "retry". This is a well-formed request that
     * breaks a rule, and every failure in this module is one.
     */
    @ExceptionHandler(WorkflowExceptions.FourEyesViolation.class)
    public ResponseEntity<ApiResponse<Void>> handleFourEyesViolation(
            WorkflowExceptions.FourEyesViolation exception, HttpServletRequest request) {

        log.info("Four-eyes violation on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, FOUR_EYES_CODE, exception.getMessage());
    }

    /**
     * The case moved while the reviewer was working on it.
     *
     * <p><strong>A 409, AND NOT A 422.</strong> The exception's own javadoc says so:
     * *"your request was well-formed but the state does not allow it"* is the wrong code
     * for *"somebody else got there first"*. The remedy is to reload the case and try
     * again, and a 409 says exactly that.
     */
    @ExceptionHandler(WorkflowExceptions.StaleWrite.class)
    public ResponseEntity<ApiResponse<Void>> handleStaleWrite(
            WorkflowExceptions.StaleWrite exception, HttpServletRequest request) {

        log.info("Stale write on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.CONFLICT, STALE_WRITE_CODE, exception.getMessage());
    }

    /**
     * The case is locked.
     *
     * <p>Not reachable from the decision route — no lock is taken there — but mapped
     * anyway, because an unmapped exception falls through to the global catch-all and
     * comes back as a 500 that says the platform is broken.
     */
    @ExceptionHandler(WorkflowExceptions.CaseLocked.class)
    public ResponseEntity<ApiResponse<Void>> handleCaseLocked(
            WorkflowExceptions.CaseLocked exception, HttpServletRequest request) {

        log.info("Case locked on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, CASE_LOCKED_CODE, exception.getMessage());
    }

    /**
     * The case needs a human decision and cannot be decided automatically.
     *
     * <p>Also not reachable from this route — the source is derived from the reviews, and
     * a human review is always {@code FOUR_EYES} — but mapped for the same reason as the
     * lock.
     */
    @ExceptionHandler(WorkflowExceptions.HumanReviewRequired.class)
    public ResponseEntity<ApiResponse<Void>> handleHumanReviewRequired(
            WorkflowExceptions.HumanReviewRequired exception, HttpServletRequest request) {

        log.info("Human review required on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, HUMAN_REVIEW_REQUIRED_CODE,
                exception.getMessage());
    }

    /**
     * The user holds no role that may act on a case.
     *
     * <p><strong>MAPPED HERE RATHER THAN LEFT TO THE GATEWAY, AND THE CODE IS SPECIFIC.</strong>
     * The gateway maps {@code AccessDeniedException} to a 403 {@code auth.forbidden} — which
     * is right for a general authorisation failure, and too vague here. A staff user with a
     * valid token who holds no reviewer role is not being refused for anything secret:
     * they are a member of the tenant who has not been given a role that acts on cases,
     * and the pilot operator needs to be able to tell that apart from a permission
     * problem. This advice is ordered ahead of the gateway's, so this handler is the one
     * that runs.
     *
     * <p><strong>AND THE EXCEPTION'S OWN MESSAGE IS SERVED, BECAUSE THE REASON IS NOT THE
     * SAME FOR EVERY REFUSAL.</strong> An administrator who is refused here may see every
     * branch, so a message that said "not your branch" would be false of them — and a
     * caller who is told the wrong reason goes looking for the wrong thing. So the
     * controller raises the refusal with the reason that is actually true of the caller,
     * and this handler serves it.
     */
    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDenied(
            org.springframework.security.access.AccessDeniedException exception,
            HttpServletRequest request) {

        log.info("Forbidden on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        String message = exception.getMessage();

        return error(HttpStatus.FORBIDDEN, FORBIDDEN_ROLE_CODE,
                message == null || message.isBlank()
                        ? "This user holds no role that may act on a case."
                        : message);
    }

    /**
     * A request that breaks a rule the platform enforces.
     *
     * <p><strong>THE CODE AND THE DETAILS ARE THE CALLER'S OWN.</strong> The controller
     * raises this with the code it wants the client to see — an unknown reason code, a
     * rejection with no reason — and with the details that make the answer actionable.
     */
    @ExceptionHandler(WorkflowExceptions.Unprocessable.class)
    public ResponseEntity<ApiResponse<Void>> handleUnprocessable(
            WorkflowExceptions.Unprocessable exception, HttpServletRequest request) {

        log.info("Unprocessable request on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        Map<String, Object> details = new LinkedHashMap<>();
        details.putAll(exception.getDetails());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, exception.getCode(),
                exception.getMessage(), details);
    }

    /**
     * Builds the error response in the platform's one envelope.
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
