package com.ekyc.api.gateway;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.contracts.envelope.Environment;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Resolves an API key to the tenant it belongs to.
 *
 * <p><strong>THE KEY IS NEVER STORED IN PLAINTEXT.</strong> The platform holds a SHA-256 hash
 * of the key material, and the plaintext is shown to the bank exactly once — at creation. That
 * is not a convenience: it means a dump of the {@code api_keys} table is a list of hashes and
 * not a list of working credentials. A hash is one-way, so the platform cannot show the key
 * again even if asked.
 *
 * <p><strong>THE HASH IS COMPUTED OVER THE FULL KEY.</strong> The stored {@code key_prefix} is
 * a human-facing label — "which of these six keys is the sandbox one?" — and it is not enough
 * to authenticate. Hashing the prefix would make the prefix a credential, and the prefix is
 * deliberately readable.
 *
 * <p><strong>WHY THE LOOKUP IS CACHED AND WHY THE CACHE IS SHORT-LIVED.</strong> Every
 * authenticated request resolves a key, and resolving it means a database round trip on a
 * row that almost never changes. Redis holds the resolution for five minutes, which takes the
 * database off the hot path without making a revoked key live for long: the cache entry
 * expires, the next request misses, and the database says REVOKED.
 *
 * <p><strong>THE CACHE IS AN ACCELERATOR, NEVER AN AUTHORISATION DECISION.</strong> A cache
 * hit is a <em>candidate</em> resolution, not a trusted one. Every cached value is re-checked
 * against the running environment and against the key's own expiry, so a poisoned or stale
 * cache entry cannot authorise a request the database would refuse.
 *
 * <p><strong>THE ENVIRONMENT CHECK IS THE POINT OF SCENARIO #2.</strong> A key carries the
 * environment it was issued for. A SANDBOX key presented to a PRODUCTION service is refused —
 * not because the key is invalid, but because it belongs to a different world. The same check
 * runs on the cached path, so a cached sandbox resolution cannot slip through either.
 */
@Service
public class ApiKeyResolver {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyResolver.class);

    /**
     * The Redis key prefix for a cached resolution.
     *
     * <p>The prefix names the thing being cached so a future cache in the same Redis instance
     * cannot collide with it, and so an operator can find these keys with {@code KEYS
     * "ekyc:apikey:*"} when investigating.
     */
    static final String CACHE_PREFIX = "ekyc:apikey:";

    /**
     * The lookup — a call to the SECURITY DEFINER function, NOT a query on the table.
     *
     * <p><strong>WHY A FUNCTION AND NOT A SELECT.</strong> The lookup runs BEFORE the tenant
     * is known — the key resolves TO the tenant — so {@code app.client_id} has never been set
     * and the table's RLS policy matches no rows. Querying the table directly returned zero
     * rows for every key, including a valid one, and every request was rejected with 401.
     *
     * <p>The measured proof, on a database with a real key seeded:
     *
     * <pre>
     *   -- no tenant setting:
     *   SELECT count(*) FROM client.api_keys WHERE key_hash = '&lt;the key&gt;';   -- 0
     *   -- with the tenant setting:
     *   BEGIN; SELECT set_config('app.client_id', '&lt;the client&gt;', true);
     *   SELECT count(*) FROM client.api_keys WHERE key_hash = '&lt;the key&gt;';   -- 1
     * </pre>
     *
     * <p>The RLS policy was working perfectly and the authentication was impossible.
     *
     * <p><strong>WHY A FUNCTION AND NOT A BYPASSRLS ROLE.</strong> Every role in this
     * platform is NOSUPERUSER NOBYPASSRLS. A SECURITY DEFINER function owned by the schema
     * owner keeps that rule true while making exactly one pre-tenant-scoped lookup
     * possible, and its blast radius is one function returning four columns about one key.
     */
    private static final String LOOKUP_SQL = """
            SELECT id, client_id, environment, status, expires_at, grace_expires_at
            FROM client.resolve_api_key(?)
            """;

    private final JdbcTemplate clientJdbcTemplate;

    private final StringRedisTemplate redisTemplate;

    private final GatewayProperties properties;

    private final SecurityEventRecorder recorder;

    public ApiKeyResolver(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            StringRedisTemplate redisTemplate,
            GatewayProperties properties,
            SecurityEventRecorder recorder) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.recorder = recorder;
    }

    /**
     * Computes the SHA-256 hash of a plaintext API key.
     *
     * <p>Hex-encoded, lowercase. The encoding must match what the key-creation path writes
     * to the database, and it must be identical on every platform — which is why this is
     * {@link HexFormat} and not {@code String.format("%02x", ...)}, and why the bytes are
     * taken from the UTF-8 encoding of the key rather than the platform default charset.
     *
     * @param plaintextKey the key as presented by the caller
     * @return the lowercase hex SHA-256 of the key
     */
    public static String hashKey(String plaintextKey) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(plaintextKey.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException exception) {
            // SHA-256 is required of every Java platform by the specification. If it is
            // missing, the JVM is broken, and failing loudly is the only honest response.
            throw new IllegalStateException(
                    "SHA-256 is not available in this JVM. Every Java platform must provide it.",
                    exception);
        }
    }

    /**
     * Resolves a plaintext API key to a tenant, WITHOUT recording a refusal.
     *
     * <p><strong>WHY RESOLVING AND AUDITING ARE TWO DIFFERENT THINGS.</strong>
     *
     * <p>Two components resolve the same credential on the same request, and they are
     * asking different questions:
     *
     * <ul>
     *   <li>The {@code RateLimitFilter} asks "WHICH TENANT is this, so I can charge the
     *       request to the right quota?" — and it asks it BEFORE authentication, because the
     *       authentication has not happened yet.</li>
     *   <li>The {@code ApiKeyAuthenticationFilter} asks "MAY this request proceed?" — and
     *       its answer of no is a REFUSAL: the request gets a 401 and stops.</li>
     * </ul>
     *
     * <p>Only the second one is a refusal. The first one's "no" means "I cannot charge
     * this to a tenant", and the request still goes on to be refused properly by the
     * authentication filter. Recording the rate limiter's non-answer as a security event
     * would write TWO rows for one refusal — and the first would be a WORSE row than no row
     * at all, because the rate limiter does not know the path it was asked about.
     *
     * <p><strong>THE MEASURED PROOF, on the live stack.</strong> A PRODUCTION key presented
     * to the SANDBOX service produced:
     *
     * <pre>
     *   ENVIRONMENT_MISMATCH | key_prefix=ekyc_live_bo | path=                        &lt;-- the rate limiter
     *   ENVIRONMENT_MISMATCH | key_prefix=ekyc_live_bo | path=/api/v1/client/config-versions
     * </pre>
     *
     * Two rows, one request, and the first one blank where the second one was complete. An
     * operator reading that trail would have to guess which row was the real refusal — and
     * the answer is "both, and only one of them knows what was attempted".
     *
     * <p>So this method is audit-free by design, and {@link #resolveAndAudit} is the one
     * that records.
     *
     * @param plaintextKey the key as presented by the caller
     * @return the resolution, or empty if the key does not resolve to a usable tenant
     */
    public java.util.Optional<ResolvedKey> resolve(String plaintextKey) {
        return resolve(plaintextKey, null);
    }

    /**
     * Resolves a plaintext API key to a tenant, WITHOUT recording a refusal.
     *
     * @param plaintextKey  the key as presented by the caller
     * @param attemptedPath the path the caller asked for, or null when the caller did not
     *                      say — recorded only when a refusal is also recorded
     * @return the resolution, or empty if the key does not resolve to a usable tenant
     */
    public java.util.Optional<ResolvedKey> resolve(String plaintextKey, String attemptedPath) {
        if (plaintextKey == null || plaintextKey.isBlank()) {
            return java.util.Optional.empty();
        }

        String hash = hashKey(plaintextKey);

        // The cache is consulted first. A hit is still re-validated below — the cache holds
        // the row's values, not the decision to trust them.
        ResolvedKey cached = readFromCache(hash);
        if (cached != null) {
            return validate(cached);
        }

        ResolvedKey row = readFromDatabase(hash);
        if (row == null) {
            return java.util.Optional.empty();
        }

        // Only a RESOLVED row is cached. A row that resolved but then failed validation —
        // wrong environment, expired, revoked — is deliberately NOT cached, so the next
        // attempt re-reads the database and picks up a change immediately. Caching a
        // refusal would hold a revoked key's refusal alive for five minutes after the
        // revocation was lifted.
        java.util.Optional<ResolvedKey> validated = validate(row);
        validated.ifPresent(resolved -> writeToCache(hash, resolved));

        return validated;
    }

    /**
     * Resolves a plaintext API key to a tenant, AND RECORDS THE REFUSAL IF THERE IS ONE.
     *
     * <p><strong>EVERY REFUSAL IS RECORDED, AND THAT IS WHAT MAKES SCENARIO #2
     * OBSERVABLE.</strong> A sandbox key presented to a production service is either a
     * misconfiguration or an attempt, and the two are indistinguishable from the outside.
     * The operator's only way to tell them apart is to see that it happened — so the
     * refusal is written to {@code shared.security_events}, with no tenant, because a
     * cross-environment refusal has no tenant by definition.
     *
     * <p>This is the method the AUTHENTICATION filter uses, because it is the component
     * that actually refuses. The rate limiter uses the audit-free {@link #resolve}.
     *
     * @param plaintextKey   the key as presented by the caller
     * @param attemptedPath  the path the caller asked for
     * @return the resolution, or empty if the key does not resolve to a usable tenant
     */
    public java.util.Optional<ResolvedKey> resolveAndAudit(String plaintextKey,
            String attemptedPath) {

        if (plaintextKey == null || plaintextKey.isBlank()) {
            recorder.record(SecurityEventRecorder.EventType.KEY_MALFORMED, null, null, null,
                    null, CorrelationIdHolder.getOrCreate(), attemptedPath);
            return java.util.Optional.empty();
        }

        String hash = hashKey(plaintextKey);

        // The cache is consulted first. A hit is still re-validated below — the cache holds
        // the row's values, not the decision to trust them.
        ResolvedKey cached = readFromCache(hash);
        if (cached != null) {
            return validateAndAudit(cached, attemptedPath);
        }

        ResolvedKey row = readFromDatabase(hash);
        if (row == null) {
            recorder.record(SecurityEventRecorder.EventType.KEY_UNKNOWN, null, null, null,
                    null, CorrelationIdHolder.getOrCreate(), attemptedPath);
            return java.util.Optional.empty();
        }

        java.util.Optional<ResolvedKey> validated = validateAndAudit(row, attemptedPath);
        validated.ifPresent(resolved -> writeToCache(hash, resolved));

        return validated;
    }

    /**
     * Reads the resolution from the database.
     *
     * @return the row, or {@code null} if no key has that hash
     */
    private ResolvedKey readFromDatabase(String hash) {
        java.util.List<ResolvedKey> rows = clientJdbcTemplate.query(LOOKUP_SQL,
                (resultSet, rowNum) -> new ResolvedKey(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        Environment.valueOf(resultSet.getString("environment")),
                        resultSet.getString("status"),
                        toInstant(resultSet.getTimestamp("expires_at")),
                        toInstant(resultSet.getTimestamp("grace_expires_at"))),
                hash);

        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Reads the resolution from Redis.
     *
     * <p>A cache failure is never fatal. If Redis is down, or the value is not in the shape
     * this code expects, the lookup falls through to the database. The cache is an
     * optimisation; treating it as a dependency would turn a Redis outage into an API
     * outage.
     *
     * @return the cached resolution, or {@code null} on a miss or a cache failure
     */
    private ResolvedKey readFromCache(String hash) {
        try {
            String cached = redisTemplate.opsForValue().get(CACHE_PREFIX + hash);
            if (cached == null) {
                return null;
            }
            return ResolvedKey.fromCacheValue(cached);
        } catch (RuntimeException exception) {
            // A Redis outage must not become an authentication outage. Log it and fall back
            // to the database.
            log.warn("API key cache read failed; falling back to the database: {}",
                    exception.getMessage());
            return null;
        }
    }

    /**
     * Writes the resolution to Redis.
     *
     * <p>Failures are swallowed for the same reason the read failures are: a cache that
     * cannot be written is a slower request, not a failed one.
     */
    private void writeToCache(String hash, ResolvedKey resolved) {
        try {
            redisTemplate.opsForValue().set(CACHE_PREFIX + hash, resolved.toCacheValue(),
                    properties.getApiKeyCacheTtl());
        } catch (RuntimeException exception) {
            log.warn("API key cache write failed; the request proceeds uncached: {}",
                    exception.getMessage());
        }
    }

    /**
     * Evicts one key's cached resolution.
     *
     * <p><strong>WHY THIS EXISTS, AND WHY IT IS NOT OPTIONAL. THE DEFECT WAS FOUND BY
     * RUNNING THE LIVE API.</strong>
     *
     * <p>The cache holds the key's ROW VALUES — its status, its expiry, its grace window.
     * The re-validation on the cached path checks those values, so the cache is safe
     * against a POISONED entry. But it is NOT safe against a STALE one: the values it
     * holds are the values the row had when the entry was written, and nothing tells the
     * cache that the row has since changed.
     *
     * <p>So the sequence below happened, live, on a real database:
     *
     * <ol>
     *   <li>A key is created and used. The resolution is cached — status {@code ACTIVE}.</li>
     *   <li>The key is rotated. Its status becomes {@code EXPIRED} and it is given a
     *       grace window. <strong>THE CACHED ENTRY STILL SAYS {@code ACTIVE}.</strong></li>
     *   <li>The key is revoked, because it was compromised. The database says
     *       {@code REVOKED}. <strong>THE CACHED ENTRY STILL SAYS {@code EXPIRED}.</strong></li>
     *   <li>The compromised key keeps authenticating, for up to the cache's TTL.</li>
     * </ol>
     *
     * <p>And the cached {@code EXPIRED} entry was the worst of the three states, because
     * an {@code EXPIRED} key inside an open grace window is DELIBERATELY valid — that is
     * the whole point of the window. So the stale entry was not merely stale, it was
     * indistinguishable from a legitimately valid key.
     *
     * <p><strong>THE MEASURED PROOF, on the live stack.</strong>
     *
     * <pre>
     *   # the key was revoked in the database:
     *   SELECT status, revoked_at FROM client.api_keys WHERE id = '...' -&gt; REVOKED
     *
     *   # the cached entry still said EXPIRED:
     *   GET ekyc:apikey:&lt;hash&gt; -&gt; 9fcba3a9-...|1111...|SANDBOX|EXPIRED||2026-12-09T...
     *
     *   # the revoked key authenticated:
     *   curl -H "X-API-Key: &lt;the revoked key&gt;" .../api/v1/client/config-versions -&gt; HTTP 200
     *
     *   # after the cache entry was removed:
     *   curl -H "X-API-Key: &lt;the revoked key&gt;" .../api/v1/client/config-versions -&gt; HTTP 401
     * </pre>
     *
     * <p>The database was right the whole time. The cache was what made revocation not
     * immediate, and the task says revocation is immediate.
     *
     * <p><strong>WHY A SHORT TTL IS NOT THE ANSWER.</strong> The cache TTL is five
     * minutes, which bounds the window but does not close it. "Up to five minutes" is not
     * "immediate", and a compromised key is the case where those five minutes are the
     * five minutes that matter.
     *
     * <p><strong>WHY THE EVICTION FAILS LOUDLY-RATHER-THAN-SILENTLY IS NOT AN OPTION
     * HERE.</strong> If Redis is unreachable, the entry cannot be evicted — and then the
     * stale entry survives until its TTL. So the failure is logged at WARN, and the
     * residual exposure is bounded by the TTL. This is the one place where the cache's
     * failure mode is not fully benign, and it is why the TTL is five minutes and not
     * five hours.
     *
     * @param hash the key's SHA-256 hash — the cache key
     */
    public void evict(String hash) {
        if (hash == null || hash.isBlank()) {
            return;
        }
        try {
            redisTemplate.delete(CACHE_PREFIX + hash);
        } catch (RuntimeException exception) {
            // The eviction failed, so the stale entry survives until its TTL. That is
            // worse than a cache miss, so it is logged — but it is not fatal: refusing
            // the revoke would be worse still, because the database has already recorded
            // it and the key would keep working regardless.
            log.warn("API key cache eviction failed; the stale entry survives until its TTL: {}",
                    exception.getMessage());
        }
    }

    /**
     * Decides whether a resolved key may be used RIGHT NOW.
     *
     * <p><strong>FOUR SEPARATE REFUSALS, AND THEY ARE NOT THE SAME REFUSAL.</strong> The
     * caller sees one 401 for all of them, because a caller who can tell "your key is
     * revoked" from "your key does not exist" can enumerate the key space. The operator
     * sees which one it was, because "is this key revoked or did I mistype it?" is the
     * difference between a two-minute fix and an afternoon.
     *
     * <ol>
     *   <li><strong>Wrong environment.</strong> The key's environment must match the running
     *       environment. This is scenario #2, and it is checked FIRST because it is the
     *       cheapest and the most important.</li>
     *   <li><strong>REVOKED.</strong> A revoked key never works again, whatever else is
     *       true.</li>
     *   <li><strong>Past {@code expires_at}.</strong> The key's own hard expiry.</li>
     *   <li><strong>Past {@code grace_expires_at}.</strong> The rotation overlap window has
     *       closed, so the old key no longer works even though it was never explicitly
     *       revoked.</li>
     * </ol>
     *
     * <p><strong>AN EXPIRED KEY WITH AN OPEN GRACE WINDOW STILL WORKS, AND THAT IS THE
     * POINT OF THE WINDOW.</strong> Rotation sets the old key's status to EXPIRED and gives
     * it a grace window — and a key whose status is not ACTIVE used to be refused
     * unconditionally, which meant the grace window was DEAD: the old key stopped working
     * the instant it was rotated, and the whole point of the window — "a deployment that has
     * not yet picked up the new key does not break" — did not happen. The defect was found
     * by RUNNING the client module's integration test, not by reading the resolver.
     *
     * <p>The status check is now: REVOKED is refused outright; EXPIRED is refused only once
     * the grace window has closed. An EXPIRED key with NO grace window is a key whose
     * window has closed already, and it is refused — which is what the sweep in
     * {@code ApiKeyService} leaves behind.
     */
    private java.util.Optional<ResolvedKey> validate(ResolvedKey key) {
        Environment running = properties.getEnvironment();

        if (key.environment() != running) {
            log.info("API key {} was issued for {} but this service serves {}",
                    key.id(), key.environment(), running);
            return java.util.Optional.empty();
        }

        if ("REVOKED".equals(key.status())) {
            log.info("API key {} was revoked", key.id());
            return java.util.Optional.empty();
        }

        if ("EXPIRED".equals(key.status()) && key.graceExpiresAt() == null) {
            // EXPIRED with no window at all — the key was retired by a sweep, or it was
            // expired by something that did not leave an overlap behind.
            log.info("API key {} is expired", key.id());
            return java.util.Optional.empty();
        }

        java.time.Instant now = java.time.Instant.now();

        if (key.expiresAt() != null && key.expiresAt().isBefore(now)) {
            log.info("API key {} expired at {}", key.id(), key.expiresAt());
            return java.util.Optional.empty();
        }

        if (key.graceExpiresAt() != null && key.graceExpiresAt().isBefore(now)) {
            log.info("API key {} is past its rotation grace window, which ended at {}",
                    key.id(), key.graceExpiresAt());
            return java.util.Optional.empty();
        }

        return java.util.Optional.of(key);
    }

    /**
     * Decides whether a resolved key may be used RIGHT NOW, AND RECORDS THE REFUSAL.
     *
     * <p>This is {@link #validate} plus the audit write. The two are separated so that a
     * component which is merely ASKING whether a credential resolves — the rate limiter —
     * does not write a refusal it did not make. See {@link #resolve} for the measured
     * proof of why that distinction matters.
     *
     * @param key           the resolved key
     * @param attemptedPath the path the caller asked for
     * @return the resolution, or empty if the key may not be used
     */
    private java.util.Optional<ResolvedKey> validateAndAudit(ResolvedKey key,
            String attemptedPath) {

        Environment running = properties.getEnvironment();

        if (key.environment() != running) {
            log.info("API key {} was issued for {} but this service serves {}",
                    key.id(), key.environment(), running);
            // THE REFUSAL IS RECORDED, AND THE KEY'S PREFIX IS RECORDED WITH IT.
            //
            // The prefix is the human-facing label — "which of these six keys is the
            // sandbox one?" — so the operator reading the table can tell which key
            // wandered, without the table holding anything credential-shaped.
            recordRefusal(SecurityEventRecorder.EventType.ENVIRONMENT_MISMATCH, key,
                    attemptedPath);
            return java.util.Optional.empty();
        }

        if ("REVOKED".equals(key.status())) {
            log.info("API key {} was revoked", key.id());
            recordRefusal(SecurityEventRecorder.EventType.KEY_REVOKED, key, attemptedPath);
            return java.util.Optional.empty();
        }

        if ("EXPIRED".equals(key.status()) && key.graceExpiresAt() == null) {
            log.info("API key {} is expired", key.id());
            recordRefusal(SecurityEventRecorder.EventType.KEY_EXPIRED, key, attemptedPath);
            return java.util.Optional.empty();
        }

        java.time.Instant now = java.time.Instant.now();

        if (key.expiresAt() != null && key.expiresAt().isBefore(now)) {
            log.info("API key {} expired at {}", key.id(), key.expiresAt());
            recordRefusal(SecurityEventRecorder.EventType.KEY_EXPIRED, key, attemptedPath);
            return java.util.Optional.empty();
        }

        if (key.graceExpiresAt() != null && key.graceExpiresAt().isBefore(now)) {
            log.info("API key {} is past its rotation grace window, which ended at {}",
                    key.id(), key.graceExpiresAt());
            recordRefusal(SecurityEventRecorder.EventType.KEY_GRACE_WINDOW_CLOSED, key,
                    attemptedPath);
            return java.util.Optional.empty();
        }

        return java.util.Optional.of(key);
    }

    /**
     * Records one refusal of a RESOLVED key.
     *
     * <p><strong>THE PREFIX IS READ FROM THE DATABASE, NOT FROM THE KEY MATERIAL.</strong>
     * The resolver holds the hash, not the plaintext — it never sees the key the caller
     * presented in a form it could take a prefix from. So the prefix comes from a second
     * read of the same row.
     *
     * <p><strong>AND A FAILURE TO READ IT DOES NOT PREVENT THE REFUSAL.</strong> The
     * recorder swallows its own failures, and the prefix is a convenience for the
     * operator, not the fact. The event type, the key's id, the two environments and the
     * correlation id are the facts, and every one of them is already in hand.
     *
     * @param eventType     the kind of refusal
     * @param key           the key that was refused
     * @param attemptedPath the path the caller asked for
     */
    private void recordRefusal(SecurityEventRecorder.EventType eventType, ResolvedKey key,
            String attemptedPath) {
        recorder.record(eventType, key.id(), readPrefix(key.id(), key.clientId()),
                key.environment(), key.clientId(), CorrelationIdHolder.getOrCreate(),
                attemptedPath);
    }

    /**
     * Reads a key's human-facing prefix.
     *
     * <p><strong>WHY THIS READS THE PREFIX OUT OF THE CACHE-FREE PATH AND NOT OUT OF
     * THE ROW.</strong> The obvious way to get the prefix is to add it to the
     * {@code resolve_api_key} function's return — but that function is a
     * SECURITY DEFINER function whose whole purpose is to return the minimum the
     * filter needs, and it deliberately does NOT return {@code key_hash} so it cannot be
     * used as an oracle for "which hashes exist". Widening it for the operator's benefit
     * would widen the one pre-tenant-scoped door in the schema.
     *
     * <p><strong>SO THE PREFIX COMES FROM A SECOND READ — AND THAT READ NEEDS THE
     * TENANT.</strong> {@code client.api_keys} is behind
     * {@code client_id = current_setting('app.client_id')}, so a query with no tenant set
     * matches NO ROWS. The refusal happens BEFORE the tenant is established, so the second
     * read would return nothing and the prefix would be null.
     *
     * <p>That is not a hypothetical: it is what the first run of
     * {@code SandboxProductionBoundaryIT} measured — every audit row had
     * {@code keyPrefix=null}, because the read was tenant-scoped and the tenant was not
     * set yet.
     *
     * <p><strong>THE FIX IS TO READ THE PREFIX WITH THE KEY'S OWN TENANT STATED.</strong>
     * The key's {@code client_id} is in hand — it came out of the lookup — so the read
     * can state the tenant it is asking about. The read is still tenant-scoped; it is just
     * scoped to the tenant that OWNS the row, which is the only tenant whose row it may
     * read.
     *
     * @param keyId   the key
     * @param clientId the tenant the key belongs to
     * @return the prefix, or null when it cannot be read
     */
    private String readPrefix(UUID keyId, UUID clientId) {
        if (clientId == null) {
            return null;
        }
        try {
            // THE READ RUNS IN ITS OWN TRANSACTION, WITH THE TENANT STATED.
            //
            // `client.api_keys` is behind `client_id = current_setting('app.client_id')`,
            // and the setting is transaction-scoped (`is_local=true`), so it has to be
            // stated INSIDE a transaction or it evaporates. The tenant being stated is the
            // key's OWN tenant — the only tenant whose row this read may see.
            //
            // The transaction manager is built from the template's own DataSource, so the
            // setting and the read share one connection BY CONSTRUCTION (decision D73).
            java.util.List<String> prefixes = new org.springframework.transaction.support
                    .TransactionTemplate(new org.springframework.jdbc.datasource
                            .DataSourceTransactionManager(
                                    clientJdbcTemplate.getDataSource()))
                    .execute(status -> {
                        clientJdbcTemplate.queryForObject(
                                "SELECT set_config(?, ?, true)", String.class,
                                com.ekyc.api.common.TenantJdbc.CLIENT_ID_SETTING,
                                clientId.toString());
                        return clientJdbcTemplate.query(
                                "SELECT key_prefix FROM client.api_keys WHERE id = ?",
                                (resultSet, rowNum) -> resultSet.getString("key_prefix"),
                                keyId);
                    });
            return prefixes == null || prefixes.isEmpty() ? null : prefixes.get(0);
        } catch (RuntimeException exception) {
            // The prefix is a convenience. The refusal is the fact, and it is already
            // being recorded without it.
            log.warn("The prefix for API key {} could not be read: {}",
                    keyId, exception.getMessage());
            return null;
        }
    }

    private static java.time.Instant toInstant(java.sql.Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    /**
     * A resolved API key.
     *
     * @param id              the key's identifier
     * @param clientId        the tenant the key belongs to
     * @param environment     the environment the key was issued for
     * @param status          ACTIVE, REVOKED or EXPIRED
     * @param expiresAt       the key's hard expiry, or null for no expiry
     * @param graceExpiresAt  the end of the rotation overlap window, or null
     */
    public record ResolvedKey(
            UUID id,
            UUID clientId,
            Environment environment,
            String status,
            java.time.Instant expiresAt,
            java.time.Instant graceExpiresAt) {

        /**
         * The cache representation.
         *
         * <p>A single delimited string rather than a structured format. The value is written
         * and read only by this class, the content is five fields of which four cannot
         * contain the delimiter (UUIDs, an enum name and a status), and a JSON codec here
         * would add a dependency to the gateway for no benefit. The one field that CAN
         * contain a delimiter is an ISO-8601 instant, and ISO-8601 contains no delimiter.
         */
        String toCacheValue() {
            return String.join("|",
                    id.toString(),
                    clientId.toString(),
                    environment.name(),
                    status,
                    expiresAt == null ? "" : expiresAt.toString(),
                    graceExpiresAt == null ? "" : graceExpiresAt.toString());
        }

        /**
         * Reads the cache representation.
         *
         * @return the resolution, or {@code null} if the value is not in the expected shape
         */
        static ResolvedKey fromCacheValue(String value) {
            String[] parts = value.split("\\|", -1);
            if (parts.length != 6) {
                return null;
            }
            try {
                return new ResolvedKey(
                        UUID.fromString(parts[0]),
                        UUID.fromString(parts[1]),
                        Environment.valueOf(parts[2]),
                        parts[3],
                        parts[4].isEmpty() ? null : java.time.Instant.parse(parts[4]),
                        parts[5].isEmpty() ? null : java.time.Instant.parse(parts[5]));
            } catch (RuntimeException exception) {
                // A cache value in an unexpected shape is treated as a miss, not as an
                // error. The next read goes to the database.
                return null;
            }
        }
    }
}
