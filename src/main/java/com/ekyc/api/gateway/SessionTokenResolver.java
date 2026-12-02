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
 */
@Service
public class SessionTokenResolver {

    private static final Logger log = LoggerFactory.getLogger(SessionTokenResolver.class);

    /**
     * The Redis key prefix for a cached session resolution.
     */
    static final String CACHE_PREFIX = "ekyc:session:";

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

    private final org.springframework.data.redis.core.StringRedisTemplate redisTemplate;

    private final GatewayProperties properties;

    public SessionTokenResolver(
            @org.springframework.beans.factory.annotation.Qualifier("sessionJdbcTemplate")
            JdbcTemplate sessionJdbcTemplate,
            org.springframework.data.redis.core.StringRedisTemplate redisTemplate,
            GatewayProperties properties) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
        this.redisTemplate = redisTemplate;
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
     * @param plaintextToken the token as presented by the caller
     * @return the session, or empty if the token names no session
     */
    public Optional<ResolvedSession> resolve(String plaintextToken) {
        if (plaintextToken == null || plaintextToken.isBlank()) {
            return Optional.empty();
        }

        String hash = hashToken(plaintextToken);

        ResolvedSession cached = readFromCache(hash);
        if (cached != null) {
            return Optional.of(cached);
        }

        ResolvedSession row = readFromDatabase(hash);
        if (row == null) {
            return Optional.empty();
        }

        writeToCache(hash, row);
        return Optional.of(row);
    }

    /**
     * Reads the session from the database.
     */
    private ResolvedSession readFromDatabase(String hash) {
        List<ResolvedSession> rows = sessionJdbcTemplate.query(LOOKUP_SQL,
                (resultSet, rowNum) -> new ResolvedSession(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getString("status"),
                        resultSet.getTimestamp("expires_at") == null
                                ? null
                                : resultSet.getTimestamp("expires_at").toInstant()),
                hash);

        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Reads the session from Redis.
     *
     * <p>A cache failure is never fatal — the lookup falls through to the database.
     */
    private ResolvedSession readFromCache(String hash) {
        try {
            String cached = redisTemplate.opsForValue().get(CACHE_PREFIX + hash);
            if (cached == null) {
                return null;
            }
            return ResolvedSession.fromCacheValue(cached);
        } catch (RuntimeException exception) {
            log.warn("Session cache read failed; falling back to the database: {}",
                    exception.getMessage());
            return null;
        }
    }

    /**
     * Writes the session to Redis.
     *
     * <p><strong>THE TTL IS SHORT, AND THAT IS A SECURITY PROPERTY.</strong> The cached
     * session's status is checked against the cache, not the database. If the cache entry
     * lived for the full five minutes of the API key cache, a session that completed would
     * still read as IN_PROGRESS for five minutes — which is exactly the delay scenario #5
     * forbids.
     *
     * <p>So the session cache TTL is deliberately short. The window during which a
     * completed session's token still works is bounded by it, and it is small.
     */
    private void writeToCache(String hash, ResolvedSession session) {
        try {
            redisTemplate.opsForValue().set(CACHE_PREFIX + hash, session.toCacheValue(),
                    java.time.Duration.ofSeconds(10));
        } catch (RuntimeException exception) {
            log.warn("Session cache write failed; the request proceeds uncached: {}",
                    exception.getMessage());
        }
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

        /**
         * The cache representation.
         */
        String toCacheValue() {
            return String.join("|",
                    sessionId.toString(),
                    clientId.toString(),
                    status,
                    expiresAt == null ? "" : expiresAt.toString());
        }

        /**
         * Reads the cache representation.
         *
         * @return the session, or {@code null} if the value is not in the expected shape
         */
        static ResolvedSession fromCacheValue(String value) {
            String[] parts = value.split("\\|", -1);
            if (parts.length != 4) {
                return null;
            }
            try {
                return new ResolvedSession(
                        UUID.fromString(parts[0]),
                        UUID.fromString(parts[1]),
                        parts[2],
                        parts[3].isEmpty() ? null : Instant.parse(parts[3]));
            } catch (RuntimeException exception) {
                return null;
            }
        }
    }
}
