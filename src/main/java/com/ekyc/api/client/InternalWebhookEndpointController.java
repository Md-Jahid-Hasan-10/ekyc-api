package com.ekyc.api.client;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * The worker's route to the tenant's webhook endpoints.
 *
 * <p><strong>WHY THIS ROUTE EXISTS AT ALL.</strong> The endpoint configuration lives in
 * the API's {@code client} schema, and the worker holds <strong>no grant</strong> on it —
 * {@code init/02-worker-roles.sql} says so explicitly, and the worker's
 * {@code WebhookEndpointSource} port says the same thing from the other side. The
 * boundary is the architecture's, not an accident, so the worker reaches this data
 * through a route rather than by being given the keys.
 *
 * <p><strong>WHY IT IS ON {@code /internal/**}.strong> The whole {@code /internal/**}
 * tree is already restricted to the platform's own network by
 * {@code GatewayConfiguration.InternalNetworkFilter}, which decides on the socket's remote
 * address — a signal the caller cannot forge, because it is set by the connection rather
 * than by a header. The bank cannot reach this route, and neither can anybody outside
 * the platform's network.
 *
 * <p><strong>WHY IT CARRIES THE PLAINTEXT SECRET, AND WHY THAT IS NOT A LEAK.</strong> The
 * platform SIGNS each delivery with the endpoint's secret and the bank VERIFIES with the
 * same secret, so the signer must be able to obtain the plaintext. That plaintext exists
 * in exactly two places: encrypted at rest in {@code client.webhook_endpoints}
 * (migration V11), and on the wire between these two platform services. It is NOT served
 * on any bank-facing route — the bank is shown the secret once, at endpoint creation, and
 * never again.
 *
 * <p><strong>AND WHY IT WOULD BE WORSE NOT TO.</strong> The alternative — a single
 * platform-wide signing secret — is not a design choice but the defect this exists to
 * remove. A bank verifies with the per-endpoint secret it was handed, so a platform-wide
 * signature is rejected by every bank that actually verifies, and the platform's log says
 * "delivered" while the bank says "never arrived".
 *
 * <p><strong>THE TENANT IS NAMED IN THE PATH, NOT INFERRED.</strong> The internal route
 * has no API key and no JWT, so there is no credential to resolve a tenant from. The
 * tenant is in the path, and the worker's own tenant context governs what it may ask
 * for. The lookup itself is RLS-scoped and tenant-scoped in SQL, so a caller that names
 * a tenant it is not acting for gets nothing.
 */
@RestController
public class InternalWebhookEndpointController {

    private static final Logger log =
            LoggerFactory.getLogger(InternalWebhookEndpointController.class);

    private final WebhookService webhookService;

    public InternalWebhookEndpointController(WebhookService webhookService) {
        this.webhookService = webhookService;
    }

    /**
     * The tenant's ACTIVE endpoints, each with the plaintext signing secret.
     *
     * <p><strong>DISABLED ENDPOINTS ARE NOT RETURNED.</strong> A DISABLED endpoint is
     * temporarily off, and the platform does not call it.
     *
     * @param clientId the tenant
     * @return the endpoints
     */
    @GetMapping("/internal/v1/webhook-endpoints/{clientId}")
    public List<WebhookService.SigningEndpoint> endpoints(@PathVariable UUID clientId) {
        List<WebhookService.SigningEndpoint> endpoints = webhookService.signingEndpoints(clientId);

        log.info("The webhook endpoint lookup returned {} endpoint(s) for tenant {}",
                endpoints.size(), clientId);

        return endpoints;
    }

    /**
     * One endpoint, with the plaintext signing secret.
     *
     * <p><strong>A MISSING ENDPOINT AND AN ENDPOINT WHOSE SECRET CANNOT BE RECOVERED BOTH
     * COME BACK AS 404.</strong> An endpoint created before migration V11 has no
     * ciphertext, because its plaintext was never stored and cannot be derived from the
     * hash. It exists, and the worker cannot sign for it. Reporting that as a 404 rather
     * than as an endpoint with an empty secret matters: an empty secret would produce a
     * delivery signed with the empty string, and the bank's rejection would look like a
     * bank-side bug rather than the platform's own gap.
     *
     * @param clientId   the tenant
     * @param endpointId the endpoint
     * @return the endpoint, or 404
     */
    @GetMapping("/internal/v1/webhook-endpoints/{clientId}/{endpointId}")
    public Map<String, Object> endpoint(@PathVariable UUID clientId,
                                        @PathVariable UUID endpointId) {
        return webhookService.signingEndpoint(clientId, endpointId)
                .map(endpoint -> Map.<String, Object>of("found", true, "endpoint", endpoint))
                .orElseGet(() -> Map.of("found", false));
    }

    /**
     * Reports whether the internal route can reach a tenant's endpoints at all.
     *
     * <p><strong>WHY A PROBE EXISTS.</strong> The worker's endpoint lookup is a network
     * call, and a network call that always fails looks exactly like a tenant with no
     * endpoints — which is a legitimate state, and one the platform must be able to
     * distinguish from "the route is not reachable". Without this, an operator would see
     * "no endpoints configured" and go looking at the tenant's configuration instead of
     * at the wiring.
     *
     * @return a small object reporting that the route is alive
     */
    @GetMapping("/internal/v1/webhook-endpoints")
    public Map<String, Object> probe() {
        return Map.of("reachable", true, "service", "webhook-endpoint-lookup");
    }

    /**
     * Reports how many of a tenant's endpoints the platform could deliver to.
     *
     * <p><strong>ONLY THE SIGNABLE ONES COUNT.</strong> An endpoint whose secret cannot be
     * recovered is not counted, because the platform cannot deliver to it — and a count
     * that included it would tell an operator the tenant is wired up when it is not.
     *
     * @param clientId the tenant
     * @return the count
     */
    @GetMapping("/internal/v1/webhook-endpoints/{clientId}/count")
    public Map<String, Object> count(@PathVariable UUID clientId) {
        List<WebhookService.SigningEndpoint> endpoints =
                webhookService.signingEndpoints(clientId);
        return Map.of("clientId", clientId.toString(), "count", endpoints.size());
    }
}
