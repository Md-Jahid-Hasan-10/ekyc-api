package com.ekyc.api.client;

import com.ekyc.api.client.model.ApiKey;
import com.ekyc.api.client.model.ClientRequests;
import com.ekyc.api.client.model.ClientResponses;
import com.ekyc.api.gateway.ApiKeyResolver;
import com.ekyc.contracts.envelope.Environment;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The API key lifecycle — generate, list, rotate, revoke.
 *
 * <p><strong>THE PLAINTEXT KEY IS SHOWN ONCE, AND THE PLATFORM CANNOT SHOW IT AGAIN.</strong>
 * Only the SHA-256 hash is stored. SHA-256 is one-way, so there is no second copy to
 * reveal: a caller that does not save the key at creation has to rotate.
 *
 * <p><strong>WHY THE HASH IS SHA-256 AND NOT ARGON2id, GIVEN THAT A KEY IS A SECRET.</strong>
 * Decision <strong>D61</strong> draws the line: the hash must be as strong as the thing it
 * protects. An API key is 256 bits of <em>random</em> material — not a password. Argon2id
 * exists to make GUESSING expensive, and a 256-bit random space has nothing to guess.
 * Putting Argon2id on the key hash would turn every single authenticated request into a
 * deliberately slow computation — which is exactly what the login path must not be — and
 * would turn the key lookup from one indexed equality read into a scan.
 *
 * <p>The comparison is against the FULL key, not the prefix. Hashing the prefix would make
 * the prefix a credential, and the prefix is deliberately readable — it is how an operator
 * recognises a key in a list.
 *
 * <p><strong>WHY ROTATION IS A TWO-KEY DANCE AND NOT A REPLACEMENT.</strong> The old key
 * keeps working until its grace window closes, so a deployment that has not yet picked up
 * the new key does not break. When the window closes the old key's status becomes EXPIRED
 * and it stops working. Nothing is deleted: a deleted key is an unknown key, and an unknown
 * key is indistinguishable from a forged one, so the operator loses the ability to say "this
 * was revoked on Tuesday" — which is exactly the question asked during an incident.
 */
@Service
public class ApiKeyService {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyService.class);

    /**
     * How many bytes of key material are generated.
     *
     * <p>32 bytes = 256 bits. Base64url-encoded into 43 characters, which fits in a header
     * without trouble and carries far more entropy than any password a human could use.
     */
    private static final int KEY_BYTES = 32;

    /**
     * How many characters of the key are kept as the recognisable prefix.
     *
     * <p>Twelve is enough to tell two keys apart in a list and far too little to be a
     * credential — the remaining 31 characters are the entropy.
     */
    static final int PREFIX_LENGTH = 12;

    /**
     * The default rotation grace window, in days.
     *
     * <p>Seven is long enough for a weekend deployment cycle and short enough that a
     * forgotten old key does not stay usable forever.
     */
    static final int DEFAULT_GRACE_DAYS = 7;

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    private final Environment environment;

    private final com.ekyc.api.gateway.ApiKeyResolver apiKeyResolver;

    private final SecureRandom random = new SecureRandom();

    public ApiKeyService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope,
            com.ekyc.api.gateway.GatewayProperties gatewayProperties,
            com.ekyc.api.gateway.ApiKeyResolver apiKeyResolver) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
        this.environment = gatewayProperties.getEnvironment();
        this.apiKeyResolver = apiKeyResolver;
    }

    // -------------------------------------------------------------------------
    //  Generate
    // -------------------------------------------------------------------------

    /**
     * Creates a key and returns the plaintext, ONCE.
     *
     * @param clientId the tenant
     * @param request  the key's label and optional expiry
     * @return the key's metadata and the plaintext
     */
    public ClientResponses.CreatedApiKey generate(UUID clientId,
            ClientRequests.CreateApiKey request) {

        String plaintext = generatePlaintext();

        return tenantScope.inScope(clientId, () -> {
            UUID id = UUID.randomUUID();
            Instant now = Instant.now();

            clientJdbcTemplate.update("""
                    INSERT INTO client.api_keys
                        (id, client_id, key_prefix, key_hash, environment, status,
                         created_at, expires_at)
                    VALUES (?, ?, ?, ?, ?, 'ACTIVE', ?, ?)
                    """,
                    id,
                    clientId,
                    plaintext.substring(0, PREFIX_LENGTH),
                    ApiKeyResolver.hashKey(plaintext),
                    environment.name(),
                    java.sql.Timestamp.from(now),
                    request.expiresAt() == null
                            ? null
                            : java.sql.Timestamp.from(request.expiresAt()));

            log.info("API key {} was created for tenant {}", id, clientId);

            ApiKey key = new ApiKey(id, clientId, plaintext.substring(0, PREFIX_LENGTH),
                    environment, ApiKey.STATUS_ACTIVE, now, request.expiresAt(), null, null,
                    null);

            return new ClientResponses.CreatedApiKey(key, plaintext);
        });
    }

    /**
     * Generates the key material.
     *
     * <p><strong>BASE64URL, NOT BASE64.</strong> The standard alphabet carries {@code +} and
     * {@code /}, and the URL-safe alphabet carries {@code -} and {@code _}. A key is carried
     * in an HTTP header, and the standard alphabet's characters are legal in a header but
     * need escaping in a URL and in a JSON string in some clients. Base64url avoids the
     * question entirely, and it is unpadded so there is no {@code =} to trip over either.
     *
     * <p><strong>A SECURE RANDOM, NOT A UUID.</strong> {@link UUID#randomUUID()} is a
     * CSPRNG, but it is only 122 bits and it is versioned and variant-flagged — four bits
     * are not random. 256 bits from {@link SecureRandom} has no such structure.
     */
    private String generatePlaintext() {
        byte[] bytes = new byte[KEY_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    // -------------------------------------------------------------------------
    //  List
    // -------------------------------------------------------------------------

    /**
     * Lists the tenant's keys — never a hash, never a plaintext.
     *
     * @param clientId the tenant
     * @return the keys
     */
    public ClientResponses.ApiKeyList list(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            List<ApiKey> keys = clientJdbcTemplate.query("""
                    SELECT id, client_id, key_prefix, environment, status, created_at,
                           expires_at, revoked_at, rotated_from, grace_expires_at
                    FROM client.api_keys
                    WHERE client_id = ?
                    ORDER BY created_at DESC
                    """, (resultSet, rowNum) -> new ApiKey(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getObject("client_id", UUID.class),
                            resultSet.getString("key_prefix"),
                            Environment.valueOf(resultSet.getString("environment")),
                            resultSet.getString("status"),
                            toInstant(resultSet.getTimestamp("created_at")),
                            toInstant(resultSet.getTimestamp("expires_at")),
                            toInstant(resultSet.getTimestamp("revoked_at")),
                            resultSet.getObject("rotated_from", UUID.class),
                            toInstant(resultSet.getTimestamp("grace_expires_at"))),
                    clientId);

            return new ClientResponses.ApiKeyList(keys);
        });
    }

    // -------------------------------------------------------------------------
    //  Rotate
    // -------------------------------------------------------------------------

    /**
     * Issues a new key and keeps the old one valid until its grace window closes.
     *
     * <p><strong>BOTH WRITES HAPPEN IN ONE TRANSACTION, AND THAT IS THE POINT.</strong> The
     * new key's row and the old key's updated grace window must land together. If the old
     * key's window were closed first and the insert then failed, the tenant would have a
     * broken integration and no replacement — and a key that was neither working nor
     * clearly retired.
     *
     * @param clientId the tenant
     * @param request  the key to rotate and the grace period
     * @return the new key's metadata and plaintext, and what happened to the old one
     */
    public ClientResponses.RotatedApiKey rotate(UUID clientId,
            ClientRequests.RotateApiKey request) {

        return tenantScope.inScope(clientId, () -> {
            Instant now = Instant.now();

            // The old key must exist and belong to this tenant. The WHERE clause carries the
            // tenant, so a cross-tenant rotation matches no row — the database refuses it
            // before the application has to think about it.
            //
            // RETURNING the hash, because the cached resolution of the OLD key is now
            // stale — it says ACTIVE, while the row says EXPIRED with a grace window.
            // The stale entry would keep the old key working past the point the rotation
            // intended to change it. See ApiKeyResolver.evict.
            List<String> hashes = clientJdbcTemplate.query("""
                    UPDATE client.api_keys
                    SET status = 'EXPIRED',
                        grace_expires_at = ?
                    WHERE id = ?
                      AND client_id = ?
                      AND status = 'ACTIVE'
                    RETURNING key_hash
                    """,
                    (resultSet, rowNum) -> resultSet.getString("key_hash"),
                    java.sql.Timestamp.from(now.plus(request.gracePeriodDays(), ChronoUnit.DAYS)),
                    request.keyId(),
                    clientId);

            if (hashes.isEmpty()) {
                throw new ClientExceptions.NotFound(
                        "No active API key with that id exists for this tenant.");
            }

            // The old key's cached resolution is evicted, so the next request for it
            // re-reads the row and learns that it is EXPIRED with a grace window —
            // which is exactly the state the rotation created.
            hashes.forEach(apiKeyResolver::evict);

            String plaintext = generatePlaintext();
            UUID newId = UUID.randomUUID();

            clientJdbcTemplate.update("""
                    INSERT INTO client.api_keys
                        (id, client_id, key_prefix, key_hash, environment, status,
                         created_at, rotated_from)
                    VALUES (?, ?, ?, ?, ?, 'ACTIVE', ?, ?)
                    """,
                    newId,
                    clientId,
                    plaintext.substring(0, PREFIX_LENGTH),
                    ApiKeyResolver.hashKey(plaintext),
                    environment.name(),
                    java.sql.Timestamp.from(now),
                    request.keyId());

            Instant graceExpiresAt = now.plus(request.gracePeriodDays(), ChronoUnit.DAYS);

            log.info("API key {} was rotated into {} for tenant {}; the old key works until {}",
                    request.keyId(), newId, clientId, graceExpiresAt);

            ApiKey key = new ApiKey(newId, clientId, plaintext.substring(0, PREFIX_LENGTH),
                    environment, ApiKey.STATUS_ACTIVE, now, null, null, request.keyId(), null);

            return new ClientResponses.RotatedApiKey(key, plaintext, request.keyId(),
                    graceExpiresAt);
        });
    }

    // -------------------------------------------------------------------------
    //  Revoke
    // -------------------------------------------------------------------------

    /**
     * Revokes a key immediately.
     *
     * <p><strong>IMMEDIATE, WITH NO GRACE WINDOW.</strong> Revocation is for a compromise or
     * a decommissioned integration — the two cases where a window would be indefensible. The
     * rotation path is the one with a window, because rotation is planned and revocation
     * is not.
     *
     * @param clientId the tenant
     * @param keyId    the key to revoke
     */
    public void revoke(UUID clientId, UUID keyId) {
        tenantScope.inScope(clientId, () -> {
            // RETURNING the hash, because the cache entry has to be evicted and the
            // cache is keyed by the hash. The alternative — reading the hash in a
            // separate SELECT — would be a second round trip and a second chance for
            // the row to change underneath.
            List<String> hashes = clientJdbcTemplate.query("""
                    UPDATE client.api_keys
                    SET status = 'REVOKED',
                        revoked_at = ?
                    WHERE id = ?
                      AND client_id = ?
                    RETURNING key_hash
                    """,
                    (resultSet, rowNum) -> resultSet.getString("key_hash"),
                    java.sql.Timestamp.from(Instant.now()),
                    keyId,
                    clientId);

            if (hashes.isEmpty()) {
                throw new ClientExceptions.NotFound(
                        "No API key with that id exists for this tenant.");
            }

            // THE EVICTION IS WHAT MAKES THE REVOKE IMMEDIATE.
            //
            // Without it the cached resolution keeps saying the key is valid — and the
            // compromised key authenticates for up to the cache's TTL. This was measured
            // on the live stack: a revoked key answered HTTP 200 until its cache entry
            // was removed, and HTTP 401 immediately after. See
            // ApiKeyResolver.evict for the full account.
            hashes.forEach(apiKeyResolver::evict);

            log.info("API key {} was revoked for tenant {}", keyId, clientId);
            return null;
        });
    }

    /**
     * Marks the keys whose grace window has closed as EXPIRED.
     *
     * <p><strong>THE RESOLVER DOES THIS CHECK ITSELF, AND THIS IS THE SWEEP THAT MAKES IT
     * CLEAN.</strong> The resolver refuses a key past its grace window (that is the scenario
     * the task names), so the key stops working the moment the window passes whether or not
     * this sweep has run. The sweep exists so that the LIST endpoint shows the truth — a
     * key whose window closed an hour ago should read EXPIRED in the list, not ACTIVE with
     * a grace timestamp in the past.
     *
     * @param clientId the tenant
     * @return how many keys were marked expired
     */
    public int expireStaleKeys(UUID clientId) {
        return tenantScope.inScope(clientId, () -> clientJdbcTemplate.update("""
                UPDATE client.api_keys
                SET status = 'EXPIRED'
                WHERE client_id = ?
                  AND status = 'ACTIVE'
                  AND grace_expires_at IS NOT NULL
                  AND grace_expires_at <= ?
                """,
                clientId,
                java.sql.Timestamp.from(Instant.now())));
    }

    private static Instant toInstant(java.sql.Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
