package com.ekyc.api.client.model;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A bank's webhook endpoint — where the platform POSTs, and the events it subscribes to.
 *
 * <p><strong>NO SECRET FIELD, AND THAT IS THE POINT.</strong> The signing secret is shown
 * ONCE, at creation, and stored hashed. This record cannot carry the hash either — a list
 * endpoint that returned hashes would hand a reader everything needed to test a secret
 * offline.
 *
 * @param id        the endpoint's identifier
 * @param clientId  the tenant
 * @param url       where to POST
 * @param events    the event names this endpoint subscribes to
 * @param status    ACTIVE or DISABLED
 * @param createdAt when the endpoint was created
 * @param updatedAt when the endpoint was last changed
 */
public record WebhookEndpoint(
        UUID id,
        UUID clientId,
        String url,
        List<String> events,
        String status,
        Instant createdAt,
        Instant updatedAt) {

    public static final String STATUS_ACTIVE = "ACTIVE";

    public static final String STATUS_DISABLED = "DISABLED";

    public WebhookEndpoint {
        events = events == null ? List.of() : List.copyOf(events);
    }
}
