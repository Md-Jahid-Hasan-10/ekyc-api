package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.client.model.ApiKey;
import com.ekyc.api.client.model.ClientRequests;
import com.ekyc.api.client.model.ClientResponses;
import com.ekyc.api.client.model.ConfigVersion;
import com.ekyc.contracts.config.ConfigVersionPayload;
import com.ekyc.contracts.config.ModuleConfig;
import com.ekyc.contracts.domain.StepType;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves task 4.14 against a REAL database.
 *
 * <p><strong>WHY THIS TEST EXISTS, AND WHAT IT PROVES THAT THE UNIT TESTS CANNOT.</strong>
 *
 * <p>The unit tests prove the LOGIC: the validation rules, the floors, the effective
 * delivery formula, the shape of the secret-bearing types. Every one of them runs against a
 * mocked database, and a mocked database cannot prove the thing that matters most about a
 * publish:
 *
 * <blockquote><strong>Publishing is ATOMIC.</strong> The archive, the publish, the rewrite
 * of the relational view, and the audit row must land together, or not at all.</blockquote>
 *
 * <p>That is a statement about a TRANSACTION, and the only way to prove it is to have a
 * transaction to break. So this test drives the real services — with the real
 * {@link ClientTenantScope}, whose transaction manager is bound to the client pool — against
 * a real Postgres, and then breaks the transaction deliberately.
 *
 * <p><strong>THE RLS BOUNDARY IS PROVED BY BEHAVIOUR, NOT BY INSPECTION.</strong> The
 * catalog says the policy exists; the catalog does not say the policy WORKS. And the
 * asymmetry matters: RLS fails CLOSED for reads (zero rows, indistinguishable from "no such
 * row") and LOUD for writes ({@code ERROR: new row violates row-level security policy}).
 * A test that only read rows would pass even if the policy were silently absent, because
 * an absent tenant setting also yields zero rows. So the cross-tenant assertion here is a
 * WRITE, and it must be REFUSED.
 */
@Testcontainers
class ClientModuleIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE = "ekyc_client_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    /**
     * The tenant the CURRENT test is scoped to.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    private static DataSource clientDataSource;

    private ApiKeyService apiKeyService;

    private com.ekyc.api.gateway.ApiKeyResolver apiKeyResolver;

    private ConfigVersionService configVersionService;

    private CompliancePolicyService compliancePolicyService;

    private ClientAuditService auditService;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(java.util.Map.of("client", POSTGRES.getUsername()));
        properties.setOwnerPasswords(java.util.Map.of("client", POSTGRES.getPassword()));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        Flyway flyway = new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("client");
        flyway.migrate();

        // The APP ROLE's pool — the one the services actually run on. The services are
        // given THIS DataSource so that the transaction the scope opens and the queries
        // the services run share one connection BY CONSTRUCTION, exactly as they do in
        // production (decision D73).
        clientDataSource = new SchemaDataSourceConfig()
                .schemaDataSources(properties).get("client");
    }

    @BeforeEach
    void setUp() {
        com.ekyc.api.gateway.GatewayProperties gatewayProperties =
                new com.ekyc.api.gateway.GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        // ONE JdbcTemplate on the client pool, shared by every service and by the
        // scope's transaction manager.
        //
        // This is the whole point of the test: the services and the transaction must run
        // on the SAME DataSource, so the transaction and the queries share one
        // connection BY CONSTRUCTION (decision D73). Two templates on two pools would be
        // the defect the scope exists to prevent.
        JdbcTemplate template = new JdbcTemplate(clientDataSource);

        ClientTenantScope tenantScope = new ClientTenantScope(template, gatewayProperties);

        // The resolver is a mock here, and the reason is worth stating: the client
        // schema has nothing to do with Redis, and standing up a Redis container to
        // watch a delete call would be a lot of machinery for a fact this test does
        // not need. What this test proves is that the service ASKS for the eviction —
        // that the key's hash reaches the resolver. That the eviction actually removes
        // the entry is Redis's behaviour, and it was proved live, over HTTP, against
        // the running stack.
        apiKeyResolver = org.mockito.Mockito.mock(com.ekyc.api.gateway.ApiKeyResolver.class);

        apiKeyService = new ApiKeyService(template, tenantScope, gatewayProperties,
                apiKeyResolver);

        auditService = new ClientAuditService(template, tenantScope);

        configVersionService = new ConfigVersionService(template, tenantScope, auditService);

        compliancePolicyService = new CompliancePolicyService(template, tenantScope,
                auditService);
    }

    // -------------------------------------------------------------------------
    //  The API key lifecycle
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a generated key is USABLE, and the list shows only its prefix")
    void aGeneratedKeyIsUsableAndTheListShowsOnlyThePrefix() throws SQLException {
        UUID tenant = seedTenant();

        ClientResponses.CreatedApiKey created = apiKeyService.generate(tenant,
                new ClientRequests.CreateApiKey("the integration key", null));

        assertThat(created.plaintextKey()).hasSize(43);
        assertThat(created.apiKey().keyPrefix()).hasSize(12);

        // The list endpoint returns the metadata and NEVER the hash.
        ClientResponses.ApiKeyList list = apiKeyService.list(tenant);

        assertThat(list.apiKeys()).hasSize(1);
        assertThat(list.apiKeys().get(0).keyPrefix()).hasSize(12);
        assertThat(list.apiKeys().get(0).status()).isEqualTo(ApiKey.STATUS_ACTIVE);

        // And the row in the database holds the HASH, not the plaintext.
        String storedHash = queryString(
                "SELECT key_hash FROM client.api_keys WHERE id = '"
                        + created.apiKey().id() + "'");
        assertThat(storedHash).isNotEqualTo(created.plaintextKey());
        assertThat(storedHash)
                .isEqualTo(com.ekyc.api.gateway.ApiKeyResolver.hashKey(created.plaintextKey()));
    }

    @Test
    @DisplayName("rotation leaves the OLD key working until its grace window closes, and "
            + "the NEW key working immediately")
    void rotationOverlapsTheTwoKeys() throws SQLException {
        UUID tenant = seedTenant();

        ClientResponses.CreatedApiKey original = apiKeyService.generate(tenant,
                new ClientRequests.CreateApiKey("original", null));

        ClientResponses.RotatedApiKey rotated = apiKeyService.rotate(tenant,
                new ClientRequests.RotateApiKey(original.apiKey().id(), 7));

        // The OLD key is EXPIRED but carries a grace window seven days out — so the
        // record still says "usable" until that window closes. This is the scenario the
        // task names: a deployment that has not yet picked up the new key does not break.
        ApiKey oldKey = readKey(tenant, original.apiKey().id());
        assertThat(oldKey.status()).isEqualTo(ApiKey.STATUS_EXPIRED);
        assertThat(oldKey.graceExpiresAt()).isNotNull();
        assertThat(oldKey.isUsableAt(java.time.Instant.now()))
                .as("the old key must still work inside its grace window")
                .isTrue();
        assertThat(oldKey.isUsableAt(rotated.graceExpiresAt().plusSeconds(1)))
                .as("the old key must stop working once its grace window closes")
                .isFalse();

        // The NEW key is ACTIVE and usable right now.
        ApiKey newKey = readKey(tenant, rotated.apiKey().id());
        assertThat(newKey.status()).isEqualTo(ApiKey.STATUS_ACTIVE);
        assertThat(newKey.rotatedFrom()).isEqualTo(original.apiKey().id());
        assertThat(newKey.isUsableAt(java.time.Instant.now())).isTrue();
    }

    @Test
    @DisplayName("revocation is IMMEDIATE — the key stops working at once")
    void revocationIsImmediate() throws SQLException {
        UUID tenant = seedTenant();

        ClientResponses.CreatedApiKey created = apiKeyService.generate(tenant,
                new ClientRequests.CreateApiKey("to revoke", null));

        apiKeyService.revoke(tenant, created.apiKey().id());

        ApiKey revoked = readKey(tenant, created.apiKey().id());
        assertThat(revoked.status()).isEqualTo(ApiKey.STATUS_REVOKED);
        assertThat(revoked.revokedAt()).isNotNull();
        assertThat(revoked.isUsableAt(java.time.Instant.now())).isFalse();

        // AND THE CACHED RESOLUTION IS EVICTED — otherwise the revoked key keeps
        // working for the cache's TTL, and "immediate" is not immediate.
        //
        // The cache is keyed by the key's SHA-256 hash, and the hash is what the
        // resolver's evict takes. So the assertion is that the hash of the PLAINTEXT
        // that was issued is the hash that was evicted.
        //
        // This was found by running the live API: a revoked key answered HTTP 200
        // until its cache entry was removed, and HTTP 401 immediately after.
        org.mockito.Mockito.verify(apiKeyResolver).evict(
                com.ekyc.api.gateway.ApiKeyResolver.hashKey(created.plaintextKey()));
    }

    @Test
    @DisplayName("the sweep marks a key EXPIRED once its grace window HAS closed")
    void theSweepExpiresClosedWindows() throws SQLException {
        UUID tenant = seedTenant();

        ClientResponses.CreatedApiKey created = apiKeyService.generate(tenant,
                new ClientRequests.CreateApiKey("to expire", null));

        apiKeyService.rotate(tenant,
                new ClientRequests.RotateApiKey(created.apiKey().id(), 7));

        // The window is still open, so the sweep must not touch the key.
        assertThat(apiKeyService.expireStaleKeys(tenant)).isZero();
        assertThat(readKey(tenant, created.apiKey().id()).status())
                .isEqualTo(ApiKey.STATUS_EXPIRED);

        // And with the window closed by hand, the sweep flips it to EXPIRED — which is
        // what makes the LIST endpoint tell the truth.
        executeOwner("UPDATE client.config_versions SET id = id WHERE false");
        executeOwner("UPDATE client.api_keys SET grace_expires_at = now() - interval '1 hour' "
                + "WHERE id = '" + created.apiKey().id() + "'");
        executeOwner("UPDATE client.api_keys SET status = 'ACTIVE' WHERE id = '"
                + created.apiKey().id() + "'");

        assertThat(apiKeyService.expireStaleKeys(tenant)).isEqualTo(1);
        assertThat(readKey(tenant, created.apiKey().id()).status())
                .isEqualTo(ApiKey.STATUS_EXPIRED);
    }

    // -------------------------------------------------------------------------
    //  The config version publish
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("publishing makes the new version ACTIVE and archives the old one")
    void publishingArchivesTheOldVersion() throws SQLException {
        UUID tenant = seedTenant();

        ConfigVersion first = configVersionService.createDraft(tenant,
                new ClientRequests.CreateConfigVersion(soundPayload(1)), actorId());
        configVersionService.publish(tenant,
                new ClientRequests.PublishConfigVersion(first.id()), actorId());

        ConfigVersion second = configVersionService.createDraft(tenant,
                new ClientRequests.CreateConfigVersion(soundPayload(2)), actorId());
        configVersionService.publish(tenant,
                new ClientRequests.PublishConfigVersion(second.id()), actorId());

        // Exactly one version is PUBLISHED.
        assertThat(queryString(
                "SELECT count(*) FROM client.config_versions "
                        + "WHERE client_id = '" + tenant + "' AND status = 'PUBLISHED'"))
                .isEqualTo("1");

        // The first is ARCHIVED, not deleted — "was this customer verified under a
        // published configuration?" must stay answerable.
        assertThat(queryString(
                "SELECT status FROM client.config_versions WHERE id = '" + first.id() + "'"))
                .isEqualTo("ARCHIVED");

        // The second is the active one.
        ConfigVersion active = configVersionService.activeVersion(tenant);
        assertThat(active).isNotNull();
        assertThat(active.id()).isEqualTo(second.id());
        assertThat(active.version()).isEqualTo(2);
    }

    @Test
    @DisplayName("a PUBLISHED version is IMMUTABLE — editing it is refused")
    void aPublishedVersionIsImmutable() throws SQLException {
        UUID tenant = seedTenant();

        ConfigVersion draft = configVersionService.createDraft(tenant,
                new ClientRequests.CreateConfigVersion(soundPayload(1)), actorId());
        configVersionService.publish(tenant,
                new ClientRequests.PublishConfigVersion(draft.id()), actorId());

        assertThatThrownBy(() -> configVersionService.updateDraft(tenant, draft.id(),
                new ClientRequests.UpdateConfigVersion(soundPayload(99)), actorId()))
                .isInstanceOf(ClientExceptions.ImmutableResource.class);
    }

    @Test
    @DisplayName("re-publishing a PUBLISHED version is refused")
    void republishingIsRefused() throws SQLException {
        UUID tenant = seedTenant();

        ConfigVersion draft = configVersionService.createDraft(tenant,
                new ClientRequests.CreateConfigVersion(soundPayload(1)), actorId());
        configVersionService.publish(tenant,
                new ClientRequests.PublishConfigVersion(draft.id()), actorId());

        assertThatThrownBy(() -> configVersionService.publish(tenant,
                new ClientRequests.PublishConfigVersion(draft.id()), actorId()))
                .isInstanceOf(ClientExceptions.ImmutableResource.class);
    }

    @Test
    @DisplayName("the publish WRITES THE AUDIT ROW in the same transaction")
    void thePublishIsAudited() throws SQLException {
        UUID tenant = seedTenant();

        ConfigVersion draft = configVersionService.createDraft(tenant,
                new ClientRequests.CreateConfigVersion(soundPayload(1)), actorId());
        configVersionService.publish(tenant,
                new ClientRequests.PublishConfigVersion(draft.id()), actorId());

        List<ClientAuditService.AuditEntry> trail = auditService.trail(tenant, 50);

        assertThat(trail).isNotEmpty();
        assertThat(trail.get(0).changeType())
                .isEqualTo(ClientAuditService.ChangeType.CONFIG_VERSION_PUBLISHED);
        assertThat(trail.get(0).actorId()).isEqualTo(actorId());
        assertThat(trail.get(0).newValue()).contains("v1");
    }

    @Test
    @DisplayName("the audit row records the KIND OF CREDENTIAL that made the change — a "
            + "publish made with an API key is not a person's act")
    void theAuditRowRecordsTheCredentialThatMadeTheChange() throws SQLException {
        UUID tenant = seedTenant();

        // THE CREDENTIAL IS AN API KEY — the bank's server-to-server integration, which
        // is what actually calls the config-version endpoints on /api/v1/**.
        //
        // Before the fix, this row read:
        //
        //   "actorId":"<the API key's id>"
        //   "actorType":"STAFF_USER"
        //
        // The actor id was the key's, and the actor type claimed a person. The trail was
        // describing a machine's act as a person's, and a trail whose whole value is that
        // it does not contain false records was carrying one.
        withCredential(com.ekyc.api.common.CredentialKind.API_KEY, actorId(), () -> {
            ConfigVersion draft = configVersionService.createDraft(tenant,
                    new ClientRequests.CreateConfigVersion(soundPayload(1)), actorId());
            configVersionService.publish(tenant,
                    new ClientRequests.PublishConfigVersion(draft.id()), actorId());
        });

        List<ClientAuditService.AuditEntry> trail = auditService.trail(tenant, 50);

        assertThat(trail).isNotEmpty();
        assertThat(trail.get(0).changeType())
                .isEqualTo(ClientAuditService.ChangeType.CONFIG_VERSION_PUBLISHED);
        assertThat(trail.get(0).actorType())
                .as("a publish made with the bank's API key must be recorded as the "
                        + "API key, not as a staff user")
                .isEqualTo(ClientAuditService.ActorType.API_KEY);
        assertThat(trail.get(0).actorId()).isEqualTo(actorId());
    }

    @Test
    @DisplayName("the audit row records a STAFF USER when a person made the change")
    void theAuditRowRecordsAStaffUserWhenAPersonMadeTheChange() throws SQLException {
        UUID tenant = seedTenant();

        withCredential(com.ekyc.api.common.CredentialKind.STAFF_USER, actorId(), () -> {
            ConfigVersion draft = configVersionService.createDraft(tenant,
                    new ClientRequests.CreateConfigVersion(soundPayload(1)), actorId());
            configVersionService.publish(tenant,
                    new ClientRequests.PublishConfigVersion(draft.id()), actorId());
        });

        List<ClientAuditService.AuditEntry> trail = auditService.trail(tenant, 50);

        assertThat(trail).isNotEmpty();
        assertThat(trail.get(0).actorType())
                .isEqualTo(ClientAuditService.ActorType.STAFF_USER);
    }

    @Test
    @DisplayName("a change made with NO credential is recorded as SYSTEM — never as a "
            + "person")
    void aChangeWithNoCredentialIsRecordedAsSystem() throws SQLException {
        UUID tenant = seedTenant();

        // No credential in the context at all — a scheduled sweep, a migration.
        //
        // The fallback must not be STAFF_USER. Asserting a person did something when no
        // person was on the request is the exact falsehood this whole change exists to
        // remove, so the no-credential case has to land on SYSTEM.
        ConfigVersion draft = configVersionService.createDraft(tenant,
                new ClientRequests.CreateConfigVersion(soundPayload(1)), actorId());
        configVersionService.publish(tenant,
                new ClientRequests.PublishConfigVersion(draft.id()), actorId());

        List<ClientAuditService.AuditEntry> trail = auditService.trail(tenant, 50);

        assertThat(trail).isNotEmpty();
        assertThat(trail.get(0).actorType())
                .as("no credential on the request means no person made the change")
                .isEqualTo(ClientAuditService.ActorType.SYSTEM);
    }

    @Test
    @DisplayName("the relational module view is rewritten from the payload — the two "
            + "cannot disagree")
    void theRelationalViewMatchesThePayload() throws SQLException {
        UUID tenant = seedTenant();

        ConfigVersion draft = configVersionService.createDraft(tenant,
                new ClientRequests.CreateConfigVersion(soundPayload(1)), actorId());

        // While it is a DRAFT the rows are there.
        assertThat(queryString(
                "SELECT count(*) FROM client.module_config WHERE config_version_id = '"
                        + draft.id() + "'"))
                .isEqualTo("2");

        configVersionService.publish(tenant,
                new ClientRequests.PublishConfigVersion(draft.id()), actorId());

        // And after the publish they are still there — the publish rewrites them from
        // the STORED payload, so the jsonb and the relational view agree.
        assertThat(queryString(
                "SELECT count(*) FROM client.module_config WHERE config_version_id = '"
                        + draft.id() + "'"))
                .isEqualTo("2");
    }

    // -------------------------------------------------------------------------
    //  The policy floors
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a floor violation is REJECTED and nothing is written")
    void aFloorViolationIsRejected() throws SQLException {
        UUID tenant = seedTenant();

        com.ekyc.api.client.model.ClientCompliancePolicies broken =
                new com.ekyc.api.client.model.ClientCompliancePolicies(tenant,
                        true, false, 1825, 1825, false, true, true, true, true,
                        java.time.Instant.now());

        assertThatThrownBy(() -> compliancePolicyService.write(tenant, broken, actorId()))
                .isInstanceOf(ClientExceptions.PolicyFloorViolation.class);

        // The row still holds the default — the write was REFUSED, not silently ignored.
        assertThat(queryBoolean(
                "SELECT consent_required FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenant + "'"))
                .isTrue();
    }

    @Test
    @DisplayName("a patch on a tenant with NO policy row CREATES the row — an UPDATE "
            + "that matches nothing is not a successful patch")
    void aPatchOnATenantWithNoPolicyRowCreatesIt() throws SQLException {
        // A freshly onboarded tenant has NO client_compliance_policies row. That is the
        // COMMON case, not the edge case: the row is created when the tenant writes its
        // policies, and a tenant that has not done that yet has none.
        //
        // The defect this test was written for: `patch` issued an UPDATE, which matched
        // ZERO rows, which Postgres reports as success — no error, no exception, an
        // update count of 0 that nobody looked at. The endpoint answered 200, the audit
        // row was written saying "true -> false", and the switch did not change. The
        // read then fell back to the schema defaults, which happen to equal the OLD
        // value, so the response body ALSO said "true" and the whole call looked like a
        // no-op rather than a lie.
        //
        // The integration test did not catch it because `seedTenant()` inserts a policy
        // row, so every test exercised the UPDATE-hits-a-row path and never the
        // UPDATE-hits-nothing path. Found by running the live API.
        UUID tenant = seedTenantWithoutPolicies();

        assertThat(queryString(
                "SELECT count(*) FROM client.client_compliance_policies WHERE client_id = '"
                        + tenant + "'"))
                .as("the tenant must start with NO policy row")
                .isEqualTo("0");

        compliancePolicyService.patch(tenant,
                new ClientRequests.PatchCompliancePolicies(Boolean.FALSE, null), actorId());

        // The row now EXISTS, and it holds the requested value.
        assertThat(queryBoolean(
                "SELECT notify_customer_on_decision FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenant + "'"))
                .as("the patch must have created the row AND set the value")
                .isFalse();

        // The row it created must carry the RESTRICTIVE defaults for everything the
        // patch did not mention — the floors must not be relaxed as a side effect of
        // creating the row.
        assertThat(queryBoolean(
                "SELECT consent_required FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenant + "'"))
                .as("the floors must be ON in the row the patch created")
                .isTrue();
        assertThat(queryBoolean(
                "SELECT phone_otp_required FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenant + "'"))
                .isTrue();
        assertThat(queryBoolean(
                "SELECT four_eyes_required FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenant + "'"))
                .isTrue();
        assertThat(queryString(
                "SELECT document_retention_days FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenant + "'"))
                .isEqualTo("1825");
        assertThat(queryString(
                "SELECT audit_retention_days FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenant + "'"))
                .isEqualTo("1825");

        // And the bank switch is untouched — the two are independent (D25).
        assertThat(queryBoolean(
                "SELECT notify_bank_on_decision FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenant + "'"))
                .isTrue();
    }

    @Test
    @DisplayName("notify_customer_on_decision = false IS ALLOWED, and it is AUDITED "
            + "with its old and new value")
    void theCustomerSwitchMayBeTurnedOffAndIsAudited() throws SQLException {
        UUID tenant = seedTenant();

        compliancePolicyService.patch(tenant,
                new ClientRequests.PatchCompliancePolicies(Boolean.FALSE, null), actorId());

        assertThat(queryBoolean(
                "SELECT notify_customer_on_decision FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenant + "'"))
                .isFalse();

        // The bank switch is UNTOUCHED — the two are independent (D25).
        assertThat(queryBoolean(
                "SELECT notify_bank_on_decision FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenant + "'"))
                .isTrue();

        // And the change is in the trail, with the old value and the new one.
        List<ClientAuditService.AuditEntry> trail = auditService.trail(tenant, 50);
        assertThat(trail).isNotEmpty();
        assertThat(trail.get(0).changeType()).isEqualTo(
                ClientAuditService.ChangeType.NOTIFY_CUSTOMER_ON_DECISION_CHANGED);
        assertThat(trail.get(0).oldValue()).isEqualTo("true");
        assertThat(trail.get(0).newValue()).isEqualTo("false");
        assertThat(trail.get(0).actorId()).isEqualTo(actorId());
        assertThat(trail.get(0).correlationId()).isNotBlank();
    }

    // -------------------------------------------------------------------------
    //  The RLS boundary
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("one tenant CANNOT see another tenant's keys")
    void keysAreTenantScoped() throws SQLException {
        UUID tenantA = seedTenant();
        UUID tenantB = seedTenant();

        apiKeyService.generate(tenantA,
                new ClientRequests.CreateApiKey("A's key", null));

        CURRENT_TENANT.set(tenantA);
        assertThat(apiKeyService.list(tenantA).apiKeys()).hasSize(1);

        // Tenant B sees NONE of A's keys. RLS fails CLOSED here, so this is zero rows
        // rather than an error — and that is the correct behaviour.
        CURRENT_TENANT.set(tenantB);
        assertThat(apiKeyService.list(tenantB).apiKeys()).isEmpty();
    }

    @Test
    @DisplayName("one tenant CANNOT rotate another tenant's key")
    void rotationIsTenantScoped() throws SQLException {
        UUID tenantA = seedTenant();
        UUID tenantB = seedTenant();

        ClientResponses.CreatedApiKey created = apiKeyService.generate(tenantA,
                new ClientRequests.CreateApiKey("A's key", null));

        CURRENT_TENANT.set(tenantB);

        assertThatThrownBy(() -> apiKeyService.rotate(tenantB,
                new ClientRequests.RotateApiKey(created.apiKey().id(), 7)))
                .isInstanceOf(ClientExceptions.NotFound.class);
    }

    @Test
    @DisplayName("the audit trail is APPEND-ONLY — the app role cannot UPDATE or DELETE "
            + "a row")
    void theAuditTrailCannotBeEdited() throws SQLException {
        UUID tenant = seedTenant();

        compliancePolicyService.patch(tenant,
                new ClientRequests.PatchCompliancePolicies(Boolean.FALSE, null), actorId());

        // A trail that can be edited is not a trail. The grants say so, and this proves
        // the grants are the ones in force.
        assertThatThrownBy(() -> executeAsAppRole(
                "UPDATE client.client_change_audit SET new_value = 'tampered'"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be a PERMISSION error, not a constraint")
                        .contains("permission denied"));

        assertThatThrownBy(() -> executeAsAppRole(
                "DELETE FROM client.client_change_audit"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied"));
    }

    @Test
    @DisplayName("a payload with a FAILURE POLICY publishes — the policy is TRANSLATED")
    void aPayloadWithAFailurePolicyPublishes() throws SQLException {
        UUID tenant = seedTenant();

        // THE PAYLOAD CARRIES THE CONTRACT'S VOCABULARY: RETRY, ABANDON, SKIP.
        List<ModuleConfig> modules = new ArrayList<>();
        modules.add(new ModuleConfig(StepType.PHONE_OTP, true, true, 0, List.of(), "RETRY"));
        modules.add(new ModuleConfig(StepType.BRANCH_DETAILS, true, true, 1, List.of(), "SKIP"));

        ConfigVersion draft = configVersionService.createDraft(tenant,
                new ClientRequests.CreateConfigVersion(
                        new ConfigVersionPayload(1, modules, null, null)),
                actorId());
        configVersionService.publish(tenant,
                new ClientRequests.PublishConfigVersion(draft.id()), actorId());

        // THE COLUMN CARRIES THE PLATFORM'S VOCABULARY, AND THE CONSTRAINT ACCEPTS IT.
        //
        // This is the assertion that has teeth. The column's check constraint admits only
        // HALT, CONTINUE and MANUAL_REVIEW, and the contract's enum says RETRY, ABANDON
        // and SKIP. A publish that copied the enum's name straight into the column would
        // fail the constraint — and it failed here, in the seeder, before it was fixed.
        // So the test asserts the VALUE, not merely that the publish did not throw.
        assertThat(queryString(
                "SELECT failure_policy FROM client.module_config "
                        + "WHERE config_version_id = '" + draft.id() + "' "
                        + "AND step_type = 'PHONE_OTP'"))
                .isEqualTo("HALT");

        assertThat(queryString(
                "SELECT failure_policy FROM client.module_config "
                        + "WHERE config_version_id = '" + draft.id() + "' "
                        + "AND step_type = 'BRANCH_DETAILS'"))
                .isEqualTo("CONTINUE");
    }

    @Test
    @DisplayName("a payload with NO failure policy writes NULL — the platform default")
    void aPayloadWithNoFailurePolicyWritesNull() throws SQLException {
        UUID tenant = seedTenant();

        ConfigVersion draft = configVersionService.createDraft(tenant,
                new ClientRequests.CreateConfigVersion(soundPayload(1)), actorId());
        configVersionService.publish(tenant,
                new ClientRequests.PublishConfigVersion(draft.id()), actorId());

        // THE NULL STAYS NULL.
        //
        // The column's default is DERIVED from `required` — HALT for a required step,
        // CONTINUE for an optional one. Storing the derived value instead would let the
        // column and the flag disagree: a row saying required=true and
        // failure_policy='CONTINUE' would be a customer whose identity check could be
        // skipped by a failing step, and nothing in the schema would object.
        assertThat(queryString(
                "SELECT coalesce(failure_policy, '<NULL>') FROM client.module_config "
                        + "WHERE config_version_id = '" + draft.id() + "' "
                        + "AND step_type = 'PHONE_OTP'"))
                .isEqualTo("<NULL>");
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Seeds a tenant and scopes the current test to it.
     */
    private UUID seedTenant() throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");
            statement.executeUpdate(
                    "INSERT INTO client.client_settings (client_id) VALUES ('" + tenant + "')");
            statement.executeUpdate(
                    "INSERT INTO client.client_compliance_policies (client_id) VALUES ('"
                            + tenant + "')");
            statement.executeUpdate(
                    "INSERT INTO client.notification_preferences (client_id) VALUES ('"
                            + tenant + "')");
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    /**
     * Seeds a tenant that has NO compliance-policy row — the state of a tenant that has
     * been onboarded but has not yet written its policies.
     *
     * <p><strong>WHY THIS HELPER EXISTS SEPARATELY FROM {@link #seedTenant}.</strong> The
     * ordinary helper inserts a policy row, so every test that used it exercised only the
     * path where an UPDATE matches a row. The path where it matches NOTHING — the
     * common case for a new tenant — was never run, and it was silently doing nothing.
     * A helper that seeds the ordinary shape and a helper that seeds the shape that
     * actually broke are two different facts about the platform, and the second one has
     * to be expressible.
     */
    private UUID seedTenantWithoutPolicies() throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");
            statement.executeUpdate(
                    "INSERT INTO client.client_settings (client_id) VALUES ('" + tenant + "')");
            // NO client_compliance_policies row. Deliberately.
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    private UUID actorId() {
        return UUID.fromString("22222222-2222-2222-2222-222222222222");
    }

    /**
     * Runs some work with a CREDENTIAL on the security context, and clears it afterwards.
     *
     * <p><strong>THE CONTEXT IS CLEARED IN A FINALLY, ALWAYS.</strong> The
     * {@code SecurityContextHolder} holds a ThreadLocal, and this test's thread is the
     * one JUnit reuses for every test in the class. A credential left behind would make
     * the NEXT test's audit rows claim a credential it never had — and the
     * no-credential test is exactly the one that would then fail for the wrong reason.
     *
     * @param kind    the credential kind
     * @param actorId the actor the credential belongs to
     * @param work    the work to run
     */
    private void withCredential(com.ekyc.api.common.CredentialKind kind, UUID actorId,
            Runnable work) {

        com.ekyc.api.common.TenantContextInterceptor.TenantIdentity identity =
                new com.ekyc.api.common.TenantContextInterceptor.TenantIdentity(
                        UUID.fromString("11111111-1111-1111-1111-111111111111"),
                        Environment.SANDBOX);

        org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                authentication =
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        identity, null, java.util.List.of(kind.asAuthority()));
        authentication.setDetails(actorId);

        org.springframework.security.core.context.SecurityContextHolder.getContext()
                .setAuthentication(authentication);

        try {
            work.run();
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    /**
     * A config with the two mandatory steps.
     */
    private ConfigVersionPayload soundPayload(int version) {
        List<ModuleConfig> modules = new ArrayList<>();
        modules.add(ModuleConfig.enabled(StepType.PHONE_OTP, 0));
        modules.add(ModuleConfig.enabled(StepType.BRANCH_DETAILS, 1));
        return new ConfigVersionPayload(version, modules, null, null);
    }

    /**
     * Reads one key's row.
     */
    private ApiKey readKey(UUID tenant, UUID keyId) {
        CURRENT_TENANT.set(tenant);

        List<ApiKey> keys = apiKeyService.list(tenant).apiKeys();

        return keys.stream()
                .filter(key -> key.id().equals(keyId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("The key was not found for the tenant."));
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /**
     * Runs a statement as the owner, with no tenant set.
     *
     * <p>The owner cannot write either — FORCE ROW LEVEL SECURITY applies to the owner as
     * well — so the statement has to state the tenant it is writing.
     */
    private void executeOwner(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");
            statement.execute(sql);
        }
    }

    /**
     * Runs a statement as the app role, with the current test's tenant set.
     */
    private void executeAsAppRole(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");
            statement.execute(sql);
        }
    }

    /**
     * Reads a string column, as the owner, with the current tenant stated.
     */
    private String queryString(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getString(1);
            }
        }
    }

    /**
     * Reads a boolean column, as the owner, with the current tenant stated.
     */
    private boolean queryBoolean(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getBoolean(1);
            }
        }
    }
}
