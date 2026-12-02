package com.ekyc.api.auth;

import com.ekyc.api.gateway.JwtAuthenticationFilter;
import com.ekyc.api.gateway.JwtProperties;
import com.ekyc.api.gateway.JwtSigningKey;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Mints and reads the staff access tokens.
 *
 * <p><strong>THE TOKEN CARRIES EXACTLY THE FIVE CLAIMS THE SPEC NAMES.</strong> {@code sub},
 * {@code email}, {@code roles}, {@code clientId} and {@code tokenVersion} — plus the
 * standard {@code iss}, {@code iat} and {@code exp} that a JWT library adds.
 *
 * <p><strong>WHY {@code tokenVersion} IS THE ONE THAT MATTERS.</strong> A JWT's authority is
 * its signature and its expiry. It says nothing about the state of the thing it names. So a
 * password change — which must invalidate every outstanding access token
 * <em>immediately</em>, not at the token's own expiry — cannot be expressed by the token
 * alone. The version claim is what makes it stop being valid: the token says it was issued
 * for version N, and the stored user says the current version is M, and they differ.
 *
 * <p>The JWT filter (task 4.6) already checks that claim against the stored user, so this
 * service's job is to MINT the claim correctly — and to mint the CURRENT one, so that a
 * freshly issued token is not immediately stale.
 *
 * <p><strong>WHY THE SIGNING KEY COMES FROM CONFIGURATION AND NEVER FROM THE REPOSITORY.</strong>
 * Anyone holding the key can mint a token the platform accepts. A hardcoded key is a key in
 * every clone of the repository, forever, and it cannot be rotated without a code change.
 *
 * <p><strong>WHY HS256 RATHER THAN RS256.</strong> The spec allows either. HS256 is a
 * symmetric algorithm: the same secret signs and verifies, so there is one secret to protect
 * and one secret to rotate. RS256 is asymmetric: a private key signs and a public key
 * verifies, so anything that needs to VERIFY a token can hold only the public key.
 *
 * <p>HS256 is right here because exactly one service both issues and verifies these tokens.
 * If a second service ever needs to verify a staff token, that is the moment to move to
 * RS256 — and the private key then lives only with the issuer.
 *
 * <p><strong>WHY THIS SERVICE DOES NOT PARSE TOKENS.</strong> It mints them. The
 * verification lives in {@link JwtAuthenticationFilter}, and a second verifier would be a
 * second place that could disagree about what a token means.
 */
@Service
public class JwtService {

    private static final Logger log = LoggerFactory.getLogger(JwtService.class);

    private final JwtProperties jwtProperties;

    public JwtService(JwtProperties jwtProperties) {
        this.jwtProperties = jwtProperties;
    }

    /**
     * Mints an access token.
     *
     * @param userId      the user's identifier — the {@code sub} claim
     * @param email       the user's address — the {@code email} claim
     * @param roles       the roles the user holds — the {@code roles} claim
     * @param clientId    the tenant — the {@code clientId} claim
     * @param tokenVersion the user's CURRENT token version — the {@code tokenVersion} claim
     * @param issuedAt    when the token was issued
     * @return the signed JWT
     * @throws IllegalStateException if no signing secret is configured
     */
    public String issueAccessToken(UUID userId, String email, List<String> roles,
            UUID clientId, int tokenVersion, Instant issuedAt) {
        return issueAccessToken(userId, email, roles, clientId, tokenVersion, false, issuedAt);
    }

    /**
     * Mints an access token, carrying the forced-password-change flag.
     *
     * <p><strong>THE FLAG IS A CLAIM BECAUSE THE BACKEND NEEDS IT AS A FACT ABOUT THE
     * TOKEN.</strong> {@link ForcedPasswordChangeFilter} reads it to decide whether to refuse
     * the request. Putting it on the token means the filter needs no database round trip and
     * no tenant setting — it is a pure function of the token the caller presented.
     *
     * <p>And it has to be a CLAIM rather than something the filter looks up, because the
     * filter runs before the tenant exists. The tenant is established by the MVC
     * interceptor, which runs after every servlet filter — so a filter that needed to read
     * {@code must_change_password} from the database would be reading it with no tenant
     * setting, and the RLS policy would return zero rows. It would find "no such user", and
     * conclude "no change required", and let the request through. A security control that
     * fails OPEN because it asked the database the wrong way is worse than no control.
     *
     * @param userId              the user's identifier
     * @param email               the user's address
     * @param roles               the roles the user holds
     * @param clientId            the tenant
     * @param tokenVersion        the user's current token version
     * @param mustChangePassword  whether the user must set their own password
     * @param issuedAt            when the token was issued
     * @return the signed JWT
     */
    public String issueAccessToken(UUID userId, String email, List<String> roles,
            UUID clientId, int tokenVersion, boolean mustChangePassword, Instant issuedAt) {

        if (!jwtProperties.hasSecret()) {
            // Fail LOUDLY. A signing service that returns an unsigned token would mint a
            // credential that nothing could verify — and the verifier would fail CLOSED, so
            // every login would fail with a confusing error instead of an obvious one.
            throw new IllegalStateException(
                    "No JWT signing secret is configured. The auth module cannot issue access "
                            + "tokens without one. Set ekyc.jwt.secret.");
        }

        Instant expiry = issuedAt.plus(jwtProperties.getAccessTokenTtl());

        return Jwts.builder()
                .subject(userId.toString())
                .issuer(jwtProperties.getIssuer())
                .issuedAt(Date.from(issuedAt))
                .expiration(Date.from(expiry))
                .claim(JwtAuthenticationFilter.CLAIM_EMAIL, email)
                .claim(JwtAuthenticationFilter.CLAIM_ROLES, roles)
                .claim(JwtAuthenticationFilter.CLAIM_CLIENT_ID, clientId.toString())
                .claim(JwtAuthenticationFilter.CLAIM_TOKEN_VERSION, tokenVersion)
                .claim(ForcedPasswordChangeFilter.CLAIM_MUST_CHANGE_PASSWORD,
                        mustChangePassword)
                .signWith(signingKey())
                .compact();
    }

    /**
     * The access token's lifetime, in seconds.
     *
     * <p>Returned to the client so the dashboard knows when to refresh — rather than
     * hardcoding 15 minutes in the front end and drifting from the server.
     *
     * @return the lifetime in seconds
     */
    public long accessTokenTtlSeconds() {
        Duration ttl = jwtProperties.getAccessTokenTtl();
        return ttl == null ? 0L : ttl.toSeconds();
    }

    /**
     * The signing key.
     *
     * <p><strong>THE ALGORITHM IS PINNED TO HS256, NOT LEFT TO THE KEY'S LENGTH.</strong>
     *
     * <p>This was found by RUNNING the code, not by reading it. {@code
     * Keys.hmacShaKeyFor(byte[])} picks the algorithm from the secret's LENGTH: 256 bits
     * gives HS256, 384 bits gives HS384, 512 bits gives HS512. So a 48-character secret
     * produced a token whose JOSE header said {@code "alg":"HS384"} — a different algorithm
     * from the one the spec names, chosen by the length of a string nobody thinks of as
     * an algorithm selector.
     *
     * <p>That matters for two reasons. The spec says HS256, and a token whose algorithm
     * depends on the length of the operator's secret is a token whose algorithm the
     * operator does not control. And a longer secret silently upgrading the algorithm is
     * the kind of thing that reads as "it works" right up until the day somebody rotates
     * the secret to a different length and every token in the fleet stops verifying.
     *
     * <p>So the key is built through {@code Jwts.SIG.HS256}, which produces a key bound to
     * HS256 and refuses one too short for it. The refusal is loud and happens at issue
     * time, rather than producing a token signed with something weaker than intended.
     *
     * @return the signing key
     */
    private SecretKey signingKey() {
        return JwtSigningKey.forSecret(jwtProperties.getSecret());
    }

    /**
     * The claims a freshly issued token carries.
     *
     * <p>Used by the module's own tests, and by anything that needs to read a token it just
     * issued. It parses with the same key and the same issuer requirement the filter uses,
     * so a test that asserts on these claims is asserting on what the filter will see.
     *
     * @param token the token
     * @return the claims
     */
    public Claims parse(String token) {
        return Jwts.parser()
                .verifyWith(signingKey())
                .requireIssuer(jwtProperties.getIssuer())
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }
}
