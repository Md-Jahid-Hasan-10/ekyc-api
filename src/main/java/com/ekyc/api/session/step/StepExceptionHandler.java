package com.ekyc.api.session.step;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.contracts.api.ApiError;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps the step engine's failures to HTTP statuses.
 *
 * <p><strong>EVERY STEP REFUSAL IS A 422.</strong> The request was well-formed and the
 * thing it asked for is not allowed in the current state. That is true of all five
 * refusals — a disabled step, an out-of-order step, a replayed step, a non-retryable step
 * and an exhausted budget — and it is what lets the hosted flow treat them uniformly: the
 * customer sees "you cannot do that yet, and here is what you can do", rather than a
 * mixture of statuses that each mean something slightly different to an integrator.
 *
 * <p><strong>THE CODE IS WHAT THE BANK BRANCHES ON.</strong> Each refusal has its own
 * stable code, so a bank's integration can tell "the flow is wrong" from "the customer
 * replayed something" from "the customer has run out of attempts" — three facts that need
 * three different responses, and one message would lose all three.
 */
@RestControllerAdvice(assignableTypes = StepController.class)
public class StepExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(StepExceptionHandler.class);

    /**
     * A request that breaks one of the step engine's rules.
     */
    @ExceptionHandler(com.ekyc.api.session.SessionExceptions.Unprocessable.class)
    public ResponseEntity<ApiResponse<Void>> handleUnprocessable(
            com.ekyc.api.session.SessionExceptions.Unprocessable exception,
            HttpServletRequest request) {

        log.info("Step request refused on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        ApiResponse<Void> body = ApiResponse.failure(
                ApiError.of(exception.getCode(), exception.getMessage(), exception.getDetails()),
                CorrelationIdHolder.getOrCreate());

        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }

    /**
     * A session that is not in a state that permits a step.
     */
    @ExceptionHandler(com.ekyc.api.session.SessionExceptions.SessionNotActive.class)
    public ResponseEntity<ApiResponse<Void>> handleSessionNotActive(
            com.ekyc.api.session.SessionExceptions.SessionNotActive exception,
            HttpServletRequest request) {

        log.info("Step request refused on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        ApiResponse<Void> body = ApiResponse.failure(
                ApiError.of("session.not_active", exception.getMessage(), Map.of()),
                CorrelationIdHolder.getOrCreate());

        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }
}
