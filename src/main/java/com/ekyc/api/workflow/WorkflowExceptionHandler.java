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
 * Maps the workflow module's refusals to HTTP statuses.
 *
 * <p><strong>WITHOUT THIS ADVICE, EVERY DESIGNED REFUSAL WOULD BE A 500.</strong> The
 * workflow module's failures are {@link WorkflowExceptions.WorkflowException}s, and only
 * one of them — {@link WorkflowExceptions.Unprocessable} — extends the gateway's
 * {@code UnprocessableEntityException}, which the catch-all already maps. The rest are
 * plain runtime exceptions with no handler, so they fall through to the global
 * {@code GatewayExceptionHandler}'s {@code @ExceptionHandler(Exception.class)} and come back
 * as <strong>500 {@code internal.error}</strong>.
 *
 * <p>And a 500 for "a reviewer tried to approve their own case twice" is not merely
 * imprecise — it is a false alarm. A 500 says "the platform is broken" and pages somebody.
 * A 409 says "somebody else got there first", and the remedy is to reload. The distinction
 * is the whole reason these refusals are named, and a handler that turns them all into
 * 500s throws that away.
 *
 * <p><strong>THE STATUSES.</strong>
 *
 * <ul>
 *   <li>{@link WorkflowExceptions.CaseNotFound} → 404.</li>
 *   <li>{@link WorkflowExceptions.StaleWrite} → <strong>409</strong>. The request was
 *       well-formed and the action was legal from the state the reviewer saw; what failed
 *       is that the state has moved on. The remedy is to reload and try again — which is
 *       what a 409 says and what a 422 does not.</li>
 *   <li>{@link WorkflowExceptions.FourEyesViolation} → 409 as well, because the remedy is
 *       the same: somebody else must act. It has its own code so a client can tell the
 *       two apart — a stale copy and a four-eyes refusal call for different advice.</li>
 *   <li>{@link WorkflowExceptions.IllegalTransition},
 *       {@link WorkflowExceptions.HumanReviewRequired},
 *       {@link WorkflowExceptions.NotYourDecision},
 *       {@link WorkflowExceptions.NotADecision},
 *       {@link WorkflowExceptions.CorrectionTargetNotFound} → 422. These are all "your
 *       request breaks a rule the platform enforces": the case is in the wrong state, the
 *       decision needs a human, the decision is not yours, the act was not a decision,
 *       the decision is not on this case.</li>
 *   <li>{@link WorkflowExceptions.CaseLocked} → 409. The case is busy; the remedy is to
 *       wait, and a 409 is what a caller retries.</li>
 *   <li>{@link WorkflowExceptions.Unprocessable} → 422, with the code and details the
 *       caller supplied.</li>
 * </ul>
 *
 * <p><strong>WHY THIS ADVICE CARRIES AN EXPLICIT ORDER.</strong> The same reasoning as
 * {@code ClientExceptionHandler}: the global catch-all matches every exception, the
 * specificity is consulted WITHIN one advice and not ACROSS advice beans, and the
 * tie-break without an explicit order is by bean name — which is arbitrary, and has put
 * the catch-all first. So this advice is ordered before the global one.
 */
@RestControllerAdvice(assignableTypes = ReviewController.class)
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class WorkflowExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(WorkflowExceptionHandler.class);

    /** The code for a case that does not exist for this tenant. */
    public static final String CASE_NOT_FOUND_CODE = "review.case_not_found";

    /** The code for a write made against a copy that has moved on. */
    public static final String STALE_WRITE_CODE = "review.stale_write";

    /** The code for a reviewer acting twice on one case. */
    public static final String FOUR_EYES_CODE = "review.four_eyes_violation";

    /** The code for an action that is not legal from the case's state. */
    public static final String ILLEGAL_TRANSITION_CODE = "review.illegal_transition";

    /** The code for a case that needs a human and cannot be decided automatically. */
    public static final String HUMAN_REVIEW_REQUIRED_CODE = "review.human_review_required";

    /** The code for a correction of somebody else's decision. */
    public static final String NOT_YOUR_DECISION_CODE = "review.not_your_decision";

    /** The code for a correction of something that was not a decision. */
    public static final String NOT_A_DECISION_CODE = "review.not_a_decision";

    /** The code for a correction pointing at a decision that is not on the case. */
    public static final String CORRECTION_TARGET_NOT_FOUND_CODE =
            "review.correction_target_not_found";

    /** The code for a case another reviewer is holding. */
    public static final String CASE_LOCKED_CODE = "review.case_locked";

    /**
     * The case does not exist, or is not this tenant's case.
     */
    @ExceptionHandler(WorkflowExceptions.CaseNotFound.class)
    public ResponseEntity<ApiResponse<Void>> handleCaseNotFound(
            WorkflowExceptions.CaseNotFound exception, HttpServletRequest request) {

        log.info("Case not found on {} {}", request.getMethod(), request.getRequestURI());

        return error(HttpStatus.NOT_FOUND, CASE_NOT_FOUND_CODE, exception.getMessage());
    }

    /**
     * The write was made against a copy of the case that has since changed.
     *
     * <p><strong>409, NOT 422.</strong> The reviewer did nothing wrong: their action was
     * legal from the state they read, and the request was well-formed. What failed is that
     * the state they read is no longer the state the case is in.
     */
    @ExceptionHandler(WorkflowExceptions.StaleWrite.class)
    public ResponseEntity<ApiResponse<Void>> handleStaleWrite(
            WorkflowExceptions.StaleWrite exception, HttpServletRequest request) {

        log.info("Stale write on {} {}", request.getMethod(), request.getRequestURI());

        return error(HttpStatus.CONFLICT, STALE_WRITE_CODE, exception.getMessage());
    }

    /**
     * The same person has already acted on this case.
     *
     * <p><strong>409, AND ITS OWN CODE.</strong> The remedy is the same as a stale write's
     * — somebody else must act — but a client that told the two apart can say something
     * useful: "reload the case" versus "this case needs a second reviewer".
     */
    @ExceptionHandler(WorkflowExceptions.FourEyesViolation.class)
    public ResponseEntity<ApiResponse<Void>> handleFourEyes(
            WorkflowExceptions.FourEyesViolation exception, HttpServletRequest request) {

        log.info("Four-eyes violation on {} {}", request.getMethod(), request.getRequestURI());

        return error(HttpStatus.CONFLICT, FOUR_EYES_CODE, exception.getMessage());
    }

    /**
     * The case is held by another reviewer.
     */
    @ExceptionHandler(WorkflowExceptions.CaseLocked.class)
    public ResponseEntity<ApiResponse<Void>> handleCaseLocked(
            WorkflowExceptions.CaseLocked exception, HttpServletRequest request) {

        log.info("Case locked on {} {}", request.getMethod(), request.getRequestURI());

        return error(HttpStatus.CONFLICT, CASE_LOCKED_CODE, exception.getMessage());
    }

    /**
     * The action is not legal from the case's current state.
     *
     * <p><strong>THE DETAILS CARRY THE STATE, BECAUSE THE REVIEWER NEEDS TO KNOW WHERE THE
     * CASE ACTUALLY IS.</strong> That is not an internal detail — it is the reviewer's own
     * case.
     */
    @ExceptionHandler(WorkflowExceptions.IllegalTransition.class)
    public ResponseEntity<ApiResponse<Void>> handleIllegalTransition(
            WorkflowExceptions.IllegalTransition exception, HttpServletRequest request) {

        log.info("Illegal transition on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, ILLEGAL_TRANSITION_CODE,
                exception.getMessage(),
                Map.of("status", exception.fromStatus()));
    }

    /**
     * The case requires a human review, so no automated decision may be made.
     */
    @ExceptionHandler(WorkflowExceptions.HumanReviewRequired.class)
    public ResponseEntity<ApiResponse<Void>> handleHumanReviewRequired(
            WorkflowExceptions.HumanReviewRequired exception, HttpServletRequest request) {

        log.info("Human review required on {} {}", request.getMethod(),
                request.getRequestURI());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, HUMAN_REVIEW_REQUIRED_CODE,
                exception.getMessage());
    }

    /**
     * The caller may not correct this decision.
     */
    @ExceptionHandler(WorkflowExceptions.NotYourDecision.class)
    public ResponseEntity<ApiResponse<Void>> handleNotYourDecision(
            WorkflowExceptions.NotYourDecision exception, HttpServletRequest request) {

        log.info("Not-your-decision on {} {}", request.getMethod(), request.getRequestURI());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, NOT_YOUR_DECISION_CODE,
                exception.getMessage());
    }

    /**
     * The act being corrected never decided anything.
     */
    @ExceptionHandler(WorkflowExceptions.NotADecision.class)
    public ResponseEntity<ApiResponse<Void>> handleNotADecision(
            WorkflowExceptions.NotADecision exception, HttpServletRequest request) {

        log.info("Not-a-decision on {} {}", request.getMethod(), request.getRequestURI());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, NOT_A_DECISION_CODE,
                exception.getMessage(),
                Map.of("action", exception.action()));
    }

    /**
     * The decision being corrected is not on this case.
     */
    @ExceptionHandler(WorkflowExceptions.CorrectionTargetNotFound.class)
    public ResponseEntity<ApiResponse<Void>> handleCorrectionTargetNotFound(
            WorkflowExceptions.CorrectionTargetNotFound exception,
            HttpServletRequest request) {

        log.info("Correction target not found on {} {}", request.getMethod(),
                request.getRequestURI());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, CORRECTION_TARGET_NOT_FOUND_CODE,
                exception.getMessage());
    }

    /**
     * A request that breaks a rule the platform enforces.
     */
    @ExceptionHandler(WorkflowExceptions.Unprocessable.class)
    public ResponseEntity<ApiResponse<Void>> handleUnprocessable(
            WorkflowExceptions.Unprocessable exception, HttpServletRequest request) {

        log.info("Unprocessable review request on {} {}: {}", request.getMethod(),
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
