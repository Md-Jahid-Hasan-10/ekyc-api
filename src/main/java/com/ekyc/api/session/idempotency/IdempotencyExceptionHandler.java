package com.ekyc.api.session.idempotency;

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
 * Maps the idempotency module's failures to HTTP statuses.
 *
 * <p><strong>THE CONFLICT IS A 409, AND IT IS THE ONLY STATUS THIS MODULE ADDS.</strong>
 *
 * <p>A key reused for a different request is a CONFLICT: the request conflicts with the
 * state the platform already holds for that key. It is not a 400 — the request is
 * well-formed — and it is not a 422 — there is no rule about the request's content being
 * unprocessable, only about the key having been used before.
 *
 * <p><strong>AN INVALID KEY IS A 400, BECAUSE THE HEADER IS MALFORMED.</strong> An empty
 * key or an over-long one is a bad request, and the caller can fix it by sending a
 * different value.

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
 * a reused idempotency key — would be swallowed by the catch-all and answered
 * {@code 500 internal.error}, telling the caller the platform had an internal fault when
 * the truth was that the key was already used for a different request. That was not hypothetical: it was measured by the task 10.6
 * scan, and the integration test that proves it goes through the dispatcher
 * ({@code ErrorMappingIT}) — a unit test of the handler methods could not have caught it,
 * because it proves the handler BUILDS a response and proves nothing about whether the
 * handler is ever REACHED.
 */
@RestControllerAdvice(assignableTypes = com.ekyc.api.session.SessionController.class)
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class IdempotencyExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyExceptionHandler.class);

    /**
     * Builds the error response in the platform's one envelope.
     */
    private ResponseEntity<ApiResponse<Void>> error(HttpStatus status, String code,
            String message, Map<String, Object> details) {

        ApiResponse<Void> body = ApiResponse.failure(
                ApiError.of(code, message, details),
                CorrelationIdHolder.getOrCreate());

        return ResponseEntity.status(status).body(body);
    }

    /**
     * A key that was reused for a different request.
     */
    @ExceptionHandler(IdempotencyExceptions.KeyReused.class)
    public ResponseEntity<ApiResponse<Void>> handleKeyReused(
            IdempotencyExceptions.KeyReused exception, HttpServletRequest request) {

        log.info("Idempotency conflict on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.CONFLICT, IdempotencyExceptions.KEY_REUSED,
                exception.getMessage(), Map.of());
    }

    /**
     * A key the platform will not accept.
     */
    @ExceptionHandler(IdempotencyExceptions.InvalidKey.class)
    public ResponseEntity<ApiResponse<Void>> handleInvalidKey(
            IdempotencyExceptions.InvalidKey exception, HttpServletRequest request) {

        log.info("Invalid Idempotency-Key on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.BAD_REQUEST, IdempotencyExceptions.KEY_INVALID,
                exception.getMessage(), exception.details());
    }
}
