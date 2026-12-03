package com.ekyc.api.client;

import com.ekyc.api.client.model.ClientRequests;
import com.ekyc.api.client.model.ClientResponses;
import com.ekyc.api.client.model.WebhookEndpoint;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Webhook endpoints — where the bank wants to be told.
 *
 * <p><strong>THE SECRET IS SHOWN ONCE AND STORED HASHED.</strong> The bank needs the
 * signing secret to verify our signature, so the plaintext has to reach it — exactly once.
 * After that the platform keeps only the hash, and cannot show the secret again. A caller
 * that does not save it has to delete the endpoint and create another.
 *
 * <p><strong>THE HASH IS SHA-256, AND THE REASON IS RECORDED IN V8's HEADER.</strong> This
 * hash is not the security boundary — the boundary is the encrypted secret in the secret
 * store, which is what the platform signs with. The hash here answers "is this the secret
 * the caller presented?", and that question is a comparison, not an attack. Decision
 * <strong>D61</strong>: the hash must be as strong as the thing it protects, and this hash
 * protects a comparison, not the signing key.
 *
 * <p><strong>THE EVENT LIST IS VALIDATED AGAINST THE PLATFORM'S OWN EVENT NAMES.</strong>
 * A typo in an event name would otherwise create an endpoint that is subscribed to
 * something that will never be published — and the tenant would discover it the first time
 * they expected to be told and were not. The known names are the platform's seventeen
 * topics plus {@code verdict.corrected}, and the list is closed so that a name which does
 * not exist cannot be stored.
 */
@Service
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);

    /**
     * The platform's known event names.
     *
     * <p><strong>THE LIST IS CLOSED, AND IT IS THE LIST OF EVENT NAMES — NOT OF TOPICS.</strong>
     * The first seventeen entries are the platform's seventeen Kafka topics, exactly as
     * {@code ekyc-platform-infra/kafka/03-kafka-topics.sh} creates them. An endpoint
     * subscribing to a name that is not here would never fire, and a subscription that never
     * fires is the hardest kind of broken integration to diagnose: the endpoint is ACTIVE,
     * the events list is non-empty, and nothing arrives.
     *
     * <p><strong>AND THE EIGHTEENT IS {@code verdict.corrected}, WHICH IS NOT A TOPIC.</strong>
     * PRD §9.2 rule 7: "A distinct VERDICT_CORRECTED webhook event type is emitted, so the
     * bank can distinguish a first verdict from a correction." The bank subscribes to an
     * EVENT TYPE, and the dispatcher matches on the outbox row's {@code event_type} column —
     * so the correction is its own name even though it travels on the workflow domain's
     * topic.
     *
     * <p><strong>WHY IT IS NOT {@code workflow.verdict_final}.</strong> Because a bank that
     * subscribes to the verdict topic wants to hear about a verdict, and the correction
     * REVERSES one. Subscribing to the topic would put a correction and a first verdict
     * into the same subscription, and the bank would have to look inside the payload to
     * tell them apart — which is exactly what rule 7 says must not be necessary. A bank
     * that wants both subscribes to both names.
     *
     * <p>The list is kept here rather than derived, because the topics are created by a
     * shell script in the infra repo and read at runtime by the API. Reading the broker's
     * topic list would make the API's validation depend on the broker being up AND on the
     * topic having been created — so an endpoint created before the topics exist would be
     * refused for a reason that has nothing to do with the endpoint.
     */
    static final List<String> KNOWN_EVENTS = List.of(
            "audit.event",
            "document.uploaded",
            "document.quality_checked",
            "ocr.completed",
            "face.liveness_completed",
            "face.match_completed",
            "screening.completed",
            "risk.evaluated",
            "notification.sent",
            "webhook.delivery_attempted",
            "webhook.delivery_failed",
            "session.created",
            "session.step_completed",
            "session.submitted",
            "session.abandoned",
            "workflow.application_created",
            "workflow.verdict_final",
            "verdict.corrected");

    /**
     * How many bytes of secret material are generated.
     *
     * <p>32 bytes = 256 bits, the same figure the API key uses. The secret is a shared
     * secret between two systems rather than a value a human types, so random material is
     * the right kind — and it means the bank never has to remember anything.
     */
    private static final int SECRET_BYTES = 32;

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    private final SecureRandom random = new SecureRandom();

    public WebhookService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
    }

    // -------------------------------------------------------------------------
    //  Create
    // -------------------------------------------------------------------------

    /**
     * Creates an endpoint and returns the signing secret ONCE.
     *
     * @param clientId the tenant
     * @param request  the URL and the events
     * @return the endpoint's metadata and the plaintext secret
     */
    public ClientResponses.CreatedWebhookEndpoint create(UUID clientId,
            ClientRequests.CreateWebhookEndpoint request) {

        validateEvents(request.events());

        return tenantScope.inScope(clientId, () -> {
            UUID id = UUID.randomUUID();
            String secret = generateSecret();
            Instant now = Instant.now();

            clientJdbcTemplate.update("""
                    INSERT INTO client.webhook_endpoints
                        (id, client_id, url, secret_hash, events, status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?::jsonb, 'ACTIVE', ?, ?)
                    """,
                    id,
                    clientId,
                    request.url(),
                    hash(secret),
                    toJson(request.events()),
                    java.sql.Timestamp.from(now),
                    java.sql.Timestamp.from(now));

            log.info("Webhook endpoint {} was created for tenant {}", id, clientId);

            WebhookEndpoint endpoint = new WebhookEndpoint(id, clientId, request.url(),
                    request.events(), WebhookEndpoint.STATUS_ACTIVE, now, now);

            return new ClientResponses.CreatedWebhookEndpoint(endpoint, secret);
        });
    }

    // -------------------------------------------------------------------------
    //  Read
    // -------------------------------------------------------------------------

    /**
     * Lists the tenant's endpoints.
     *
     * <p><strong>NO HASHES AND NO SECRETS.</strong> The endpoint's record cannot carry
     * either, so there is nothing for this method to leak even if it wanted to.
     *
     * @param clientId the tenant
     * @return the endpoints
     */
    public ClientResponses.WebhookEndpointList list(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            List<WebhookEndpoint> endpoints = clientJdbcTemplate.query("""
                    SELECT id, client_id, url, events::text, status, created_at, updated_at
                    FROM client.webhook_endpoints
                    WHERE client_id = ?
                    ORDER BY created_at DESC
                    """, (resultSet, rowNum) -> new WebhookEndpoint(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getObject("client_id", UUID.class),
                            resultSet.getString("url"),
                            parseEvents(resultSet.getString("events")),
                            resultSet.getString("status"),
                            resultSet.getTimestamp("created_at").toInstant(),
                            resultSet.getTimestamp("updated_at").toInstant()),
                    clientId);

            return new ClientResponses.WebhookEndpointList(endpoints);
        });
    }

    /**
     * Reads one endpoint.
     *
     * @param clientId the tenant
     * @param id      the endpoint
     * @return the endpoint
     */
    public WebhookEndpoint read(UUID clientId, UUID id) {
        return tenantScope.inScope(clientId, () -> {
            List<WebhookEndpoint> endpoints = clientJdbcTemplate.query("""
                    SELECT id, client_id, url, events::text, status, created_at, updated_at
                    FROM client.webhook_endpoints
                    WHERE id = ? AND client_id = ?
                    """, (resultSet, rowNum) -> new WebhookEndpoint(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getObject("client_id", UUID.class),
                            resultSet.getString("url"),
                            parseEvents(resultSet.getString("events")),
                            resultSet.getString("status"),
                            resultSet.getTimestamp("created_at").toInstant(),
                            resultSet.getTimestamp("updated_at").toInstant()),
                    id, clientId);

            if (endpoints.isEmpty()) {
                throw new ClientExceptions.NotFound(
                        "No webhook endpoint with that id exists for this tenant.");
            }
            return endpoints.get(0);
        });
    }

    // -------------------------------------------------------------------------
    //  Update
    // -------------------------------------------------------------------------

    /**
     * Updates an endpoint.
     *
     * <p><strong>A NULL FIELD MEANS "LEAVE IT ALONE".</strong> The URL, the events and the
     * status are all independently optional, and a caller that wants to disable an endpoint
     * should not have to re-send its URL and event list — re-sending them creates a window
     * in which a concurrent change to the URL is silently overwritten by an older copy.
     *
     * <p><strong>THE SECRET IS NOT ROTATABLE THROUGH THIS PATH.</strong> A new secret means
     * a new signature, and the bank would have to swap its verifier at the same instant —
     * which is a coordinated change across two systems, not a field update. So the secret
     * changes by creating a new endpoint.
     *
     * @param clientId the tenant
     * @param id       the endpoint
     * @param request  the changes
     * @return the updated endpoint
     */
    public WebhookEndpoint update(UUID clientId, UUID id,
            ClientRequests.UpdateWebhookEndpoint request) {

        if (request.events() != null) {
            validateEvents(request.events());
        }

        if (request.status() != null
                && !WebhookEndpoint.STATUS_ACTIVE.equals(request.status())
                && !WebhookEndpoint.STATUS_DISABLED.equals(request.status())) {
            throw new ClientExceptions.Unprocessable("INVALID_WEBHOOK_STATUS",
                    "The webhook status must be ACTIVE or DISABLED.",
                    java.util.Map.of("status", request.status()));
        }

        return tenantScope.inScope(clientId, () -> {
            WebhookEndpoint existing = read(clientId, id);

            String url = request.url() == null ? existing.url() : request.url();
            List<String> events = request.events() == null
                    ? existing.events()
                    : request.events();
            String status = request.status() == null
                    ? existing.status()
                    : request.status();

            // The WHERE clause carries the tenant, so a cross-tenant update matches no row
            // — the database refuses it before the application has to think about it.
            int updated = clientJdbcTemplate.update("""
                    UPDATE client.webhook_endpoints
                    SET url = ?,
                        events = ?::jsonb,
                        status = ?,
                        updated_at = ?
                    WHERE id = ? AND client_id = ?
                    """,
                    url,
                    toJson(events),
                    status,
                    java.sql.Timestamp.from(Instant.now()),
                    id,
                    clientId);

            if (updated == 0) {
                throw new ClientExceptions.NotFound(
                        "No webhook endpoint with that id exists for this tenant.");
            }

            log.info("Webhook endpoint {} was updated for tenant {}", id, clientId);

            return new WebhookEndpoint(existing.id(), existing.clientId(), url, events,
                    status, existing.createdAt(), Instant.now());
        });
    }

    // -------------------------------------------------------------------------
    //  Delete
    // -------------------------------------------------------------------------

    /**
     * Deletes an endpoint.
     *
     * <p><strong>DELETING IS ALLOWED, AND IT IS THE RIGHT BEHAVIOUR HERE.</strong> A webhook
     * endpoint is a configuration the tenant owns, not a record of something that happened —
     * there is nothing to audit about a URL the tenant chose not to be called at. The
     * opposite case is a published config version: deleting that would destroy the record of
     * what a customer was verified under. The two are different things and the platform
     * treats them differently.
     *
     * @param clientId the tenant
     * @param id       the endpoint
     */
    public void delete(UUID clientId, UUID id) {
        tenantScope.inScope(clientId, () -> {
            int deleted = clientJdbcTemplate.update("""
                    DELETE FROM client.webhook_endpoints
                    WHERE id = ? AND client_id = ?
                    """, id, clientId);

            if (deleted == 0) {
                throw new ClientExceptions.NotFound(
                        "No webhook endpoint with that id exists for this tenant.");
            }

            log.info("Webhook endpoint {} was deleted for tenant {}", id, clientId);
            return null;
        });
    }

    // -------------------------------------------------------------------------
    //  Internals
    // -------------------------------------------------------------------------

    /**
     * Checks the event list against the platform's known event names.
     *
     * <p><strong>THE ERROR NAMES THE UNKNOWN EVENTS, ALL OF THEM.</strong> A tenant
     * subscribing to a list of four names with one typo should learn about the typo in one
     * round trip, not one per attempt.
     *
     * @param events the requested events
     * @throws ClientExceptions.Unprocessable if any event is not a known name
     */
    private void validateEvents(List<String> events) {
        Set<String> unknown = new LinkedHashSet<>();

        for (String event : events) {
            if (!KNOWN_EVENTS.contains(event)) {
                unknown.add(event);
            }
        }

        if (unknown.isEmpty()) {
            return;
        }

        throw new ClientExceptions.Unprocessable("UNKNOWN_WEBHOOK_EVENT",
                "These are not known event names: " + String.join(", ", unknown),
                java.util.Map.of(
                        "unknownEvents", unknown,
                        "knownEvents", KNOWN_EVENTS));
    }

    /**
     * Generates the signing secret.
     *
     * <p>Base64url, unpadded — the same alphabet the API key uses, for the same reason: the
     * secret travels in a header and in a JSON body, and the URL-safe alphabet needs no
     * escaping in either.
     *
     * @return the plaintext secret
     */
    private String generateSecret() {
        byte[] bytes = new byte[SECRET_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Hashes the secret.
     *
     * <p>The same SHA-256 the API key uses, for the same reason: this is a high-entropy
     * random value, and the comparison is an equality check against a stored hash rather
     * than a guess. See V8's header and decision <strong>D61</strong>.
     *
     * @param secret the plaintext
     * @return the hash, hex-encoded
     */
    private String hash(String secret) {
        return com.ekyc.api.gateway.ApiKeyResolver.hashKey(secret);
    }

    /**
     * Serialises the event list for the jsonb column.
     *
     * @param events the events
     * @return the JSON text
     */
    private String toJson(List<String> events) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(events);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException(
                    "The event list could not be serialised. It came from a validated "
                            + "list of strings, so this is a defect, not bad input.", exception);
        }
    }

    /**
     * Parses the event list back from the jsonb column.
     *
     * @param json the JSON text
     * @return the events
     */
    private List<String> parseEvents(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json,
                            new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {
                            });
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException(
                    "The stored event list could not be parsed. It was written by this "
                            + "service, so this is a defect, not bad data.", exception);
        }
    }
}
