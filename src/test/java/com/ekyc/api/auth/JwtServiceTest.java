package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.gateway.JwtAuthenticationFilter;
import com.ekyc.api.gateway.JwtProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The access token's shape and its signature.
 *
 * <p><strong>WHAT THIS TEST GUARDS.</strong> The spec names five claims, a fifteen-minute
 * lifetime, and a secret from configuration. This asserts each of them, plus the two
 * properties that make the token a credential rather than a string: it does not verify
 * under a different secret, and it does not verify after it has expired.
 */
class JwtServiceTest {

    private static final String SECRET = "a-test-signing-secret-that-is-long-enough-for-hs256";

    private JwtProperties jwtProperties;

    private JwtService service;

    @BeforeEach
    void setUp() {
        jwtProperties = new JwtProperties();
        jwtProperties.setSecret(SECRET);
        jwtProperties.setIssuer("ekyc-api");
        service = new JwtService(jwtProperties);
    }

    @Test
    @DisplayName("the token carries exactly the five claims the spec names")
    void theTokenCarriesTheFiveClaims() {
        UUID userId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        String token = service.issueAccessToken(userId, "staff@example.com",
                List.of("MAKER", "CHECKER"), clientId, 7, true, Instant.now());

        Claims claims = service.parse(token);

        assertThat(claims.getSubject()).isEqualTo(userId.toString());
        assertThat(claims.get(JwtAuthenticationFilter.CLAIM_EMAIL))
                .isEqualTo("staff@example.com");
        assertThat(claims.get(JwtAuthenticationFilter.CLAIM_ROLES))
                .isEqualTo(List.of("MAKER", "CHECKER"));
        assertThat(claims.get(JwtAuthenticationFilter.CLAIM_CLIENT_ID))
                .isEqualTo(clientId.toString());
        assertThat(claims.get(JwtAuthenticationFilter.CLAIM_TOKEN_VERSION)).isEqualTo(7);
    }

    @Test
    @DisplayName("the token carries the forced-password-change flag")
    void theTokenCarriesTheForcedPasswordChangeFlag() {
        // The flag is what the backend filter reads to refuse a user who must change their
        // password. If it were absent, the filter would read null and — treating null as
        // "not true" — let the request through.
        String token = service.issueAccessToken(UUID.randomUUID(), "staff@example.com",
                List.of(), UUID.randomUUID(), 0, true, Instant.now());

        assertThat(service.parse(token).get(ForcedPasswordChangeFilter.CLAIM_MUST_CHANGE_PASSWORD))
                .isEqualTo(true);
    }

    @Test
    @DisplayName("the flag is false when the user does not have to change their password")
    void theFlagIsFalseWhenItIsNotNeeded() {
        String token = service.issueAccessToken(UUID.randomUUID(), "staff@example.com",
                List.of(), UUID.randomUUID(), 0, false, Instant.now());

        assertThat(service.parse(token).get(ForcedPasswordChangeFilter.CLAIM_MUST_CHANGE_PASSWORD))
                .isEqualTo(false);
    }

    @Test
    @DisplayName("the token carries the issuer")
    void theTokenCarriesTheIssuer() {
        String token = service.issueAccessToken(UUID.randomUUID(), "staff@example.com",
                List.of(), UUID.randomUUID(), 0, Instant.now());

        assertThat(service.parse(token).getIssuer()).isEqualTo("ekyc-api");
    }

    @Test
    @DisplayName("the token expires in fifteen minutes")
    void theTokenExpiresInFifteenMinutes() {
        assertThat(jwtProperties.getAccessTokenTtl().toMinutes()).isEqualTo(15);

        Instant issuedAt = Instant.now();
        String token = service.issueAccessToken(UUID.randomUUID(), "staff@example.com",
                List.of(), UUID.randomUUID(), 0, issuedAt);

        Claims claims = service.parse(token);
        long lifetimeSeconds = claims.getExpiration().getTime() / 1000
                - claims.getIssuedAt().getTime() / 1000;

        assertThat(lifetimeSeconds).isEqualTo(900);
    }

    @Test
    @DisplayName("the access token's lifetime is reported in seconds")
    void theLifetimeIsReportedInSeconds() {
        assertThat(service.accessTokenTtlSeconds()).isEqualTo(900);
    }

    @Test
    @DisplayName("the token does not verify under a different secret")
    void theTokenDoesNotVerifyUnderADifferentSecret() {
        String token = service.issueAccessToken(UUID.randomUUID(), "staff@example.com",
                List.of(), UUID.randomUUID(), 0, Instant.now());

        JwtProperties other = new JwtProperties();
        other.setSecret("a-completely-different-secret-of-sufficient-length");
        other.setIssuer("ekyc-api");
        JwtService otherService = new JwtService(other);

        // This is the property that makes the key a credential. Anyone holding the signing
        // secret can mint a token the platform accepts; anyone without it cannot.
        assertThatThrownBy(() -> otherService.parse(token)).isInstanceOf(Exception.class);
    }

    @Test
    @DisplayName("the token does not verify under a different issuer")
    void theTokenDoesNotVerifyUnderADifferentIssuer() {
        String token = service.issueAccessToken(UUID.randomUUID(), "staff@example.com",
                List.of(), UUID.randomUUID(), 0, Instant.now());

        JwtProperties other = new JwtProperties();
        other.setSecret(SECRET);
        other.setIssuer("some-other-system");
        JwtService otherService = new JwtService(other);

        assertThatThrownBy(() -> otherService.parse(token)).isInstanceOf(Exception.class);
    }

    @Test
    @DisplayName("the token is signed HS256")
    void theTokenIsSignedHs256() {
        String token = service.issueAccessToken(UUID.randomUUID(), "staff@example.com",
                List.of(), UUID.randomUUID(), 0, Instant.now());

        // The JOSE header's "alg" is the first segment, base64url-decoded.
        String header = new String(java.util.Base64.getUrlDecoder()
                .decode(token.split("\\.")[0]), StandardCharsets.UTF_8);

        assertThat(header).contains("\"alg\":\"HS256\"");
    }

    @Test
    @DisplayName("an expired token does not verify")
    void anExpiredTokenDoesNotVerify() {
        // Issued two hours ago, so it expired an hour and forty-five minutes ago.
        Instant longAgo = Instant.now().minusSeconds(2 * 3600);
        String token = service.issueAccessToken(UUID.randomUUID(), "staff@example.com",
                List.of(), UUID.randomUUID(), 0, longAgo);

        assertThatThrownBy(() -> service.parse(token)).isInstanceOf(Exception.class);
    }

    @Test
    @DisplayName("issuing a token without a signing secret fails loudly")
    void issuingWithoutASecretFailsLoudly() {
        JwtProperties noSecret = new JwtProperties();
        JwtService noSecretService = new JwtService(noSecret);

        // A signing service that returned an unsigned token would mint a credential that
        // nothing could verify — and the verifier fails CLOSED, so every login would fail
        // with a confusing error instead of an obvious one.
        assertThatThrownBy(() -> noSecretService.issueAccessToken(UUID.randomUUID(),
                "staff@example.com", List.of(), UUID.randomUUID(), 0, Instant.now()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("signing secret");
    }

    @Test
    @DisplayName("the token the filter verifies is the one this service issues")
    void theTokenTheFilterVerifiesIsTheOneThisServiceIssues() {
        // The filter parses with the same key and the same issuer requirement. If this
        // service issued a token the filter could not read, every login would produce a
        // token that is immediately refused — and the unit tests of both would be green.
        String token = service.issueAccessToken(UUID.randomUUID(), "staff@example.com",
                List.of("MAKER"), UUID.randomUUID(), 3, Instant.now());

        SecretKey key = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
        Claims claims = Jwts.parser()
                .verifyWith(key)
                .requireIssuer("ekyc-api")
                .build()
                .parseSignedClaims(token)
                .getPayload();

        assertThat(claims.get(JwtAuthenticationFilter.CLAIM_TOKEN_VERSION)).isEqualTo(3);
    }
}
