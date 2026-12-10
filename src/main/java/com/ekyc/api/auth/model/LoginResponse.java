package com.ekyc.api.auth.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * What a successful login returns.
 *
 * <p><strong>THIS RECORD IS THE REASON THE SPEC SAYS "a dedicated response DTO".</strong>
 *
 * <p>It carries exactly three things: the access token, the refresh token, and whether the
 * user must change their password. It does NOT carry the user, and it does NOT carry the
 * password hash — because a serialised {@link User} would put an Argon2id hash on the wire,
 * and a hash on the wire is a credential on the wire.
 *
 * <p><strong>WHY {@code mustChangePassword} IS IN THE RESPONSE RATHER THAN ONLY IN THE
 * TOKEN.</strong> The dashboard needs to know it must show the change-password page and
 * block every other route. It could read that from a claim on the access token — but the
 * flag is about the SESSION, and the session outlives the token: a user whose 15-minute
 * token expires and is refreshed must still be told to change their password. Putting it on
 * the response makes the contract explicit at the moment it matters, and putting it in the
 * token as well makes it available to a middleware that has only the token.
 *
 * @param accessToken        the short-lived staff JWT
 * @param refreshToken       the long-lived opaque refresh token
 * @param mustChangePassword true when the user must set their own password before doing
 *                            anything else
 * @param expiresInSeconds   the access token's lifetime, so the client knows when to refresh
 * @param roles              the roles the user holds — for the dashboard's own use, not for
 *                            authorisation
 * @param email              the address the session belongs to
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record LoginResponse(
        String accessToken,
        String refreshToken,
        boolean mustChangePassword,
        long expiresInSeconds,
        List<String> roles,
        String email) {
}
