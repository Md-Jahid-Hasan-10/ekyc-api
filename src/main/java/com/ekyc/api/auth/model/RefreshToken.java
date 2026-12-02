package com.ekyc.api.auth.model;

import java.time.Instant;
import java.util.UUID;

/**
 * A refresh token, as the database holds it.
 *
 * <p><strong>ONLY THE HASH IS EVER STORED, AND THIS RECORD NEVER CARRIES THE TOKEN.</strong>
 *
 * <p>The plaintext token exists exactly once, in the response to the login or refresh call
 * that issued it. The database holds {@code tokenHash}, and a dump of
 * {@code auth.refresh_tokens} is a list of hashes and not a list of working credentials.
 *
 * <p><strong>WHY SHA-256 AND NOT ARGON2id — decision D61.</strong> Argon2id exists to make
 * GUESSING expensive, and a refresh token is 256 bits of randomness: there is nothing to
 * guess. Argon2id on it would add ~264ms of CPU to every single refresh for no security gain,
 * and would turn a single indexed equality read into a deliberately slow one — a
 * denial-of-service lever aimed at the login path, which is the one endpoint an attacker
 * aims at. SHA-256 of a random token is not a weakening: an attacker who has the table also
 * has the token-space, and a 256-bit space cannot be searched.
 *
 * <p>A password gets Argon2id. A token gets SHA-256. They are different secrets with
 * different properties, and the reason is the same in both directions.
 *
 * @param id        the row's identifier
 * @param clientId  the tenant the token belongs to
 * @param userId    the user the token refreshes for
 * @param tokenHash the SHA-256 of the token — NEVER the token itself
 * @param expiresAt when the token stops being valid
 * @param revokedAt when the token was revoked, or null if it is still valid
 * @param createdAt when the token was issued
 */
public record RefreshToken(
        UUID id,
        UUID clientId,
        UUID userId,
        String tokenHash,
        Instant expiresAt,
        Instant revokedAt,
        Instant createdAt) {

    /**
     * Whether the token may still be used right now.
     *
     * @param now the current time
     * @return true if the token is neither revoked nor expired
     */
    public boolean isUsableAt(Instant now) {
        return revokedAt == null && expiresAt != null && expiresAt.isAfter(now);
    }
}
