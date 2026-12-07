package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionProperties;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.idempotency.IdempotencyExceptions;
import com.ekyc.api.session.idempotency.IdempotencyProperties;
import com.ekyc.api.session.idempotency.IdempotencyRepository;
import com.ekyc.api.session.idempotency.IdempotencyService;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Scenario #17 — "a session-creation request with a repeated {@code Idempotency-Key}
 * returns the original session".
 *
 * <p><strong>WHY THIS IS IN THE SCENARIO SUITE AND NOT ONLY IN THE MODULE SUITE.</strong>
 * {@code IdempotencyModuleIT} proves the mechanism thoroughly — the record is written,
 * the fingerprint is stored, the handoff code is encrypted, five concurrent requests
 * create one session, a reused key with a different body is refused. All of that is
 * correct and all of it is about the RECORD.
 *
 * <p>Scenario #17 asks a different question, and the difference is the word
 * <strong>"returns"</strong>: what does the CALLER get back? A record that is written
 * correctly but whose stored response is not returned would satisfy every module test and
 * fail the scenario. So this file asserts the RESPONSE — the same session id, the same
 * handoff code, the same URL — and it asserts that the customer who replays the request
 * ends up in the same place, not a second place.
 *
 * <p><strong>AND THE POINT OF THE SCENARIO IS THE SECOND CALL.</strong> A bank retrying a
 * failed request is the reason the header exists. The retry must not create a second
 * session, must not issue a second handoff code, and must not reset the first session's
 * progress — because the customer may have already completed a step between the two
 * attempts.
 *
 * <p><strong>THE TENANT IS A REAL ONE, AND IT IS NOT THE SUPERUSER.</strong>
 * {@code ekyc_session_app} is NOSUPERUSER and NOBYPASSRLS.
 *
 * <p><strong>A FINDING FROM THE D110 BREAK, AND IT IS NOT A DEFECT.</strong> Removing
 * this scenario's fast-path lookup — the scoped read that finds the stored record and
 * replays it — left this file GREEN. That is not because the test is weak; it is because
 * the outcome is OVER-DETERMINED, and the platform has three independent paths that all
 * produce "the original session":
 *
 * <ol>
 *   <li>the step-1 scoped lookup finds the live record and replays it;</li>
 *   <li>the lookup misses, the claim's unique constraint fires, and the catch block
 *       replays the winner's record;</li>
 *   <li>the reclaim path's fallback reads the record and replays it.</li>
 * </ol>
 *
 * <p>All three were broken in turn and the file stayed green. So this file proves the
 * SCENARIO — the caller's observable outcome — and it does NOT prove which path served
 * it. The path-level proofs live in {@code IdempotencyModuleIT}, where the constraint
 * itself is the subject.
 *
 * <p><strong>THE BREAK THAT DOES GO RED IS THE ONE THE SCENARIO IS ABOUT.</strong>
 * Substituting a re-issued handoff code for the stored one turns this file red on
 * "the replay must return the ORIGINAL handoff code" — which is the assertion that
 * owns the stored-response mechanism, and the reason the scenario suite exists at all
 * alongside the module suite.
 */
@Testcontainers
class IdempotencyScenariosIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE = "ekyc_session_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private SessionTestFixture.Wiring wiring;

    private IdempotencyService idempotencyService;

    private UUID tenant;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "session", POSTGRES.getUsername(),
                "client", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "session", POSTGRES.getPassword(),
                "client", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        FlywayFactory flywayFactory = new FlywayFactory();
        Map<String, Flyway> flyways = flywayFactory.schemaFlyways(ownerDataSources, properties);
        flyways.get("client").migrate();
        flyways.get("session").migrate();

        SchemaDataSourceProperties appProperties = new SchemaDataSourceProperties();
        appProperties.setUrl(POSTGRES.getJdbcUrl());
        appProperties.setOwnerUsername(APP_ROLE);
        appProperties.setOwnerPassword(APP_ROLE_PASSWORD);
        appProperties.setOwnerUsernames(Map.of(
                "session", APP_ROLE,
                "client", APP_ROLE));
        appProperties.setOwnerPasswords(Map.of(
                "session", APP_ROLE_PASSWORD,
                "client", APP_ROLE_PASSWORD));

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(appProperties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");
    }

    @BeforeEach
    void setUp() throws Exception {
        wiring = SessionTestFixture.build(sessionDataSource, clientDataSource);
        tenant = seedTenant();

        IdempotencyProperties idempotencyProperties = new IdempotencyProperties();
        idempotencyProperties.setTtl(Duration.ofHours(24));

        idempotencyService = new IdempotencyService(
                new IdempotencyRepository(wiring.sessionTemplate()),
                wiring.tenantScope(),
                wiring.encryption(),
                idempotencyProperties,
                wiring.sessionProperties(),
                wiring.sessionService()::createWithinScope);
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #17 — A REPEATED IDEMPOTENCY-KEY RETURNS THE ORIGINAL SESSION
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#17 — a repeated Idempotency-Key returns the ORIGINAL session")
    void aRepeatedIdempotencyKeyReturnsTheOriginalSession() {
        String key = "bank-retry-key-001";
        SessionRequests.CreateSession request =
                new SessionRequests.CreateSession("CUST-S17", null);

        // THE FIRST REQUEST.
        IdempotencyService.CreatedSession first =
                idempotencyService.create(tenant, key, request);

        assertThat(first.session().sessionId())
                .as("the first request must create a session")
                .isNotNull();

        // THE RETRY — the same key, the same body.
        IdempotencyService.CreatedSession second =
                idempotencyService.create(tenant, key, request);

        // THE SECOND CALL WAS A REPLAY, NOT A SECOND CREATION.
        //
        // The flag is not part of the HTTP response — it exists for the log and for this
        // assertion. A platform that created a second session and returned the first
        // one's details would satisfy every assertion below, so the flag is checked too:
        // it is the difference between "replayed the original" and "built a new one and
        // dressed it up".
        assertThat(second.replayed())
                .as("SCENARIO #17 FAILED: the second call must be a REPLAY of the stored "
                        + "response, not a fresh creation")
                .isTrue();

        // THE SESSION ID IS THE SAME.
        assertThat(second.session().sessionId())
                .as("SCENARIO #17 FAILED: a repeated Idempotency-Key must return the ORIGINAL "
                        + "session. It returned %s instead of %s",
                        second.session().sessionId(), first.session().sessionId())
                .isEqualTo(first.session().sessionId());

        // AND THE HANDOFF CODE IS THE SAME.
        //
        // This is the half that matters for the customer. A replay that returned the right
        // session id but a NEW handoff code would still hand the bank two different
        // credentials for one journey — and the bank's retry, which was supposed to be
        // harmless, would invalidate the first code.
        assertThat(second.session().handoffCode())
                .as("SCENARIO #17 FAILED: the replay must return the ORIGINAL handoff code")
                .isEqualTo(first.session().handoffCode());

        // AND THE URL IS THE SAME.
        assertThat(second.session().handoffUrl())
                .as("SCENARIO #17 FAILED: the replay must return the ORIGINAL resume URL")
                .isEqualTo(first.session().handoffUrl());

        // AND ONLY ONE SESSION EXISTS.
        //
        // The response assertions above could all pass against a platform that created a
        // second session and returned the first one's details — so the row count is
        // asserted too.
        assertThat(sessionRowCount())
                .as("SCENARIO #17 FAILED: the retry must NOT have created a second session")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("#17 — the replay does NOT reset the original's progress")
    void theReplayDoesNotResetTheOriginalsProgress() throws Exception {
        String key = "bank-retry-key-002";
        IdempotencyService.CreatedSession first = idempotencyService.create(tenant, key,
                new SessionRequests.CreateSession("CUST-S17-PROGRESS", null));

        // THE CUSTOMER MAKES PROGRESS — the session's status moves on.
        //
        // The status is set directly because the session module has no journey-completion
        // path yet (a known gap, recorded in MASTER.md). What matters here is not HOW the
        // status changed but that it CHANGED — a replay must not roll it back.
        markSessionStatus(first.session().sessionId(), "IN_PROGRESS");
        assertThat(sessionStatus(first.session().sessionId())).isEqualTo("IN_PROGRESS");

        // THE RETRY.
        IdempotencyService.CreatedSession second = idempotencyService.create(tenant, key,
                new SessionRequests.CreateSession("CUST-S17-PROGRESS", null));

        assertThat(second.session().sessionId())
                .as("the replay must return the original session")
                .isEqualTo(first.session().sessionId());

        assertThat(sessionStatus(first.session().sessionId()))
                .as("SCENARIO #17 FAILED: the replay must not have reset the original "
                        + "session's state. A customer who completed a step between the "
                        + "original request and the bank's retry must not lose it")
                .isEqualTo("IN_PROGRESS");
    }

    @Test
    @DisplayName("#17 — a DIFFERENT key creates a DIFFERENT session")
    void aDifferentKeyCreatesADifferentSession() {
        // THE CONTROL.
        //
        // Without this, the scenario would pass against a platform that returned the same
        // session for EVERY request — which satisfies "a repeated key returns the original"
        // and breaks the platform. Two different keys are two different requests, and must
        // produce two different sessions.
        IdempotencyService.CreatedSession first = idempotencyService.create(tenant, "key-one",
                new SessionRequests.CreateSession("CUST-S17-A", null));
        IdempotencyService.CreatedSession second = idempotencyService.create(tenant, "key-two",
                new SessionRequests.CreateSession("CUST-S17-B", null));

        assertThat(second.session().sessionId())
                .as("the control: a DIFFERENT key must create a DIFFERENT session")
                .isNotEqualTo(first.session().sessionId());
    }

    @Test
    @DisplayName("#17 — the SAME key from TWO different tenants is TWO different requests")
    void theSameKeyFromTwoTenantsIsTwoDifferentRequests() throws Exception {
        // THE TENANT BOUNDARY ON THE KEY.
        //
        // An idempotency key is issued by a bank, so it is scoped to that bank. If the key
        // were global, one bank's retry would return another bank's session — and the
        // caller would be handed a session id it has no right to.
        UUID otherTenant = seedTenant();

        IdempotencyService.CreatedSession mine = idempotencyService.create(tenant, "shared-key",
                new SessionRequests.CreateSession("CUST-S17-MINE", null));
        IdempotencyService.CreatedSession theirs = idempotencyService.create(otherTenant,
                "shared-key", new SessionRequests.CreateSession("CUST-S17-THEIRS", null));

        assertThat(theirs.session().sessionId())
                .as("SCENARIO #17 FAILED: the same key from another tenant must be a DIFFERENT "
                        + "request — a shared key must never return another bank's session")
                .isNotEqualTo(mine.session().sessionId());
    }

    @Test
    @DisplayName("#17 — a key reused for a DIFFERENT body is REFUSED")
    void aKeyReusedForADifferentBodyIsRefused() {
        // THE REFUSAL.
        //
        // A key is a claim on a request. If the same key arrives with a DIFFERENT body, the
        // caller made a mistake — and returning the first response would answer a question
        // nobody asked, with a session for a different customer.
        String key = "bank-retry-key-003";
        idempotencyService.create(tenant, key,
                new SessionRequests.CreateSession("CUST-S17-FIRST", null));

        assertThatThrownBy(() -> idempotencyService.create(tenant, key,
                new SessionRequests.CreateSession("CUST-S17-SECOND", null)))
                .as("SCENARIO #17 FAILED: a key reused with a DIFFERENT body must be refused — "
                        + "returning the first response would hand the caller a session for a "
                        + "different customer")
                .isInstanceOf(IdempotencyExceptions.KeyReused.class);
    }

    // -------------------------------------------------------------------------
    //  THE FIXTURE
    // -------------------------------------------------------------------------

    /**
     * Counts the session rows for the tenant.
     *
     * @return the count
     */
    private int sessionRowCount() {
        return wiring.tenantScope().inScope(tenant, () -> {
            JdbcTemplate template = wiring.sessionTemplate();
            Integer count = template.queryForObject(
                    "SELECT count(*) FROM session.kyc_sessions", Integer.class);
            return count == null ? 0 : count;
        });
    }

    /**
     * Reads a session's status.
     *
     * @param sessionId the session
     * @return the status
     */
    private String sessionStatus(UUID sessionId) {
        return wiring.tenantScope().inScope(tenant, () -> wiring.sessionTemplate()
                .queryForObject("SELECT status FROM session.kyc_sessions WHERE id = ?",
                        String.class, sessionId));
    }

    /**
     * Sets a session's status, as the owner.
     *
     * @param sessionId the session
     * @param status    the status
     * @throws SQLException if the write fails
     */
    private void markSessionStatus(UUID sessionId, String status) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET status = '" + status + "' WHERE id = '"
                            + sessionId + "'");
        }
    }

    /**
     * Seeds a tenant with a published configuration carrying a PHONE_OTP step.
     *
     * @return the tenant
     * @throws Exception if the seed fails
     */
    private UUID seedTenant() throws Exception {
        UUID seeded = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + seeded + "', 'Bank " + seeded + "', 'SANDBOX', 'ACTIVE')");

            UUID version = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + version + "', '" + seeded + "', 1, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + seeded + "', '" + version + "', 'PHONE_OTP', true, true, 0, "
                            + "'[]'::jsonb)");
        }

        return seeded;
    }

    private static Connection ownerConnection() throws SQLException {
        return java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
