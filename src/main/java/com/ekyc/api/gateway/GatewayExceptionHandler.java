package com.ekyc.api.gateway;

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
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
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
 *
 * <p><strong>THIS ADVICE IS ORDERED LAST, AND THAT IS LOAD-BEARING (D148).</strong>
 * {@code @RestControllerAdvice} beans are consulted in {@code @Order} order by Spring's
 * {@code ExceptionHandlerExceptionResolver}, and <strong>the FIRST advice with a matching
 * method wins</strong>. The specificity of the exception type is only consulted
 * <em>within</em> one advice; it is <strong>not</strong> consulted across advice beans.
 *
 * <p>That is why this advice carries {@code @Order(Ordered.LOWEST_PRECEDENCE)}: it holds an
 * {@code @ExceptionHandler(Exception.class)}, which matches <strong>every</strong> exception, so
 * without an explicit order it could be reached first and <strong>swallow every module's
 * designed refusal</strong> — a {@code RecordNotFound} that should be a 404 would come back as
 * a 500, and a bank integrating against the platform could not tell a routine "no such record"
 * from a platform fault. <strong>That was not hypothetical: it was measured</strong> by the
 * task 10.6 scan. {@code GET /api/v1/kyc-records/{id}} for a record that does not exist
 * answered <strong>500 {@code internal.error}</strong>, and
 * {@code GET /api/v1/kyc-records?status=NONSENSE} answered 500 instead of the 422 that names
 * the legal values. The module advices existed and were correct; they were simply never
 * reached.
 *
 * <p><strong>THE ORDER MUST BE THE OPPOSITE OF THE NATURAL READING.</strong> "The advice that
 * handles the most general exception should be the most general" is the intuition, and it is
 * wrong here: the catch-all is the advice that must be consulted <em>last</em>, because it is
 * the one that matches everything.
 *
 * <p><strong>AND THE FIX IS TWO-SIDED, BECAUSE THIS ADVICE ALONE IS NOT ENOUGH (D148).</strong>
 * The first attempt ordered only this advice, at {@code LOWEST_PRECEDENCE}. That did not
 * work, and the reason is worth recording because it is easy to get wrong: a bean with
 * <strong>no</strong> {@code @Order} is also treated as {@code LOWEST_PRECEDENCE}, so the
 * global advice and the six module advices <strong>tied</strong>.
 *
 * <p><strong>THE TIE-BREAK IS THE PACKAGE-SCAN ORDER, AND THAT IS WHY THE FIX HAS TO BE
 * EXPLICIT ON BOTH SIDES.</strong> {@code ControllerAdviceBean.findAnnotatedBeans} sorts the
 * advices with {@code OrderComparator.sort}, which is <strong>stable</strong>: advices that
 * compare equal keep the order in which the container registered them, and the container
 * registers component-scanned beans in <strong>package-scan order</strong>. The module
 * advices live in {@code com.ekyc.api.auth}, {@code com.ekyc.api.client},
 * {@code com.ekyc.api.gateway}, {@code com.ekyc.api.record} and {@code com.ekyc.api.session},
 * so {@code auth} and {@code client} are registered <em>before</em> this advice and
 * {@code record} and {@code session} <em>after</em> it.
 *
 * <p>That is not a tie-break, it is a coin toss decided by a package name — and it is
 * <strong>measured</strong>, not inferred. With this advice's {@code @Order} in place and
 * the module advices' removed, the record and session refusals came back as 500s (this
 * advice won) while the client's came back as a 404 (the client's advice won). The
 * <em>same</em> defect, answered two different ways, depending on which package a module
 * happened to live in.
 *
 * <p>So the module advices now carry an explicit
 * {@code @Order(Ordered.HIGHEST_PRECEDENCE + 100)} and this one carries
 * {@code LOWEST_PRECEDENCE}. The order is now <em>total</em>: every module advice is
 * strictly ahead of the catch-all, and the catch-all is strictly behind all of them. No
 * module's answer depends on where its package sorts.
 *
 * <p><strong>THE TEST THAT PROVED IT.</strong> {@code ErrorMappingIT} goes over real HTTP
 * through the whole chain — filter, security chain, dispatcher, advice — because the
 * existing {@code GatewayExceptionHandlerTest} calls the handler methods <em>directly</em>.
 * That proves the handler <strong>builds</strong> a 404. It proves nothing about whether
 * the handler is ever <strong>reached</strong>. The integration test is the only shape that
 * can tell.
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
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
     * The path exists but the HTTP method does not.
     *
     * <p><strong>THIS IS A 405, NOT A 500, AND IT WAS MEASURED AS A 500 (D148).</strong>
     * {@code GET /verify/v1/resume} — a POST-only endpoint — came back as
     * {@code 500 internal.error}, because this advice handled
     * {@link NoHandlerFoundException} and {@link NoResourceFoundException} (the 404 case) and
     * <strong>not</strong> {@code HttpRequestMethodNotSupportedException}, so the wrong-method
     * refusal fell through to the catch-all.
     *
     * <p>The 404 case was fixed once already, by running the service and reading the status
     * codes; the 405 case was simply never done. It is the same defect class and the same
     * lesson: <strong>a refusal the platform can name deserves the status that names it</strong>,
     * because a caller that sends the wrong method is a caller that needs to be told what the
     * right one is.
     *
     * <p><strong>NOTE, FOR A READER WHO FINDS THE OLD CODE IN THIS JAVADOC.</strong> The
     * catch-all's code was {@code internal.error} when the measurement above was taken. It is
     * now {@link #UNMAPPED_FAILURE_CODE} — see F-07 in the findings list. The measurement is
     * still accurate about what the platform <em>did</em>; the code it answers with has
     * since changed.
     *
     * <p>The {@code Allow} header is carried, because a 405 without it tells the caller only
     * that it was wrong, not what would be right.
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodNotAllowed(
            HttpRequestMethodNotSupportedException exception, HttpServletRequest request) {
        ResponseEntity<ApiResponse<Void>> response =
                error(HttpStatus.METHOD_NOT_ALLOWED, "request.method_not_allowed",
                        "That HTTP method is not supported for this resource.", Map.of());

        String allow = exception.getSupportedHttpMethods() == null
                ? null
                : exception.getSupportedHttpMethods().stream()
                        .map(Object::toString)
                        .sorted()
                        .collect(java.util.stream.Collectors.joining(", "));

        if (allow == null || allow.isBlank()) {
            return response;
        }

        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .header(HttpHeaders.ALLOW, allow)
                .body(response.getBody());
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
     * The code carried by a genuinely unmapped failure.
     *
     * <p><strong>IT NAMES THE REQUEST'S OUTCOME, NOT THE PLATFORM'S HANDLER TABLE (F-07).</strong>
     * It used to be {@code internal.error}, and that value was a small leak: it told an
     * attacker the request had reached an <em>unmapped exception path</em>, as opposed to a
     * mapped one — a one-bit distinction between "the platform has a handler for this" and
     * "the platform does not". A caller who can tell those apart can enumerate the
     * platform's handler table, and the handler table is the map of what the platform does
     * not handle.
     *
     * <p>The fix is the one F-07 prescribed: a <strong>single generic code</strong> for the
     * genuinely unmapped ones, with the <strong>detail kept in the log</strong> where it
     * already is. {@code request.failed} says what happened to the request and nothing about
     * the platform's internals — and it is drawn from the same vocabulary as the codes
     * around it ({@code request.malformed}, {@code request.bad_parameter},
     * {@code request.method_not_allowed}), so the family reads as one family.
     *
     * <p><strong>WHY THE STATUS CODE STAYS 500.</strong> The status is the honest answer:
     * the platform did fail, and the bank's integration needs to know that the request did
     * not succeed. It is the CODE that was carrying the extra information, and the code is
     * what this change removes. A 500 is not a secret — every HTTP client can see it — but
     * the code is where the platform's vocabulary leaks.
     */
    public static final String UNMAPPED_FAILURE_CODE = "request.failed";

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
                UNMAPPED_FAILURE_CODE, GENERIC_ERROR_MESSAGE, Map.of());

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
