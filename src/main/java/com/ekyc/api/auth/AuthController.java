package com.ekyc.api.auth;

import com.ekyc.api.auth.model.AuthRequests;
import com.ekyc.api.auth.model.LoginRequest;
import com.ekyc.api.auth.model.LoginResponse;
import com.ekyc.api.auth.model.TokenResponse;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.validation.Valid;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The auth module's endpoints.
 *
 * <p><strong>TWO GROUPS OF ROUTES, AND THE DIFFERENCE IS THE CREDENTIAL.</strong>
 *
 * <table>
 *   <caption>The two groups</caption>
 *   <tr><th>Path</th><th>Credential</th><th>Who calls it</th></tr>
 *   <tr><td>{@code /api/v1/auth/**}</td><td>none (it is what you GET a credential from)</td>
 *       <td>a user with no session</td></tr>
 *   <tr><td>{@code /dashboard/v1/auth/**}</td><td>the staff JWT</td>
 *       <td>a signed-in user</td></tr>
 * </table>
 *
 * <p><strong>WHY THE SPEC'S PATHS ARE KEPT AND WHY THEY ARE EXEMPT FROM THE API KEY.</strong>
 *
 * <p>The spec puts the login at {@code /api/v1/auth/login}. {@code /api/v1/**} is the bank's
 * server-to-server route, and the API key filter (task 4.5) demands an {@code X-API-Key} on
 * every request under it.
 *
 * <p>So as written, logging in would REQUIRE an API key — the bank would have to already
 * hold a machine credential to obtain a human one. That is a deadlock, not a design, and it
 * is the same category of mistake as the servlet-versus-Spring URL pattern (D68) and the
 * committed-response header (D69): the code reads correctly and is completely broken.
 *
 * <p>The resolution: the auth path is EXEMPT from the API key filter. The credential-issuing
 * endpoints are the one place on the API where the caller has no credential yet. Every
 * OTHER path under {@code /api/v1/} still demands one, and the exemption is an exact list
 * of paths rather than a wildcard.
 *
 * <p><strong>WHY THE FORGOT-PASSWORD ENDPOINT IS DOCUMENTED AS ALWAYS 200.</strong> The
 * implementation is in {@link InvitationService#forgotPassword}; the guarantee is here
 * because it is a property of the ENDPOINT, and the endpoint is this class.
 */
@RestController
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    /**
     * The path the credential-issuing endpoints live under.
     *
     * <p>Named here, and in the API key filter, because the two have to agree — and the
     * agreement is asserted by a test rather than left to a reader.
     */
    public static final String AUTH_PATH_PREFIX = "/api/v1/auth/";

    private final AuthService authService;

    private final InvitationService invitationService;

    public AuthController(AuthService authService, InvitationService invitationService) {
        this.authService = authService;
        this.invitationService = invitationService;
    }

    // -------------------------------------------------------------------------
    //  The credential-issuing endpoints — /api/v1/auth/**
    // -------------------------------------------------------------------------

    /**
     * Logs a staff user in.
     *
     * @param request the login request
     * @return the token pair
     */
    @PostMapping("/api/v1/auth/login")
    public ResponseEntity<ApiResponse<LoginResponse>> login(
            @Valid @RequestBody LoginRequest request) {

        LoginResponse response = authService.login(request);

        return ResponseEntity.ok(ApiResponse.success(response, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Exchanges a refresh token for a new pair.
     *
     * @param request the refresh request
     * @return the new pair
     */
    @PostMapping("/api/v1/auth/refresh")
    public ResponseEntity<ApiResponse<TokenResponse>> refresh(
            @Valid @RequestBody AuthRequests.Refresh request) {

        TokenResponse response = authService.refresh(request);

        return ResponseEntity.ok(ApiResponse.success(response, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Revokes a refresh token.
     *
     * @param request the logout request
     * @return an empty success
     */
    @PostMapping("/api/v1/auth/logout")
    public ResponseEntity<ApiResponse<Map<String, Object>>> logout(
            @Valid @RequestBody AuthRequests.Logout request) {

        authService.logout(request);

        return ResponseEntity.ok(ApiResponse.empty(CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Issues a password reset token.
     *
     * <p><strong>THE RESPONSE IS 200 WHETHER OR NOT THE ADDRESS EXISTS.</strong> The
     * difference between the two cases is confined to the database; the response does not
     * change. A caller who can tell "no such user" from "reset sent" has an account
     * enumeration oracle, and a list of the bank's staff addresses is worth building.
     *
     * <p><strong>THE RESET TOKEN IS IN THE BODY ONLY IN THE SANDBOX.</strong> See
     * {@link AuthProperties#isExposeResetToken()}.
     *
     * @param request the forgot-password request
     * @return an empty success — plus the token, in the sandbox only
     */
    @PostMapping("/api/v1/auth/forgot-password")
    public ResponseEntity<ApiResponse<Map<String, Object>>> forgotPassword(
            @Valid @RequestBody AuthRequests.ForgotPassword request) {

        String token = invitationService.forgotPassword(request.clientId(), request.email())
                .orElse(null);

        // The body is THE SAME either way. In the sandbox it carries the token, so the
        // flow can be exercised without a mail server; in production it carries nothing.
        Map<String, Object> data = token == null
                ? Map.of("resetRequested", true)
                : Map.of("resetRequested", true, "resetToken", token);

        return ResponseEntity.ok(ApiResponse.success(data, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Consumes a reset token and sets a new password.
     *
     * @param request the reset request
     * @return an empty success
     */
    @PostMapping("/api/v1/auth/reset-password")
    public ResponseEntity<ApiResponse<Map<String, Object>>> resetPassword(
            @Valid @RequestBody AuthRequests.ResetPassword request) {

        invitationService.resetPassword(request);

        return ResponseEntity.ok(ApiResponse.empty(CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Accepts an invitation and sets the invitee's first password.
     *
     * @param request the acceptance
     * @return an empty success
     */
    @PostMapping("/api/v1/auth/accept-invite")
    public ResponseEntity<ApiResponse<Map<String, Object>>> acceptInvite(
            @Valid @RequestBody AuthRequests.AcceptInvite request) {

        invitationService.acceptInvitation(request);

        return ResponseEntity.ok(ApiResponse.empty(CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  The authenticated endpoint — /dashboard/v1/auth/**
    // -------------------------------------------------------------------------

    /**
     * Changes the signed-in user's password.
     *
     * <p><strong>IT IS ON THE DASHBOARD ROUTE, NOT THE API ROUTE, BECAUSE IT IS
     * AUTHENTICATED.</strong> The change-password endpoint needs the caller's identity, and
     * the identity comes from the staff JWT — which the dashboard route already requires and
     * the API route (an API-key route) does not.
     *
     * <p>Putting it under {@code /api/v1/**} would mean it was reachable with an API key
     * and no user identity, and the "whose password are we changing" question would have no
     * answer.
     *
     * @param request the change request
     * @return an empty success
     */
    @PostMapping("/dashboard/v1/auth/change-password")
    public ResponseEntity<ApiResponse<Map<String, Object>>> changePassword(
            @Valid @RequestBody AuthRequests.ChangePassword request) {

        UUID userId = currentUserId();
        UUID clientId = currentClientId();

        authService.changePassword(userId, clientId, request);

        return ResponseEntity.ok(ApiResponse.empty(CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * The signed-in user's identifier.
     *
     * <p>Read from the JWT filter's authentication details, which is where the filter put
     * the user id it read from the token's {@code sub} claim. The filter already parsed and
     * verified the token; this class does not parse it again.
     *
     * @return the user's identifier
     */
    private UUID currentUserId() {
        Authentication authentication =
                SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null || !(authentication.getDetails() instanceof UUID userId)) {
            // The JWT filter refuses a request with no valid staff token, so this can only
            // be reached in a test that calls the controller directly. Failing loudly is
            // right: a silent null would become a null user id in a SQL parameter.
            throw new AuthExceptions.InvalidCredentials();
        }

        return userId;
    }

    /**
     * The signed-in user's tenant.
     *
     * <p>Read from the principal, which the JWT filter set to the tenant identity.
     *
     * @return the tenant's identifier
     */
    private UUID currentClientId() {
        Authentication authentication =
                SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal()
                        instanceof com.ekyc.api.common.TenantContextInterceptor.TenantIdentity identity)) {
            throw new AuthExceptions.InvalidCredentials();
        }

        return identity.clientId();
    }
}
