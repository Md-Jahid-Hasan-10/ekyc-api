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
 *
 * <p><strong>AND THE SCOPE LIST NAMES EVERY CONTROLLER THAT CREATES A SESSION.</strong>
 * {@code assignableTypes} is not a filter — it is the advice's <strong>applicability</strong>.
 * A controller that is not named here gets <strong>no advice at all</strong>, so its
 * designed refusal falls through to the catch-all and comes back
 * {@code 500 request.failed}.
 *
 * <p><strong>AND THAT WAS MEASURED, NOT INFERRED.</strong> The dashboard's session door —
 * {@link com.ekyc.api.session.dashboard.DashboardSessionController}, the tenant
 * administrator's "Create link" button — was NOT in this list. It calls
 * {@link SessionService#create} directly, so it reaches
 * {@link SessionExceptions.NoPublishedConfigVersion} for a tenant that has never published
 * a configuration version, and that refusal was answered
 * {@code 500 request.failed / "An unexpected error occurred. Quote the requestId when
 * reporting this."} — a platform fault, in front of a bank administrator who had done
 * nothing wrong but had not published their configuration yet.
 *
 * <p>The API-key route has always answered {@code 422 session.no_published_config_version}
 * for the identical condition, because {@link SessionController} <em>is</em> in this list.
 * One door told the truth and the other did not, and the one that lied was the one a
 * person is looking at.
 *
 * <p>So {@code DashboardSessionController} is named here too. The two doors create the
 * same session through the same service, so they must answer the same refusals the same
 * way — a second implementation of "create a session" would be a second implementation to
 * drift, and this one already drifted.
 */
@RestControllerAdvice(assignableTypes = {SessionController.class,
        com.ekyc.api.session.dashboard.DashboardSessionController.class})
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
     * The code for a published configuration version that has no steps in it.
     *
     * <p><strong>A SEPARATE CODE FROM {@link #NO_PUBLISHED_CONFIG}, BECAUSE THEY NEED
     * SEPARATE FIXES.</strong> "You have no published configuration version" sends the
     * bank to the publish button. "Your published configuration version has no steps in
     * it" sends them to the configuration editor, to add the steps. One code for both
     * would send half the callers to the wrong screen.
     */
    public static final String PUBLISHED_CONFIG_HAS_NO_MODULES =
            "session.published_config_has_no_modules";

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
     * A published configuration version that has no steps in it.
     *
     * <p><strong>THIS HAD NO HANDLER ANYWHERE, AND THAT WAS A 500 ON BOTH DOORS.</strong>
     * {@link SessionExceptions.PublishedConfigHasNoModules} is thrown by
     * {@link SessionService} when a tenant's published version has an empty module set —
     * a journey with no steps, which cannot start and cannot be completed. The publish-time
     * validation refuses an empty module set already, so this is a second line of
     * defence; but a second line of defence that answers "the platform is broken" is not
     * a defence at all. It tells the bank to open a support ticket instead of telling
     * them to add a step.
     *
     * <p>So it is answered {@code 422 session.published_config_has_no_modules}, with the
     * same message that says what to do — and with its own code, because it needs a
     * different fix from "you have no published configuration version".
     */
    @ExceptionHandler(SessionExceptions.PublishedConfigHasNoModules.class)
    public ResponseEntity<ApiResponse<Void>> handlePublishedConfigHasNoModules(
            SessionExceptions.PublishedConfigHasNoModules exception, HttpServletRequest request) {

        log.info("Session creation refused on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, PUBLISHED_CONFIG_HAS_NO_MODULES,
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
