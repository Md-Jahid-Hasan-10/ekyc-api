package com.ekyc.api.client;

import com.ekyc.api.client.model.ClientRequests;
import com.ekyc.api.client.model.ClientResponses;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The tenant administrator's webhook configuration — one per tenant.
 *
 * <p><strong>THE TENANT COMES FROM THE CALLER, NEVER FROM THE REQUEST.</strong> Every
 * method here takes the tenant as an argument, and the caller is the controller, which
 * reads it from the JWT's claim. There is no request field that could name another bank,
 * so there is no field for a caller to get wrong.
 *
 * <p><strong>THE SECRET IS WRITTEN ONCE AND READ NEVER.</strong> The tenant administrator
 * types a secret, or accepts the one the platform generated, and the platform stores it
 * ENCRYPTED (AES-256-GCM) with its SHA-256 hash beside it. What the screen shows
 * afterwards is a MASK — never the secret, never the hash, never the ciphertext. A secret
 * that can be read back is a secret that ends up in a screenshot, and a screenshot of a
 * webhook secret is a signature forgery.
 *
 * <p><strong>AND ROTATION IS AN EXPLICIT ACT, NOT A FIELD UPDATE.</strong> A rotation
 * replaces the secret the platform signs with; the bank has to swap its verifier at the
 * same moment. So rotation is its own method with its own route, and it answers with the
 * new secret ONCE — because after that the platform will not show it again, and the bank
 * needs it exactly once.
 *
 * <p><strong>THE URL IS GUARDED BEFORE IT IS STORED.</strong> See {@link WebhookUrlGuard}:
 * a tenant admin may not point the platform at the cloud metadata service, at localhost,
 * at a private network, or at a name that resolves into one. The guard runs on the way IN,
 * and the worker re-checks on the way OUT — because a name that resolved publicly when
 * the tenant saved it may resolve privately when the delivery is made.
 */
@Service
public class TenantWebhookConfigService {

    private static final Logger log = LoggerFactory.getLogger(TenantWebhookConfigService.class);

    /**
     * The event a tenant's webhook configuration subscribes to.
     *
     * <p><strong>ONE EVENT, AND IT IS THE ACCEPTANCE.</strong> The task this serves asks
     * for a webhook that fires when a Checker accepts an eKYC request. The tenant's
     * configuration is that webhook, so it subscribes to the acceptance event and to
     * nothing else — and the platform's general-purpose
     * {@code client.webhook_endpoints} table remains the surface for a tenant who wants
     * the other events.
     */
    public static final String EVENT_ACCEPTED = "ekyc.accepted";

    /**
     * The masked form of a stored secret.
     *
     * <p>What the screen shows in place of the secret. It is a fixed-shape mask rather
     * than a truncation of the real value: a truncation would leak the real secret's
     * length and its prefix, and a length is a small amount of the brute-force search
     * space.
     */
    public static final String SECRET_MASK = "••••••••";

    /**
     * The configuration row.
     */
    private static final String SELECT_CONFIG_SQL = """
            SELECT client_id, enabled, endpoint_id, last_success_at, last_failure_at,
                   success_count, failure_count, created_at, updated_at
            FROM client.tenant_webhook_config
            WHERE client_id = ?
            """;

    /**
     * The endpoint the configuration points at, with its URL.
     *
     * <p>The URL is read from the ENDPOINT row, because that is where the URL lives — the
     * configuration references it rather than copying it, so the two cannot disagree.
     */
    private static final String SELECT_ENDPOINT_SQL = """
            SELECT id, url, status
            FROM client.webhook_endpoints
            WHERE id = ? AND client_id = ?
            """;

    /**
     * The endpoint the configuration points at, with its encrypted secret.
     *
     * <p>The secret is read HERE and nowhere else. The tenant admin's read path never
     * selects this column.
     */
    private static final String SELECT_ENDPOINT_SECRET_SQL = """
            SELECT secret_ciphertext
            FROM client.webhook_endpoints
            WHERE id = ? AND client_id = ?
            """;

    /**
     * The deliveries the tenant's log shows.
     */
    private static final String SELECT_DELIVERIES_SQL = """
            SELECT id, delivery_id, event_id, event_type, status, attempt_count,
                   last_attempt_at, next_attempt_at, http_status, error, endpoint_url,
                   correlation_id, created_at, updated_at
            FROM shared.webhook_delivery_log
            WHERE client_id = ?
            ORDER BY created_at DESC
            LIMIT ?
            OFFSET ?
            """;

    /**
     * One delivery, for the manual retry.
     */
    private static final String SELECT_DELIVERY_SQL = """
            SELECT id, delivery_id, event_id, event_type, status, attempt_count,
                   last_attempt_at, next_attempt_at, http_status, error, endpoint_url,
                   correlation_id, created_at, updated_at
            FROM shared.webhook_delivery_log
            WHERE id = ? AND client_id = ?
            """;

    /**
     * The summary the configuration screen shows.
     */
    private static final String SELECT_SUMMARY_SQL = """
            SELECT last_success_at, last_failure_at, success_count, failure_count
            FROM client.tenant_webhook_config
            WHERE client_id = ?
            """;

    private final JdbcTemplate clientJdbcTemplate;

    private final JdbcTemplate sharedJdbcTemplate;

    private final ClientTenantScope tenantScope;

    private final com.ekyc.api.common.SharedTenantScope sharedTenantScope;

    private final WebhookService webhookService;

    private final ClientAuditService auditService;

    private final boolean requireHttps;

    public TenantWebhookConfigService(
            @Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            @Qualifier("sharedJdbcTemplate")
            JdbcTemplate sharedJdbcTemplate,
            ClientTenantScope tenantScope,
            com.ekyc.api.common.SharedTenantScope sharedTenantScope,
            WebhookService webhookService,
            ClientAuditService auditService,
            WebhookUrlPolicy policy) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.sharedJdbcTemplate = sharedJdbcTemplate;
        this.tenantScope = tenantScope;
        this.sharedTenantScope = sharedTenantScope;
        this.webhookService = webhookService;
        this.auditService = auditService;
        this.requireHttps = policy.requireHttps();
    }

    // -------------------------------------------------------------------------
    //  Read
    // -------------------------------------------------------------------------

    /**
     * Reads the tenant's webhook configuration.
     *
     * <p><strong>A TENANT WITH NO CONFIGURATION GETS THE DEFAULT, NOT A 404.</strong> Every
     * tenant may configure a webhook, and a tenant that has not done so yet has a
     * configuration that is simply switched off with no URL — which is what the screen
     * shows.
     *
     * @param clientId the tenant
     * @return the configuration
     */
    public ClientResponses.TenantWebhookConfigView read(UUID clientId) {
        return tenantScope.inScope(clientId, () -> buildView(clientId));
    }

    /**
     * Builds the view of the tenant's configuration.
     *
     * @param clientId the tenant
     * @return the view
     */
    private ClientResponses.TenantWebhookConfigView buildView(UUID clientId) {
        List<ConfigRow> rows = clientJdbcTemplate.query(SELECT_CONFIG_SQL,
                (resultSet, rowNum) -> new ConfigRow(
                        resultSet.getBoolean("enabled"),
                        resultSet.getObject("endpoint_id", UUID.class),
                        resultSet.getTimestamp("last_success_at") == null ? null
                                : resultSet.getTimestamp("last_success_at").toInstant(),
                        resultSet.getTimestamp("last_failure_at") == null ? null
                                : resultSet.getTimestamp("last_failure_at").toInstant(),
                        resultSet.getObject("success_count", Integer.class),
                        resultSet.getObject("failure_count", Integer.class)),
                clientId);

        if (rows.isEmpty()) {
            return new ClientResponses.TenantWebhookConfigView(
                    false,
                    null,
                    null,
                    null,
                    false,
                    EVENT_ACCEPTED,
                    null,
                    null,
                    null,
                    null);
        }

        ConfigRow row = rows.get(0);

        String url = null;
        String endpointStatus = null;
        boolean hasSecret = false;

        if (row.endpointId() != null) {
            List<EndpointRow> endpoints = clientJdbcTemplate.query(SELECT_ENDPOINT_SQL,
                    (resultSet, rowNum) -> new EndpointRow(
                            resultSet.getString("url"),
                            resultSet.getString("status")),
                    row.endpointId(), clientId);

            if (!endpoints.isEmpty()) {
                url = endpoints.get(0).url();
                endpointStatus = endpoints.get(0).status();
                hasSecret = hasSecret(row.endpointId(), clientId);
            }
        }

        return new ClientResponses.TenantWebhookConfigView(
                row.enabled(),
                url,
                row.endpointId(),
                endpointStatus,
                hasSecret,
                EVENT_ACCEPTED,
                row.lastSuccess(),
                row.lastFailure(),
                row.successCount(),
                row.failureCount());
    }

    // -------------------------------------------------------------------------
    //  Write
    // -------------------------------------------------------------------------

    /**
     * Saves the tenant's webhook configuration.
     *
     * <p><strong>THE URL IS GUARDED BEFORE ANYTHING IS WRITTEN.</strong> A refused URL
     * writes nothing — not the enable flag, not the endpoint, not the secret. A partial
     * write would leave the tenant switched on with the old URL and the new secret, and
     * the platform would sign with a secret the bank has not been told.
     *
     * <p><strong>AND THE SECRET IS OPTIONAL, AND ITS ABSENCE MEANS "KEEP THE CURRENT
     * ONE".</strong> A tenant administrator who edits the URL and forgets the secret field
     * must not silently rotate the secret — that would break every delivery until the bank
     * swapped its verifier. So the secret is only changed when it is sent, and a change
     * goes through {@link #rotateSecret}, which is the explicit act.
     *
     * @param clientId the tenant
     * @param request  the configuration to save
     * @param actorId  who is saving it
     * @return the saved configuration
     */
    public ClientResponses.TenantWebhookConfigView save(UUID clientId,
            ClientRequests.SaveTenantWebhookConfig request,
            UUID actorId) {

        String url = request.url() == null ? null : request.url().trim();

        // THE GUARD RUNS FIRST, AND A REFUSAL WRITES NOTHING.
        if (url != null && !url.isBlank()) {
            WebhookUrlGuard.check(url, requireHttps, true);
        }

        return tenantScope.inScope(clientId, () -> {
            Instant now = Instant.now();

            String previousUrl = currentUrl(clientId);

            UUID endpointId = resolveEndpoint(clientId, url, request.secret(), now);

            upsertConfig(clientId, request.enabled(), endpointId, now);

            auditService.record(clientId,
                    ClientAuditService.ChangeType.WEBHOOK_CONFIG_CHANGED,
                    previousUrl,
                    "enabled=" + request.enabled() + " url=" + (url == null ? previousUrl : url),
                    actorId);

            log.info("The webhook configuration for tenant {} was saved by {}", clientId,
                    actorId);

            return buildView(clientId);
        });
    }

    /**
     * Rotates the tenant's webhook secret.
     *
     * <p><strong>THE NEW SECRET IS ANSWERED EXACTLY ONCE.</strong> After this call the
     * platform will not show it again — it is encrypted at rest and the read path returns
     * a mask. So the caller MUST pass the returned secret to the bank, and the bank MUST
     * swap its verifier before the next delivery is signed with the new one.
     *
     * <p><strong>AND THE DELIVERYS IN FLIGHT KEEP THE OLD SECRET'S SIGNATURES VALID.</strong>
     * A delivery that was signed with the old secret stays verifiable by the old secret.
     * Rotating does not invalidate what the bank already received.
     *
     * @param clientId the tenant
     * @param actorId  who is rotating it
     * @return the new secret, once
     */
    public ClientResponses.TenantWebhookSecretRotation rotateSecret(UUID clientId, UUID actorId) {
        return tenantScope.inScope(clientId, () -> {
            List<ConfigRow> rows = clientJdbcTemplate.query(SELECT_CONFIG_SQL,
                    (resultSet, rowNum) -> new ConfigRow(
                            resultSet.getBoolean("enabled"),
                            resultSet.getObject("endpoint_id", UUID.class),
                            null, null, null, null),
                    clientId);

            if (rows.isEmpty() || rows.get(0).endpointId() == null) {
                throw new ClientExceptions.Unprocessable(
                        "client.webhook_not_configured",
                        "There is no webhook endpoint to rotate the secret of. Save a "
                                + "webhook endpoint URL first.",
                        java.util.Map.of());
            }

            UUID endpointId = rows.get(0).endpointId();

            String secret = webhookService.rotateEndpointSecret(clientId, endpointId);

            auditService.record(clientId,
                    ClientAuditService.ChangeType.WEBHOOK_SECRET_ROTATED,
                    "A signing secret was configured.",
                    "The tenant's webhook signing secret was rotated.",
                    actorId);

            log.info("The webhook secret for tenant {} was rotated by {}", clientId, actorId);

            return new ClientResponses.TenantWebhookSecretRotation(
                    secret, SECRET_MASK, Instant.now());
        });
    }

    // -------------------------------------------------------------------------
    //  The delivery log
    // -------------------------------------------------------------------------

    /**
     * Reads the tenant's delivery log.
     *
     * <p><strong>THE LOG CARRIES NO PAYLOAD AND NO CUSTOMER DATA.</strong> The payload IS
     * the customer's personal data; a log that listed deliveries and carried their
     * contents would be a second copy of every customer's details, in a table that is
     * read by a screen rather than by a code path that knows what it is doing.
     *
     * @param clientId the tenant
     * @param limit    how many rows
     * @param offset   how many rows to skip
     * @return the deliveries
     */
    public ClientResponses.WebhookDeliveryLog readDeliveries(UUID clientId, int limit, int offset) {
        // THE SHARED POOL'S OWN SCOPE, AND NOT THE CLIENT'S.
        //
        // The delivery log lives in `shared`, and `shared` is a DIFFERENT POOL — so the
        // tenant setting applied on the client pool's connection is invisible to a query
        // that borrows a connection from the shared pool. The shared pool's scope opens
        // its own transaction on its own connection and applies the tenant there.
        //
        // Without it the read returns ZERO rows rather than an error, and the tenant
        // administrator is shown "you have never had a delivery" when they have.
        return sharedTenantScope.inScope(clientId, () -> {
            List<DeliveryRow> rows = sharedJdbcTemplate.query(SELECT_DELIVERIES_SQL,
                    (resultSet, rowNum) -> new DeliveryRow(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getObject("delivery_id", UUID.class),
                            resultSet.getObject("event_id", UUID.class),
                            resultSet.getString("event_type"),
                            resultSet.getString("status"),
                            resultSet.getInt("attempt_count"),
                            resultSet.getTimestamp("last_attempt_at") == null ? null
                                    : resultSet.getTimestamp("last_attempt_at").toInstant(),
                            resultSet.getTimestamp("next_attempt_at") == null ? null
                                    : resultSet.getTimestamp("next_attempt_at").toInstant(),
                            resultSet.getObject("http_status", Integer.class),
                            resultSet.getString("error"),
                            resultSet.getString("endpoint_url"),
                            resultSet.getObject("correlation_id", UUID.class),
                            resultSet.getTimestamp("created_at").toInstant(),
                            resultSet.getTimestamp("updated_at").toInstant()),
                    clientId, limit, offset);

            List<ClientResponses.WebhookDeliveryView> deliveries = rows.stream()
                    .map(TenantWebhookConfigService::toDeliveryView)
                    .toList();

            return new ClientResponses.WebhookDeliveryLog(deliveries, limit, offset);
        });
    }

    /**
     * Reads one delivery, for the manual retry.
     *
     * @param clientId   the tenant
     * @param deliveryId the delivery
     * @return the delivery
     */
    public ClientResponses.WebhookDeliveryView readDelivery(UUID clientId, UUID deliveryId) {
        return sharedTenantScope.inScope(clientId, () -> {
            List<DeliveryRow> rows = sharedJdbcTemplate.query(SELECT_DELIVERY_SQL,
                    (resultSet, rowNum) -> new DeliveryRow(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getObject("delivery_id", UUID.class),
                            resultSet.getObject("event_id", UUID.class),
                            resultSet.getString("event_type"),
                            resultSet.getString("status"),
                            resultSet.getInt("attempt_count"),
                            resultSet.getTimestamp("last_attempt_at") == null ? null
                                    : resultSet.getTimestamp("last_attempt_at").toInstant(),
                            resultSet.getTimestamp("next_attempt_at") == null ? null
                                    : resultSet.getTimestamp("next_attempt_at").toInstant(),
                            resultSet.getObject("http_status", Integer.class),
                            resultSet.getString("error"),
                            resultSet.getString("endpoint_url"),
                            resultSet.getObject("correlation_id", UUID.class),
                            resultSet.getTimestamp("created_at").toInstant(),
                            resultSet.getTimestamp("updated_at").toInstant()),
                    deliveryId, clientId);

            if (rows.isEmpty()) {
                throw new ClientExceptions.NotFound(
                        "No webhook delivery with that id exists for this tenant.");
            }

            return toDeliveryView(rows.get(0));
        });
    }

    /**
     * Marks a failed delivery for an immediate retry.
     *
     * <p><strong>THE RETRY IS A REQUEST TO THE WORKER, NOT AN HTTP CALL FROM THE BROWSER
     * SESSION.</strong> The delivery itself is made by the worker, in the background,
     * from the worker's own credentials. This method only moves the delivery's status
     * back to PENDING and pulls its next attempt forward — the worker picks it up on its
     * next sweep.
     *
     * <p>So the tenant administrator's browser being open is irrelevant to whether the
     * delivery happens. A request that times out, a laptop that sleeps, a tab that is
     * closed — none of them affects a delivery that has been handed to the worker.
     *
     * @param clientId   the tenant
     * @param deliveryId the delivery
     * @param actorId    who is asking for the retry
     * @return the delivery, in its new state
     */
    public ClientResponses.WebhookDeliveryView retry(UUID clientId, UUID deliveryId, UUID actorId) {
        // THE DELIVERY'S OWN STATE LIVES IN `shared`, AND THE AUDIT ROW LIVES IN `client`.
        //
        // So the two halves run in their own scopes: the shared half inside the shared
        // pool's transaction, and the audit half inside the client pool's. Nesting the
        // two would put the shared write inside the client transaction, where the tenant
        // setting is applied to a different connection and the shared write would be
        // refused by the very policy that is meant to protect it.
        ClientResponses.WebhookDeliveryView existing = readDelivery(clientId, deliveryId);

        if ("DELIVERED".equals(existing.status())) {
            throw new ClientExceptions.Unprocessable(
                    "client.webhook_delivery_already_delivered",
                    "That delivery was already accepted by the receiving API, so there "
                            + "is nothing to retry.",
                    java.util.Map.of("status", existing.status()));
        }

        sharedTenantScope.inScope(clientId, () -> {
            sharedJdbcTemplate.update("""
                    UPDATE shared.webhook_delivery_log
                    SET status = 'PENDING',
                        next_attempt_at = now(),
                        error = NULL,
                        updated_at = now()
                    WHERE id = ? AND client_id = ?
                    """, deliveryId, clientId);
            return null;
        });

        tenantScope.inScope(clientId, () -> {
            auditService.record(clientId,
                    ClientAuditService.ChangeType.WEBHOOK_CONFIG_CHANGED,
                    "A webhook delivery was in status " + existing.status() + ".",
                    "A failed webhook delivery was queued for another attempt.",
                    actorId);
            return null;
        });

        log.info("Webhook delivery {} for tenant {} was queued for a manual retry",
                deliveryId, clientId);

        return readDelivery(clientId, deliveryId);
    }

    /**
     * Refreshes the configuration's delivery summary from the mirror.
     *
     * <p><strong>THE SUMMARY IS DERIVED, NOT COUNTED IN PLACE.</strong> The mirror is the
     * record of what happened; the summary on the configuration is what the screen shows
     * at a glance. So the summary is recomputed from the mirror rather than incremented,
     * which means it cannot drift.
     *
     * @param clientId the tenant
     */
    public void refreshSummary(UUID clientId) {
        // THE SUMMARY IS DERIVED FROM THE MIRROR, AND THE MIRROR IS IN `shared`.
        //
        // So the derivation reads on the shared pool — in the shared pool's own scope,
        // because that is where the tenant setting has to be applied for the read to see
        // anything — and the result is then written to the client pool.
        SummaryRow row = sharedTenantScope.inScope(clientId, () -> {
            List<SummaryRow> rows = sharedJdbcTemplate.query("""
                    SELECT
                        MAX(last_attempt_at) FILTER (WHERE status = 'DELIVERED') AS last_success,
                        MAX(last_attempt_at) FILTER (WHERE status = 'FAILED') AS last_failure,
                        count(*) FILTER (WHERE status = 'DELIVERED') AS successes,
                        count(*) FILTER (WHERE status = 'FAILED') AS failures
                    FROM shared.webhook_delivery_log
                    WHERE client_id = ?
                    """, (resultSet, rowNum) -> new SummaryRow(
                            resultSet.getTimestamp("last_success") == null ? null
                                    : resultSet.getTimestamp("last_success").toInstant(),
                            resultSet.getTimestamp("last_failure") == null ? null
                                    : resultSet.getTimestamp("last_failure").toInstant(),
                            resultSet.getLong("successes"),
                            resultSet.getLong("failures")),
                    clientId);

            return rows.isEmpty() ? null : rows.get(0);
        });

        if (row == null) {
            return;
        }

        tenantScope.inScope(clientId, () -> {
            clientJdbcTemplate.update("""
                    UPDATE client.tenant_webhook_config
                    SET last_success_at = ?, last_failure_at = ?,
                        success_count = ?, failure_count = ?, updated_at = now()
                    WHERE client_id = ?
                    """,
                    row.lastSuccess() == null ? null : java.sql.Timestamp.from(row.lastSuccess()),
                    row.lastFailure() == null ? null : java.sql.Timestamp.from(row.lastFailure()),
                    row.successes(),
                    row.failures(),
                    clientId);

            return null;
        });
    }

    // -------------------------------------------------------------------------
    //  Internals
    // -------------------------------------------------------------------------

    /**
     * Resolves the endpoint the configuration points at, creating or updating it.
     *
     * <p><strong>THE ENDPOINT IS THE TENANT'S SINGLE WHEEL, AND IT IS REUSED.</strong>
     * The tenant's configuration points at ONE endpoint, so saving a new URL UPDATES that
     * endpoint rather than creating a second one. A tenant who saved the configuration
     * twice would otherwise end up with two endpoints, two secrets, and two deliveries
     * per acceptance — and the bank would receive the customer's details twice.
     *
     * @param clientId the tenant
     * @param url      the URL, or null to keep the current one
     * @param secret   the secret, or null to keep the current one
     * @param now      the timestamp
     * @return the endpoint's id
     */
    private UUID resolveEndpoint(UUID clientId, String url, String secret, Instant now) {
        List<ConfigRow> configs = clientJdbcTemplate.query(SELECT_CONFIG_SQL,
                (resultSet, rowNum) -> new ConfigRow(
                        resultSet.getBoolean("enabled"),
                        resultSet.getObject("endpoint_id", UUID.class),
                        null, null, null, null),
                clientId);

        UUID existingEndpointId = configs.isEmpty() ? null : configs.get(0).endpointId();

        if (existingEndpointId == null) {
            if (url == null || url.isBlank()) {
                // NOTHING TO POINT AT. The configuration is saved with no endpoint, and
                // the screen reports "enabled but with nowhere to send".
                return null;
            }
            return webhookService.createEndpoint(clientId, url, List.of(EVENT_ACCEPTED),
                    secret);
        }

        if (url != null && !url.isBlank()) {
            webhookService.updateEndpointUrl(clientId, existingEndpointId, url);
        }

        if (secret != null && !secret.isBlank()) {
            webhookService.setEndpointSecret(clientId, existingEndpointId, secret);
        }

        return existingEndpointId;
    }

    /**
     * The URL the tenant's configuration currently points at.
     *
     * <p><strong>THIS IS WHAT THE AUDIT ROW COMPARES AGAINST.</strong> A change of the
     * webhook URL is a change of where every future customer's personal data goes, so
     * the trail has to say what it was before. And it is read from the ENDPOINT row,
     * because that is where the URL lives.
     *
     * @param clientId the tenant
     * @return the current URL, or null when there is none
     */
    private String currentUrl(UUID clientId) {
        List<ConfigRow> configs = clientJdbcTemplate.query(SELECT_CONFIG_SQL,
                (resultSet, rowNum) -> new ConfigRow(
                        resultSet.getBoolean("enabled"),
                        resultSet.getObject("endpoint_id", UUID.class),
                        null, null, null, null),
                clientId);

        if (configs.isEmpty() || configs.get(0).endpointId() == null) {
            return null;
        }

        List<EndpointRow> endpoints = clientJdbcTemplate.query(SELECT_ENDPOINT_SQL,
                (resultSet, rowNum) -> new EndpointRow(
                        resultSet.getString("url"),
                        resultSet.getString("status")),
                configs.get(0).endpointId(), clientId);

        return endpoints.isEmpty() ? null : endpoints.get(0).url();
    }

    /**
     * Writes the configuration row.
     *
     * @param clientId   the tenant
     * @param enabled    whether the webhook is on
     * @param endpointId the endpoint it points at, or null
     * @param now        the timestamp
     */
    private void upsertConfig(UUID clientId, boolean enabled, UUID endpointId, Instant now) {
        clientJdbcTemplate.update("""
                INSERT INTO client.tenant_webhook_config
                    (client_id, enabled, endpoint_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (client_id) DO UPDATE
                SET enabled = EXCLUDED.enabled,
                    endpoint_id = EXCLUDED.endpoint_id,
                    updated_at = EXCLUDED.updated_at
                """,
                clientId,
                enabled,
                endpointId,
                java.sql.Timestamp.from(now),
                java.sql.Timestamp.from(now));
    }

    /**
     * Whether the endpoint has a secret that can be used to sign.
     *
     * @param endpointId the endpoint
     * @param clientId   the tenant
     * @return {@code true} when a secret is stored
     */
    private boolean hasSecret(UUID endpointId, UUID clientId) {
        List<byte[]> rows = clientJdbcTemplate.query(SELECT_ENDPOINT_SECRET_SQL,
                (resultSet, rowNum) -> resultSet.getBytes("secret_ciphertext"),
                endpointId, clientId);

        return !rows.isEmpty() && rows.get(0) != null;
    }

    /**
     * Converts a delivery row into the view the screen shows.
     *
     * @param row the row
     * @return the view
     */
    private static ClientResponses.WebhookDeliveryView toDeliveryView(DeliveryRow row) {
        return new ClientResponses.WebhookDeliveryView(
                row.id(),
                row.eventId(),
                row.eventType(),
                row.status(),
                row.attemptCount(),
                row.lastAttemptAt(),
                row.nextAttemptAt(),
                row.httpStatus(),
                row.error(),
                row.endpointUrl(),
                row.correlationId(),
                row.createdAt(),
                row.updatedAt());
    }

    /**
     * The configuration row.
     *
     * @param enabled      whether the webhook is on
     * @param endpointId   the endpoint it points at
     * @param lastSuccess  when a delivery last succeeded
     * @param lastFailure  when a delivery last failed
     * @param successCount how many succeeded
     * @param failureCount how many failed
     */
    private record ConfigRow(boolean enabled,
                             UUID endpointId,
                             Instant lastSuccess,
                             Instant lastFailure,
                             Integer successCount,
                             Integer failureCount) {
    }

    /**
     * The endpoint row.
     *
     * @param url    the endpoint's URL
     * @param status the endpoint's status
     */
    private record EndpointRow(String url, String status) {
    }

    /**
     * A delivery row.
     *
     * @param id            the log row's id
     * @param deliveryId    the worker's delivery id
     * @param eventId       the platform event's id
     * @param eventType     the event's name
     * @param status        the delivery's status
     * @param attemptCount  how many attempts have been made
     * @param lastAttemptAt when the last attempt was made
     * @param nextAttemptAt when the next attempt is due
     * @param httpStatus    the status the receiving API returned
     * @param error         the error summary
     * @param endpointUrl   where it was sent
     * @param correlationId the trace id
     * @param createdAt     when the row was created
     * @param updatedAt     when the row was last written
     */
    private record DeliveryRow(UUID id,
                               UUID deliveryId,
                               UUID eventId,
                               String eventType,
                               String status,
                               int attemptCount,
                               Instant lastAttemptAt,
                               Instant nextAttemptAt,
                               Integer httpStatus,
                               String error,
                               String endpointUrl,
                               UUID correlationId,
                               Instant createdAt,
                               Instant updatedAt) {
    }

    /**
     * The summary row.
     *
     * @param lastSuccess when a delivery last succeeded
     * @param lastFailure when a delivery last failed
     * @param successes   how many succeeded
     * @param failures    how many failed
     */
    private record SummaryRow(Instant lastSuccess,
                               Instant lastFailure,
                               long successes,
                               long failures) {
    }
}
