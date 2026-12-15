package com.ekyc.api.record;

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
 * Maps the merged-records module's failures to HTTP statuses.
 *
 * <p><strong>A RECORD THAT DOES NOT EXIST IS A 404.</strong> Unlike the session module's
 * rule violations — which are 422 because the request was well-formed and the THING it
 * asked for is in the wrong state — a record that is not there is simply not there. The
 * bank asked for a resource by identifier and there is no such resource.
 *
 * <p><strong>AND A REQUEST THAT BREAKS A RULE IS A 422.</strong> The same shape as every
 * other module: the request was well-formed and it breaks a rule the platform enforces.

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
 * a missing record — would be swallowed by the catch-all and answered
 * {@code 500 internal.error}, telling the caller the platform had an internal fault when
 * the truth was that the resource does not exist. That was not hypothetical: it was measured by the task 10.6
 * scan, and the integration test that proves it goes through the dispatcher
 * ({@code ErrorMappingIT}) — a unit test of the handler methods could not have caught it,
 * because it proves the handler BUILDS a response and proves nothing about whether the
 * handler is ever REACHED.
 * <p><strong>IT COVERS BOTH RECORD CONTROLLERS.</strong> The {@code assignableTypes} list
 * names the bank route AND the staff route, because both raise this module's refusals and
 * both must answer with the same codes. A staff route that fell through to the global
 * catch-all would answer a designed refusal with {@code 500 internal.error} — telling the
 * reviewer the platform had an internal fault when the truth was that the record does not
 * exist.
 *
 * <p><strong>AND NOW THE THIRD: THE IMAGE ROUTE.</strong>
 * {@link ReviewImageController} serves a reviewer's photograph and raises this module's
 * refusals too — an unknown step ({@code record.unknown_image_step}), a missing record
 * ({@code record.not_found}) and a missing photograph
 * ({@code record.image_not_found}). It was NOT in this list, so all three fell through to
 * the global catch-all and answered {@code 500 request.failed}: a reviewer who asked for
 * a case that did not exist was told the platform was broken.
 *
 * <p>It was found by the widened scope scan in {@code ErrorMappingIT}, which is the scan
 * that asks the question every module's advice has to answer — "which controllers can
 * raise my exceptions, and does my list name them?" — for the whole source tree rather
 * than for one package.
 */
@RestControllerAdvice(assignableTypes = {RecordController.class,
        ReviewRecordController.class,
        ReviewImageController.class})
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class RecordExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(RecordExceptionHandler.class);

    /**
     * The code for a record that does not exist.
     */
    public static final String RECORD_NOT_FOUND = "record.not_found";

    /**
     * The code for a request that breaks a rule the platform enforces.
     */
    public static final String UNPROCESSABLE_CODE = "record.unprocessable";

    /**
     * A record that this tenant cannot see.
     */
    @ExceptionHandler(RecordExceptions.RecordNotFound.class)
    public ResponseEntity<ApiResponse<Void>> handleNotFound(
            RecordExceptions.RecordNotFound exception, HttpServletRequest request) {

        log.info("KYC record not found on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.NOT_FOUND, RECORD_NOT_FOUND, exception.getMessage(),
                Map.of());
    }

    /**
     * A request that breaks a rule the platform enforces.
     */
    @ExceptionHandler(RecordExceptions.Unprocessable.class)
    public ResponseEntity<ApiResponse<Void>> handleUnprocessable(
            RecordExceptions.Unprocessable exception, HttpServletRequest request) {

        log.info("Unprocessable request on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, exception.getCode(),
                exception.getMessage(), exception.getDetails());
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
