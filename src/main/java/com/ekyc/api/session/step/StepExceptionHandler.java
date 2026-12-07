package com.ekyc.api.session.step;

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
 * a step refusal — would be swallowed by the catch-all and answered
 * {@code 500 internal.error}, telling the caller the platform had an internal fault when
 * the truth was that the step is not allowed in the current state. That was not hypothetical: it was measured by the task 10.6
 * scan, and the integration test that proves it goes through the dispatcher
 * ({@code ErrorMappingIT}) — a unit test of the handler methods could not have caught it,
 * because it proves the handler BUILDS a response and proves nothing about whether the
 * handler is ever REACHED.
 */
@RestControllerAdvice(assignableTypes = StepController.class)
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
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
