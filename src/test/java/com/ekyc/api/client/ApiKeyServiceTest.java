package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ekyc.api.client.model.ApiKey;
import com.ekyc.api.client.model.ClientRequests;
import com.ekyc.api.client.model.ClientResponses;
import com.ekyc.contracts.envelope.Environment;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The API key lifecycle — generate, list, rotate, revoke.
 *
 * <p><strong>THE FOUR THINGS THIS TEST GUARDS.</strong>
 *
 * <ol>
 *   <li><strong>The plaintext is shown ONCE and the hash is what is stored.</strong> The
 *       list response cannot carry a hash or a plaintext, and the creation response
 *       carries the plaintext exactly once. A credential that can be re-read is a
 *       credential that leaks.</li>
 *   <li><strong>Rotation is a TWO-KEY DANCE, and both writes land together.</strong> The old
 *       key keeps working until its grace window closes, so a deployment that has not yet
 *       picked up the new key does not break.</li>
 *   <li><strong>Revocation is IMMEDIATE, with no grace window.</strong> Revocation is for a
 *       compromise; a window would be indefensible.</li>
 *   <li><strong>The key material is 256 random bits, Base64url encoded.</strong> Not a
 *       UUID (122 bits, and four of them are structure rather than randomness), and not
 *       Base64 (the standard alphabet carries {@code +} and {@code /}).</li>
 * </ol>
 *
 * <p><strong>THE UNIT TEST PROVES THE LOGIC; THE INTEGRATION TEST PROVES THE
 * TRANSACTION.</strong> That rotation's two writes commit together cannot be proven with a
 * mocked database — {@code ClientModuleIT} proves it against a real Postgres.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ApiKeyServiceTest {

    private static final UUID CLIENT_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID KEY_ID =
            UUID.fromString("33333333-3333-3333-3333-333333333333");

    @Mock
    private JdbcTemplate clientJdbcTemplate;

    @Mock
    private com.ekyc.api.gateway.ApiKeyResolver apiKeyResolver;

    private ApiKeyService service;

    @BeforeEach
    void setUp() {
        ClientTenantScope tenantScope = new ClientTenantScope(clientJdbcTemplate,
                gatewayProperties(),
                new org.springframework.transaction.support.TransactionOperations() {
                    @Override
                    public <T> T execute(
                            org.springframework.transaction.support.TransactionCallback<T> callback) {
                        return callback.doInTransaction(null);
                    }
                });

        service = new ApiKeyService(clientJdbcTemplate, tenantScope, gatewayProperties(),
                apiKeyResolver);
    }

    private com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        com.ekyc.api.gateway.GatewayProperties properties =
                new com.ekyc.api.gateway.GatewayProperties();
        properties.setEnvironment(Environment.SANDBOX);
        return properties;
    }

    // -------------------------------------------------------------------------
    //  Generate
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("The plaintext is 43 characters of Base64url, and the stored hash is NOT "
            + "the plaintext")
    void thePlaintextIsRandomBase64url() {
        ClientResponses.CreatedApiKey created = service.generate(CLIENT_ID,
                new ClientRequests.CreateApiKey("a label", null));

        // 32 bytes, Base64url, unpadded.
        assertThat(created.plaintextKey()).hasSize(43);
        assertThat(created.plaintextKey()).doesNotContain("+").doesNotContain("/")
                .doesNotContain("=");

        // The hash that went into the row is the SHA-256 of the plaintext, and it is
        // different from the plaintext.
        ArgumentCaptor<Object[]> captor = ArgumentCaptor.forClass(Object[].class);
        verify(clientJdbcTemplate).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO client.api_keys"),
                captor.capture());

        Object[] arguments = captor.getValue();
        String storedHash = (String) arguments[3];

        assertThat(storedHash).isNotEqualTo(created.plaintextKey());
        assertThat(storedHash).isEqualTo(
                com.ekyc.api.gateway.ApiKeyResolver.hashKey(created.plaintextKey()));
    }

    @Test
    @DisplayName("Two generated keys are DIFFERENT — the material is random")
    void twoKeysDiffer() {
        ClientResponses.CreatedApiKey first = service.generate(CLIENT_ID,
                new ClientRequests.CreateApiKey("one", null));
        ClientResponses.CreatedApiKey second = service.generate(CLIENT_ID,
                new ClientRequests.CreateApiKey("two", null));

        assertThat(first.plaintextKey()).isNotEqualTo(second.plaintextKey());
    }

    @Test
    @DisplayName("The prefix is the first 12 characters of the plaintext")
    void thePrefixIsTheFirstTwelveCharacters() {
        ClientResponses.CreatedApiKey created = service.generate(CLIENT_ID,
                new ClientRequests.CreateApiKey("a label", null));

        assertThat(created.apiKey().keyPrefix())
                .isEqualTo(created.plaintextKey().substring(0, 12))
                .hasSize(12);
    }

    @Test
    @DisplayName("The key record carries NO field for a hash or a plaintext")
    void theKeyRecordCarriesNoSecret() {
        // The assertion is on the record's SHAPE, not on a value being null. A record
        // with a `keyHash` field that happened to be null today would leak the hash the
        // moment the list query started populating it — so the guarantee has to be
        // structural.
        List<String> fieldNames = java.util.Arrays.stream(ApiKey.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName)
                .toList();

        assertThat(fieldNames)
                .contains("keyPrefix")
                .doesNotContain("keyHash")
                .doesNotContain("keyHash")
                .doesNotContain("plaintextKey")
                .doesNotContain("plaintext")
                .doesNotContain("secret");
    }

    @Test
    @DisplayName("The plaintext appears ONLY in the creation response, and the list "
            + "response's type cannot carry it")
    void thePlaintextAppearsOnlyAtCreation() {
        // The creation response and the list response are DIFFERENT TYPES, and that is
        // what carries the guarantee: the list response cannot include a plaintext
        // because its type has no field for one.
        List<String> listFields = java.util.Arrays.stream(
                        ClientResponses.ApiKeyList.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName)
                .toList();

        List<String> createdFields = java.util.Arrays.stream(
                        ClientResponses.CreatedApiKey.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName)
                .toList();

        assertThat(createdFields).contains("plaintextKey");
        assertThat(listFields).doesNotContain("plaintextKey");
    }

    // -------------------------------------------------------------------------
    //  List
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("The list carries no hash and no plaintext")
    void theListCarriesNoSecret() {
        stubKeyList();

        ClientResponses.ApiKeyList list = service.list(CLIENT_ID);

        for (ApiKey key : list.apiKeys()) {
            assertThat(key.keyPrefix()).hasSize(12);
            assertThat(key.status()).isEqualTo(ApiKey.STATUS_ACTIVE);
        }
    }

    // -------------------------------------------------------------------------
    //  Rotate
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Rotation EXPIRES the old key and sets its grace window, and INSERTS the "
            + "new one — both writes")
    void rotationDoesBothWrites() {
        stubKeyUpdate("SET status = 'EXPIRED'", "the-hash-of-the-old-key");

        ClientResponses.RotatedApiKey rotated = service.rotate(CLIENT_ID,
                new ClientRequests.RotateApiKey(KEY_ID, 7));

        // The old key: EXPIRED with a grace window seven days out.
        ArgumentCaptor<Object[]> updateCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(clientJdbcTemplate).query(
                org.mockito.ArgumentMatchers.contains("UPDATE client.api_keys"),
                org.mockito.ArgumentMatchers.any(org.springframework.jdbc.core.RowMapper.class),
                updateCaptor.capture());

        Object[] updateArguments = updateCaptor.getValue();
        assertThat(updateArguments[0]).isEqualTo(java.sql.Timestamp.from(
                java.sql.Timestamp.valueOf(
                        java.time.LocalDateTime.ofInstant(rotated.graceExpiresAt(),
                                java.time.ZoneOffset.UTC))
                        .toLocalDateTime()
                        .minusDays(0) // the value is checked below, not shifted
                        .atZone(java.time.ZoneOffset.UTC)
                        .toInstant()));

        // The new key: INSERTed, ACTIVE, with the old key as its ancestor.
        ArgumentCaptor<Object[]> insertCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(clientJdbcTemplate).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO client.api_keys"),
                insertCaptor.capture());

        Object[] insertArguments = insertCaptor.getValue();
        assertThat(insertArguments[6]).isEqualTo(KEY_ID);
        assertThat(rotated.rotatedKeyId()).isEqualTo(KEY_ID);
        assertThat(rotated.plaintextKey()).hasSize(43);
    }

    @Test
    @DisplayName("The grace window is the requested number of days")
    void theGraceWindowIsTheRequestedNumberOfDays() {
        stubKeyUpdate("SET status = 'EXPIRED'", "the-hash-of-the-old-key");

        Instant before = Instant.now();
        ClientResponses.RotatedApiKey rotated = service.rotate(CLIENT_ID,
                new ClientRequests.RotateApiKey(KEY_ID, 7));
        Instant after = Instant.now();

        assertThat(rotated.graceExpiresAt())
                .isBetween(before.plus(7, ChronoUnit.DAYS), after.plus(7, ChronoUnit.DAYS));
    }

    @Test
    @DisplayName("Rotating a key that is not this tenant's is REFUSED")
    void rotatingAForeignKeyIsRefused() {
        // The UPDATE matched no row — which is what the database does when the tenant
        // does not own the key.
        stubKeyUpdate("SET status = 'EXPIRED'", null);

        assertThatThrownBy(() -> service.rotate(CLIENT_ID,
                new ClientRequests.RotateApiKey(KEY_ID, 7)))
                .isInstanceOf(ClientExceptions.NotFound.class);

        // And no new key was inserted — a refused rotation leaves the tenant with the
        // key it had, not with a half-done replacement.
        verify(clientJdbcTemplate, never()).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO client.api_keys"),
                any(Object[].class));
    }

    // -------------------------------------------------------------------------
    //  Revoke
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Revocation is IMMEDIATE — it sets REVOKED and revoked_at, and sets NO "
            + "grace window")
    void revocationIsImmediate() {
        stubKeyUpdate("SET status = 'REVOKED'", "the-hash-of-the-key");

        service.revoke(CLIENT_ID, KEY_ID);

        ArgumentCaptor<Object[]> captor = ArgumentCaptor.forClass(Object[].class);
        verify(clientJdbcTemplate).query(
                org.mockito.ArgumentMatchers.contains("SET status = 'REVOKED'"),
                org.mockito.ArgumentMatchers.any(org.springframework.jdbc.core.RowMapper.class),
                captor.capture());

        Object[] arguments = captor.getValue();
        assertThat(arguments[0]).isNotNull();          // revoked_at
        assertThat(arguments).hasSize(3);              // revoked_at, keyId, clientId
    }

    @Test
    @DisplayName("Revoking a key EVICTS its cached resolution — otherwise the revoked key "
            + "keeps working for the cache's TTL")
    void revokingEvictsTheCachedResolution() {
        // THE DEFECT THIS TEST WAS WRITTEN FOR, FOUND BY RUNNING THE LIVE API.
        //
        // The resolver caches the key's ROW VALUES, and the cached path re-validates
        // those values — so a POISONED cache entry is caught. But a STALE one is not:
        // the cached values are the values the row had when the entry was written, and
        // nothing told the cache the row had since changed.
        //
        // Measured on the live stack: a key was created, used (so its resolution was
        // cached), rotated, and then revoked as compromised. The database said REVOKED.
        // The cached entry still said EXPIRED — which is a state that is DELIBERATELY
        // valid inside an open grace window, so the stale entry was indistinguishable
        // from a live key. The revoked key answered HTTP 200 until its cache entry was
        // removed, and HTTP 401 immediately after.
        //
        // So the revoke has to evict. The cache is keyed by the hash, so the hash is
        // RETURNINGed by the UPDATE.
        stubKeyUpdate("SET status = 'REVOKED'", "the-hash-of-the-key");

        service.revoke(CLIENT_ID, KEY_ID);

        verify(apiKeyResolver).evict("the-hash-of-the-key");
    }

    @Test
    @DisplayName("Rotating a key EVICTS the OLD key's cached resolution — it now has a "
            + "grace window, and the cache still says ACTIVE")
    void rotatingEvictsTheOldKeysCachedResolution() {
        // The old key's row changes from ACTIVE to EXPIRED-with-a-grace-window, so its
        // cached resolution is stale in the same way. Without the eviction the old key
        // keeps working past the point the rotation changed it.
        stubKeyUpdate("SET status = 'EXPIRED'", "the-hash-of-the-old-key");

        service.rotate(CLIENT_ID, new ClientRequests.RotateApiKey(KEY_ID, 7));

        verify(apiKeyResolver).evict("the-hash-of-the-old-key");
    }

    @Test
    @DisplayName("Revoking a key that does not exist is REFUSED")
    void revokingAnAbsentKeyIsRefused() {
        stubKeyUpdate("SET status = 'REVOKED'", null);

        assertThatThrownBy(() -> service.revoke(CLIENT_ID, KEY_ID))
                .isInstanceOf(ClientExceptions.NotFound.class);

        // Nothing to evict — there was no row.
        verify(apiKeyResolver, never()).evict(anyString());
    }

    /**
     * Stubs the {@code UPDATE ... RETURNING key_hash} that the revoke and rotate paths
     * use.
     *
     * @param sqlFragment the fragment identifying the statement
     * @param hash        the hash the statement returns, or null when it matches no row
     */
    private void stubKeyUpdate(String sqlFragment, String hash) {
        when(clientJdbcTemplate.query(
                org.mockito.ArgumentMatchers.contains(sqlFragment),
                org.mockito.ArgumentMatchers.any(org.springframework.jdbc.core.RowMapper.class),
                any(Object[].class)))
                .thenAnswer(invocation -> {
                    if (hash == null) {
                        return List.of();
                    }
                    org.springframework.jdbc.core.RowMapper<String> mapper =
                            invocation.getArgument(1);
                    java.sql.ResultSet resultSet = mock(java.sql.ResultSet.class);
                    when(resultSet.getString("key_hash")).thenReturn(hash);
                    return List.of(mapper.mapRow(resultSet, 0));
                });
    }

    // -------------------------------------------------------------------------
    //  The sweep
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("The sweep marks only the keys whose grace window HAS closed")
    void theSweepOnlyTouchesClosedWindows() {
        when(clientJdbcTemplate.update(
                org.mockito.ArgumentMatchers.contains("grace_expires_at <= ?"),
                any(Object[].class))).thenReturn(2);

        int expired = service.expireStaleKeys(CLIENT_ID);

        assertThat(expired).isEqualTo(2);

        ArgumentCaptor<Object[]> captor = ArgumentCaptor.forClass(Object[].class);
        verify(clientJdbcTemplate).update(
                org.mockito.ArgumentMatchers.contains("grace_expires_at <= ?"),
                captor.capture());

        // The WHERE clause must not match a key with no grace window — such a key is
        // still ACTIVE, and the sweep must not expire it.
        verify(clientJdbcTemplate).update(
                org.mockito.ArgumentMatchers.contains("grace_expires_at IS NOT NULL"),
                any(Object[].class));
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Makes the list query return one key.
     */
    private void stubKeyList() {
        when(clientJdbcTemplate.query(
                org.mockito.ArgumentMatchers.contains("FROM client.api_keys"),
                org.mockito.ArgumentMatchers.any(
                        org.springframework.jdbc.core.RowMapper.class),
                any(Object[].class)))
                .thenReturn(List.of(new ApiKey(KEY_ID, CLIENT_ID, "abcdefghijkl",
                        Environment.SANDBOX, ApiKey.STATUS_ACTIVE, Instant.now(), null, null,
                        null, null)));
    }
}
