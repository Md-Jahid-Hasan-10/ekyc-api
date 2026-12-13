package com.ekyc.api.risk;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * THE CUSTOMER'S DROPDOWN OPTIONS — the answers a customer may give.
 *
 * <p><strong>THIS ROUTE SENDS NO POINTS, NO WEIGHTS AND NO SCORE.</strong> The customer
 * is choosing an answer to a question their bank asks; they are not being told what their
 * answer is worth. A dropdown that read "Salaried — 1 point" would tell a customer how
 * to game the bank's scoring, and it would put the bank's rules in front of the person
 * the rules are about. The risk matrix is the BANK's configuration, and the customer sees
 * only the questions and the answers.
 *
 * <p><strong>THE TENANT COMES FROM THE CREDENTIAL, NEVER FROM THE REQUEST.</strong> There
 * is no tenant in the path and no tenant in the body. A caller that could name its own
 * tenant would be reading another bank's options — and, worse, could submit an answer
 * against another bank's matrix.
 *
 * <p><strong>AND THE ROUTE IS UNDER {@code /verify/v1/}, SO IT DEMANDS A SESSION TOKEN.</strong>
 * The customer has one by the time they are on the form. The route is behind the same
 * filter as every other customer route.
 */
@RestController
@RequestMapping("/verify/v1/risk-options")
public class RiskOptionController {

    private final RiskOptionCatalog optionCatalog;

    public RiskOptionController(RiskOptionCatalog optionCatalog) {
        this.optionCatalog = optionCatalog;
    }

    /**
     * The tenant's ACTIVE options for each question the customer answers.
     *
     * @return each factor's options, keyed by factor code
     */
    @GetMapping
    public ResponseEntity<ApiResponse<Map<String, List<Map<String, Object>>>>> options() {
        UUID clientId = currentClientId();

        Map<String, List<Map<String, Object>>> options = optionCatalog.optionLists(clientId);

        return ResponseEntity.ok(ApiResponse.success(options, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The calling tenant.
     *
     * <p><strong>IT COMES FROM THE PRINCIPAL.</strong> The session token's filter puts the
     * token's tenant into the principal, so this is the only place the tenant can come
     * from.
     *
     * @return the tenant's identifier
     */
    private UUID currentClientId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new com.ekyc.api.session.SessionExceptions.Unprocessable(
                    "session.unauthenticated",
                    "This endpoint requires a customer session token.",
                    Map.of());
        }

        return identity.clientId();
    }
}
