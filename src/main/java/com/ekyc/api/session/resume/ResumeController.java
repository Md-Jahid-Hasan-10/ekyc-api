package com.ekyc.api.session.resume;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The resume endpoint — the way a customer gets back into a journey they abandoned.
 *
 * <p><strong>ONE ROUTE, THREE THINGS IT DOES.</strong> The HLD specifies a single endpoint
 * — {@code POST /verify/v1/resume}, described as "Phone → resume link / OTP → resume" —
 * and this controller carries all three operations on it:
 *
 * <ul>
 *   <li>{@code {"phoneNumber": "..."}} — ask for a resume code. The fallback's first
 *       request.</li>
 *   <li>{@code {"phoneNumber": "...", "code": "..."}} — submit a resume code. The
 *       fallback's second request.</li>
 *   <li>{@code {"token": "..."}} — redeem a resume link.</li>
 * </ul>
 *
 * <p><strong>THE ROUTE IS EXEMPT FROM THE SESSION TOKEN, AND IT HAS TO BE.</strong> Every
 * other {@code /verify/v1/**} route demands one — the customer has already exchanged a
 * handoff code and holds a token. The resume route is the opposite: it exists for the
 * customer who has LOST that token, or never had one. So the session-token filter carves
 * it out; see {@link com.ekyc.api.gateway.JwtAuthenticationFilter#VERIFY_EXEMPT_PATH_PREFIXES}.
 *
 * <p><strong>AND THE TENANT IS NOT KNOWN AT THIS ROUTE.</strong> The customer has no
 * credential at all — no session token, no API key, and by definition no tenant. The
 * resume token resolves to the session and the session carries the tenant, and the phone
 * lookup is a SECURITY DEFINER function that returns the session ids and the tenants
 * without either being known beforehand. That is the reason those lookups are functions
 * and not plain queries: with no {@code app.client_id} set, the forced RLS policy would
 * match no rows.
 *
 * <p><strong>THE REQUEST-CODE RESPONSE IS THE SAME FOR EVERY PHONE NUMBER.</strong>
 * Scenario #22. The response carries no masked number, no "we found your session" flag,
 * and no count of sessions the number could resume. See {@link ResumeService} for the full
 * argument.
 */
@RestController
@RequestMapping("/verify/v1")
public class ResumeController {

    private static final Logger log = LoggerFactory.getLogger(ResumeController.class);

    private final ResumeService resumeService;

    public ResumeController(ResumeService resumeService) {
        this.resumeService = resumeService;
    }

    /**
     * Asks for a resume code.
     *
     * <p><strong>202, AND THE SAME 202 FOR EVERY NUMBER.</strong> The status code is part
     * of the guard: a caller who got 200 for a known number and 202 for an unknown one
     * would learn everything the body is careful not to say.
     *
     * <p><strong>AND THE RESPONSE IS THE SAME BYTES.</strong> Not merely the same status
     * and the same fields — the same bytes, so that a comparison of two responses reveals
     * nothing at all. The body carries only the expiry and the TTL, and both are
     * constants of the configuration rather than of the phone number.
     *
     * @param request the number
     * @return what the customer is told
     */
    @PostMapping("/resume")
    public ResponseEntity<ApiResponse<ResumeController.ResumeCodeIssuedResponse>> requestCode(
            @Valid @RequestBody ResumeRequests.RequestResumeCode request) {

        ResumeService.ResumeCodeIssued issued = resumeService.issueOtp(request.phoneNumber());

        return ResponseEntity.status(202).body(ApiResponse.success(
                new ResumeCodeIssuedResponse(issued.expiresAt(), issued.ttl().toSeconds()),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Submits a resume code.
     *
     * <p><strong>THE RESPONSE CARRIES THE SESSION TOKEN, AND IT IS THE ONLY PLACE IT IS
     * EVER VISIBLE.</strong> The platform holds only its SHA-256 hash, so the token cannot
     * be shown again — a customer who loses it must go through the resume flow a second
     * time.
     *
     * @param request the number and the code
     * @return the fresh session token and the session
     */
    @PostMapping("/resume/verify")
    public ResponseEntity<ApiResponse<ResumeController.ResumedSessionResponse>> verifyCode(
            @Valid @RequestBody ResumeRequests.VerifyResumeCode request) {

        ResumeService.ResumeResult result =
                resumeService.verifyOtp(request.phoneNumber(), request.code());

        return ResponseEntity.ok(ApiResponse.success(
                toResponse(result), CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Redeems a resume link.
     *
     * <p><strong>THE LINK IS SINGLE-USE, AND THE SECOND CLICK IS REFUSED.</strong> The
     * redemption is refused unless the session is still live, and the refusal says
     * nothing about whether the token ever existed, whether it expired, or whether the
     * session has completed — all four cases are one answer.
     *
     * @param request the token
     * @return the fresh session token and the session
     */
    @PostMapping("/resume/link")
    public ResponseEntity<ApiResponse<ResumeController.ResumedSessionResponse>> redeemLink(
            @Valid @RequestBody ResumeRequests.RedeemResumeToken request) {

        ResumeService.ResumeResult result = resumeService.redeem(request.token());

        return ResponseEntity.ok(ApiResponse.success(
                toResponse(result), CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Builds the response to a successful resume.
     *
     * <p><strong>THE SESSION'S VIEW CARRIES NO CREDENTIAL.</strong> The token is in the
     * record beside it, once; the session's own fields are the same shape every other
     * response uses, so the hosted flow does not have to special-case a resumed session.
     */
    private ResumedSessionResponse toResponse(ResumeService.ResumeResult result) {
        ResumeRepository.SessionIdentity session = result.session();

        return new ResumedSessionResponse(result.sessionToken(),
                new ResumedSessionView(
                        session.sessionId(),
                        session.customerReference(),
                        session.status(),
                        session.currentStep(),
                        session.currentStepIndex(),
                        session.configVersionId(),
                        session.expiresAt(),
                        session.createdAt()));
    }

    /**
     * The response to an issued resume code.
     *
     * <p><strong>IT HAS NO ADDRESS-DERIVED FIELD, AND THAT IS THE WHOLE POINT.</strong>
     * No masked number, no "we found your session" flag, no indication of how many
     * sessions the number could resume. The response says a code was sent and how long it
     * is valid for — and both of those are the same for every number.
     *
     * @param expiresAt   when the code stops working
     * @param ttlSeconds  how many seconds it is valid for
     */
    public record ResumeCodeIssuedResponse(Instant expiresAt, long ttlSeconds) {
    }

    /**
     * The response to a successful resume.
     *
     * @param sessionToken the fresh session token, shown exactly once
     * @param session      the session it belongs to
     */
    public record ResumedSessionResponse(String sessionToken, ResumedSessionView session) {
    }

    /**
     * The session, as the resume response carries it.
     *
     * <p><strong>IT CARRIES NO TOKEN, NO HASH AND NO RESUME TOKEN.</strong> It is a
     * different type from {@link ResumedSessionResponse} precisely so that a credential
     * cannot be added to it by accident.
     *
     * @param sessionId          the session's identifier
     * @param customerReference  the bank's identifier for the customer
     * @param status             the session's status
     * @param currentStep        the step the customer is on, or null
     * @param currentStepIndex   the index of that step
     * @param configVersionId    the PINNED configuration version — unchanged by the resume
     * @param expiresAt          when the session expires
     * @param createdAt          when the session was created
     */
    public record ResumedSessionView(
            UUID sessionId,
            String customerReference,
            String status,
            String currentStep,
            int currentStepIndex,
            UUID configVersionId,
            Instant expiresAt,
            Instant createdAt) {
    }
}
