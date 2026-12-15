package com.ekyc.api.client;

import com.ekyc.api.client.model.ClientRequests;
import com.ekyc.api.client.model.ClientResponses;
import com.ekyc.api.client.model.WebhookEndpoint;
import com.ekyc.api.session.FieldEncryptionService;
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
 * <p><strong>THE SECRET IS SHOWN ONCE AND THEN STORED ENCRYPTED.</strong> The bank needs
 * the signing secret to verify our signature, so the plaintext has to reach it — exactly
 * once, at creation. After that the platform keeps the secret ENCRYPTED (AES-256-GCM, under
 * the platform master key) and the hash, and can neither show the secret to the caller nor
 * recover it from the hash.
 *
 * <p><strong>WHY IT IS ENCRYPTED AND NOT ONLY HASHED — AND WHY THIS CHANGED.</strong> The
 * original design (V8's header, and this class's own javadoc) said the secret would live
 * "in the secret store" and that the table would hold only a hash. <strong>That secret
 * store was never built.</strong> The design was documented in two places and implemented in
 * neither, and the consequence was that the platform could not reproduce the secret it had
 * given the bank — so the worker signed every tenant's delivery with a single platform-wide
 * default, and the bank rejected every one of them. The secret store is now
 * {@code client.webhook_endpoints.secret_ciphertext}, added by migration V11, and the
 * header that described it now describes something that exists.
 *
 * <p><strong>THE HASH IS SHA-256, AND IT STILL ANSWERS A DIFFERENT QUESTION.</strong> The
 * hash answers "is this the secret the caller presented?", which is a comparison, not an
 * attack. Decision <strong>D61</strong>: the hash must be as strong as the thing it
 * protects, and this hash protects a comparison. The ciphertext answers the other question
 * — "what do we sign with?" — and a dump of the table yields no signing key without the
 * master key.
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
            "verdict.corrected",
            // -------------------------------------------------------------------
            // AND THE THREE NAMES THE WEBHOOK MODULE ACTUALLY PUBLISHES.
            //
            // These were MISSING, and their absence was a real defect, not a
            // tidiness gap: the bank subscribes to the webhook module's events, the
            // webhook module publishes exactly these three, and the API REFUSED to
            // create an endpoint subscribed to any of them.
            //
            // So the platform could not be configured to deliver webhooks AT ALL —
            // the one integration the whole module exists for was impossible to
            // configure, and the refusal was a 422 naming the very events the bank
            // wanted. Found by RUNNING it: the endpoint creation was attempted
            // against the live API and refused.
            //
            // WHY THEY ARE NOT THE PLATFORM'S NAMES. The platform's names describe
            // what happened inside the platform; the webhook module's names describe
            // what the BANK is being told. The bank subscribes to the latter, and
            // the module maps each arriving platform event onto its own name — see
            // the worker's `WebhookEventListener.mapEventType`.
            //
            // WHY `case.corrected` IS HERE AND NOT ONLY `verdict.corrected`. Both
            // are accepted. `verdict.corrected` is the platform's event name (D133),
            // and `case.corrected` is the webhook module's name for the same thing —
            // a bank may have been told either, and refusing one of them would be
            // refusing a name the platform has published.
            // -------------------------------------------------------------------
            "case.submitted",
            "case.decided",
            "case.corrected",
            // -------------------------------------------------------------------
            // AND THE ACCEPTANCE, WHICH IS THE EVENT THE TENANT'S OWN WEBHOOK
            // CONFIGURATION SUBSCRIBES TO.
            //
            // The tenant administrator's configuration page creates an endpoint
            // subscribed to `ekyc.accepted` — so without this name here, the page
            // would save a configuration whose endpoint the API REFUSES to
            // create, and the tenant admin would see a 422 naming the very event
            // their own screen asked for.
            // -------------------------------------------------------------------
            "ekyc.accepted");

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

    /**
     * The encryption service — the secret store's cipher.
     *
     * <p><strong>WHY THE SERVICE ENCRYPTS AND NOT HASHES THE SECRET NOW.</strong> The
     * platform SIGNS each webhook with this secret and the bank VERIFIES with the same
     * secret, so the platform must be able to produce the plaintext again. A hash cannot
     * be signed with. See the class javadoc.
     */
    private final FieldEncryptionService encryption;

    private final SecureRandom random = new SecureRandom();

    public WebhookService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope,
            FieldEncryptionService encryption) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
        this.encryption = encryption;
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

            // THE SECRET IS STORED TWICE — HASHED AND ENCRYPTED — AND THE TWO DO
            // DIFFERENT JOBS.
            //
            // The hash is what the platform compares a PRESENTED secret against. The
            // ciphertext is what the platform SIGNS with, and it is the reason the bank
            // can verify a delivery at all: the bank verifies with the secret it was
            // handed once, and the platform must be able to produce that same secret
            // again.
            //
            // Writing only the hash was the original design, and it made every delivery
            // unverifiable — see the class javadoc.
            clientJdbcTemplate.update("""
                    INSERT INTO client.webhook_endpoints
                        (id, client_id, url, secret_hash, secret_ciphertext, events,
                         status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?::jsonb, 'ACTIVE', ?, ?)
                    """,
                    id,
                    clientId,
                    request.url(),
                    hash(secret),
                    encryption.encrypt(secret),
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
    //  The tenant administrator's single wheel
    // -------------------------------------------------------------------------

    /**
     * Creates an endpoint for the tenant's webhook configuration.
     *
     * <p><strong>THE EVENT LIST IS FIXED, AND IT IS THE ACCEPTANCE.</strong> The tenant
     * administrator's configuration is the acceptance webhook — one thing, subscribed to
     * one event. The general-purpose {@code create(...)} above remains the surface for a
     * tenant who wants the other events.
     *
     * @param clientId the tenant
     * @param url      the endpoint's URL
     * @param events   the events it subscribes to
     * @param secret   the secret to use, or null to have one generated
     * @return the endpoint's id
     */
    public UUID createEndpoint(UUID clientId, String url, List<String> events,
            String secret) {
        validateEvents(events);

        return tenantScope.inScope(clientId, () -> {
            UUID id = UUID.randomUUID();
            String effectiveSecret = secret == null || secret.isBlank()
                    ? generateSecret()
                    : secret;
            Instant now = Instant.now();

            clientJdbcTemplate.update("""
                    INSERT INTO client.webhook_endpoints
                        (id, client_id, url, secret_hash, secret_ciphertext, events,
                         status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?::jsonb, 'ACTIVE', ?, ?)
                    """,
                    id,
                    clientId,
                    url,
                    hash(effectiveSecret),
                    encryption.encrypt(effectiveSecret),
                    toJson(events),
                    java.sql.Timestamp.from(now),
                    java.sql.Timestamp.from(now));

            log.info("A webhook endpoint {} was created for tenant {}", id, clientId);

            return id;
        });
    }

    /**
     * Changes an endpoint's URL.
     *
     * @param clientId   the tenant
     * @param endpointId the endpoint
     * @param url        the new URL
     */
    public void updateEndpointUrl(UUID clientId, UUID endpointId, String url) {
        tenantScope.inScope(clientId, () -> {
            int updated = clientJdbcTemplate.update("""
                    UPDATE client.webhook_endpoints
                    SET url = ?, updated_at = ?
                    WHERE id = ? AND client_id = ?
                    """,
                    url,
                    java.sql.Timestamp.from(Instant.now()),
                    endpointId,
                    clientId);

            if (updated == 0) {
                throw new ClientExceptions.NotFound(
                        "No webhook endpoint with that id exists for this tenant.");
            }
            return null;
        });
    }

    /**
     * Sets an endpoint's secret to a value the tenant chose.
     *
     * <p><strong>THE TENANT'S OWN SECRET IS ACCEPTED, NOT ONLY A GENERATED ONE.</strong> A
     * bank whose security policy requires its secrets to come from its own vault cannot
     * use a value the platform generated. So the tenant may supply one.
     *
     * @param clientId   the tenant
     * @param endpointId the endpoint
     * @param secret     the plaintext secret
     */
    public void setEndpointSecret(UUID clientId, UUID endpointId, String secret) {
        if (secret == null || secret.isBlank()) {
            throw new ClientExceptions.Unprocessable(
                    "client.webhook_secret_required",
                    "A webhook secret must not be blank.",
                    java.util.Map.of());
        }

        tenantScope.inScope(clientId, () -> {
            int updated = clientJdbcTemplate.update("""
                    UPDATE client.webhook_endpoints
                    SET secret_hash = ?, secret_ciphertext = ?, updated_at = ?
                    WHERE id = ? AND client_id = ?
                    """,
                    hash(secret),
                    encryption.encrypt(secret),
                    java.sql.Timestamp.from(Instant.now()),
                    endpointId,
                    clientId);

            if (updated == 0) {
                throw new ClientExceptions.NotFound(
                        "No webhook endpoint with that id exists for this tenant.");
            }
            return null;
        });
    }

    /**
     * Replaces an endpoint's secret with a freshly generated one, and returns it ONCE.
     *
     * <p><strong>THE NEW SECRET IS RETURNED EXACTLY ONCE.</strong> It is encrypted at
     * rest, and every read path returns a mask. So the caller MUST pass it to the bank,
     * and the bank MUST swap its verifier before the next delivery is signed with it.
     *
     * @param clientId   the tenant
     * @param endpointId the endpoint
     * @return the new plaintext secret
     */
    public String rotateEndpointSecret(UUID clientId, UUID endpointId) {
        String secret = generateSecret();

        tenantScope.inScope(clientId, () -> {
            int updated = clientJdbcTemplate.update("""
                    UPDATE client.webhook_endpoints
                    SET secret_hash = ?, secret_ciphertext = ?, updated_at = ?
                    WHERE id = ? AND client_id = ?
                    """,
                    hash(secret),
                    encryption.encrypt(secret),
                    java.sql.Timestamp.from(Instant.now()),
                    endpointId,
                    clientId);

            if (updated == 0) {
                throw new ClientExceptions.NotFound(
                        "No webhook endpoint with that id exists for this tenant.");
            }
            return null;
        });

        log.info("The signing secret of webhook endpoint {} was rotated for tenant {}",
                endpointId, clientId);

        return secret;
    }

    // -------------------------------------------------------------------------
    //  The worker's endpoint lookup
    // -------------------------------------------------------------------------

    /**
     * Reads one endpoint's SIGNING DETAIL for the worker.
     *
     * <p><strong>WHY THIS IS HERE AND NOT IN THE WORKER.</strong> The endpoint
     * configuration lives in the API's {@code client} schema, and the worker holds
     * <strong>no grant</strong> on it — {@code init/02-worker-roles.sql} says so
     * explicitly, and {@link WebhookEndpointSource}'s javadoc says the same thing from
     * the other side. The boundary is the architecture's, not an accident, so the worker
     * reaches this data through a PORT rather than by being given the keys.
     *
     * <p><strong>WHY THE PLAINTEXT COMES BACK AT ALL.</strong> The platform SIGNS each
     * delivery with the endpoint's secret and the bank VERIFIES with the same secret, so
     * the plaintext has to reach the signer. The alternative — a single platform-wide
     * signing secret — is not a design choice, it is the defect this fixes: the bank
     * verifies with the per-endpoint secret it was handed once, so a platform-wide
     * signature is rejected by every bank that actually verifies.
     *
     * <p><strong>AND WHY IT IS SAFE TO SERVE OVER A ROUTE.</strong> The route is under
     * {@code /internal/**}, which {@code GatewayConfiguration.InternalNetworkFilter}
     * already restricts to the platform's own network by the socket's remote address —
     * a signal the caller cannot forge. The bank cannot reach it, and neither can anyone
     * outside the platform's network.
     *
     * <p><strong>AN ENDPOINT WHOSE SECRET CANNOT BE RECOVERED IS AN ERROR, NOT AN EMPTY
     * SECRET.</strong> An endpoint created before migration V11 has no ciphertext — its
     * plaintext was never stored — so there is nothing to sign with. Returning an empty
     * secret would produce a delivery signed with the empty string, and the bank would
     * reject it with a signature error that looks like a bank-side bug. It is reported as
     * absent instead, so the worker records "this endpoint cannot be signed for" and the
     * operator sees the real cause.
     *
     * @param clientId   the tenant
     * @param endpointId the endpoint
     * @return the endpoint's signing detail, or empty when there is no such endpoint or
     *         its secret cannot be recovered
     */
    public java.util.Optional<SigningEndpoint> signingEndpoint(UUID clientId, UUID endpointId) {
        return tenantScope.inScope(clientId, () -> {
            List<SigningEndpoint> found = clientJdbcTemplate.query("""
                    SELECT id, url, secret_ciphertext, events::text, status
                    FROM client.webhook_endpoints
                    WHERE id = ? AND client_id = ?
                    """, (resultSet, rowNum) -> {
                        byte[] ciphertext = resultSet.getBytes("secret_ciphertext");
                        if (ciphertext == null) {
                            return null;
                        }
                        return new SigningEndpoint(
                                resultSet.getObject("id", UUID.class),
                                resultSet.getString("url"),
                                encryption.decrypt(ciphertext),
                                parseEvents(resultSet.getString("events")),
                                resultSet.getString("status"));
                    },
                    endpointId, clientId);

            for (SigningEndpoint endpoint : found) {
                if (endpoint != null) {
                    return java.util.Optional.of(endpoint);
                }
            }
            return java.util.Optional.empty();
        });
    }

    /**
     * Reads every endpoint of a tenant that subscribes to an event.
     *
     * <p><strong>WHY A DISABLED ENDPOINT IS NOT RETURNED.</strong> A DISABLED endpoint
     * exists and is temporarily off. The platform does not call it, and returning it would
     * make the platform call it. The row stays, so the operator can still see that the
     * endpoint existed and when it was turned off.
     *
     * <p><strong>WHY AN EVENT LIST THAT NAMES NOTHING THE PLATFORM PUBLISHES STILL
     * COUNTS.</strong> The API's own event vocabulary and the worker's are different
     * vocabularies — the API knows the platform's eighteen event names, and the webhook
     * module publishes three of its own ({@code case.submitted}, {@code case.decided},
     * {@code case.corrected}). The subscription is matched by NAME against the three the
     * webhook module publishes, and the worker's side does the matching, so this method
     * returns the tenant's ACTIVE endpoints with their event lists intact. Deciding what
     * "subscribed" means belongs to the module that owns the event names, and that is the
     * worker.
     *
     * @param clientId the tenant
     * @return the tenant's active endpoints, with their signing secrets
     */
    public List<SigningEndpoint> signingEndpoints(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            List<SigningEndpoint> endpoints = clientJdbcTemplate.query("""
                    SELECT id, url, secret_ciphertext, events::text, status
                    FROM client.webhook_endpoints
                    WHERE client_id = ? AND status = 'ACTIVE'
                    """, (resultSet, rowNum) -> {
                        byte[] ciphertext = resultSet.getBytes("secret_ciphertext");
                        if (ciphertext == null) {
                            return null;
                        }
                        return new SigningEndpoint(
                                resultSet.getObject("id", UUID.class),
                                resultSet.getString("url"),
                                encryption.decrypt(ciphertext),
                                parseEvents(resultSet.getString("events")),
                                resultSet.getString("status"));
                    },
                    clientId);

            List<SigningEndpoint> present = new java.util.ArrayList<>();
            for (SigningEndpoint endpoint : endpoints) {
                if (endpoint != null) {
                    present.add(endpoint);
                }
            }
            return present;
        });
    }

    /**
     * An endpoint as the signer needs it: the URL, the PLAINTEXT secret, and the events
     * it subscribes to.
     *
     * <p><strong>THE PLAINTEXT IS HERE ON PURPOSE.</strong> This record is what crosses the
     * internal route to the worker, and it is the only shape in the platform that carries
     * a webhook secret in the clear. It is built only by the two methods above, it is
     * served only on the internal route, and it never reaches the bank's API — the bank
     * sees the secret once, at creation, and that is the only time it is shown to anyone
     * who is not the platform.
     *
     * @param endpointId      the endpoint
     * @param url             where to POST
     * @param secret          the plaintext signing secret
     * @param subscribedEvents the event names it subscribes to
     * @param status          the endpoint's status
     */
    public record SigningEndpoint(UUID endpointId,
                                   String url,
                                   String secret,
                                   List<String> subscribedEvents,
                                   String status) {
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
