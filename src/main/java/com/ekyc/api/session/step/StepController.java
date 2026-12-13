package com.ekyc.api.session.step;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.CredentialKind;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import com.ekyc.contracts.domain.StepType;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The customer-facing step endpoints.
 *
 * <p><strong>ONE GENERIC ENDPOINT SERVES EVERY STEP TYPE.</strong>
 * {@code POST /verify/v1/steps/{stepType}} — not one endpoint per step. A per-step
 * endpoint set would mean every new step type is a new route, a new method, and a new
 * place for the four gates to be forgotten. With one endpoint, the gates are in one place
 * and every step gets them.
 *
 * <p><strong>THE ROUTE IS UNDER {@code /verify/v1/}, WHICH DEMANDS A SESSION TOKEN.</strong>
 * The customer has one by the time they are attempting a step — they got it by exchanging
 * the handoff code (task 8.1). So the step endpoint does not need an exemption from the API
 * key filter, and does not get one: it is a protected route like every other customer
 * route.
 *
 * <p><strong>THE SESSION IS NOT IN THE PATH AND NOT IN THE BODY.</strong> It comes from the
 * credential. The session token resolves to the session, and the session carries the
 * tenant. A customer who could name a different session id in the body could attempt steps
 * on somebody else's journey.
 */
@RestController
@RequestMapping("/verify/v1")
public class StepController {

    private static final Logger log = LoggerFactory.getLogger(StepController.class);

    private final StepEngine stepEngine;

    private final StepOutcomeParser outcomeParser;

    /**
     * The OTP branch of this endpoint.
     *
     * <p><strong>THE OTP STEPS ARE NOT COMPLETED BY THE GENERIC STEP ENDPOINT.</strong>
     * Proving ownership of a phone number is a two-request conversation (send, then
     * verify), and the code is the proof — so the OTP module owns those steps. This
     * controller routes them there. See {@link OtpStepSubmissionService}.
     */
    private final OtpStepSubmissionService otpStepSubmissionService;

    /**
     * The server's own verdict on the steps that carry a photograph.
     *
     * <p><strong>WHY THE VERDICT IS MADE HERE AND NOT IN THE ENGINE.</strong> The engine
     * records what the caller said. For a step that carries a photograph, what the caller
     * said is not evidence — the client's own "verified" flag was the whole of the old
     * check. So the verdict is made here, against the images the platform actually holds,
     * and the engine records the SERVER's result.
     */
    private final StepVerificationService verificationService;

    public StepController(StepEngine stepEngine, StepOutcomeParser outcomeParser,
            OtpStepSubmissionService otpStepSubmissionService,
            StepVerificationService verificationService) {
        this.stepEngine = stepEngine;
        this.outcomeParser = outcomeParser;
        this.otpStepSubmissionService = otpStepSubmissionService;
        this.verificationService = verificationService;
    }

    /**
     * Attempts a step.
     *
     * <p><strong>A SUBMITTED APPLICATION IS REFUSED BEFORE ANYTHING ELSE HAPPENS.</strong>
     * The check is first because it is the most important thing the customer can be told:
     * their application is with the bank, and no amount of submitting steps will change
     * that.
     *
     * @param stepType which step
     * @param request  the attempt's payload
     * @return the recorded attempt
     */
    @PostMapping("/steps/{stepType}")
    public ResponseEntity<ApiResponse<StepEngine.StepAttempt>> attempt(
            @PathVariable("stepType") String stepType,
            @RequestBody(required = false) Map<String, Object> request,
            HttpServletRequest httpRequest) {

        StepType type = parseStepType(stepType);
        Caller caller = currentCaller();

        // THE APPLICATION MUST STILL BE THE CUSTOMER'S TO CHANGE.
        stepEngine.assertOpenForStep(caller.clientId(), caller.sessionId());

        // THE OTP STEPS GO TO THE OTP MODULE, WHICH CHECKS THE CODE.
        if (otpStepSubmissionService.isOtpStep(type)) {
            StepEngine.StepAttempt attempt = otpStepSubmissionService.submit(
                    caller.clientId(), caller.sessionId(), type, request);

            return ResponseEntity.ok(ApiResponse.success(attempt,
                    CorrelationIdHolder.getOrCreate()));
        }

        StepEngine.StepOutcome outcome = outcomeParser.parse(request);

        // THE SERVER'S OWN VERDICT, FOR THE STEPS THAT CARRY A PHOTOGRAPH.
        //
        // The client's result is not what gets recorded. The platform decides what the
        // photographs are, and the decision is what is stored — so a client cannot post a
        // "verified" flag and have it believed. A step with no photograph passes through
        // untouched, and `decide` returns null for it.
        String decided = verificationService.decide(caller.clientId(), caller.sessionId(), type,
                outcome.resultJson());

        if (decided != null) {
            outcome = new StepEngine.StepOutcome(outcome.status(), decided,
                    outcome.providerName(), outcome.modelVersion(),
                    outcome.reasonCode(), outcome.reasonDetail());
        }

        StepEngine.StepAttempt attempt = stepEngine.attempt(
                caller.clientId(), caller.sessionId(), type, outcome);

        return ResponseEntity.ok(ApiResponse.success(attempt,
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The session's progress: the enabled steps, the completed steps, and the next step.
     *
     * @return the progress
     */
    @GetMapping("/session")
    public ResponseEntity<ApiResponse<StepEngine.SessionProgress>> session() {
        Caller caller = currentCaller();

        StepEngine.SessionProgress progress =
                stepEngine.progress(caller.clientId(), caller.sessionId());

        return ResponseEntity.ok(ApiResponse.success(progress,
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Parses the step type from the path.
     *
     * <p><strong>AN UNKNOWN STEP TYPE IS A 422, NOT A 404.</strong> The path names a
     * shape the request does not have — the caller asked for a step that does not exist.
     * A 404 would say "there is no such resource", which is true of the URL and not what
     * went wrong; what went wrong is that the request is not allowed in the current state.
     */
    private StepType parseStepType(String stepType) {
        try {
            return StepType.valueOf(stepType);
        } catch (IllegalArgumentException exception) {
            throw new com.ekyc.api.session.SessionExceptions.Unprocessable(
                    StepEngine.STEP_NOT_IN_SESSION,
                    "There is no step of type " + stepType + " in this platform.",
                    Map.of("stepType", stepType));
        }
    }

    /**
     * The caller: the tenant and the session, both from the credential.
     *
     * <p><strong>THE CREDENTIAL KIND IS CHECKED.</strong> This route is under
     * {@code /verify/v1/}, so the gateway's filter chain has already established that the
     * caller presented a session token. The check here is a second opinion on the same
     * fact — and the reason for it is that a staff JWT would also carry a
     * {@code TenantIdentity}, and a staff user is not a customer. Reading the session id
     * out of the details without checking the credential kind would hand a staff member
     * a session id to act on.
     */
    private Caller currentCaller() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new com.ekyc.api.session.SessionExceptions.Unprocessable(
                    "session.unauthenticated",
                    "This endpoint requires a customer session token.",
                    Map.of());
        }

        CredentialKind kind = CredentialKind.of(authentication);
        if (kind != CredentialKind.SESSION_TOKEN) {
            log.info("A {} credential was presented to a customer session route.",
                    kind == null ? "unidentified" : kind);
            throw new com.ekyc.api.session.SessionExceptions.Unprocessable(
                    "session.unauthenticated",
                    "This endpoint requires a customer session token.",
                    Map.of());
        }

        Object details = authentication.getDetails();
        if (!(details instanceof UUID sessionId)) {
            throw new com.ekyc.api.session.SessionExceptions.Unprocessable(
                    "session.unauthenticated",
                    "The session token did not resolve to a session.",
                    Map.of());
        }

        return new Caller(identity.clientId(), sessionId);
    }

    /**
     * The caller of a customer route.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     */
    private record Caller(UUID clientId, UUID sessionId) {
    }
}
