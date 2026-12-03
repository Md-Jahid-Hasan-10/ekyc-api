package com.ekyc.api.session.otp;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.CredentialKind;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.validation.Valid;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The OTP step's customer-facing endpoints.
 *
 * <p><strong>THE ROUTE IS UNDER {@code /verify/v1/}, WHICH DEMANDS A SESSION TOKEN.</strong>
 * The customer has one by the time they verify a contact — they got it by exchanging the
 * handoff code (task 8.1). So this endpoint does not need an exemption from the API key
 * filter, and does not get one.
 *
 * <p><strong>THE SESSION IS NOT IN THE PATH AND NOT IN THE BODY.</strong> It comes from
 * the credential, exactly as it does for the step endpoints (task 8.2). A customer who
 * could name a different session id in the body could bind a phone number to somebody
 * else's journey.
 *
 * <p><strong>THE ISSUE ENDPOINT'S RESPONSE IS THE SAME BYTES FOR EVERY ADDRESS.</strong>
 * That is scenario #22, and it is the reason the response type below has no
 * address-derived field. See {@link OtpService} for the full argument.
 */
@RestController
@RequestMapping("/verify/v1")
public class OtpController {

    private static final Logger log = LoggerFactory.getLogger(OtpController.class);

    private final OtpService otpService;

    public OtpController(OtpService otpService) {
        this.otpService = otpService;
    }

    /**
     * Sends a code to a phone number.
     *
     * <p><strong>202, AND THE SAME 202 FOR EVERY NUMBER.</strong> The status code is part
     * of the guard: a caller who got 200 for a known number and 202 for an unknown one
     * would learn everything the body is careful not to say.
     *
     * @param request the number
     * @return what the customer is told
     */
    @PostMapping("/otp/phone")
    public ResponseEntity<ApiResponse<OtpController.OtpIssuedResponse>> requestPhoneOtp(
            @Valid @RequestBody OtpRequests.RequestPhoneOtp request) {

        Caller caller = currentCaller();

        OtpService.OtpIssued issued =
                otpService.issueForPhone(caller.clientId(), caller.sessionId(),
                        request.phoneNumber());

        return ResponseEntity.status(202).body(ApiResponse.success(
                toResponse(issued), CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Sends a code to an email address.
     *
     * @param request the address
     * @return what the customer is told
     */
    @PostMapping("/otp/email")
    public ResponseEntity<ApiResponse<OtpController.OtpIssuedResponse>> requestEmailOtp(
            @Valid @RequestBody OtpRequests.RequestEmailOtp request) {

        Caller caller = currentCaller();

        OtpService.OtpIssued issued =
                otpService.issueForEmail(caller.clientId(), caller.sessionId(),
                        request.emailAddress());

        return ResponseEntity.status(202).body(ApiResponse.success(
                toResponse(issued), CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Verifies a submitted code.
     *
     * @param request the code
     * @return the confirmation
     */
    @PostMapping("/otp/verify")
    public ResponseEntity<ApiResponse<OtpController.OtpVerifiedResponse>> verify(
            @Valid @RequestBody OtpRequests.VerifyOtp request) {

        Caller caller = currentCaller();

        OtpService.OtpVerified verified = otpService.verify(caller.clientId(),
                caller.sessionId(), OtpChannel.PHONE, request.code());

        return ResponseEntity.ok(ApiResponse.success(
                new OtpVerifiedResponse(verified.channel().name(), verified.masked()),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Verifies a submitted code on the EMAIL channel.
     *
     * <p><strong>THE VERIFY ROUTE IS PER CHANNEL, AND THE CHANNEL IS NOT IN THE BODY.</strong>
     * If the body carried a "channel" field, then a caller could submit a code against
     * the wrong channel and the platform would have to decide what to do about it. The
     * route says which channel; the body says only the code.
     *
     * @param request the code
     * @return the confirmation
     */
    @PostMapping("/otp/email/verify")
    public ResponseEntity<ApiResponse<OtpController.OtpVerifiedResponse>> verifyEmail(
            @Valid @RequestBody OtpRequests.VerifyOtp request) {

        Caller caller = currentCaller();

        OtpService.OtpVerified verified = otpService.verify(caller.clientId(),
                caller.sessionId(), OtpChannel.EMAIL, request.code());

        return ResponseEntity.ok(ApiResponse.success(
                new OtpVerifiedResponse(verified.channel().name(), verified.masked()),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Builds the response to an issued code.
     *
     * <p><strong>THE TTL IS IN SECONDS, NOT THE INSTANT.</strong> The expiry instant is in
     * the response as well, and a customer does not need both. The seconds are what the
     * hosted flow uses to run its own countdown — and a countdown driven by the CLIENT's
     * clock would disagree with the server's, whereas a countdown driven by the server's
     * own TTL figure cannot.
     *
     * @param issued what the service issued
     * @return the response
     */
    private OtpIssuedResponse toResponse(OtpService.OtpIssued issued) {
        return new OtpIssuedResponse(issued.channel().name(), issued.expiresAt(),
                issued.ttl().toSeconds());
    }

    /**
     * The response to an issued code.
     *     *
     * <p><strong>IT HAS NO ADDRESS-DERIVED FIELD, AND THAT IS THE WHOLE POINT.</strong>
     *
     * <p>There is no masked phone number and no masked email address. There is no "new"
     * flag, no "alreadyRegistered" flag, and no indication of whether a code was already
     * outstanding. The response says: a code was sent, it is valid for this long, and
     * this is the channel it went on.
     *
     * <p><strong>THE CHANNEL IS IN THE RESPONSE BECAUSE THE ROUTES ARE DIFFERENT.</strong>
     * A caller who reached {@code /otp/phone} knows it was the phone channel, so the
     * field carries no information the caller did not already have. It is there so the
     * response is self-describing for a log or a support screen.
     *
     * @param channel   which channel the code went on
     * @param expiresAt when the code stops working
     * @param ttlSeconds how many seconds it is valid for
     */
    public record OtpIssuedResponse(String channel, Instant expiresAt, long ttlSeconds) {
    }

    /**
     * The response to a verified code.
     *
     * <p><strong>THE MASKED CONTACT IS DELIBERATELY NOT HERE.</strong> The customer
     * supplied the contact; telling them the masked form of it back tells them nothing
     * they do not already know, and the field would be one more thing to get wrong in the
     * guard's byte-for-byte comparison.
     *
     * @param channel which channel was verified
     */
    public record OtpVerifiedResponse(String channel, String masked) {
    }

    /**
     * The caller: the tenant and the session, both from the credential.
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
