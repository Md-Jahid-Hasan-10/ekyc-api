package com.ekyc.api.risk;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.client.ClientExceptions;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * THE TENANT ADMINISTRATOR'S DROPDOWN OPTIONS — the answers their customers may give.
 *
 * <p><strong>ONLY A TENANT ADMINISTRATOR REACHES THESE ROUTES.</strong> A MAKER or a
 * CHECKER works on cases; they do not decide what answers a customer may give. A
 * reviewer who could rewrite the options could rewrite them so that the case in front of
 * them scores LOW — so the role check is on the ROUTE, not on the setting.
 *
 * <p><strong>THE TENANT IS THE JWT's CLAIM, AND NEVER A PATH OR A BODY FIELD.</strong>
 * There is no tenant in this route's path and no tenant in its body. A caller that could
 * name a tenant could change another bank's rules, and the audit trail would attribute
 * the change to a bank that never made it.
 *
 * <p><strong>AND EVERY CHANGE IS AUDITED.</strong> "Who changed this option, when, and
 * what was it before?" is a question a compliance reviewer asks during an incident, so
 * the change is written to the trail synchronously, in the same transaction as the change
 * itself.
 */
@RestController
@RequestMapping("/dashboard/v1/settings/risk-matrix/options")
public class RiskOptionAdminController {

    private static final Logger log = LoggerFactory.getLogger(RiskOptionAdminController.class);

    /**
     * The roles that may manage the dropdown options.
     *
     * <p><strong>ONLY THE TENANT ADMINISTRATOR, AND NOT THE PLATFORM ADMINISTRATOR.</strong>
     * What a bank's customers are asked, and what each answer is worth, is that bank's
     * decision to make.
     */
    private static final List<String> ADMINISTRATOR_ROLES = List.of("TENANT_ADMIN");

    private final RiskOptionService optionService;

    private final AuthService authService;

    public RiskOptionAdminController(RiskOptionService optionService, AuthService authService) {
        this.optionService = optionService;
        this.authService = authService;
    }

    /**
     * The options of one factor.
     *
     * @param factorCode the factor
     * @return the factor's options
     */
    @GetMapping("/{factorCode}")
    public ResponseEntity<ApiResponse<RiskOptionView>> read(
            @PathVariable("factorCode") String factorCode) {

        Caller caller = tenantAdministrator();

        RiskOptionView view = optionService.view(caller.clientId(), factorCode);

        return ResponseEntity.ok(ApiResponse.success(view, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Adds an option.
     *
     * @param factorCode the factor
     * @param request    the option
     * @return the factor's options, in the new matrix version
     */
    @PostMapping("/{factorCode}")
    public ResponseEntity<ApiResponse<RiskOptionView>> add(
            @PathVariable("factorCode") String factorCode,
            @RequestBody RiskOptionService.OptionRequest request) {

        Caller caller = tenantAdministrator();

        RiskOptionView view = optionService.add(caller.clientId(), factorCode, request,
                caller.actorId());

        return ResponseEntity.ok(ApiResponse.success(view, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Changes an option.
     *
     * @param factorCode the factor
     * @param optionCode the option
     * @param request    the change
     * @return the factor's options, in the new matrix version
     */
    @PutMapping("/{factorCode}/{optionCode}")
    public ResponseEntity<ApiResponse<RiskOptionView>> update(
            @PathVariable("factorCode") String factorCode,
            @PathVariable("optionCode") String optionCode,
            @RequestBody RiskOptionService.OptionRequest request) {

        Caller caller = tenantAdministrator();

        RiskOptionView view = optionService.update(caller.clientId(), factorCode, optionCode,
                request, caller.actorId());

        return ResponseEntity.ok(ApiResponse.success(view, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Takes an option off offer.
     *
     * <p><strong>THIS IS A DEACTIVATION, NOT A DELETION.</strong> The option may already
     * have been chosen by a customer, and a case that chose it must still be able to say
     * what it chose.
     *
     * @param factorCode the factor
     * @param optionCode the option
     * @return the factor's options, in the new matrix version
     */
    @PostMapping("/{factorCode}/{optionCode}/deactivate")
    public ResponseEntity<ApiResponse<RiskOptionView>> deactivate(
            @PathVariable("factorCode") String factorCode,
            @PathVariable("optionCode") String optionCode) {

        Caller caller = tenantAdministrator();

        RiskOptionView view = optionService.deactivate(caller.clientId(), factorCode,
                optionCode, caller.actorId());

        return ResponseEntity.ok(ApiResponse.success(view, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Moves an option to a new place in the list.
     *
     * @param factorCode the factor
     * @param optionCode the option
     * @param position   where it goes
     * @return the factor's options, in the new matrix version
     */
    @PostMapping("/{factorCode}/{optionCode}/position")
    public ResponseEntity<ApiResponse<RiskOptionView>> reorder(
            @PathVariable("factorCode") String factorCode,
            @PathVariable("optionCode") String optionCode,
            @RequestParam("position") int position) {

        Caller caller = tenantAdministrator();

        RiskOptionView view = optionService.reorder(caller.clientId(), factorCode,
                optionCode, position, caller.actorId());

        return ResponseEntity.ok(ApiResponse.success(view, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The caller — and the check that the caller may do this at all.
     *
     * <p><strong>THE ROLE IS READ FROM THE TABLE, NOT FROM THE TOKEN.</strong> The token's
     * roles can be stale — a revoked admin role has to stop working now, not when the
     * token expires — so the answer comes from {@link AuthService#rolesOf}.
     *
     * <p><strong>AND A MAKER OR A CHECKER GETS A 403, NOT A 404 AND NOT A 200.</strong>
     * The options exist and the caller is authenticated, so nothing is wrong with the
     * request's shape — the caller is simply not allowed to make it.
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
                    Map.of());
        }

        UUID actorId = authentication.getDetails() instanceof UUID id ? id : null;

        if (actorId == null) {
            log.info("A call to the risk-option route carried no staff user");
            throw new AccessDeniedException("Only a tenant administrator may change these.");
        }

        List<String> roles = authService.rolesOf(identity.clientId(), actorId);

        boolean isAdministrator = roles.stream().anyMatch(ADMINISTRATOR_ROLES::contains);

        if (!isAdministrator) {
            log.warn("User {} of tenant {} attempted to change the risk options without an "
                    + "administrative role", actorId, identity.clientId());
            throw new AccessDeniedException(
                    "Only a tenant administrator may change the risk options.");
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
