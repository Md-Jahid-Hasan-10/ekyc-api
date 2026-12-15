package com.ekyc.api.client;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Who the signed-in staff member is, and which bank they work for.
 *
 * <p><strong>THE BANK NAME COMES FROM THE TENANT, NEVER FROM A PARAMETER.</strong> There
 * is no tenant in this route's path and none in its body. The tenant is the JWT's claim,
 * and the read that fetches the name is inside the tenant's own RLS scope — so the answer
 * can only ever be the caller's OWN bank. A staff member of one bank cannot be shown
 * another bank's name, because the query they would need to run sees one row.
 *
 * <p><strong>AND A PLATFORM ADMINISTRATOR IS SHOWN NO BANK AT ALL.</strong> A platform
 * administrator manages every bank, so they are not tied to one — and their request carries
 * no tenant. But the platform administrator IS anchored at a tenant row (the platform's own
 * tenant, so that {@code auth.users.client_id} can stay NOT NULL), which means a naive
 * lookup would hand them that tenant's name and paint it across their console as though
 * it were a bank. So the rule is decided by the ROLE, not by the tenant's presence: the
 * absence of a bank is the answer, and the response says so with an empty name rather than
 * a name that is wrong.
 *
 * <p><strong>WHY THE ROLE IS READ FROM THE TABLE AND NOT FROM THE TOKEN.</strong> A
 * token's roles are a snapshot from the moment it was issued, and a role can be revoked
 * after that. The name on a screen has to be right now, so the roles come from the stored
 * rows — the same rule {@code DashboardSessionController} follows.
 */
@RestController
@RequestMapping("/dashboard/v1/tenant")
public class TenantIdentityController {

    private static final Logger log = LoggerFactory.getLogger(TenantIdentityController.class);

    /**
     * The role that means "this person is not tied to one bank".
     */
    private static final String PLATFORM_ADMIN = "PLATFORM_ADMIN";

    private final TenantInfoService tenantInfoService;

    private final AuthService authService;

    public TenantIdentityController(TenantInfoService tenantInfoService, AuthService authService) {
        this.tenantInfoService = tenantInfoService;
        this.authService = authService;
    }

    /**
     * The signed-in staff member's own bank.
     *
     * @return the bank the caller works for, or no bank when they work for all of them
     */
    @GetMapping("/me")
    public ResponseEntity<ApiResponse<OwnTenant>> me() {

        Caller caller = caller();

        // THE PLATFORM ADMINISTRATOR IS CHECKED FIRST, AND THE ABSENCE IS THE ANSWER.
        //
        // A platform administrator may ALSO hold a tenant role — the platform's own
        // administrator is a tenant administrator of the platform tenant. Their scope is
        // every bank, so the console shows no bank name for them, exactly as the login
        // landing does.
        if (caller.roles().contains(PLATFORM_ADMIN)) {
            return ResponseEntity.ok(ApiResponse.success(
                    OwnTenant.noBank(), CorrelationIdHolder.getOrCreate()));
        }

        // THE TENANT-SCOPED READ. It can only ever return the caller's own row.
        TenantInfoService.TenantInfo tenant = tenantInfoService.findOwnTenant(caller.clientId())
                .orElse(null);

        if (tenant == null) {
            // THE TENANT HAS NO ROW. That is a data problem, not a permission one — and
            // the honest answer is no bank, because there is no name to show.
            log.warn("A staff member of tenant {} asked which bank they work for, and that "
                    + "tenant has no row", caller.clientId());
            return ResponseEntity.ok(ApiResponse.success(
                    OwnTenant.noBank(), CorrelationIdHolder.getOrCreate()));
        }

        return ResponseEntity.ok(ApiResponse.success(
                OwnTenant.of(tenant.id(), tenant.name()), CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The caller — their tenant and their roles.
     *
     * @return the caller
     */
    private Caller caller() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            // The security chain refuses a request with no valid credential before it
            // reaches here, so this is only reachable from a test calling the controller
            // directly. Failing loudly is right.
            throw new ClientExceptions.Unprocessable("client.unauthenticated",
                    "This endpoint requires a staff token.",
                    Map.of());
        }

        UUID actorId = authentication.getDetails() instanceof UUID id ? id : null;

        if (actorId == null) {
            throw new ClientExceptions.Unprocessable("client.unauthenticated",
                    "This endpoint requires a staff token.",
                    Map.of());
        }

        List<String> roles = authService.rolesOf(identity.clientId(), actorId);

        return new Caller(identity.clientId(), roles);
    }

    /**
     * The caller of this endpoint.
     *
     * @param clientId the tenant, from the JWT
     * @param roles    the staff user's stored roles
     */
    private record Caller(UUID clientId, List<String> roles) {
    }

    /**
     * The caller's own bank.
     *
     * @param id   the bank's identifier, or null when there is no bank
     * @param name the bank's display name, or null when there is no bank
     */
    public record OwnTenant(UUID id, String name) {

        /**
         * The bank the caller works for.
         *
         * @param id   the bank's identifier
         * @param name the bank's display name
         * @return the bank
         */
        public static OwnTenant of(UUID id, String name) {
            return new OwnTenant(id, name);
        }

        /**
         * No bank at all.
         *
         * <p><strong>THE NAME IS NULL AND NOT AN EMPTY STRING.</strong> A caller cannot
         * tell an empty string from a bank whose name is empty; a null is the absence, and
         * the client renders nothing for it.
         *
         * @return the absence of a bank
         */
        public static OwnTenant noBank() {
            return new OwnTenant(null, null);
        }
    }
}
