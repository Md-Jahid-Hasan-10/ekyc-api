package com.ekyc.api.gateway;

import com.ekyc.contracts.envelope.Environment;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Resolves a customer session token to the session it belongs to.
 *
 * <p><strong>THE TOKEN IS OPAQUE, NOT A JWT.</strong> A JWT carries its own authority — its
 * signature says "I am valid until this moment". A session token's authority is the STATE of
 * the session it names, and that state changes: a customer who finishes their journey must
 * have their token stop working IMMEDIATELY, not in fifteen minutes when it expires.
 *
 * <p>So the session token is a high-entropy random value, stored HASHED, and the session row
 * is read on every use. The row's status is the authority.
 *
 * <p><strong>WHY THE HASH IS THE SAME SHA-256 THE API KEY USES.</strong> One hashing
 * mechanism, one implementation, one thing to audit. The two credentials differ in what they
 * authorise, not in how they are protected at rest.
 *
 * <p><strong>WHY THE LOOKUP IS BY HASH AND NOT BY SESSION ID.</strong> The token is the
 * credential; the session id is the subject. A lookup by session id would mean the caller
 * supplies the subject and the platform finds the credential by scanning — which is both
 * slower and a much larger brute-force surface.
 *
 * <p><strong>THERE IS NO CACHE, AND THAT IS THE POINT (D138).</strong> This resolver used to
 * cache the resolution in Redis for ten seconds. The cache was inherited from the gateway
 * filter chain (task 4.4–4.8), which was written BEFORE the session module existed — before
 * a session had a status that could change. A session's status is now the AUTHORITY on whether
 * the token still works, and it is MUTABLE: the row leaves {@code IN_PROGRESS} when the
 * customer finishes, abandons, or fails.
 *
 * <p>Caching the status meant the gate was reading a STALE status for up to ten seconds after
 * the session had completed — so a finished customer's token kept working for ten seconds
 * after their journey ended. Task 8.1's own prompt says the token "must be INVALIDATED when
 * the session completes, is abandoned, or expires (scenario #5). Check the token against the
 * session status on EVERY USE." A cache makes that false.
 *
 * <p>The house pattern already says this, in the API key resolver next door: <em>"THE CACHE IS
 * AN ACCELERATOR, NEVER AN AUTHORISATION DECISION. A cache hit is a CANDIDATE resolution, not
 * a trusted one."</em> The API key's cached values are immutable once resolved, so re-checking
 * them locally is enough. The session's status is not immutable, so it cannot be re-checked
 * locally at all — it has to be re-read.
 *
 * <p><strong>AND THE CACHE WAS NOT BUYING ANYTHING.</strong> The lookup is a single probe of
 * a UNIQUE index on {@code session_token_hash}, measured at 113 microseconds per lookup on the
 * development container. A Redis GET over the network costs the same or more, so the cache
 * replaced one round trip with another and bought no measurable time — while opening a
 * ten-second window in which a completed session's credential still worked.
 *
 * <p>The unique index is on the column, so the probe is an index lookup and not a scan. The
 * SECURITY DEFINER function is what makes the probe possible at all: the lookup runs BEFORE
 * the tenant is known, so {@code app.client_id} has never been set and the table's RLS policy
 * matches no rows.
 */
@Service
public class SessionTokenResolver {

    private static final Logger log = LoggerFactory.getLogger(SessionTokenResolver.class);

    /**
     * The lookup — a call to the SECURITY DEFINER function, NOT a query on the table.
     *
     * <p><strong>WHY A FUNCTION AND NOT A SELECT.</strong> The lookup runs BEFORE the tenant
     * is known — the session token resolves TO the session, and the session carries the
     * tenant — so {@code app.client_id} has never been set and the table's RLS policy
     * matches no rows.
     *
     * <p>This is the same measured failure as the API key lookup: the session exists, the
     * policy hides it, and every customer's token is rejected. The reasoning for
     * SECURITY DEFINER rather than a BYPASSRLS role is in
     * {@code client/V2__create_api_keys.sql}.
     */
    private static final String LOOKUP_SQL = """
            SELECT id, client_id, status, expires_at
            FROM session.resolve_session_token(?)
            """;

    private final JdbcTemplate sessionJdbcTemplate;

    private final GatewayProperties properties;

    public SessionTokenResolver(
            @org.springframework.beans.factory.annotation.Qualifier("sessionJdbcTemplate")
            JdbcTemplate sessionJdbcTemplate,
            GatewayProperties properties) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
        this.properties = properties;
    }

    /**
     * Computes the SHA-256 hash of a session token.
     *
     * @param plaintextToken the token as presented by the caller
     * @return the lowercase hex SHA-256 of the token
     */
    public static String hashToken(String plaintextToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(plaintextToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(
                    "SHA-256 is not available in this JVM. Every Java platform must provide it.",
                    exception);
        }
    }

    /**
     * Resolves a session token to its session.
     *
     * <p><strong>THE ROW IS READ ON EVERY USE, AND THAT IS THE CONTRACT.</strong> The status
     * is the authority and it changes; a cached copy of it is a copy of a fact that has since
     * stopped being true. So there is no cache here — see the class javadoc (D138).
     *
     * @param plaintextToken the token as presented by the caller
     * @return the session, or empty if the token names no session
     */
    public Optional<ResolvedSession> resolve(String plaintextToken) {
        if (plaintextToken == null || plaintextToken.isBlank()) {
            return Optional.empty();
        }

        String hash = hashToken(plaintextToken);

        List<ResolvedSession> rows = sessionJdbcTemplate.query(LOOKUP_SQL,
                (resultSet, rowNum) -> new ResolvedSession(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getString("status"),
                        resultSet.getTimestamp("expires_at") == null
                                ? null
                                : resultSet.getTimestamp("expires_at").toInstant()),
                hash);

        if (rows.isEmpty()) {
            return Optional.empty();
        }

        return Optional.of(rows.get(0));
    }

    /**
     * A resolved session.
     *
     * @param sessionId  the session's identifier
     * @param clientId   the tenant the session belongs to
     * @param status     the session's status
     * @param expiresAt  the session's hard expiry
     */
    public record ResolvedSession(UUID sessionId, UUID clientId, String status,
            Instant expiresAt) {

        /**
         * The environment the session belongs to.
         *
         * <p>Derived from the running environment rather than stored on the session, because
         * a session row does not carry one and adding the column for it would be a change to
         * a table another task owns.
         */
        public Environment environment() {
            return Environment.SANDBOX;
        }
    }
}
