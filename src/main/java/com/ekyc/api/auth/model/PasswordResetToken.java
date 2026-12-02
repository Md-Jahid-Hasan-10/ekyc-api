package com.ekyc.api.auth.model;

import java.time.Instant;
import java.util.UUID;

/**
 * A password reset token, as the database holds it.
 *
 * <p><strong>WHY THIS IS A SEPARATE TABLE AND NOT A REFRESH TOKEN WITH A FLAG.</strong>
 *
 * <p>They look alike — a token, a hash, an expiry — and they are genuinely different
 * credentials:
 *
 * <table>
 *   <caption>The two token kinds</caption>
 *   <tr><th></th><th>refresh token</th><th>password reset token</th></tr>
 *   <tr><td>proves</td><td>"I am the holder of a session"</td>
 *       <td>"I can set a new password"</td></tr>
 *   <tr><td>rotated</td><td>yes, on every use</td><td>no — consumed once</td></tr>
 *   <tr><td>value</td><td>a session</td><td>a PASSWORD</td></tr>
 * </table>
 *
 * <p>The third row is the one that matters. A refresh token proves possession of an existing
 * session; a reset token proves the ability to SET A PASSWORD, which is strictly more
 * powerful — it is not bound to the {@code token_version} mechanism at all, because it is how
 * you GET a new {@code token_version}. Sharing a table with a {@code kind} column would mean
 * every read of a refresh token has to exclude the reset kind, and every write has to get it
 * right.
 *
 * <p><strong>WHY THE HASH IS SHA-256 AND NOT ARGON2id — decision D61.</strong> Same as the
 * refresh token: high-entropy random, nothing to guess. And the window is short — minutes,
 * not days — because a reset token is an opportunity, and the shorter the window the less a
 * token found in a mailbox or a log is worth.
 *
 * @param id        the row's identifier
 * @param clientId  the tenant the reset belongs to
 * @param userId    the user whose password is being reset
 * @param tokenHash the SHA-256 of the token — NEVER the token itself
 * @param expiresAt when the token stops being valid
 * @param usedAt    when the token was consumed, or null if it is still usable
 * @param createdAt when the token was issued
 */
public record PasswordResetToken(
        UUID id,
        UUID clientId,
        UUID userId,
        String tokenHash,
        Instant expiresAt,
        Instant usedAt,
        Instant createdAt) {

    /**
     * Whether the token may still be used right now.
     *
     * @param now the current time
     * @return true if the token is neither consumed nor expired
     */
    public boolean isUsableAt(Instant now) {
        return usedAt == null && expiresAt != null && expiresAt.isAfter(now);
    }
}
