package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.contracts.api.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Proves every exception maps to the one envelope, with the exact JSON shape.
 *
 * <p><strong>WHY THE EXACT JSON SHAPE AND NOT JUST THE STATUS.</strong> The envelope is a
 * CROSS-REPO CONTRACT — Yamin's {@code api/client.ts} unwraps it, and the bank's integration
 * branches on {@code error.code}. A handler that returns the right status with the wrong
 * body is broken for every consumer even though the status looks right. So these assertions
 * are on the serialised JSON, not on the Java object.
 *
 * <p><strong>THE INVARIANTS EVERY ERROR RESPONSE MUST HOLD.</strong>
 *
 * <ul>
 *   <li>Exactly one of {@code data} and {@code error} is non-null.</li>
 *   <li>{@code requestId} is present and equals the correlation ID.</li>
 *   <li>{@code error.code} is a stable machine-readable string.</li>
 *   <li>No stack trace, no exception class name, no SQL — ever.</li>
 * </ul>
 *
 * <p><strong>THE 404 MAPPING IS THE ONE THAT HAD A REAL DEFECT.</strong> Spring 6 raises
 * {@link NoResourceFoundException} rather than {@link NoHandlerFoundException} by default,
 * because "no static resource" became an exception instead of a 404 page. Handling only the
 * older exception sent every unknown URL to the catch-all, which answered 500 — telling the
 * caller the platform had an internal fault when the truth was that the URL does not exist.
 * Both are asserted here.
 */
class GatewayExceptionHandlerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private GatewayExceptionHandler handler;

    private MockHttpServletRequest request;

    @BeforeEach
    void setUp() {
        handler = new GatewayExceptionHandler();
        request = new MockHttpServletRequest("POST", "/api/v1/sessions");
        CorrelationIdHolder.set("test-correlation-id");
    }

    @AfterEach
    void clearTheThread() {
        CorrelationIdHolder.clear();
    }

    /**
     * Serialises a response body and asserts the envelope's invariants.
     */
    private String assertEnvelope(ResponseEntity<ApiResponse<Void>> response,
            HttpStatus expectedStatus, String expectedCode) throws Exception {

        assertThat(response.getStatusCode()).isEqualTo(expectedStatus);

        ApiResponse<Void> body = response.getBody();
        assertThat(body).isNotNull();

        // The envelope's own invariants.
        assertThat(body.data()).isNull();
        assertThat(body.error()).isNotNull();
        assertThat(body.requestId()).isEqualTo("test-correlation-id");
        assertThat(body.error().code()).isEqualTo(expectedCode);
        assertThat(body.error().message()).isNotBlank();
        assertThat(body.error().details()).isNotNull();

        String json = MAPPER.writeValueAsString(body);

        // The exact shape, as the consumer sees it.
        assertThat(json).contains("\"data\":null");
        assertThat(json).contains("\"error\":{");
        assertThat(json).contains("\"code\":\"" + expectedCode + "\"");
        assertThat(json).contains("\"requestId\":\"test-correlation-id\"");

        // Nothing that would tell an attacker about the internals.
        assertThat(json).doesNotContain("Exception");
        assertThat(json).doesNotContain("java.");
        assertThat(json).doesNotContain("at com.ekyc");
        assertThat(json).doesNotContain("SELECT");
        assertThat(json).doesNotContain("org.springframework");

        return json;
    }

    @Test
    @DisplayName("a bean-validation failure is a 400 with the offending fields in details")
    void aBeanValidationFailureIsAFourHundred() throws Exception {
        BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(null, "request");
        bindingResult.addError(new FieldError("request", "email", "must be a valid email"));
        bindingResult.addError(new FieldError("request", "reference", "must not be blank"));

        ResponseEntity<ApiResponse<Void>> response = handler.handleValidationFailure(
                new MethodArgumentNotValidException(null, bindingResult), request);

        String json = assertEnvelope(response, HttpStatus.BAD_REQUEST, "validation.failed");

        assertThat(json).contains("\"email\"");
        assertThat(json).contains("must be a valid email");
        assertThat(json).contains("\"reference\"");
        assertThat(json).contains("must not be blank");
    }

    @Test
    @DisplayName("one field with several problems produces one entry, not several")
    void oneFieldWithSeveralProblemsProducesOneEntry() throws Exception {
        BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(null, "request");
        bindingResult.addError(new FieldError("request", "email", "must be a valid email"));
        bindingResult.addError(new FieldError("request", "email", "must not be blank"));

        ResponseEntity<ApiResponse<Void>> response = handler.handleValidationFailure(
                new MethodArgumentNotValidException(null, bindingResult), request);

        ApiResponse<Void> body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.error().details()).hasSize(1);
        assertThat(body.error().details()).containsKey("email");
    }

    @Test
    @DisplayName("an authentication failure is a 401 with no hint about which check failed")
    void anAuthenticationFailureIsAFourOhOne() throws Exception {
        ResponseEntity<ApiResponse<Void>> response = handler.handleAuthenticationFailure(
                new AuthenticationServiceException("the token was revoked"), request);

        String json = assertEnvelope(response, HttpStatus.UNAUTHORIZED,
                "auth.invalid_credentials");

        // The exception's message names WHICH check failed, which would let a caller
        // enumerate. It must not reach the response.
        assertThat(json).doesNotContain("revoked");
    }

    @Test
    @DisplayName("an access-denied failure is a 403")
    void anAccessDeniedFailureIsAForbidden() throws Exception {
        ResponseEntity<ApiResponse<Void>> response = handler.handleAccessDenied(
                new AccessDeniedException("the tenant is not allowed to do this"), request);

        String json = assertEnvelope(response, HttpStatus.FORBIDDEN, "auth.forbidden");

        assertThat(json).doesNotContain("not allowed to do this");
    }

    @Test
    @DisplayName("a missing handler is a 404, not a 500")
    void aMissingHandlerIsANotFound() throws Exception {
        ResponseEntity<ApiResponse<Void>> response = handler.handleNotFound(
                new NoHandlerFoundException("GET", "/api/v1/nope", null), request);

        assertEnvelope(response, HttpStatus.NOT_FOUND, "resource.not_found");
    }

    @Test
    @DisplayName("a missing static resource is also a 404, not a 500")
    void aMissingStaticResourceIsAlsoANotFound() throws Exception {
        // Spring 6 raises this one by default, because "no static resource" became an
        // exception rather than a 404 page. Handling only NoHandlerFoundException sent
        // every unknown URL to the catch-all, which answered 500.
        ResponseEntity<ApiResponse<Void>> response = handler.handleNotFound(
                new NoResourceFoundException(org.springframework.http.HttpMethod.GET,
                        "/api/v1/nope"), request);

        assertEnvelope(response, HttpStatus.NOT_FOUND, "resource.not_found");
    }

    @Test
    @DisplayName("an unexpected failure is a 500 with a generic message and the correlation id")
    void anUnexpectedFailureIsAFiveHundredWithAGenericMessage() throws Exception {
        ResponseEntity<ApiResponse<Void>> response = handler.handleUnexpected(
                new IllegalStateException("the database connection pool is exhausted at "
                        + "jdbc:postgresql://localhost:5432/ekyc?user=ek_admin"), request);

        String json = assertEnvelope(response, HttpStatus.INTERNAL_SERVER_ERROR,
                GatewayExceptionHandler.UNMAPPED_FAILURE_CODE);

        // The message must say nothing about what failed.
        assertThat(json).doesNotContain("database");
        assertThat(json).doesNotContain("connection pool");
        assertThat(json).doesNotContain("jdbc:");
        assertThat(json).doesNotContain("ek_admin");
        assertThat(json).contains("requestId");
    }

    @Test
    @DisplayName("F-07: the code does not tell the caller the request hit an UNMAPPED path")
    void theCodeDoesNotAnnounceThatThePathWasUnmapped() throws Exception {
        ResponseEntity<ApiResponse<Void>> response = handler.handleUnexpected(
                new IllegalStateException("boom"), request);

        String json = assertEnvelope(response, HttpStatus.INTERNAL_SERVER_ERROR,
                GatewayExceptionHandler.UNMAPPED_FAILURE_CODE);

        // THE ONE-BIT LEAK, AND WHAT IT IS.
        //
        // The code used to be `internal.error`, and that value told the caller the request
        // had reached an UNMAPPED exception path — as opposed to a mapped one. A caller who
        // can tell those apart can enumerate the platform's handler table, and the handler
        // table is the map of what the platform does NOT handle. The distinction is one bit,
        // and it is about the platform's internals rather than about the caller's request.
        //
        // The fix F-07 prescribed is a SINGLE GENERIC CODE for the genuinely unmapped
        // cases, with the detail kept in the log where it already is. So the code must no
        // longer carry the word "internal" — that word IS the announcement.
        assertThat(json)
                .as("the code must not announce that the request reached an unmapped handler "
                        + "path — `internal` IS the announcement, and it told a caller whether "
                        + "the platform had a handler for what it sent")
                .doesNotContain("internal");

        // AND IT MUST NOT BE THE OLD VALUE EITHER, under any spelling.
        assertThat(json)
                .as("the old code must be gone — it is the value the finding names")
                .doesNotContain("internal.error");
    }

    @Test
    @DisplayName("F-07: the unmapped code is drawn from the SAME vocabulary as the mapped ones")
    void theUnmappedCodeIsInTheSameFamilyAsTheMappedOnes() throws Exception {
        // The house rule for a code is that it names the CALLER'S situation, in the same
        // vocabulary as its neighbours. `request.malformed`, `request.bad_parameter`,
        // `request.method_not_allowed` and `resource.not_found` all name the request's
        // outcome. The unmapped code must read as one of them, not as a different kind of
        // thing — a differently-shaped code is itself a distinguisher.
        assertThat(GatewayExceptionHandler.UNMAPPED_FAILURE_CODE)
                .as("the unmapped failure's code must be drawn from the request.* family, so "
                        + "the codes in the envelope form one family and a caller cannot "
                        + "tell which family a refusal came from")
                .startsWith("request.");
    }

    @Test
    @DisplayName("a rate-limit failure is a 429 carrying Retry-After and the retry delay")
    void aRateLimitFailureIsAFourTwentyNine() throws Exception {
        RateLimitExceededException exception = new RateLimitExceededException(42);

        ResponseEntity<ApiResponse<Void>> response = handler.handleRateLimited(exception, request);

        String json = assertEnvelope(response, HttpStatus.TOO_MANY_REQUESTS,
                "rate_limit.exceeded");

        assertThat(json).contains("\"retryAfterSeconds\":42");
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("42");
    }

    @Test
    @DisplayName("an unreadable body is a 400 and does not quote the offending fragment")
    void anUnreadableBodyIsAFourHundred() throws Exception {
        ResponseEntity<ApiResponse<Void>> response = handler.handleUnreadableBody(
                new org.springframework.http.converter.HttpMessageNotReadableException(
                        "Unexpected character ('<' (code 60)) in the JSON at line 1, column 2",
                        (org.springframework.http.HttpInputMessage) null), request);

        String json = assertEnvelope(response, HttpStatus.BAD_REQUEST, "request.malformed");

        // The parser's message quotes the request fragment. It must not reach the caller.
        assertThat(json).doesNotContain("Unexpected character");
        assertThat(json).doesNotContain("column 2");
    }

    @Test
    @DisplayName("a missing parameter is a 400")
    void aMissingParameterIsAFourHundred() throws Exception {
        ResponseEntity<ApiResponse<Void>> response = handler.handleBadParameter(
                new org.springframework.web.bind.MissingServletRequestParameterException(
                        "reference", "String"), request);

        assertEnvelope(response, HttpStatus.BAD_REQUEST, "request.bad_parameter");
    }

    @Test
    @DisplayName("an unprocessable-entity failure carries its own code and details")
    void anUnprocessableEntityFailureCarriesItsOwnCodeAndDetails() throws Exception {
        UnprocessableEntityException exception = new UnprocessableEntityException(
                "step.out_of_order", "That step cannot be submitted yet.",
                Map.of("currentStep", "identity"));

        ResponseEntity<ApiResponse<Void>> response = handler.handleUnprocessable(exception, request);

        String json = assertEnvelope(response, HttpStatus.UNPROCESSABLE_ENTITY,
                "step.out_of_order");

        assertThat(json).contains("\"currentStep\"");
        assertThat(json).contains("identity");
    }
}
