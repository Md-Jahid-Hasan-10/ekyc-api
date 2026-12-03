package com.ekyc.api.record;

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
 * Maps the merged-records module's failures to HTTP statuses.
 *
 * <p><strong>A RECORD THAT DOES NOT EXIST IS A 404.</strong> Unlike the session module's
 * rule violations — which are 422 because the request was well-formed and the THING it
 * asked for is in the wrong state — a record that is not there is simply not there. The
 * bank asked for a resource by identifier and there is no such resource.
 *
 * <p><strong>AND A REQUEST THAT BREAKS A RULE IS A 422.</strong> The same shape as every
 * other module: the request was well-formed and it breaks a rule the platform enforces.
 */
@RestControllerAdvice(assignableTypes = RecordController.class)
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
