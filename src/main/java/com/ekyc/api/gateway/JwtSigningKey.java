package com.ekyc.api.gateway;

import java.nio.charset.StandardCharsets;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/**
 * The ONE place a JWT signing key is built.
 *
 * <p><strong>WHY THIS EXISTS: THE ALGORITHM WAS BEING CHOSEN BY THE SECRET'S LENGTH.</strong>
 *
 * <p>This was found by RUNNING the code — a unit test asserted the JOSE header said
 * {@code "alg":"HS256"} and got {@code "alg":"HS384"} instead.
 *
 * <p>The cause is {@code io.jsonwebtoken.security.Keys.hmacShaKeyFor(byte[])}, which picks
 * the algorithm from the byte count and nothing else:
 *
 * <pre>
 *   &gt;= 512 bits -&gt; HmacSHA512
 *   &gt;= 384 bits -&gt; HmacSHA384
 *   &gt;= 256 bits -&gt; HmacSHA256
 * </pre>
 *
 * <p>So the algorithm was a function of the length of a string that an operator thinks of
 * as a password, not as an algorithm selector. A 32-character secret signed HS256 and a
 * 48-character secret signed HS384, and nothing anywhere said so.
 *
 * <p><strong>WHY THAT MATTERS.</strong>
 *
 * <ul>
 *   <li>The spec names HS256. A token whose algorithm depends on the length of a secret
 *       is a token whose algorithm the platform does not control.</li>
 *   <li>Rotating the secret to a different length would silently change the algorithm, and
 *       every outstanding token would stop verifying — a rotation that looks like a
 *       rotation and behaves like an outage.</li>
 *   <li>HS384 and HS512 are not weaker, but they are not what was specified, and a
 *       specification that is silently reinterpreted is a specification nobody can rely
 *       on.</li>
 * </ul>
 *
 * <p><strong>WHY A SHARED HELPER RATHER THAN THREE INLINE FIXES.</strong> The issuer
 * ({@code com.ekyc.api.auth.JwtService}), the verifier
 * ({@link JwtAuthenticationFilter}) and the forced-password-change filter all build the
 * key. If each built its own, a future change to one of them would leave the others
 * disagreeing — and the disagreement is invisible: the token is issued with one algorithm
 * and verified with another, so every token is refused, with an error that says "signature
 * invalid" rather than "the key was built differently".
 *
 * <p>So there is one builder, and the three call sites use it.
 */
public final class JwtSigningKey {

    /**
     * The JCA algorithm name for HMAC with SHA-256.
     *
     * <p>This is the name that goes into the {@code SecretKeySpec}, and it is what makes
     * the key HS256 regardless of how long the secret is.
     */
    public static final String HS256_ALGORITHM = "HmacSHA256";

    /**
     * The shortest secret HS256 accepts, in BYTES.
     *
     * <p>HS256's key is 256 bits — 32 bytes. A shorter secret is REFUSED rather than
     * padded or stretched, because accepting it would mean the signature is over less
     * entropy than the algorithm claims, and a reader of the token would have no way to
     * know.
     */
    public static final int MINIMUM_SECRET_BYTES = 32;

    private JwtSigningKey() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * Builds the HS256 signing key from a secret.
     *
     * @param secret the configured secret
     * @return the key, bound to HS256
     * @throws IllegalArgumentException if the secret is null, blank, or too short
     */
    public static SecretKey forSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException(
                    "The JWT signing secret is not configured. Every staff token is signed "
                            + "with it, so there is nothing to verify a token against without "
                            + "one.");
        }

        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);

        if (bytes.length < MINIMUM_SECRET_BYTES) {
            throw new IllegalArgumentException(
                    "The JWT signing secret must be at least " + MINIMUM_SECRET_BYTES
                            + " bytes for HS256. A shorter secret cannot carry 256 bits of "
                            + "key material, and padding it would make the signature weaker "
                            + "than the algorithm claims.");
        }

        // The algorithm name is EXPLICIT. This is the whole point of this class.
        return new SecretKeySpec(bytes, HS256_ALGORITHM);
    }
}
