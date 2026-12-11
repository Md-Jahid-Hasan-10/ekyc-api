package com.ekyc.api.client;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.client.model.ClientRequests;
import com.ekyc.api.client.model.ClientResponses;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The tenant administrator's KYC-steps setting.
 *
 * <p><strong>ONLY A TENANT ADMINISTRATOR REACHES THESE ROUTES.</strong> A MAKER or a
 * CHECKER works on cases; they do not decide what questions the bank's customers are
 * asked. A reviewer who could switch off the identity check would be able to approve an
 * application with no identity check on it — so the role check is on the ROUTE, not on
 * the setting.
 *
 * <p><strong>THE TENANT IS THE JWT's CLAIM, AND NEVER A PATH OR A BODY FIELD.</strong>
 * There is no tenant in this route's path and no tenant in its body. A caller that could
 * name a tenant could change another bank's setting, and the audit trail would attribute
 * the change to a bank that never made it.
 *
 * <p><strong>WHY A SEPARATE CONTROLLER AND NOT A PAIR OF METHODS ON ClientController.</strong>
 * The client controller's routes are {@code /dashboard/v1/client/**} and
 * {@code /api/v1/client/**}, and this setting is neither of them: it is a console
 * setting, it is not the bank's server-to-server integration, and it is scoped to a
 * tenant administrator. The route is {@code /dashboard/v1/settings/kyc-steps}, and a
 * controller that owns exactly that route makes the rule — "this route is for tenant
 * administrators" — readable in one place.
 */
@RestController
@RequestMapping("/dashboard/v1/settings")
public class KycStepsController {

    private static final Logger log = LoggerFactory.getLogger(KycStepsController.class);

    /**
     * The roles that may read and change this setting.
     *
     * <p><strong>ONLY THE TENANT ADMINISTRATOR, AND NOT THE PLATFORM ADMINISTRATOR.</strong>
     * The platform administrator onboards banks and manages the platform; changing what
     * one bank's customers are asked is that bank's decision to make. A platform
     * administrator who could do it would be able to weaken a bank's identity checks
     * without the bank knowing.
     */
    private static final List<String> ADMINISTRATOR_ROLES = List.of("TENANT_ADMIN");

    private final KycStepsService kycStepsService;

    private final AuthService authService;

    public KycStepsController(KycStepsService kycStepsService, AuthService authService) {
        this.kycStepsService = kycStepsService;
        this.authService = authService;
    }

    /**
     * Reads the tenant's KYC-steps setting.
     *
     * @return the eight steps, in the fixed order
     */
    @GetMapping("/kyc-steps")
    public ResponseEntity<ApiResponse<ClientResponses.KycStepsView>> readKycSteps() {

        Caller caller = tenantAdministrator();

        ClientResponses.KycStepsView view = kycStepsService.read(caller.clientId());

        return ResponseEntity.ok(ApiResponse.success(view, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Replaces the tenant's KYC-steps setting.
     *
     * <p><strong>THE LIST NAMES EVERY STEP THAT IS ON.</strong> A PUT replaces the
     * setting, so a step the list does not mention is switched off. The mandatory step
     * must be in the list, and a name the platform does not offer is refused.
     *
     * @param request the names of the steps that should be on
     * @return the new setting — all eight steps, in the fixed order
     */
    @PutMapping("/kyc-steps")
    public ResponseEntity<ApiResponse<ClientResponses.KycStepsView>> updateKycSteps(
            @Valid @RequestBody ClientRequests.UpdateKycSteps request) {

        Caller caller = tenantAdministrator();

        ClientResponses.KycStepsView view = kycStepsService.update(
                caller.clientId(), request.enabledSteps(), caller.actorId());

        return ResponseEntity.ok(ApiResponse.success(view, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The caller — and the check that the caller may do this at all.
     *
     * <p><strong>THE ROLE IS READ FROM THE TABLE, NOT FROM THE TOKEN.</strong> The token's
     * roles can be stale — a revoked admin role has to stop working now, not when the
     * token expires — so the answer comes from {@link AuthService#rolesOf}, which reads
     * the tenant's own rows.
     *
     * <p><strong>AND A MAKER OR A CHECKER GETS A 403, NOT A 404 AND NOT A 200.</strong> The
     * setting exists and the caller is authenticated, so there is nothing wrong with the
     * request's shape — the caller is simply not allowed to make it. The gateway maps
     * {@code AccessDeniedException} to a 403.
     *
     * @return the caller
     */
    private Caller tenantAdministrator() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new ClientExceptions.Unprocessable(
                    "client.unauthenticated",
                    "This endpoint requires a tenant administrator's staff token.",
                    java.util.Map.of());
        }

        UUID actorId = authentication.getDetails() instanceof UUID id ? id : null;

        if (actorId == null) {
            log.info("A call to the KYC-steps setting carried no staff user");
            throw new AccessDeniedException("Only a tenant administrator may change this.");
        }

        List<String> roles = authService.rolesOf(identity.clientId(), actorId);

        boolean isAdministrator = roles.stream().anyMatch(ADMINISTRATOR_ROLES::contains);

        if (!isAdministrator) {
            log.warn("User {} of tenant {} attempted to read or change the KYC-steps "
                    + "setting without an administrative role", actorId, identity.clientId());
            throw new AccessDeniedException(
                    "Only a tenant administrator may read or change the KYC steps.");
        }

        return new Caller(identity.clientId(), actorId);
    }

    /**
     * The caller of a tenant-settings route.
     *
     * @param clientId the tenant, from the JWT
     * @param actorId  the staff user, from the JWT
     */
    private record Caller(UUID clientId, UUID actorId) {
    }
}
