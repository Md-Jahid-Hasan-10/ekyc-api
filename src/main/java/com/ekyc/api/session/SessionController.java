package com.ekyc.api.session;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.validation.Valid;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The session module's endpoints.
 *
 * <p><strong>TWO ROUTES, TWO DIFFERENT CALLERS, TWO DIFFERENT CREDENTIALS.</strong>
 *
 * <table>
 *   <caption>The two routes</caption>
 *   <tr><th>Path</th><th>Caller</th><th>Credential</th></tr>
 *   <tr><td>{@code POST /api/v1/kyc-sessions}</td><td>the BANK</td>
 *       <td>the bank's API key</td></tr>
 *   <tr><td>{@code POST /api/v1/sessions/exchange}</td><td>the CUSTOMER</td>
 *       <td>the handoff code, and nothing else</td></tr>
 * </table>
 *
 * <p><strong>WHY THE EXCHANGE ROUTE IS EXEMPT FROM THE API KEY.</strong> The customer has
 * no API key — they are the person the bank is verifying, and giving them a bank credential
 * would give every customer access to every other customer's data. The route is listed in
 * {@link com.ekyc.api.gateway.ApiKeyAuthenticationFilter#EXEMPT_PATH_PREFIXES}, which is
 * where the platform's other credential-issuing endpoints live too: the login endpoint is
 * exempt because the caller has no credential yet, and the exchange endpoint is exempt for
 * exactly the same reason.
 *
 * <p><strong>WHY IT IS NOT ON {@code /verify/v1/}.</strong> Because that path requires a
 * session token — and the whole point of the exchange is to GET one. A customer arriving
 * with only a handoff code has, by definition, no session token yet.
 *
 * <p><strong>WHY THE TENANT IS NOT KNOWN AT THE EXCHANGE.</strong> The handoff code
 * identifies the session, and the session carries the tenant. The exchange therefore does
 * not need a credential to know which tenant it is acting for — the code IS the proof, and
 * it is bound to exactly one (client, session, environment) triple.
 */
@RestController
@RequestMapping("/api/v1")
public class SessionController {

    private static final Logger log = LoggerFactory.getLogger(SessionController.class);

    private final SessionService sessionService;

    private final com.ekyc.api.session.idempotency.IdempotencyService idempotencyService;

    public SessionController(
            SessionService sessionService,
            com.ekyc.api.session.idempotency.IdempotencyService idempotencyService) {
        this.sessionService = sessionService;
        this.idempotencyService = idempotencyService;
    }

    /**
     * Creates a KYC session.
     *
     * <p>Called by the bank with its API key. The response carries the handoff URL and the
     * handoff code — the two things the bank passes to the customer so they can start the
     * journey.
     *
     * <p><strong>THE SESSION TOKEN IS NOT IN THIS RESPONSE, AND MUST NOT BE.</strong> The
     * token authorises the customer. A bank that held it could act as its own customer.
     *
     * <p><strong>THE {@code Idempotency-Key} HEADER IS OPTIONAL, AND IT CHANGES WHAT A
     * RETRY MEANS.</strong> With no key, the request creates a session — and a retry of
     * that request creates a second one. With a key, a repeated request returns the
     * ORIGINAL session, unchanged: the same sessionId, the same handoff code, the same
     * response. The bank sends the key so that a request whose response it never received
     * can be retried without starting the customer's journey twice.
     *
     * <p><strong>THE HEADER IS READ AS AN OPTIONAL REQUEST PARAMETER, NOT AS A HEADER
     * BINDING.</strong> The key is bound as a request parameter so that the endpoint's
     * signature shows the whole contract in one place, and so that a missing header is
     * simply null rather than an empty string.
     */
    @PostMapping("/kyc-sessions")
    public ResponseEntity<ApiResponse<SessionResponses.CreatedSession>> createSession(
            @Valid @RequestBody SessionRequests.CreateSession request,
            @RequestHeader(
                    name = com.ekyc.api.session.idempotency.IdempotencyService.HEADER,
                    required = false) String idempotencyKey) {

        UUID clientId = currentClientId();

        SessionResponses.CreatedSession created = idempotencyService
                .create(clientId, idempotencyKey, request)
                .session();

        return ResponseEntity.status(201).body(ApiResponse.success(
                created, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Exchanges a handoff code for a session token.
     *
     * <p>Called by the customer from the hosted flow. The code is spent by this call — a
     * second attempt with the same code is refused.
     */
    @PostMapping("/sessions/exchange")
    public ResponseEntity<ApiResponse<SessionResponses.ExchangedSession>> exchange(
            @Valid @RequestBody SessionRequests.ExchangeHandoffCode request) {

        SessionResponses.ExchangedSession exchanged =
                sessionService.exchange(request.handoffCode());

        return ResponseEntity.ok(ApiResponse.success(
                exchanged, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The calling tenant.
     *
     * <p>Read from the security context, which the API key filter populated. The filter is
     * the only thing that decides who the caller is — the controller does not re-derive
     * it, because a second derivation is a second opinion that can disagree with the
     * first.
     */
    private UUID currentClientId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new SessionExceptions.Unprocessable(
                    "session.unauthenticated",
                    "This endpoint requires the bank's API key.",
                    java.util.Map.of());
        }
        return identity.clientId();
    }
}
