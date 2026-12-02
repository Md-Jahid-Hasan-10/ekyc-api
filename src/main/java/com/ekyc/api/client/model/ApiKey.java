package com.ekyc.api.client.model;

import com.ekyc.contracts.envelope.Environment;
import java.time.Instant;
import java.util.UUID;

/**
 * An API key — the credential the bank presents on every server-to-server call.
 *
 * <p><strong>THIS RECORD CANNOT CARRY A HASH OR A PLAINTEXT KEY.</strong> That is the whole
 * point of the shape: the list endpoint returns this record, and if it had a {@code keyHash}
 * field then the list endpoint would be leaking hashes to anyone who could call it. The
 * plaintext is not here either — it is shown ONCE, at creation, and never again.
 *
 * <p>What IS here is the {@code keyPrefix}: the recognisable head of the key, which is a
 * human-facing label ("which of these six keys is the sandbox one?") and is deliberately not
 * sufficient to authenticate.
 *
 * @param id              the key's identifier
 * @param clientId        the tenant the key belongs to
 * @param keyPrefix       the recognisable head of the key — a label, not a credential
 * @param environment     the environment the key was ISSUED for
 * @param status          ACTIVE, REVOKED or EXPIRED
 * @param createdAt       when the key was created
 * @param expiresAt       the key's hard expiry, or null for none
 * @param revokedAt       when the key was revoked, or null
 * @param rotatedFrom     the key this one replaced, or null
 * @param graceExpiresAt  the end of the rotation overlap window, or null
 */
public record ApiKey(
        UUID id,
        UUID clientId,
        String keyPrefix,
        Environment environment,
        String status,
        Instant createdAt,
        Instant expiresAt,
        Instant revokedAt,
        UUID rotatedFrom,
        Instant graceExpiresAt) {

    public static final String STATUS_ACTIVE = "ACTIVE";

    public static final String STATUS_REVOKED = "REVOKED";

    public static final String STATUS_EXPIRED = "EXPIRED";

    /**
     * Whether the key authenticates right now.
     *
     * <p><strong>THE GRACE WINDOW IS INCLUDED, AND AN EXPIRED KEY INSIDE IT STILL
     * WORKS.</strong> A key that has been rotated out is still good until its grace window
     * closes — that window exists so a deployment that has not yet picked up the new key
     * does not break. This is the scenario the task names: "a key past its grace window
     * stops working".
     *
     * <p><strong>AND THIS MATCHES {@code ApiKeyResolver}.</strong> The two answers must be
     * the same answer: the resolver decides whether a key authenticates, and this method
     * says whether it would. If this method refused every EXPIRED key while the resolver
     * honoured the window, the record would claim a rotated-out key is dead while the
     * platform was still accepting it — and the operator reading the key list would be
     * told the old key is broken when the deployment has not picked up the new one yet.
     *
     * @param now the current time
     * @return true if the key would authenticate
     */
    public boolean isUsableAt(Instant now) {
        if (STATUS_REVOKED.equals(status)) {
            // A revoked key never works again, whatever else is true.
            return false;
        }
        if (!STATUS_ACTIVE.equals(status)
                && !(STATUS_EXPIRED.equals(status) && graceExpiresAt != null)) {
            // EXPIRED is only survivable inside an OPEN grace window. An EXPIRED key with
            // no window has had its window closed already.
            return false;
        }
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            return false;
        }
        return graceExpiresAt == null || graceExpiresAt.isAfter(now);
    }
}
