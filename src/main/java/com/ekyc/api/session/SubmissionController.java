package com.ekyc.api.session;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.CredentialKind;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.api.session.model.SessionResponses;
import com.ekyc.contracts.api.ApiResponse;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The submission endpoint — the customer's explicit act.
 *
 * <p><strong>THIS ROUTE IS {@code POST /verify/v1/submit}, AND THE FRONTEND HAS BEEN
 * CALLING IT SINCE IT WAS WRITTEN.</strong> {@code ekyc-web}'s {@code SubmitStep} screen
 * renders the customer's review of their completed journey and posts to this path when
 * the customer presses the button. The route did not exist on the API side, so a customer
 * who finished every step the bank asked for pressed the button and got a 404 — and no
 * case was ever created.
 *
 * <p><strong>THE ROUTE IS UNDER {@code /verify/v1/}, SO IT DEMANDS A SESSION TOKEN.</strong>
 * The customer is the only caller: the bank's API key must not be able to submit a
 * customer's journey on their behalf, because a submission is the customer's own act
 * (PRD §8.4: "The end user must explicitly submit the KYC application").
 *
 * <p><strong>THE SESSION IS NOT IN THE PATH AND NOT IN THE BODY.</strong> It comes from
 * the credential, exactly as it does for the step endpoint. A caller who could name a
 * different session id would be submitting somebody else's journey.
 */
@RestController
@RequestMapping("/verify/v1")
public class SubmissionController {

    private static final Logger log = LoggerFactory.getLogger(SubmissionController.class);

    private final SubmissionService submissionService;

    public SubmissionController(SubmissionService submissionService) {
        this.submissionService = submissionService;
    }

    /**
     * Submits the session for review.
     *
     * <p><strong>THE BODY IS NOT READ, BECAUSE THERE IS NOTHING IN IT.</strong> The
     * submission's facts are the session's own — the steps that completed, the customer's
     * reference, the tenant's review model — and every one of them is read from the
     * platform rather than taken from the caller. A body a caller could populate would be
     * a body a caller could populate with a step list that does not match the journey.
     *
     * @return the submission's outcome
     */
    @PostMapping("/submit")
    public ResponseEntity<ApiResponse<SessionResponses.SubmittedSession>> submit() {

        Caller caller = currentCaller();

        SubmissionService.SubmissionOutcome outcome =
                submissionService.submit(caller.clientId(), caller.sessionId());

        log.info("Session {} submitted by the customer — application {}.",
                outcome.recordId(), outcome.applicationId());

        return ResponseEntity.ok(ApiResponse.success(
                new SessionResponses.SubmittedSession(
                        outcome.recordId(),
                        outcome.status(),
                        outcome.applicationId()),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The caller: the tenant and the session, both from the credential.
     *
     * <p><strong>THE CREDENTIAL KIND IS CHECKED.</strong> This route is under
     * {@code /verify/v1/}, so the gateway's filter chain has already established that the
     * caller presented a session token. The check here is a second opinion on the same
     * fact — and the reason for it is that a staff JWT would also carry a
     * {@code TenantIdentity}, and a staff member is not a customer. Reading the session id
     * out of the details without checking the credential kind would hand a staff member
     * a session id to act on.
     */
    private Caller currentCaller() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new SessionExceptions.Unprocessable(
                    "session.unauthenticated",
                    "This endpoint requires a customer session token.",
                    Map.of());
        }

        CredentialKind kind = CredentialKind.of(authentication);
        if (kind != CredentialKind.SESSION_TOKEN) {
            log.info("A {} credential was presented to a customer session route.",
                    kind == null ? "unidentified" : kind);
            throw new SessionExceptions.Unprocessable(
                    "session.unauthenticated",
                    "This endpoint requires a customer session token.",
                    Map.of());
        }

        Object details = authentication.getDetails();
        if (!(details instanceof UUID sessionId)) {
            throw new SessionExceptions.Unprocessable(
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
