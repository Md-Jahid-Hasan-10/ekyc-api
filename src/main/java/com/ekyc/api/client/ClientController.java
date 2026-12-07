package com.ekyc.api.client;

import com.ekyc.api.client.model.ApiKey;
import com.ekyc.api.client.model.ClientRequests;
import com.ekyc.api.client.model.ClientResponses;
import com.ekyc.api.client.model.ConfigVersion;
import com.ekyc.api.client.model.WebhookEndpoint;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The client module's endpoints — the bank's configuration.
 *
 * <p><strong>TWO ROUTE GROUPS, AND THE DIFFERENCE IS THE CREDENTIAL.</strong>
 *
 * <table>
 *   <caption>The two groups</caption>
 *   <tr><th>Path</th><th>Credential</th><th>Who calls it</th></tr>
 *   <tr><td>{@code /api/v1/client/**}</td><td>the bank's API key</td>
 *       <td>the bank's server-to-server integration</td></tr>
 *   <tr><td>{@code /dashboard/v1/client/**}</td><td>the staff JWT</td>
 *       <td>a signed-in TENANT ADMIN</td></tr>
 * </table>
 *
 * <p><strong>WHY THE NOTIFICATION TOGGLES ARE ON THE DASHBOARD ROUTE.</strong> The task says
 * a TENANT_ADMIN must be able to read and change them. A tenant admin is a person in the
 * bank's admin console, and the dashboard route is where the platform puts console-shaped
 * endpoints. The API route is a machine route, and a machine credential changing who gets
 * notified about a decision is a different — and much less accountable — act than a named
 * person doing it.
 *
 * <p><strong>WHY THE API KEY ENDPOINTS ARE ON THE DASHBOARD ROUTE. THE DEADLOCK WAS FOUND
 * BY RUNNING THE LIVE API.</strong>
 *
 * <p>They were originally on {@code /api/v1/client/**}, on the reasoning that "a machine
 * manages machine credentials; a human does not need to". That reasoning produced an
 * unbreakable deadlock:
 *
 * <blockquote><strong>Creating an API key required an API key.</strong> The route was
 * behind the API-key filter, so {@code POST /api/v1/client/api-keys} was refused with a
 * 401 — and it was refused for a bank that had NO keys yet, which is every bank on its
 * first day. The only way to obtain the credential needed to create the credential was to
 * already have it.</blockquote>
 *
 * <p>The bank could never issue its first key. No error message said so; every response
 * was a clean 401, and the same 401 a caller with a wrong key would have got.
 *
 * <p><strong>THE FIX IS THE ROUTE, NOT AN EXEMPTION LIST.</strong> The alternative would
 * have been to add the key-management paths to
 * {@code ApiKeyAuthenticationFilter.EXEMPT_PATH_PREFIXES} — but that would leave the
 * endpoints with NO authentication at all, so anybody could mint a key for any tenant by
 * naming the tenant in a path. Moving them to the dashboard route puts them behind the
 * staff JWT, which is a real credential that resolves a real tenant, so:
 *
 * <ul>
 *   <li>the bootstrap works — a signed-in tenant admin mints the bank's first key;</li>
 *   <li>the endpoints are authenticated, and the tenant comes from the JWT's claim
 *       rather than from anything the caller supplies;</li>
 *   <li>the actor recorded in the audit trail is the STAFF USER, which is the honest
 *       answer for "a human issued a machine credential".</li>
 * </ul>
 *
 * <p>And the model is the right one on its own terms: a machine credential is issued by a
 * person who is accountable for it. A key that a human creates in the bank's admin console
 * is attributed to that human; a key that a machine creates for itself is not.
 *
 * <p><strong>THE CONFIG VERSION ENDPOINTS STAY ON THE API ROUTE.</strong> Unlike key
 * management they are not a bootstrap problem — a bank configures its flow with the key it
 * already has — and they are genuinely part of the bank's server-to-server integration.
 *
 * <p><strong>THE ACTOR IS READ FROM THE AUTHENTICATION, NOT FROM THE REQUEST BODY.</strong>
 * Every audit row records who made a change, and "who" must be the credential that made
 * the call — never a field the caller supplied. A caller that could name its own actor
 * could attribute a change to somebody else, and the trail would be worth nothing.
 */
@RestController
@RequestMapping
public class ClientController {

    private static final Logger log = LoggerFactory.getLogger(ClientController.class);

    private final ClientService clientService;

    private final ApiKeyService apiKeyService;

    private final ConfigVersionService configVersionService;

    private final CompliancePolicyService compliancePolicyService;

    private final WebhookService webhookService;

    private final ClientAuditService auditService;

    public ClientController(
            ClientService clientService,
            ApiKeyService apiKeyService,
            ConfigVersionService configVersionService,
            CompliancePolicyService compliancePolicyService,
            WebhookService webhookService,
            ClientAuditService auditService) {
        this.clientService = clientService;
        this.apiKeyService = apiKeyService;
        this.configVersionService = configVersionService;
        this.compliancePolicyService = compliancePolicyService;
        this.webhookService = webhookService;
        this.auditService = auditService;
    }

    // -------------------------------------------------------------------------
    //  The bank's own API — /api/v1/client/**
    //
    //  The CONFIG VERSION endpoints. The API KEY endpoints are on the dashboard route
    //  below, and the class javadoc says why — it is the bootstrap deadlock.
    // -------------------------------------------------------------------------

    /**
     * Lists the tenant's config versions.
     *
     * @return the versions
     */
    @GetMapping("/api/v1/client/config-versions")
    public ResponseEntity<ApiResponse<List<ConfigVersion>>> listConfigVersions() {
        List<ConfigVersion> versions = configVersionService.list(currentClientId());
        return ResponseEntity.ok(ApiResponse.success(versions, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Creates a config draft.
     *
     * @param request the payload
     * @return the draft
     */
    @PostMapping("/api/v1/client/config-versions")
    public ResponseEntity<ApiResponse<ConfigVersion>> createConfigVersion(
            @Valid @RequestBody ClientRequests.CreateConfigVersion request) {

        ConfigVersion version = configVersionService.createDraft(currentClientId(), request,
                currentActorId());

        return ResponseEntity.ok(ApiResponse.success(version, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Edits a config DRAFT.
     *
     * @param versionId the draft
     * @param request   the replacement payload
     * @return the edited draft
     */
    @PutMapping("/api/v1/client/config-versions/{versionId}")
    public ResponseEntity<ApiResponse<ConfigVersion>> updateConfigVersion(
            @PathVariable UUID versionId,
            @Valid @RequestBody ClientRequests.UpdateConfigVersion request) {

        ConfigVersion version = configVersionService.updateDraft(currentClientId(), versionId,
                request, currentActorId());

        return ResponseEntity.ok(ApiResponse.success(version, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Publishes a config draft.
     *
     * @param versionId the draft
     * @return the published version
     */
    @PostMapping("/api/v1/client/config-versions/{versionId}/publish")
    public ResponseEntity<ApiResponse<ConfigVersion>> publishConfigVersion(
            @PathVariable UUID versionId) {

        ConfigVersion version = configVersionService.publish(currentClientId(),
                new ClientRequests.PublishConfigVersion(versionId), currentActorId());

        return ResponseEntity.ok(ApiResponse.success(version, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The tenant's ACTIVE config version.
     *
     * <p><strong>AN EMPTY SUCCESS WHEN THERE IS NONE, NOT A 500 (D148).</strong> This
     * endpoint was measured answering <strong>500 {@code internal.error}</strong> for a tenant
     * with no published version, because it called {@code ApiResponse.success(null, ...)} and
     * the envelope refuses to carry a null payload. The envelope's own message says what it
     * wants — {@code ApiResponse.empty(requestId)} — and the envelope is right: a success with
     * no payload is a shape the contract already defines, and a bank asking "do I have a
     * published config?" deserves that answer rather than a platform fault.
     *
     * <p>The response type is {@code ApiResponse<?>} rather than
     * {@code ApiResponse<ConfigVersion>} because the two cases carry different payloads —
     * the version, or nothing — and a generic that can only hold one of them would have to lie
     * about the other. The serialised JSON is identical in shape to every other success in the
     * platform, so no consumer has to learn a second envelope.
     *
     * @return the published version, or an empty success when there is none
     */
    @GetMapping("/api/v1/client/config-versions/active")
    public ResponseEntity<ApiResponse<?>> activeConfigVersion() {
        ConfigVersion version = configVersionService.activeVersion(currentClientId());
        if (version == null) {
            return ResponseEntity.ok(ApiResponse.empty(CorrelationIdHolder.getOrCreate()));
        }
        return ResponseEntity.ok(ApiResponse.success(version, CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  The tenant admin console — /dashboard/v1/client/**
    // -------------------------------------------------------------------------

    /**
     * Lists the tenant's API keys.
     *
     * <p><strong>NO HASHES AND NO PLAINTEXTS.</strong> The key's record has no field for
     * either, so there is nothing here to leak.
     *
     * @return the keys
     */
    @GetMapping("/dashboard/v1/client/api-keys")
    public ResponseEntity<ApiResponse<ClientResponses.ApiKeyList>> listApiKeys() {
        ClientResponses.ApiKeyList keys = apiKeyService.list(currentClientId());
        return ResponseEntity.ok(ApiResponse.success(keys, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Creates an API key and returns the plaintext ONCE.
     *
     * <p><strong>THIS IS THE TENANT'S BOOTSTRAP.</strong> It is here, behind the staff
     * JWT, because it has to be somewhere a bank can reach BEFORE it has any key. See
     * the class javadoc.
     *
     * @param request the key's label and optional expiry
     * @return the key's metadata and the plaintext
     */
    @PostMapping("/dashboard/v1/client/api-keys")
    public ResponseEntity<ApiResponse<ClientResponses.CreatedApiKey>> createApiKey(
            @Valid @RequestBody ClientRequests.CreateApiKey request) {

        ClientResponses.CreatedApiKey created =
                apiKeyService.generate(currentClientId(), request);

        return ResponseEntity.ok(ApiResponse.success(created, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Rotates an API key.
     *
     * @param keyId   the key to rotate
     * @param request the grace period
     * @return the new key and what happened to the old one
     */
    @PostMapping("/dashboard/v1/client/api-keys/{keyId}/rotate")
    public ResponseEntity<ApiResponse<ClientResponses.RotatedApiKey>> rotateApiKey(
            @PathVariable UUID keyId,
            @Valid @RequestBody ClientRequests.RotateApiKey request) {

        ClientResponses.RotatedApiKey rotated = apiKeyService.rotate(currentClientId(),
                new ClientRequests.RotateApiKey(keyId, request.gracePeriodDays()));

        return ResponseEntity.ok(ApiResponse.success(rotated, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Revokes an API key, immediately.
     *
     * @param keyId the key to revoke
     * @return an empty success
     */
    @DeleteMapping("/dashboard/v1/client/api-keys/{keyId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> revokeApiKey(
            @PathVariable UUID keyId) {

        apiKeyService.revoke(currentClientId(), keyId);

        return ResponseEntity.ok(ApiResponse.empty(CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Reads the tenant's compliance policies and the effective delivery rule.
     *
     * @return the policies, the channel selectors and the effective rule
     */
    @GetMapping("/dashboard/v1/client/compliance-policies")
    public ResponseEntity<ApiResponse<ClientResponses.CompliancePoliciesView>>
            readCompliancePolicies() {

        ClientResponses.CompliancePoliciesView view =
                compliancePolicyService.read(currentClientId());

        return ResponseEntity.ok(ApiResponse.success(view, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Changes the decision-notification switches.
     *
     * <p><strong>THE FLOORS ARE NOT FIELDS IN THE REQUEST, SO THEY CANNOT BE DISABLED
     * FROM HERE.</strong> The request record carries the two switches and nothing else.
     *
     * @param request the two switches
     * @return the policies, the channel selectors and the effective rule
     */
    @PatchMapping("/dashboard/v1/client/compliance-policies")
    public ResponseEntity<ApiResponse<ClientResponses.CompliancePoliciesView>>
            patchCompliancePolicies(
                    @Valid @RequestBody ClientRequests.PatchCompliancePolicies request) {

        ClientResponses.CompliancePoliciesView view =
                compliancePolicyService.patch(currentClientId(), request, currentActorId());

        return ResponseEntity.ok(ApiResponse.success(view, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Lists the tenant's webhook endpoints.
     *
     * @return the endpoints
     */
    @GetMapping("/dashboard/v1/client/webhooks")
    public ResponseEntity<ApiResponse<ClientResponses.WebhookEndpointList>> listWebhooks() {
        ClientResponses.WebhookEndpointList endpoints =
                webhookService.list(currentClientId());
        return ResponseEntity.ok(ApiResponse.success(endpoints, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Creates a webhook endpoint and returns the signing secret ONCE.
     *
     * @param request the URL and the events
     * @return the endpoint's metadata and the plaintext secret
     */
    @PostMapping("/dashboard/v1/client/webhooks")
    public ResponseEntity<ApiResponse<ClientResponses.CreatedWebhookEndpoint>> createWebhook(
            @Valid @RequestBody ClientRequests.CreateWebhookEndpoint request) {

        ClientResponses.CreatedWebhookEndpoint created =
                webhookService.create(currentClientId(), request);

        return ResponseEntity.ok(ApiResponse.success(created, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Reads one webhook endpoint.
     *
     * @param id the endpoint
     * @return the endpoint
     */
    @GetMapping("/dashboard/v1/client/webhooks/{id}")
    public ResponseEntity<ApiResponse<WebhookEndpoint>> readWebhook(@PathVariable UUID id) {
        WebhookEndpoint endpoint = webhookService.read(currentClientId(), id);
        return ResponseEntity.ok(ApiResponse.success(endpoint, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Updates a webhook endpoint.
     *
     * @param id      the endpoint
     * @param request the changes
     * @return the updated endpoint
     */
    @PutMapping("/dashboard/v1/client/webhooks/{id}")
    public ResponseEntity<ApiResponse<WebhookEndpoint>> updateWebhook(
            @PathVariable UUID id,
            @Valid @RequestBody ClientRequests.UpdateWebhookEndpoint request) {

        WebhookEndpoint endpoint = webhookService.update(currentClientId(), id, request);

        return ResponseEntity.ok(ApiResponse.success(endpoint, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Deletes a webhook endpoint.
     *
     * @param id the endpoint
     * @return an empty success
     */
    @DeleteMapping("/dashboard/v1/client/webhooks/{id}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> deleteWebhook(
            @PathVariable UUID id) {

        webhookService.delete(currentClientId(), id);

        return ResponseEntity.ok(ApiResponse.empty(CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The tenant's configuration trail, newest first.
     *
     * @return the entries
     */
    @GetMapping("/dashboard/v1/client/audit-trail")
    public ResponseEntity<ApiResponse<List<ClientAuditService.AuditEntry>>> auditTrail() {
        List<ClientAuditService.AuditEntry> entries =
                auditService.trail(currentClientId(), 200);
        return ResponseEntity.ok(ApiResponse.success(entries, CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * The calling tenant.
     *
     * <p>Read from the principal, which BOTH credential filters set to a
     * {@link TenantIdentity}. The API key filter sets it from the key's tenant; the JWT
     * filter sets it from the token's {@code clientId} claim. Neither is read from the
     * request body or a path parameter, because a tenant must never be something the
     * caller chooses.
     *
     * @return the tenant's identifier
     */
    private UUID currentClientId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            // The security chain refuses a request with no valid credential before it
            // reaches here, so this is only reachable from a test calling the controller
            // directly. Failing loudly is right: a silent null would become a null tenant
            // in a SQL parameter.
            throw new ClientExceptions.Unprocessable("NO_TENANT",
                    "The request carries no tenant identity.",
                    Map.of());
        }

        return identity.clientId();
    }

    /**
     * The calling actor's identifier.
     *
     * <p>Read from the authentication's DETAILS, which the API key filter sets to the key's
     * id and the JWT filter sets to the staff user's id. This is the "who" that lands in
     * the audit trail — and it is the credential that made the call, never a value the
     * caller supplied.
     *
     * @return the actor's identifier, or null when there is none
     */
    private UUID currentActorId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null) {
            return null;
        }

        return authentication.getDetails() instanceof UUID actorId ? actorId : null;
    }
}
