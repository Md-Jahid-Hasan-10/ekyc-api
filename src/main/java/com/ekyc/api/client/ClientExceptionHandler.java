package com.ekyc.api.client;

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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps the client module's failures to HTTP statuses.
 *
 * <p><strong>WHY A SEPARATE ADVICE, AND WHY IT MATTERS.</strong> The auth module's advice
 * exists because of a defect that was only visible by RUNNING the service: a wrong
 * password fell through to the gateway's catch-all and came back as a
 * <strong>500 {@code internal.error}</strong>. A 500 says "the platform is broken" and
 * pages somebody; a 422 says "your request breaks a rule" and does not.
 *
 * <p>The client module's failures have exactly the same character — a well-formed request
 * that breaks a rule — and exactly the same risk of falling through to a 500 if nothing
 * maps them. So they are mapped here, explicitly, rather than by hoping the catch-all
 * produces something sensible.
 *
 * <p><strong>THE STATUSES.</strong>
 *
 * <ul>
 *   <li>{@link ClientExceptions.PolicyFloorViolation} → 422, with the offending field and
 *       the rule it broke. The caller is authenticated and the request is well-formed; it
 *       is the VALUE that is not allowed, and the caller needs to know which value and
 *       why.</li>
 *   <li>{@link ClientExceptions.ImmutableResource} → 422. A published config version is
 *       immutable, and no retry will help — the answer is "publish a new version".</li>
 *   <li>{@link ClientExceptions.InvalidConfigPayload} → 422, with EVERY violation. The task
 *       says the client must be able to fix the config from the message alone, so all the
 *       violations come back at once.</li>
 *   <li>{@link ClientExceptions.NotFound} → 404.</li>
 *   <li>{@link ClientExceptions.Unprocessable} → 422, with the code and details the caller
 *       supplied.</li>
 * </ul>
 *
 * <p><strong>NOTHING HERE IS A 400.</strong> A 400 means "you sent me something malformed";
 * every failure in this module is a well-formed request that breaks a rule, and calling
 * that a 400 would tell the caller their JSON was wrong when it was not.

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
 * a missing config version — would be swallowed by the catch-all and answered
 * {@code 500 internal.error}, telling the caller the platform had an internal fault when
 * the truth was that the resource does not exist. That was not hypothetical: it was measured by the task 10.6
 * scan, and the integration test that proves it goes through the dispatcher
 * ({@code ErrorMappingIT}) — a unit test of the handler methods could not have caught it,
 * because it proves the handler BUILDS a response and proves nothing about whether the
 * handler is ever REACHED.
 *
 * <p><strong>AND THE SCOPE LIST NAMES EVERY CONTROLLER THAT THROWS ONE OF THESE.</strong>
 * {@code assignableTypes} is not a filter — it is the ADVICE'S APPLICABILITY. A controller
 * that is not named here gets no advice at all, so its designed refusal falls through to
 * the catch-all and comes back as {@code 500 internal.error}: a caller that asked for an
 * impossible step list would be told the platform had an internal fault. So
 * {@link KycStepsController} is named here too, because it refuses an unknown step and a
 * missing mandatory step by name.
 *
 * <p><strong>AND THE RISK-MATRIX CONTROLLER IS NAMED HERE FOR THE SAME REASON.</strong> It
 * refuses an unknown factor, an unknown answer, weights that do not add up, bands that
 * overlap and a factor without its "not collected" answer — each with its own code, so
 * the console can tell the tenant exactly which rule it broke. Without this advice those
 * refusals would be answered {@code 500 internal.error}, and a tenant administrator would
 * be told the platform had an internal fault when the truth was that their matrix was
 * wrong.
 *
 * <p><strong>AND SO IS THE RISK-SCORE CONTROLLER, WHICH THE REVIEWER READS.</strong> It
 * refuses a caller who is not a MAKER or a CHECKER. A tenant administrator who asked for
 * a case's risk would be told "only a reviewer may read a case's risk" — a rule, and a
 * 403 — rather than {@code 500 internal.error}, which says the platform is broken.
 *
 * <p><strong>AND SO IS THE BRANCH CONTROLLER.</strong> It refuses a close or a re-open of
 * a branch that does not exist by name ({@code client.not_found}), and it refuses a write
 * that breaks a branch rule by name ({@code client.branch_*} — a branch code that is
 * already taken, a branch that still has staff assigned to it). Those are rules and
 * missing resources, not platform faults: a tenant administrator who closed a branch
 * twice was told the platform had an internal error, and the console could not tell a
 * rule from a fault.
 *
 * <p><strong>AND SO ARE THE TWO CONTROLLERS THAT ANSWER "WHICH BANK IS THIS?" AND
 * "START A CUSTOMER'S JOURNEY".</strong> {@link TenantIdentityController} refuses a
 * request with no staff token, and {@link DashboardSessionController} refuses a request
 * with no staff token and a customer reference it cannot accept. Both are rules, and both
 * would have been answered {@code 500 internal.error} — telling a bank employee the
 * platform had an internal fault when the truth was that their token was missing.
 *
 * <p><strong>THE SECOND ONE IS OUTSIDE THIS PACKAGE, AND THAT IS WHY IT WAS MISSED.</strong>
 * The dashboard's session door lives in {@code session/dashboard}, so a scan of this
 * package alone would never have found it. The check that finds these now searches the
 * WHOLE source tree, not this package.
 *
 * <p><strong>AND THE WIDER SCAN FOUND A THIRD, WHICH WAS NOT PART OF ANY CHANGE.</strong>
 * The risk-option administrator refuses a change that breaks a risk rule by name, and
 * it was answering {@code 500 internal.error} — telling a tenant administrator the
 * platform had an internal fault when the truth was that their risk option was wrong.
 * It had been that way since it was written; the narrow scan simply could not see it.
 *
 * <p><strong>AND SO IS THE TENANT ADMINISTRATOR'S WEBHOOK CONFIGURATION.</strong> It
 * refuses a URL that points inside the platform's own network by name
 * ({@code client.webhook_url_*}), it refuses to rotate a secret for a tenant that has
 * no endpoint ({@code client.webhook_not_configured}), and it refuses to retry a
 * delivery that does not belong to the caller ({@code client.not_found}). All three
 * are rules and missing resources, not platform faults — and all three would have been
 * answered {@code 500 internal.error}, which is what a tenant administrator would then
 * have reported: "the webhook page is broken".
 *
 * <p><strong>AND IT IS A FOURTH, FOR THE SAME REASON.</strong> The controller was
 * written AFTER the scan that produced this list, so the scan could not have found it.
 * That is the trap in this list's own shape: {@code assignableTypes} is a WHITELIST, and
 * a whitelist only holds what somebody added to it. A controller written tomorrow is
 * outside it until somebody remembers — and the failure is a 500, which is the one
 * status that says "the platform is broken" and names no rule.
 */
@RestControllerAdvice(assignableTypes = {ClientController.class, PlatformClientController.class,
        KycStepsController.class, BranchController.class,
        com.ekyc.api.risk.RiskMatrixController.class,
        com.ekyc.api.risk.RiskScoreController.class,
        com.ekyc.api.risk.RiskOptionAdminController.class,
        TenantIdentityController.class,
        TenantWebhookConfigController.class,
        com.ekyc.api.session.dashboard.DashboardSessionController.class})
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class ClientExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ClientExceptionHandler.class);

    /**
     * The code for a write that would break a policy floor.
     *
     * <p>Distinct from the generic unprocessable code because the caller needs to branch on
     * it: this one means "the platform will never accept this value, no matter what you
     * change", which is a different thing from "this request was malformed".
     */
    public static final String POLICY_FLOOR_CODE = "client.policy_floor_violation";

    /** The code for an attempt to change something immutable. */
    public static final String IMMUTABLE_CODE = "client.immutable_resource";

    /** The code for a config payload that breaks a validation rule. */
    public static final String INVALID_PAYLOAD_CODE = "client.invalid_config_payload";

    /** The code for a resource that does not exist for this tenant. */
    public static final String NOT_FOUND_CODE = "client.not_found";

    /**
     * A write that would disable a policy floor.
     *
     * <p><strong>THE DETAILS CARRY THE FIELD AND THE RULE, BOTH.</strong> The field is what
     * the caller's form needs to mark; the rule is what the person needs to understand
     * why the platform refused.
     */
    @ExceptionHandler(ClientExceptions.PolicyFloorViolation.class)
    public ResponseEntity<ApiResponse<Void>> handlePolicyFloorViolation(
            ClientExceptions.PolicyFloorViolation exception, HttpServletRequest request) {

        log.info("Policy floor violation on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.violation());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, POLICY_FLOOR_CODE,
                "The write would disable a policy floor.",
                Map.of(
                        "field", exception.field(),
                        "violation", exception.violation()));
    }

    /**
     * An attempt to edit or re-publish an immutable resource.
     */
    @ExceptionHandler(ClientExceptions.ImmutableResource.class)
    public ResponseEntity<ApiResponse<Void>> handleImmutableResource(
            ClientExceptions.ImmutableResource exception, HttpServletRequest request) {

        log.info("Immutable-resource violation on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, IMMUTABLE_CODE, exception.getMessage());
    }

    /**
     * An invalid config payload.
     *
     * <p><strong>EVERY VIOLATION COMES BACK, NOT JUST THE FIRST.</strong> A config with
     * four problems should take one round trip to fix, not four.
     */
    @ExceptionHandler(ClientExceptions.InvalidConfigPayload.class)
    public ResponseEntity<ApiResponse<Void>> handleInvalidConfigPayload(
            ClientExceptions.InvalidConfigPayload exception, HttpServletRequest request) {

        log.info("Invalid config payload on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, INVALID_PAYLOAD_CODE,
                "The configuration payload is not valid.",
                Map.of("violations", exception.violations()));
    }

    /**
     * A resource that does not exist for this tenant.
     */
    @ExceptionHandler(ClientExceptions.NotFound.class)
    public ResponseEntity<ApiResponse<Void>> handleNotFound(
            ClientExceptions.NotFound exception, HttpServletRequest request) {

        log.info("Not found on {} {}: {}", request.getMethod(), request.getRequestURI(),
                exception.getMessage());

        return error(HttpStatus.NOT_FOUND, NOT_FOUND_CODE, exception.getMessage());
    }

    /**
     * A request that breaks a rule the platform enforces.
     */
    @ExceptionHandler(ClientExceptions.Unprocessable.class)
    public ResponseEntity<ApiResponse<Void>> handleUnprocessable(
            ClientExceptions.Unprocessable exception, HttpServletRequest request) {

        log.info("Unprocessable request on {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());

        Map<String, Object> details = new LinkedHashMap<>();
        details.putAll(exception.getDetails());

        return error(HttpStatus.UNPROCESSABLE_ENTITY, exception.getCode(),
                exception.getMessage(), details);
    }

    /**
     * The address is already in use by another staff member.
     *
     * <p><strong>THE SAME ANSWER THE AUTH ADVICE GIVES, FOR THE SAME REASON.</strong> This
     * advice covers the platform routes — creating a bank with its first administrator, and
     * hiring staff into an existing bank — and the auth advice covers the tenant-side
     * routes. A caller that handles one has to handle the other, so the code and the
     * message are identical.
     *
     * <p>The message names no bank and no role. See
     * {@link com.ekyc.api.auth.AuthExceptions.DuplicateEmail} for why.
     */
    @ExceptionHandler(com.ekyc.api.auth.AuthExceptions.DuplicateEmail.class)
    public ResponseEntity<ApiResponse<Void>> handleDuplicateEmail(
            com.ekyc.api.auth.AuthExceptions.DuplicateEmail exception,
            HttpServletRequest request) {

        log.info("Refused a staff invitation on {} {}: the address is already in use",
                request.getMethod(), request.getRequestURI());

        return error(HttpStatus.CONFLICT, "auth.duplicate_email",
                com.ekyc.api.auth.AuthExceptions.DuplicateEmail.MESSAGE,
                exception.getDetails());
    }

    /**
     * Builds the error response in the platform's one envelope.
     */
    private ResponseEntity<ApiResponse<Void>> error(HttpStatus status, String code,
            String message) {
        return error(status, code, message, Map.of());
    }

    private ResponseEntity<ApiResponse<Void>> error(HttpStatus status, String code,
            String message, Map<String, Object> details) {

        ApiResponse<Void> body = ApiResponse.failure(
                ApiError.of(code, message, details),
                CorrelationIdHolder.getOrCreate());

        return ResponseEntity.status(status).body(body);
    }
}
