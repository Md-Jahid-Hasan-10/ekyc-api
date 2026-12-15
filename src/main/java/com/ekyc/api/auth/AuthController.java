package com.ekyc.api.auth;

import com.ekyc.api.auth.model.AuthRequests;
import com.ekyc.api.auth.model.EmailAvailability;
import com.ekyc.api.auth.model.InvitationResponse;
import com.ekyc.api.auth.model.LoginRequest;
import com.ekyc.api.auth.model.LoginResponse;
import com.ekyc.api.auth.model.ResetKeyResponse;
import com.ekyc.api.auth.model.TokenResponse;
import com.ekyc.api.auth.model.UserRole;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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

    /**
     * The roles that may invite staff.
     *
     * <p><strong>ADMINISTRATIVE ROLES ONLY, AND NOT "ANY ROLE".</strong> An invitation
     * creates somebody who will be able to review cases, so the people who may issue one
     * are the people who administer the tenant — not the people who work in it. A MAKER
     * who could invite could create the second pair of eyes on a case and defeat the
     * four-eyes rule by themselves.
     */
    private static final List<String> ADMINISTRATOR_ROLES =
            List.of("TENANT_ADMIN", "PLATFORM_ADMIN");

    /**
     * The platform tier's own role code.
     *
     * <p><strong>SEPARATE FROM {@link #ADMINISTRATOR_ROLES} ON PURPOSE.</strong> A
     * platform administrator IS an administrator — so they appear in both lists — but they
     * are a DIFFERENT tier, and they are refused on the tenant-scoped invitation route.
     * Folding the two together would take the refusal with them.
     */
    private static final String PLATFORM_ADMIN_ROLE = "PLATFORM_ADMIN";

    private final AuthService authService;

    private final InvitationService invitationService;

    /**
     * The tier that issues a password reset key.
     *
     * <p>See {@link PasswordResetKeyService} for the rule about WHO may be reset. The
     * controller only wires it up; the rule itself lives in the service, so the two tiers
     * are answered by the same place.
     */
    private final PasswordResetKeyService passwordResetKeyService;

    /**
     * Whether a staff address is still free.
     *
     * <p>See {@link StaffEmailUniquenessService} for the rule. The controller uses it for
     * the optional endpoint that lets a form check the address while the person is typing
     * it; the refusal itself is raised deeper, where the write happens.
     */
    private final StaffEmailUniquenessService emailUniqueness;

    public AuthController(AuthService authService, InvitationService invitationService,
            PasswordResetKeyService passwordResetKeyService,
            StaffEmailUniquenessService emailUniqueness) {
        this.authService = authService;
        this.invitationService = invitationService;
        this.passwordResetKeyService = passwordResetKeyService;
        this.emailUniqueness = emailUniqueness;
    }

    /**
     * Whether a staff address is still free.
     *
     * <p><strong>ONLY AN ADMINISTRATOR MAY ASK, AND ONLY ABOUT AN ADDRESS THEY MAY USE.</strong>
     * The answer is a BOOLEAN about one address, and the caller has to be authenticated and
     * hold an administrative role — so the endpoint is not a way to ask about the platform's
     * staff.
     *
     * <p><strong>THE ANSWER IS A BOOLEAN AND NOT A MESSAGE.</strong> "This address is
     * already in use at Test Bank by a maker" is a way of discovering the staff of every
     * bank in the platform. "That address is taken" is what a form needs, and it says
     * nothing it should not.
     *
     * <p><strong>IT IS RATE LIMITED BY THE EXISTING PER-IP LIMIT</strong>, like every other
     * dashboard route — the rate limiter runs on {@code /*} and classifies the dashboard
     * paths. An endpoint that answers "is this address taken" is exactly the shape that
     * would be walked to enumerate addresses, so it inherits the platform's per-IP limit
     * rather than getting a route of its own.
     */
    @GetMapping("/dashboard/v1/users/email-available")
    public ResponseEntity<ApiResponse<EmailAvailability>> emailAvailable(
            @RequestParam(name = "email") String email) {

        UUID userId = currentUserId();
        UUID clientId = currentClientId();

        requireAdministrator(clientId, userId);

        boolean available = emailUniqueness.isFree(email, clientId);

        return ResponseEntity.ok(ApiResponse.success(
                new EmailAvailability(available), CorrelationIdHolder.getOrCreate()));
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
     * <p><strong>THE RESPONSE IS A SESSION, NOT AN ACKNOWLEDGEMENT.</strong> This endpoint
     * used to return an empty body, which left the invitee holding an account and no way
     * into it: the only thing they could do was go and type their email and the password
     * they had just chosen into the login form — and the response could not say who they
     * were, so the client could not route them either. A bank administrator who had just
     * accepted their own invitation would arrive at the sign-in page with no idea which of
     * the three consoles to ask for.
     *
     * <p>So the acceptance returns the same token pair a login returns, and the invitee
     * lands in the console their role opens.
     *
     * <p><strong>THE INVITATION TOKEN IS THE CREDENTIAL HERE, AND IT IS SINGLE-USE.</strong>
     * The invitation is consumed in the same statement that creates the user, so a token
     * that has been accepted cannot be accepted again — and the response does not say
     * whether a token was valid, unknown, used or expired, so it is not an oracle.
     *
     * @param request the acceptance
     * @return the token pair
     */
    @PostMapping("/api/v1/auth/accept-invite")
    public ResponseEntity<ApiResponse<LoginResponse>> acceptInvite(
            @Valid @RequestBody AuthRequests.AcceptInvite request) {

        InvitationService.AcceptedInvitation accepted =
                invitationService.acceptInvitation(request);

        // THE ROLE COMES FROM THE INVITATION, NOT FROM THE REQUEST. A caller cannot
        // name their own role here: the invitation was written by an administrator at
        // the bank, and that is the only thing that decides what the invitee becomes.
        List<String> roles = List.of(accepted.role());

        LoginResponse response = authService.issueSession(
                accepted.clientId(), accepted.userId(), accepted.email(), roles);
        return ResponseEntity.ok(ApiResponse.success(response, CorrelationIdHolder.getOrCreate()));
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

    /**
     * Invites a staff member to the calling tenant.
     *
     * <p><strong>ONLY A TENANT ADMIN MAY INVITE, AND THAT IS THE POINT OF THE ENDPOINT.</strong>
     * An invitation creates somebody who can then REVIEW CASES. If a MAKER could invite,
     * then a reviewer could mint a second reviewer — and the four-eyes rule, which is about
     * two distinct people, would be defeated by one person creating another. So the check is
     * on the STORED roles, and it is a check for an administrative role specifically.
     *
     * <p><strong>THE ROLES ARE READ FROM THE DATABASE, NOT FROM THE TOKEN.</strong> The
     * token carries the roles the user held when it was issued; a role granted or revoked
     * since then lives only in the table. A check that read the token would honour a
     * revoked admin role until the token expired.
     *
     * <p><strong>AND THE INVITATION CARRIES NO PASSWORD.</strong> There is deliberately no
     * password field on the request and none on the service. The invitation carries a
     * token, and the invitee sets their own password when they accept it.
     *
     * <p><strong>THE TOKEN IS IN THE RESPONSE BECAUSE THERE IS NO EMAIL PROVIDER YET.</strong>
     * That is task 10.4 and it belongs to another owner. The token is shown once, and the
     * pilot operating procedure says it must be handed over personally. The day the mail
     * provider lands, this response stops carrying it.
     *
     * @param request the invitation
     * @return the invitation, with its token
     */
    @PostMapping("/dashboard/v1/auth/invitations")
    public ResponseEntity<ApiResponse<InvitationResponse>> invite(
            @Valid @RequestBody AuthRequests.Invite request) {

        UUID userId = currentUserId();
        UUID clientId = currentClientId();

        requireAdministrator(clientId, userId);

        UserRole role = resolveRole(request.role());

        // THE BRANCH COMES FROM THE REQUEST AND GOES TO THE SERVICE, WHICH DECIDES WHETHER
        // IT IS ALLOWED. A maker with no branch is refused; a maker with a closed branch
        // is refused; an administrator with a branch is refused. The rule needs both the
        // role and the branch, so it lives where both are — not in a field annotation.
        String token = invitationService.invite(clientId, request.email(), role, userId,
                request.branchCode());

        InvitationResponse response = new InvitationResponse(
                request.email(),
                role.code(),
                token,
                Instant.now().plus(invitationService.invitationTtl()));

        return ResponseEntity.ok(ApiResponse.success(response, CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  The admin-issued reset key — /dashboard/v1/auth/**
    //
    //  THE PLATFORM TIER RESETS A TENANT ADMINISTRATOR; THE TENANT TIER RESETS ITS OWN
    //  MAKERS AND CHECKERS. Both go through one service method, so the two tiers cannot
    //  drift apart.
    // -------------------------------------------------------------------------

    /**
     * Issues a password reset key for a member of the calling tenant's staff.
     *
     * <p><strong>THE TENANT COMES FROM THE TOKEN, NEVER FROM THE REQUEST.</strong> A caller
     * that could name its own tenant could address another bank's staff — so this route
     * takes no tenant at all, and the tenant-scoped reset is the tenant administrator's
     * alone.
     *
     * <p><strong>ONLY A TENANT ADMINISTRATOR, AND ONLY FOR A MAKER OR A CHECKER.</strong>
     * The check is on the STORED roles, and the rule about WHO may be reset lives in
     * {@link PasswordResetKeyService} — so the platform tier and this tier are answered by
     * the same rule, and a new tier cannot be added without that rule being asked.
     *
     * <p><strong>THE KEY IS IN THE RESPONSE, ONCE.</strong> Only its hash is stored, so it
     * cannot be shown again, and the administrator hands it over personally.
     *
     * @param userId the person who will use the key
     * @return the key, with the person it is for
     */
    @PostMapping("/dashboard/v1/client/staff/{userId}/password-reset-keys")
    public ResponseEntity<ApiResponse<ResetKeyResponse>> issueResetKey(
            @PathVariable UUID userId) {

        UUID callerUserId = currentUserId();
        UUID clientId = currentClientId();

        requireTenantAdministrator(clientId, callerUserId);

        PasswordResetKeyService.IssuedResetKey issued = passwordResetKeyService.issueResetKey(
                clientId, userId, callerUserId, false, true);

        return ResponseEntity.ok(
                ApiResponse.success(toResponse(issued), CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Issues a password reset key for a tenant administrator, at a named tenant.
     *
     * <p><strong>THE TENANT IS IN THE PATH, BECAUSE NAMING A TENANT IS THE PLATFORM TIER'S
     * JOB.</strong> The platform administrator manages every bank, so their routes take the
     * tenant as a path segment — which is the opposite of the tenant tier's rule, and for
     * the same reason: the tenant tier's tenant comes from the token because a caller that
     * could name its own tenant could address another bank's staff.
     *
     * <p><strong>ONLY A PLATFORM ADMINISTRATOR, AND ONLY FOR A TENANT ADMINISTRATOR.</strong>
     * A platform administrator is a platform administrator because of the STORED role rows,
     * not because of what the token says — and the service then refuses any target who is
     * not a tenant administrator, which is what keeps the platform tier out of a bank's
     * own hiring decisions.
     *
     * @param clientId the tenant the administrator belongs to
     * @param userId   the tenant administrator who will use the key
     * @return the key, with the person it is for
     */
    @PostMapping("/dashboard/v1/platform/tenants/{clientId}/staff/{userId}/password-reset-keys")
    public ResponseEntity<ApiResponse<ResetKeyResponse>> issueResetKeyForTenant(
            @PathVariable UUID clientId,
            @PathVariable UUID userId) {

        UUID callerUserId = currentUserId();

        requirePlatformAdmin(callerUserId);

        PasswordResetKeyService.IssuedResetKey issued = passwordResetKeyService.issueResetKey(
                clientId, userId, callerUserId, true, false);

        return ResponseEntity.ok(
                ApiResponse.success(toResponse(issued), CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The service's record as the response the console reads.
     *
     * <p><strong>THE ROLES BECOME THEIR CODES.</strong> The service holds the enum, because
     * the rule about who may be reset is a question about roles and an enum is the honest
     * way to ask it. The wire carries the code, because the code is what the console
     * already renders on a staff row — so the console does not have to know what an enum is.
     *
     * @param issued the key that was issued
     * @return the response
     */
    private ResetKeyResponse toResponse(PasswordResetKeyService.IssuedResetKey issued) {
        return new ResetKeyResponse(
                issued.userId().toString(),
                issued.email(),
                issued.roles().stream().map(UserRole::code).collect(Collectors.toList()),
                issued.key(),
                issued.expiresAt());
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

    /**
     * Refuses a caller who does not administer their own tenant.
     *
     * <p><strong>THE PLATFORM TIER IS REFUSED HERE TOO, AND THAT IS THE POINT.</strong> A
     * platform administrator IS an administrator, so a check for "an administrative role"
     * would let them through — but they are a DIFFERENT tier. The platform manages banks;
     * a bank's makers and checkers are that bank's own decision. So this check asks for the
     * TENANT tier specifically, and the platform tier is excluded by name rather than by
     * accident.
     *
     * <p><strong>THE ROLES COME FROM THE TABLE.</strong> See the method's own javadoc in
     * {@link AuthService#rolesOf} — the token's roles can be stale, and a revoked admin
     * role must stop working now, not when the token expires.
     *
     * @param clientId the tenant
     * @param userId   the caller
     */
    private void requireTenantAdministrator(UUID clientId, UUID userId) {
        List<String> roles = authService.rolesOf(clientId, userId);

        boolean isTenantAdministrator = roles.stream()
                .anyMatch(ADMINISTRATOR_ROLES::contains)
                && !roles.stream().anyMatch(PLATFORM_ADMIN_ROLE::equals);

        if (!isTenantAdministrator) {
            log.warn("User {} of tenant {} attempted to issue a password reset key without a "
                    + "tenant-administrator role", userId, clientId);
            throw new AuthExceptions.Forbidden(
                    "Only a tenant administrator may issue a password reset key.");
        }
    }

    /**
     * Refuses a caller who is not the platform tier.
     *
     * <p><strong>THE CHECK IS CROSS-TENANT, AND IT READS THE STORED ROWS.</strong> A platform
     * administrator is anchored at some tenant, and the caller's own tenant is not the one
     * being administered — so {@link AuthService#rolesOf}, which is tenant-scoped, cannot
     * answer it. {@link AuthService#isPlatformAdmin} can: it reads the stored role rows
     * through a discovery function that returns ids.
     *
     * <p><strong>AND THE ROLES ARE NEVER READ FROM THE TOKEN.</strong> The token's roles are
     * a snapshot from the moment it was issued, and a revoked platform-admin role has to
     * stop working now rather than when the token expires.
     *
     * @param userId the caller
     */
    private void requirePlatformAdmin(UUID userId) {
        if (!authService.isPlatformAdmin(userId)) {
            log.warn("User {} attempted a platform-only action without the role", userId);
            throw new AuthExceptions.Forbidden(
                    "Only a platform administrator may perform this action.");
        }
    }

    /**
     * Refuses a caller who may not administer staff.
     *
     * <p><strong>THE CHECK IS FOR AN ADMINISTRATIVE ROLE, NOT FOR "SOME ROLE".</strong> The
     * reviewer routes accept a MAKER, a CHECKER or an admin, because any of them may act on
     * a case. This endpoint is different in kind: it creates a person who will be able to
     * act on cases. A MAKER who could invite would be able to create the second pair of
     * eyes on a case and defeat the four-eyes rule by himself.
     *
     * <p><strong>THE ROLES COME FROM THE TABLE.</strong> See the method's own javadoc in
     * {@link AuthService#rolesOf} — the token's roles can be stale, and a revoked admin
     * role must stop working now, not when the token expires.
     *
     * @param clientId the tenant
     * @param userId   the caller
     */
    private void requireAdministrator(UUID clientId, UUID userId) {
        List<String> roles = authService.rolesOf(clientId, userId);

        boolean isAdministrator = roles.stream()
                .anyMatch(ADMINISTRATOR_ROLES::contains);

        if (!isAdministrator) {
            log.warn("User {} of tenant {} attempted to invite a staff member without an "
                    + "administrative role", userId, clientId);
            throw new AuthExceptions.Forbidden(
                    "Only a tenant administrator may invite staff.");
        }

        // THE PLATFORM TIER IS REFUSED ON THIS ROUTE TOO. It is an administrator — so it
        // passed the check above — but it is a DIFFERENT tier: the platform manages banks,
        // and a bank's own people are that bank's decision. Without this second check the
        // refusal on the client-module's invitation route would have a hole in it, because
        // this endpoint creates the same thing.
        boolean isPlatformAdmin = roles.stream()
                .anyMatch(PLATFORM_ADMIN_ROLE::equals);

        if (isPlatformAdmin) {
            log.warn("Platform administrator {} attempted to invite a staff member for "
                    + "tenant {}", userId, clientId);
            throw new AuthExceptions.Forbidden(
                    "The platform tier manages banks; a bank's own staff are managed by that "
                            + "bank's tenant administrator.");
        }
    }

    /**
     * The role the invitation names.
     *
     * <p><strong>AN UNKNOWN ROLE IS A 422, NOT A 400.</strong> The request is well-formed —
     * it is the VALUE that is not one the platform knows. The house pattern for that is the
     * one {@code record.unknown_status} sets: a 422 that names the legal values, so the
     * caller is told which roles exist rather than being told their request was malformed.
     *
     * @param code the role code the caller sent
     * @return the role
     */
    private UserRole resolveRole(String code) {
        UserRole role = null;

        for (UserRole candidate : UserRole.values()) {
            if (candidate.code().equals(code)) {
                role = candidate;
                break;
            }
        }

        if (role == null) {
            throw new AuthExceptions.Unprocessable(
                    "auth.unknown_role",
                    "That role is not one the platform knows. Valid values are: "
                            + Arrays.stream(UserRole.values())
                                    .map(UserRole::code)
                                    .collect(Collectors.joining(", ")) + ".",
                    Map.of("role", code));
        }

        return role;
    }
}
