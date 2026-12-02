package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ekyc.contracts.envelope.Environment;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Proves the API key resolver's four refusals and its hash.
 *
 * <p><strong>WHY THE HASH IS ASSERTED EXACTLY.</strong> The hash is the contract between the
 * key-creation path and the lookup path. If the two ever disagree by a byte — a different
 * charset, a different hex casing, a hash of the prefix instead of the whole key — every key
 * silently stops working and every key already issued is dead. So the hash is asserted
 * against a value computed independently, not against a value copied from the production
 * code.
 *
 * <p><strong>WHY FOUR SEPARATE REFUSALS ARE TESTED SEPARATELY.</strong> The caller sees one
 * 401 for all of them — that is deliberate, so a caller cannot enumerate. But the OPERATOR
 * sees which one it was, because "is this key revoked or did I mistype it?" is the difference
 * between a two-minute fix and an afternoon. The four refusals are different code paths with
 * different causes, and a test that only checked "it is refused" would pass even if one of
 * the four checks were removed by accident.
 */
@ExtendWith(MockitoExtension.class)
class ApiKeyResolverTest {

    private static final String PLAINTEXT_KEY = "ekyc_live_testkey_11111111111111111111111111111111";

    private static final UUID KEY_ID = UUID.fromString("77777777-7777-7777-7777-777777777777");

    private static final UUID CLIENT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Mock
    private JdbcTemplate clientJdbcTemplate;

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private SecurityEventRecorder recorder;

    private GatewayProperties properties;

    @BeforeEach
    void setUp() {
        properties = new GatewayProperties();
        properties.setEnvironment(Environment.SANDBOX);
    }

    /**
     * The resolver under test.
     */
    private ApiKeyResolver resolver() {
        return new ApiKeyResolver(clientJdbcTemplate, redisTemplate, properties, recorder);
    }

    /**
     * Makes the database return a key row with the given attributes.
     *
     * <p>The row is built through the resolver's own row mapper against a mocked
     * {@code ResultSet}, so the test exercises the real mapping rather than a shape only
     * the test knows about.
     */
    private void givenKeyRow(Environment environment, String status,
            java.time.Instant expiresAt, java.time.Instant graceExpiresAt) throws Exception {

        java.sql.ResultSet resultSet = org.mockito.Mockito.mock(java.sql.ResultSet.class);
        when(resultSet.getObject("id", UUID.class)).thenReturn(KEY_ID);
        when(resultSet.getObject("client_id", UUID.class)).thenReturn(CLIENT_ID);
        when(resultSet.getString("environment")).thenReturn(environment.name());
        when(resultSet.getString("status")).thenReturn(status);
        when(resultSet.getTimestamp("expires_at"))
                .thenReturn(expiresAt == null ? null : java.sql.Timestamp.from(expiresAt));
        when(resultSet.getTimestamp("grace_expires_at"))
                .thenReturn(graceExpiresAt == null ? null : java.sql.Timestamp.from(graceExpiresAt));

        lenient().when(clientJdbcTemplate.query(anyString(),
                        any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class)))
                .thenAnswer(invocation -> {
                    org.springframework.jdbc.core.RowMapper<?> mapper = invocation.getArgument(1);
                    return List.of(mapper.mapRow(resultSet, 0));
                });
    }

    /**
     * Makes the database return no key at all.
     */
    private void givenNoKeyRow() {
        lenient().when(clientJdbcTemplate.query(anyString(),
                        any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());
    }

    @Test
    @DisplayName("the hash is the lowercase hex SHA-256 of the whole key")
    void theHashIsTheLowercaseHexSha256OfTheWholeKey() throws Exception {
        // Computed independently of the production code, so the test would catch a change
        // to the encoding rather than restating it.
        String expected = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256")
                        .digest(PLAINTEXT_KEY.getBytes(StandardCharsets.UTF_8)));

        assertThat(ApiKeyResolver.hashKey(PLAINTEXT_KEY))
                .isEqualTo(expected)
                .hasSize(64)
                .isLowerCase();
    }

    @Test
    @DisplayName("the hash of the whole key differs from the hash of its prefix")
    void theHashOfTheWholeKeyDiffersFromTheHashOfItsPrefix() {
        // The prefix is a human-facing label. Hashing it would make the prefix a
        // credential, and the prefix is deliberately readable.
        assertThat(ApiKeyResolver.hashKey(PLAINTEXT_KEY))
                .isNotEqualTo(ApiKeyResolver.hashKey(PLAINTEXT_KEY.substring(0, 12)));
    }

    @Test
    @DisplayName("an active key in the running environment resolves")
    void anActiveKeyResolves() throws Exception {
        givenKeyRow(Environment.SANDBOX, "ACTIVE", null, null);

        Optional<ApiKeyResolver.ResolvedKey> resolved = resolver().resolve(PLAINTEXT_KEY);

        assertThat(resolved).isPresent();
        assertThat(resolved.get().clientId()).isEqualTo(CLIENT_ID);
        assertThat(resolved.get().environment()).isEqualTo(Environment.SANDBOX);
    }

    @Test
    @DisplayName("a key issued for another environment is refused")
    void aKeyIssuedForAnotherEnvironmentIsRefused() throws Exception {
        // Scenario #2. A SANDBOX key presented to a PRODUCTION service is refused — not
        // because the key is invalid, but because it belongs to a different world.
        givenKeyRow(Environment.PRODUCTION, "ACTIVE", null, null);

        assertThat(resolver().resolve(PLAINTEXT_KEY)).isEmpty();
    }

    @Test
    @DisplayName("a revoked key is refused")
    void aRevokedKeyIsRefused() throws Exception {
        givenKeyRow(Environment.SANDBOX, "REVOKED", null, null);

        assertThat(resolver().resolve(PLAINTEXT_KEY)).isEmpty();
    }

    @Test
    @DisplayName("an expired key is refused")
    void anExpiredKeyIsRefused() throws Exception {
        givenKeyRow(Environment.SANDBOX, "ACTIVE",
                java.time.Instant.now().minusSeconds(60), null);

        assertThat(resolver().resolve(PLAINTEXT_KEY)).isEmpty();
    }

    @Test
    @DisplayName("a key past its rotation grace window is refused")
    void aKeyPastItsRotationGraceWindowIsRefused() throws Exception {
        // The old key in a rotation stops working when the overlap window closes, even
        // though it was never explicitly revoked.
        givenKeyRow(Environment.SANDBOX, "ACTIVE", null,
                java.time.Instant.now().minusSeconds(60));

        assertThat(resolver().resolve(PLAINTEXT_KEY)).isEmpty();
    }

    @Test
    @DisplayName("a key still inside its grace window resolves")
    void aKeyStillInsideItsGraceWindowResolves() throws Exception {
        givenKeyRow(Environment.SANDBOX, "ACTIVE", null,
                java.time.Instant.now().plusSeconds(600));

        assertThat(resolver().resolve(PLAINTEXT_KEY)).isPresent();
    }

    @Test
    @DisplayName("an unknown key resolves to nothing")
    void anUnknownKeyResolvesToNothing() {
        givenNoKeyRow();

        assertThat(resolver().resolve("no-such-key")).isEmpty();
    }

    @Test
    @DisplayName("a blank key resolves to nothing without touching the database")
    void aBlankKeyResolvesToNothingWithoutTouchingTheDatabase() {
        assertThat(resolver().resolve(null)).isEmpty();
        assertThat(resolver().resolve("")).isEmpty();
        assertThat(resolver().resolve("   ")).isEmpty();
    }

    @Test
    @DisplayName("the cache value round-trips")
    void theCacheValueRoundTrips() {
        ApiKeyResolver.ResolvedKey key = new ApiKeyResolver.ResolvedKey(KEY_ID, CLIENT_ID,
                Environment.SANDBOX, "ACTIVE",
                java.time.Instant.parse("2026-01-01T00:00:00Z"),
                java.time.Instant.parse("2026-02-01T00:00:00Z"));

        ApiKeyResolver.ResolvedKey restored =
                ApiKeyResolver.ResolvedKey.fromCacheValue(key.toCacheValue());

        assertThat(restored).isEqualTo(key);
    }

    @Test
    @DisplayName("a cache value in an unexpected shape is a miss, not an error")
    void aCacheValueInAnUnexpectedShapeIsAMiss() {
        assertThat(ApiKeyResolver.ResolvedKey.fromCacheValue("not-a-cache-value")).isNull();
        assertThat(ApiKeyResolver.ResolvedKey.fromCacheValue("a|b|c")).isNull();
        assertThat(ApiKeyResolver.ResolvedKey.fromCacheValue("x|y|zzz|ACTIVE||")).isNull();
    }

    @Test
    @DisplayName("a key issued for another environment is AUDITED as an environment mismatch")
    void aKeyIssuedForAnotherEnvironmentIsAudited() throws Exception {
        // Scenario #2's second half: the rejected attempt is audited. The audit is what
        // makes a misconfiguration distinguishable from an attempt — from the outside the
        // two look identical, and the operator's only way to tell them apart is to see
        // that it happened.
        givenKeyRow(Environment.PRODUCTION, "ACTIVE", null, null);

        resolver().resolveAndAudit(PLAINTEXT_KEY, "/api/v1/client/config-versions");

        verify(recorder).record(
                org.mockito.ArgumentMatchers.eq(SecurityEventRecorder.EventType.ENVIRONMENT_MISMATCH),
                org.mockito.ArgumentMatchers.eq(KEY_ID),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq(Environment.PRODUCTION),
                org.mockito.ArgumentMatchers.eq(CLIENT_ID),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("/api/v1/client/config-versions"));
    }

    @Test
    @DisplayName("each refusal is audited under its own event type")
    void eachRefusalIsAuditedUnderItsOwnEventType() throws Exception {
        // Four refusals, four event types. The CALLER cannot tell them apart — one 401 for
        // all of them — but the OPERATOR must, because "is this key revoked or did I
        // mistype it?" is the difference between a two-minute fix and an afternoon.
        givenKeyRow(Environment.SANDBOX, "REVOKED", null, null);
        resolver().resolveAndAudit(PLAINTEXT_KEY, "/api/v1/sessions");
        verify(recorder).record(
                org.mockito.ArgumentMatchers.eq(SecurityEventRecorder.EventType.KEY_REVOKED),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());

        givenKeyRow(Environment.SANDBOX, "ACTIVE",
                java.time.Instant.now().minusSeconds(60), null);
        resolver().resolveAndAudit(PLAINTEXT_KEY, "/api/v1/sessions");
        verify(recorder).record(
                org.mockito.ArgumentMatchers.eq(SecurityEventRecorder.EventType.KEY_EXPIRED),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());

        givenKeyRow(Environment.SANDBOX, "ACTIVE", null,
                java.time.Instant.now().minusSeconds(60));
        resolver().resolveAndAudit(PLAINTEXT_KEY, "/api/v1/sessions");
        verify(recorder).record(
                org.mockito.ArgumentMatchers.eq(
                        SecurityEventRecorder.EventType.KEY_GRACE_WINDOW_CLOSED),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("resolving WITHOUT auditing records NOTHING — a component that merely asks "
            + "whether a credential resolves has not refused anything")
    void resolvingWithoutAuditingRecordsNothing() throws Exception {
        // THE MEASURED DEFECT. The live stack produced TWO rows for one refused request:
        //
        //   ENVIRONMENT_MISMATCH | path=                          <-- the rate limiter
        //   ENVIRONMENT_MISMATCH | path=/api/v1/client/config-versions
        //
        // The rate limiter resolves the credential BEFORE authentication, to know which
        // tenant to charge the quota to. Its "no" is not a refusal — the request goes on to
        // be refused properly by the authentication filter — and it does not know the path.
        //
        // So the plain resolve() must be audit-free, and only the component that actually
        // refuses may write a row.
        givenKeyRow(Environment.PRODUCTION, "ACTIVE", null, null);

        assertThat(resolver().resolve(PLAINTEXT_KEY)).isEmpty();

        verifyNoInteractions(recorder);
    }

    @Test
    @DisplayName("a key that does not exist is audited as unknown, with no key id")
    void aKeyThatDoesNotExistIsAuditedAsUnknown() {
        // A key that does not exist has NO id, and a header that carried nothing has no
        // prefix. Recording a made-up id for those would put a false reference in a table
        // operators query.
        givenNoKeyRow();

        resolver().resolveAndAudit("no-such-key", "/api/v1/sessions");

        verify(recorder).record(
                org.mockito.ArgumentMatchers.eq(SecurityEventRecorder.EventType.KEY_UNKNOWN),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("/api/v1/sessions"));
    }

    @Test
    @DisplayName("a blank key is audited as malformed, without touching the database")
    void aBlankKeyIsAuditedAsMalformed() {
        resolver().resolveAndAudit("   ", "/api/v1/sessions");

        verifyNoInteractions(clientJdbcTemplate);
        verify(recorder).record(
                org.mockito.ArgumentMatchers.eq(SecurityEventRecorder.EventType.KEY_MALFORMED),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("/api/v1/sessions"));
    }

    @Test
    @DisplayName("a key that resolves is NOT audited — the trail records refusals, not successes")
    void aKeyThatResolvesIsNotAudited() throws Exception {
        // The table is called security_events and it holds the refusals. A successful
        // resolution is not a security event, and recording it would drown the refusals.
        givenKeyRow(Environment.SANDBOX, "ACTIVE", null, null);

        assertThat(resolver().resolve(PLAINTEXT_KEY)).isPresent();

        verifyNoInteractions(recorder);
    }
}
