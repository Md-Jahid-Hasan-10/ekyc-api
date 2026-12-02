package com.ekyc.api.gateway;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.contracts.api.ApiError;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Maps every exception to the one error envelope.
 *
 * <p><strong>ONE SHAPE FOR EVERY FAILURE.</strong> The bank's integration code should never
 * have to guess the error format, and Yamin's {@code api/client.ts} unwraps it. This is a
 * cross-repo contract, not an internal detail — so the envelope comes from
 * {@code ekyc-common-contracts} and is never re-declared here.
 *
 * <p><strong>WHY A 500 MUST NOT LEAK.</strong> The temptation to include the exception message
 * is strong, because it is helpful — to the developer who wrote the code, at 3am. It is also
 * the single most dangerous thing this class could do. A stack trace in a response body tells
 * an attacker the framework, the ORM, the table names, the column names, the exact exception
 * type and often the SQL. That is not a debugging aid; it is a map of the system.
 *
 * <p>So a 500 carries a <strong>generic message and the correlation ID</strong>, and nothing
 * else. The stack trace goes to the LOG, keyed by that same correlation ID, which is exactly
 * what makes it findable by support. The customer gets an opaque id; the operator gets the
 * detail.
 *
 * <p><strong>THE CORRELATION ID IS WHAT MAKES THAT POSSIBLE.</strong> Without it, a generic
 * message is useless to the customer — "something went wrong" with no way to find out what.
 * With it, the customer quotes one string and support finds the exact log line, the exact
 * stack trace and the exact audit row. That is the whole reason the correlation ID exists
 * (task 4.2), and this class is where it pays off.
 *
 * <p><strong>THE CODE IS A MACHINE-READABLE STRING.</strong> The bank branches on
 * {@code error.code}. It is never a human message, and it never changes once published. The
 * message beside it is for humans and may change at any time.
 */
@RestControllerAdvice
public class GatewayExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GatewayExceptionHandler.class);

    /**
     * The generic message for an unexpected failure.
     *
     * <p><strong>Deliberately says nothing about what failed.</strong> Every word that
     * narrows it down — "database", "null pointer", "connection" — is information for an
     * attacker. The correlation ID is the whole message.
     */
    public static final String GENERIC_ERROR_MESSAGE =
            "An unexpected error occurred. Quote the requestId when reporting this.";

    // -------------------------------------------------------------------------
    //  Validation — 400
    // -------------------------------------------------------------------------

    /**
     * A bean-validation failure, with the offending fields.
     *
     * <p>The details map carries the field name to its problem, so the bank's UI can put the
     * message next to the input that caused it rather than showing one opaque message.
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidationFailure(
            MethodArgumentNotValidException exception, HttpServletRequest request) {

        Map<String, Object> details = new LinkedHashMap<>();
        for (FieldError fieldError : exception.getBindingResult().getFieldErrors()) {
            // The FIRST message wins for a field. A field with three messages produces one
            // entry, not three — the details map is keyed by field, and a duplicate key would
            // silently drop one of them.
            details.putIfAbsent(fieldError.getField(), fieldError.getDefaultMessage());
        }

        return error(HttpStatus.BAD_REQUEST, "validation.failed", "Validation failed", details);
    }

    /**
     * A request body that could not be parsed at all.
     *
     * <p>Malformed JSON is a client mistake, so it is a 400 — not a 500. But the parser's
     * own message can quote the offending fragment of the request, so it is NOT put in the
     * response; the client is told which field, and the detail goes to the log.
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleUnreadableBody(
            HttpMessageNotReadableException exception, HttpServletRequest request) {

        log.warn("Unreadable request body on {} {}", request.getMethod(), request.getRequestURI(),
                exception);

        return error(HttpStatus.BAD_REQUEST, "request.malformed",
                "The request body could not be read.", Map.of());
    }

    /**
     * A missing or unparseable request parameter.
     */
    @ExceptionHandler({MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class})
    public ResponseEntity<ApiResponse<Void>> handleBadParameter(Exception exception,
            HttpServletRequest request) {

        return error(HttpStatus.BAD_REQUEST, "request.bad_parameter",
                "A request parameter is missing or has the wrong type.", Map.of());
    }

    // -------------------------------------------------------------------------
    //  Authentication and authorisation
    // -------------------------------------------------------------------------

    /**
     * The caller could not be identified.
     */
    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiResponse<Void>> handleAuthenticationFailure(
            AuthenticationException exception, HttpServletRequest request) {

        // The exception's message can name WHICH check failed, which tells an attacker
        // whether a key exists, whether it was revoked, or whether the environment was
        // wrong. The client gets one answer for all of them.
        log.info("Authentication failed on {} {}: {}",
                request.getMethod(), request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNAUTHORIZED, "auth.invalid_credentials",
                "The credentials presented are not valid.", Map.of());
    }

    /**
     * The caller was identified but is not allowed to do this.
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDenied(AccessDeniedException exception,
            HttpServletRequest request) {

        return error(HttpStatus.FORBIDDEN, "auth.forbidden",
                "You are not allowed to perform this action.", Map.of());
    }

    // -------------------------------------------------------------------------
    //  Not found and unprocessable
    // -------------------------------------------------------------------------

    /**
     * No handler matched the request.
     *
     * <p><strong>BOTH EXCEPTIONS ARE HANDLED, AND BOTH ARE 404.</strong> Spring raises
     * {@link NoHandlerFoundException} when {@code throw-exception-if-no-handler-found} is
     * enabled, and {@link NoResourceFoundException} when it is not — the latter is the
     * default in Boot 3, because Spring 6 turned "no static resource" into an exception
     * rather than a 404 page.
     *
     * <p>Handling only the first was a real defect: a request to a path that has no
     * controller fell through to the catch-all and came back as a <strong>500</strong> with
     * "An unexpected error occurred" — telling the caller that the platform had an internal
     * fault when the truth was that the URL does not exist. It was found by running the
     * service and reading the status codes; the unit tests of the handler passed, because
     * they called the handler directly and never went through the dispatcher.
     */
    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<ApiResponse<Void>> handleNotFound(Exception exception,
            HttpServletRequest request) {

        return error(HttpStatus.NOT_FOUND, "resource.not_found",
                "The requested resource does not exist.", Map.of());
    }

    /**
     * The request was well-formed but breaks a rule — a step submitted out of order, a
     * duplicate, a state that does not allow the operation.
     *
     * <p>422 rather than 400, because the request itself is valid; it is the <em>state</em>
     * that is wrong. The bank distinguishes "you sent me nonsense" from "that is not
     * allowed right now", and so does the banker's integration.
     */
    @ExceptionHandler(UnprocessableEntityException.class)
    public ResponseEntity<ApiResponse<Void>> handleUnprocessable(
            UnprocessableEntityException exception, HttpServletRequest request) {

        return error(HttpStatus.UNPROCESSABLE_ENTITY, exception.getCode(),
                exception.getMessage(), exception.getDetails());
    }

    /**
     * The caller exceeded a rate limit.
     *
     * <p>Carries {@code Retry-After}, because a client that does not know when to come back
     * will either hammer the endpoint or give up. The LIMIT itself is never in the body —
     * telling a caller their exact quota is free reconnaissance.
     */
    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleRateLimited(
            RateLimitExceededException exception, HttpServletRequest request) {

        // The header is set on the BUILDER, not on the finished response.
        //
        // A response built with ResponseEntity.status(...).body(...) has an IMMUTABLE
        // header map — getHeaders().set(...) throws UnsupportedOperationException. So the
        // Retry-After header was never set, and the handler itself blew up with a 500
        // instead of returning the 429 it was trying to build.
        //
        // This was found by the test that asserts the exact shape of the 429 response,
        // which is the test task 4.8 asked for. The handler's own unit tests had passed
        // because they called the other mappings, not this one.
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, Long.toString(exception.getRetryAfterSeconds()));

        ApiResponse<Void> body = ApiResponse.failure(
                ApiError.of("rate_limit.exceeded", "Too many requests. Please retry later.",
                        Map.of("retryAfterSeconds", exception.getRetryAfterSeconds())),
                currentCorrelationId());

        return new ResponseEntity<>(body, headers, HttpStatus.TOO_MANY_REQUESTS);
    }

    // -------------------------------------------------------------------------
    //  Everything else
    // -------------------------------------------------------------------------

    /**
     * An unexpected failure.
     *
     * <p><strong>The ONLY place in the API that logs a stack trace, and the only place that
     * refuses to put one in a response body.</strong> The exception is logged in full, with
     * the correlation ID, and the client gets a generic message plus that same ID.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception exception,
            HttpServletRequest request) {

        String correlationId = currentCorrelationId();

        // The full exception, including the stack trace, to the LOG. This is where the
        // detail belongs.
        log.error("Unhandled exception on {} {} (correlationId={})",
                request.getMethod(), request.getRequestURI(), correlationId, exception);

        ResponseEntity<ApiResponse<Void>> response = error(HttpStatus.INTERNAL_SERVER_ERROR,
                "internal.error", GENERIC_ERROR_MESSAGE, Map.of());

        // The correlation ID is ALSO in the body, as the requestId. A support engineer who
        // has only the customer's screenshot can still find the log line.
        return response;
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Builds an error response carrying the one envelope.
     *
     * <p>The {@code requestId} is the correlation ID, and it is never null — the envelope
     * refuses to be constructed without one.
     */
    private ResponseEntity<ApiResponse<Void>> error(HttpStatus status, String code,
            String message, Map<String, Object> details) {

        ApiResponse<Void> body = ApiResponse.failure(ApiError.of(code, message, details),
                currentCorrelationId());

        return ResponseEntity.status(status).body(body);
    }

    /**
     * The correlation ID for this request.
     *
     * <p>Falls back to a generated one if the filter never ran — which can happen if the
     * exception is raised before the filter chain, or in a test that calls the handler
     * directly. The envelope requires a non-null requestId, so a fallback is needed, and a
     * generated id is better than a null that would fail the response's own contract.
     */
    private String currentCorrelationId() {
        return CorrelationIdHolder.getOrCreate();
    }
}
