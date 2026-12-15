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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The tenant administrator's webhook configuration — the routes, the delivery log, and the
 * manual retry.
 *
 * <p><strong>ONLY A TENANT ADMINISTRATOR REACHES THESE ROUTES.</strong> A MAKER or a
 * CHECKER works on cases. A platform administrator manages banks. Neither of them
 * decides where one bank's customer data is sent — so the role check is on the ROUTE,
 * not on the data, and the role is read from the DATABASE rather than from the token, so
 * a revoked admin role stops working now rather than when the token expires.
 *
 * <p><strong>THE TENANT IS THE JWT's CLAIM, AND NEVER A PATH OR A BODY FIELD.</strong>
 * There is no tenant in this route's path and no tenant in its body. A caller that could
 * name a tenant could change another bank's webhook, and the audit trail would attribute
 * the change to a bank that never made it.
 *
 * <p><strong>AND NO RESPONSE ON THIS ROUTE CARRIES A SECRET.</strong> The configuration
 * says whether a secret is configured; the rotation route returns a new secret exactly
 * once; nothing else returns one, and there is no field in any of these responses that
 * could hold one.
 */
@RestController
@RequestMapping("/dashboard/v1/settings/webhook")
public class TenantWebhookConfigController {

    private static final Logger log = LoggerFactory.getLogger(TenantWebhookConfigController.class);

    /**
     * The roles that may read and change the tenant's webhook configuration.
     *
     * <p><strong>ONLY THE TENANT ADMINISTRATOR, AND NOT THE PLATFORM ADMINISTRATOR.</strong>
     * The platform administrator onboards banks and manages the platform. Where one
     * bank's customer data is sent is that bank's own decision — and a platform
     * administrator who could change it could redirect a bank's customer records to an
     * endpoint the bank never chose.
     */
    private static final List<String> ADMINISTRATOR_ROLES = List.of("TENANT_ADMIN");

    /**
     * The largest page of deliveries the log will serve.
     *
     * <p>A log that can be asked for a million rows is a log that can be used to pull the
     * whole delivery history out of the platform in one request.
     */
    private static final int MAX_PAGE_SIZE = 200;

    private final TenantWebhookConfigService configService;

    private final AuthService authService;

    public TenantWebhookConfigController(TenantWebhookConfigService configService,
            AuthService authService) {
        this.configService = configService;
        this.authService = authService;
    }

    /**
     * Reads the tenant's webhook configuration.
     *
     * @return the configuration
     */
    @GetMapping
    public ResponseEntity<ApiResponse<ClientResponses.TenantWebhookConfigView>> read() {
        Caller caller = tenantAdministrator();

        return ResponseEntity.ok(ApiResponse.success(
                configService.read(caller.clientId()),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Saves the tenant's webhook configuration.
     *
     * @param request the configuration to save
     * @return the saved configuration
     */
    @PutMapping
    public ResponseEntity<ApiResponse<ClientResponses.TenantWebhookConfigView>> save(
            @Valid @RequestBody ClientRequests.SaveTenantWebhookConfig request) {

        Caller caller = tenantAdministrator();

        ClientResponses.TenantWebhookConfigView view = configService.save(
                caller.clientId(), request, caller.actorId());

        return ResponseEntity.ok(ApiResponse.success(view, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Rotates the tenant's webhook signing secret.
     *
     * <p><strong>THE NEW SECRET IS IN THE RESPONSE, EXACTLY ONCE.</strong> The bank has
     * to be given it, and the platform will not show it again — so the caller must pass it
     * on, and the bank must swap its verifier before the next delivery is signed.
     *
     * @return the new secret, once
     */
    @PostMapping("/secret/rotate")
    public ResponseEntity<ApiResponse<ClientResponses.TenantWebhookSecretRotation>>
            rotateSecret() {

        Caller caller = tenantAdministrator();

        ClientResponses.TenantWebhookSecretRotation rotation =
                configService.rotateSecret(caller.clientId(), caller.actorId());

        return ResponseEntity.ok(ApiResponse.success(rotation,
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Reads the tenant's webhook delivery log.
     *
     * @param limit  how many rows
     * @param offset how many rows to skip
     * @return the deliveries, most recent first
     */
    @GetMapping("/deliveries")
    public ResponseEntity<ApiResponse<ClientResponses.WebhookDeliveryLog>> deliveries(
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {

        Caller caller = tenantAdministrator();

        int boundedLimit = Math.max(1, Math.min(limit, MAX_PAGE_SIZE));
        int boundedOffset = Math.max(0, offset);

        ClientResponses.WebhookDeliveryLog log = configService.readDeliveries(
                caller.clientId(), boundedLimit, boundedOffset);

        return ResponseEntity.ok(ApiResponse.success(log, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Queues a failed delivery for another attempt.
     *
     * <p><strong>THE RETRY IS HANDED TO THE WORKER, NOT PERFORMED HERE.</strong> The
     * browser session that asked for it is not involved in the delivery itself — the
     * worker picks the delivery up on its next sweep and makes the call from its own
     * credentials. So the retry happens whether or not the browser is still open.
     *
     * @param deliveryId the delivery to retry
     * @return the delivery, in its new state
     */
    @PostMapping("/deliveries/{deliveryId}/retry")
    public ResponseEntity<ApiResponse<ClientResponses.WebhookDeliveryView>> retry(
            @PathVariable UUID deliveryId) {

        Caller caller = tenantAdministrator();

        ClientResponses.WebhookDeliveryView delivery = configService.retry(
                caller.clientId(), deliveryId, caller.actorId());

        return ResponseEntity.ok(ApiResponse.success(delivery,
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The caller — and the check that the caller may do this at all.
     *
     * @return the caller
     */
    private Caller tenantAdministrator() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new AccessDeniedException("You are not allowed to perform this action.");
        }

        UUID actorId = actorId(authentication);

        List<String> roles = authService.rolesOf(identity.clientId(), actorId);

        if (!ADMINISTRATOR_ROLES.stream().anyMatch(roles::contains)) {
            log.info("A user with roles {} was refused the tenant's webhook configuration",
                    roles);
            throw new AccessDeniedException("You are not allowed to perform this action.");
        }

        return new Caller(identity.clientId(), actorId);
    }

    /**
     * The acting user's id.
     *
     * <p>It is in the authentication's DETAILS, which the JWT filter sets to the user's
     * id — not in the name, which is the email and may be changed.
     *
     * @param authentication the authentication
     * @return the user's id
     */
    private UUID actorId(Authentication authentication) {
        Object details = authentication.getDetails();
        if (details instanceof UUID userId) {
            return userId;
        }
        throw new AccessDeniedException("You are not allowed to perform this action.");
    }

    /**
     * The caller of a tenant-administrator route.
     *
     * @param clientId the tenant
     * @param actorId  who is acting
     */
    private record Caller(UUID clientId, UUID actorId) {
    }
}
