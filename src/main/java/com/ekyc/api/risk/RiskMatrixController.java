package com.ekyc.api.risk;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.client.ClientExceptions;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * THE TENANT ADMINISTRATOR'S RISK MATRIX — the rules their customers are judged by.
 *
 * <p><strong>ONLY A TENANT ADMINISTRATOR REACHES THESE ROUTES.</strong> A MAKER or a
 * CHECKER works on cases; they do not decide what makes a customer risky. A reviewer who
 * could rewrite the matrix could rewrite the rules so that the case in front of them
 * scores LOW — so the role check is on the ROUTE, not on the setting.
 *
 * <p><strong>THE TENANT IS THE JWT's CLAIM, AND NEVER A PATH OR A BODY FIELD.</strong>
 * There is no tenant in this route's path and no tenant in its body. A caller that could
 * name a tenant could change another bank's risk rules, and the audit trail would
 * attribute the change to a bank that never made it.
 *
 * <p><strong>AND THE MATRIX IS NEVER READ BY A CUSTOMER-FACING ROUTE.</strong> The
 * customer cannot see their own risk score, and nothing in this controller is reachable
 * from {@code /verify/v1/**}. A risk score is internal: the bank may show it to its
 * reviewers, and the customer may never see it.
 */
@RestController
@RequestMapping("/dashboard/v1/settings/risk-matrix")
public class RiskMatrixController {

    private static final Logger log = LoggerFactory.getLogger(RiskMatrixController.class);

    /**
     * The roles that may read and change the risk matrix.
     *
     * <p><strong>ONLY THE TENANT ADMINISTRATOR, AND NOT THE PLATFORM ADMINISTRATOR.</strong>
     * The platform administrator onboards banks and manages the platform; what makes one
     * bank's customers risky is that bank's decision to make.
     */
    private static final List<String> ADMINISTRATOR_ROLES = List.of("TENANT_ADMIN");

    private final RiskMatrixService matrixService;

    private final AuthService authService;

    private final Validator validator;

    public RiskMatrixController(RiskMatrixService matrixService, AuthService authService,
            Validator validator) {
        this.matrixService = matrixService;
        this.authService = authService;
        this.validator = validator;
    }

    /**
     * Reads the tenant's risk matrix.
     *
     * @return the matrix, its factors, its answers and its bands
     */
    @GetMapping
    public ResponseEntity<ApiResponse<RiskMatrixView>> readRiskMatrix() {
        Caller caller = tenantAdministrator();
        RiskMatrixView view = matrixService.read(caller.clientId());
        return ResponseEntity.ok(ApiResponse.success(view, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Replaces the tenant's risk matrix.
     *
     * @param request the matrix the tenant wants
     * @return the new matrix
     */
    @PutMapping
    public ResponseEntity<ApiResponse<RiskMatrixView>> updateRiskMatrix(
            @RequestBody RiskMatrixRequest request) {
        Caller caller = tenantAdministrator();

        RiskMatrixRequest valid = validate(request);

        RiskMatrixView view = matrixService.update(
                caller.clientId(), valid, caller.actorId());
        return ResponseEntity.ok(ApiResponse.success(view, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Checks the shape of the matrix the caller wants to save.
     *
     * <p><strong>THE SAME ANNOTATIONS AS BEFORE, RUN BY HAND.</strong> The constraints on
     * {@link RiskMatrixRequest} are unchanged; only the moment at which they are applied
     * has moved. Validating them here — after {@link #tenantAdministrator()} has run —
     * is what makes a maker's refusal a 403 whatever they sent.
     *
     * <p><strong>AND THE FAILURE IS A 422, NOT A 400.</strong> The body is
     * well-formed JSON; it is the CONTENT that is wrong — a weight above 1, a factor with
     * no answers. That is a semantic problem with the request, which is what the other
     * matrix failures already answer with, so an admin is told the same way whether the
     * matrix breaks the weights or breaks the annotation.
     *
     * @param request the matrix as it arrived
     * @return the matrix, if it is well-formed
     */
    private RiskMatrixRequest validate(RiskMatrixRequest request) {
        if (request == null) {
            throw new ClientExceptions.Unprocessable(
                    "client.invalid_risk_matrix",
                    "A risk matrix must have at least one factor and at least one band.",
                    java.util.Map.of());
        }

        Set<ConstraintViolation<RiskMatrixRequest>> violations =
                validator.validate(request);

        if (!violations.isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            for (ConstraintViolation<RiskMatrixRequest> violation : violations) {
                details.put(violation.getPropertyPath().toString(), violation.getMessage());
            }
            throw new ClientExceptions.Unprocessable(
                    "client.invalid_risk_matrix",
                    "The risk matrix is not valid: "
                            + details.values().stream().findFirst().orElse("it is incomplete."),
                    details);
        }

        return request;
    }

    /**
     * Puts the tenant's risk matrix back to the platform's default.
     *
     * @return the restored matrix
     */
    @PostMapping("/reset")
    public ResponseEntity<ApiResponse<RiskMatrixView>> resetRiskMatrix() {
        Caller caller = tenantAdministrator();
        RiskMatrixView view = matrixService.resetToDefault(caller.clientId(), caller.actorId());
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
     * The setting exists and the caller is authenticated, so nothing is wrong with the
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
                    java.util.Map.of());
        }

        UUID actorId = authentication.getDetails() instanceof UUID id ? id : null;

        if (actorId == null) {
            log.info("A call to the risk-matrix setting carried no staff user");
            throw new AccessDeniedException("Only a tenant administrator may change this.");
        }

        List<String> roles = authService.rolesOf(identity.clientId(), actorId);

        boolean isAdministrator = roles.stream().anyMatch(ADMINISTRATOR_ROLES::contains);

        if (!isAdministrator) {
            log.warn("User {} of tenant {} attempted to read or change the risk matrix "
                    + "without an administrative role", actorId, identity.clientId());
            throw new AccessDeniedException(
                    "Only a tenant administrator may read or change the risk matrix.");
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
