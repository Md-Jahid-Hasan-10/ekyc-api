package com.ekyc.api.session.dashboard;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The tenant administrator's session door.
 *
 * <p><strong>THE ADMINISTRATOR STARTS THE SESSION, NOT THE CUSTOMER.</strong> The
 * customer never creates a session and never authenticates to create one. A bank's
 * administrator opens a journey for a customer and sends them the link; the customer opens
 * it and the link is their only credential.
 *
 * <p><strong>ONLY A TENANT ADMINISTRATOR MAY CALL THIS.</strong> A MAKER and a CHECKER
 * work on cases; a PLATFORM ADMINISTRATOR manages the platform and is not tied to any one
 * bank, so there is no bank for them to start a journey for. All three get a 403.
 *
 * <p><strong>THE TENANT IS THE JWT's CLAIM, AND NEVER A REQUEST FIELD.</strong> There is
 * no tenant in this route's path and none in its body. A caller that could name a tenant
 * could start a customer's journey in another bank — and the bank's staff would see a
 * case they never created, for a customer they never spoke to.
 */
@RestController
@RequestMapping("/dashboard/v1/kyc-sessions")
public class DashboardSessionController {

    private static final Logger log = LoggerFactory.getLogger(DashboardSessionController.class);

    /**
     * The roles that may start a customer's journey.
     *
     * <p><strong>ONLY THE TENANT ADMINISTRATOR, AND NOT THE PLATFORM ADMINISTRATOR.</strong>
     * The platform administrator onboards banks and manages the platform; which bank a
     * customer applies to is that bank's decision, and a platform administrator who could
     * start a journey in any bank would be starting journeys in banks they do not run.
     */
    private static final List<String> ADMINISTRATOR_ROLES = List.of("TENANT_ADMIN");

    private final DashboardSessionService dashboardSessionService;

    private final AuthService authService;

    public DashboardSessionController(
            DashboardSessionService dashboardSessionService,
            AuthService authService) {
        this.dashboardSessionService = dashboardSessionService;
        this.authService = authService;
    }

    /**
     * Starts a customer's verification and returns the link to send them.
     *
     * <p><strong>THE RESPONSE CARRIES THE LINK, THE ID AND THE EXPIRY — AND NOT THE
     * HANDOFF CODE AS A SEPARATE FIELD.</strong> The code is inside the link, which is
     * where the customer needs it. A separate code field would be a second copy of a
     * credential in a JSON body that might be logged, pasted into a chat, or read over a
     * shoulder — and the link is the thing the administrator actually sends.
     *
     * @param request the administrator's request
     * @return the created session, with the link
     */
    @PostMapping
    public ResponseEntity<ApiResponse<DashboardSessionResponses.CreatedSessionLink>> create(
            @RequestBody(required = false) DashboardSessionRequests.CreateFromDashboard request) {

        Caller caller = tenantAdministrator();

        String reference = request == null ? null : request.customerReference();

        DashboardSessionResponses.CreatedSessionLink created = dashboardSessionService.create(
                caller.clientId(), caller.actorId(), reference);

        return ResponseEntity.status(201).body(ApiResponse.success(
                created, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The caller — and the check that the caller may do this at all.
     *
     * <p><strong>THE ROLE IS READ FROM THE TABLE, NOT FROM THE TOKEN.</strong> The
     * token's roles can be stale — a revoked administrator role has to stop working now,
     * not when the token expires — so the answer comes from {@link AuthService#rolesOf},
     * which reads the tenant's own rows.
     *
     * <p><strong>AND A MAKER, A CHECKER OR A PLATFORM ADMINISTRATOR GETS A 403.</strong>
     * The route exists and the caller is authenticated, so nothing is wrong with the
     * request's shape — the caller is simply not allowed to make it. The gateway maps
     * {@code AccessDeniedException} to a 403.
     *
     * @return the caller
     */
    private Caller tenantAdministrator() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new com.ekyc.api.client.ClientExceptions.Unprocessable(
                    "client.unauthenticated",
                    "This endpoint requires a tenant administrator's staff token.",
                    java.util.Map.of());
        }

        UUID actorId = authentication.getDetails() instanceof UUID id ? id : null;

        if (actorId == null) {
            log.info("A call to the session door carried no staff user");
            throw new AccessDeniedException("Only a tenant administrator may start a session.");
        }

        List<String> roles = authService.rolesOf(identity.clientId(), actorId);

        boolean isAdministrator = roles.stream().anyMatch(ADMINISTRATOR_ROLES::contains);

        if (!isAdministrator) {
            log.warn("User {} of tenant {} attempted to start a customer session without an "
                    + "administrative role", actorId, identity.clientId());
            throw new AccessDeniedException(
                    "Only a tenant administrator may start a customer's verification.");
        }

        return new Caller(identity.clientId(), actorId);
    }

    /**
     * The caller of the session door.
     *
     * @param clientId the tenant, from the JWT
     * @param actorId  the staff user, from the JWT
     */
    private record Caller(UUID clientId, UUID actorId) {
    }
}
