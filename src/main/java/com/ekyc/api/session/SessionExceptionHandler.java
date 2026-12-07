package com.ekyc.api.session;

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
 * Maps the session module's failures to HTTP statuses.
 *
 * <p><strong>WHY A SEPARATE ADVICE, AND WHY IT MATTERS.</strong> The same reasoning as
 * the auth module's and the client module's advices: a defect that was only visible by
 * RUNNING the service. A wrong password fell through to the gateway's catch-all and came
 * back as a <strong>500 {@code internal.error}</strong>. A 500 says "the platform is
 * broken" and pages somebody; a 422 says "your request breaks a rule" and does not.
 *
 * <p><strong>THE HANDOFF-CODE REFUSAL IS A 422, NOT A 404 AND NOT A 401.</strong>
 *
 * <ul>
 *   <li>Not a 404 — the code names a real thing; it is simply not usable now.</li>
 *   <li>Not a 401 — the caller did not present a credential that was rejected as
 *       malformed. They presented a code that was not usable.</li>
 *   <li>A 422 — the request was well-formed and the thing it asked for is not allowed in
 *       the current state. The same shape as every other rule violation in the platform.</li>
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
 * a session that breaks a rule — would be swallowed by the catch-all and answered
 * {@code 500 internal.error}, telling the caller the platform had an internal fault when
 * the truth was that the request breaks a rule the platform enforces. That was not hypothetical: it was measured by the task 10.6
 * scan, and the integration test that proves it goes through the dispatcher
 * ({@code ErrorMappingIT}) — a unit test of the handler methods could not have caught it,
 * because it proves the handler BUILDS a response and proves nothing about whether the
 * handler is ever REACHED.
 */
@RestControllerAdvice(assignableTypes = SessionController.class)
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class SessionExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(SessionExceptionHandler.class);

    /**
     * The code for a handoff code that cannot be redeemed.
     *
     * <p>Stable, machine-readable, and the bank branches on it: "this code is spent" is a
     * different thing for the bank's integration than "the request was malformed".
     */
    public static final String INVALID_HANDOFF_CODE = "session.invalid_handoff_code";

    /**
     * The code for a tenant with no published configuration.
     */
    public static final String NO_PUBLISHED_CONFIG = "session.no_published_config_version";

    /**
     * The code for a request that breaks a rule the platform enforces.
     */
    public static final String UNPROCESSABLE_CODE = "session.unprocessable";

    /**
     * A handoff code that is unknown, expired or already used.
     */
    @ExceptionHandler(SessionExceptions.InvalidHandoffCode.class)
    public ResponseEntity<ApiResponse<Void>> handleInvalidHandoffCode(
            SessionExceptions.InvalidHandoffCode exception, HttpServletRequest request) {

        log.info("Handoff code exchange refused on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, INVALID_HANDOFF_CODE,
                exception.getMessage());
    }

    /**
     * A tenant with no published configuration version.
     */
    @ExceptionHandler(SessionExceptions.NoPublishedConfigVersion.class)
    public ResponseEntity<ApiResponse<Void>> handleNoPublishedConfigVersion(
            SessionExceptions.NoPublishedConfigVersion exception, HttpServletRequest request) {

        log.info("Session creation refused on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, NO_PUBLISHED_CONFIG,
                exception.getMessage());
    }

    /**
     * A request that breaks a rule the platform enforces.
     */
    @ExceptionHandler(SessionExceptions.Unprocessable.class)
    public ResponseEntity<ApiResponse<Void>> handleUnprocessable(
            SessionExceptions.Unprocessable exception, HttpServletRequest request) {

        log.info("Unprocessable request on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, exception.getCode(),
                exception.getMessage(), exception.getDetails());
    }

    /**
     * Builds the error response in the platform's one envelope.
     */
    private ResponseEntity<ApiResponse<Void>> error(HttpStatus status, String code,
            String message) {
        return error(status, code, message, Map.of());
    }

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
}
