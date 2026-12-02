package com.ekyc.api.auth.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * What a refresh returns — a new access token, and a rotated refresh token.
 *
 * <p><strong>WHY THE REFRESH RESPONSE CARRIES A NEW REFRESH TOKEN.</strong> The refresh token
 * is rotated on use: presenting one invalidates it and issues a new one. That is the
 * theft-detection property — a stolen token used twice finds a row that is already revoked,
 * and the whole family goes with it. A refresh endpoint that returned ONLY an access token
 * would leave the client holding a token that is already dead, and the client would have to
 * re-login on every refresh.
 *
 * @param accessToken      the new short-lived staff JWT
 * @param refreshToken     the new refresh token — the presented one is now revoked
 * @param expiresInSeconds the access token's lifetime
 * @param roles            the user's current roles
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record TokenResponse(
        String accessToken,
        String refreshToken,
        long expiresInSeconds,
        List<String> roles) {
}
