package com.ekyc.api.session.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.session.EncryptionProperties;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionProperties;
import com.ekyc.api.session.SessionService;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
 * Proves task 8.5 against a REAL database: a repeated {@code Idempotency-Key} returns the
 * ORIGINAL session, unchanged, and two simultaneous requests with the same key produce ONE
 * session.
 *
 * <p><strong>WHY A REAL DATABASE AND NOT A MOCK.</strong> Three of this task's properties
 * are statements about the DATABASE, and no mock can assert any of them:
 *
 * <ol>
 *   <li><strong>The ATOMICITY.</strong> "Two simultaneous requests with the same key must
 *       produce ONE session" is a statement about a unique constraint and the row lock
 *       Postgres takes on the violating insert. A mock cannot show it.</li>
 *   <li><strong>THE STORED RESPONSE.</strong> "A repeated key returns the ORIGINAL session
 *       — the same sessionId, the same handoff code" requires that the code be recoverable
 *       from the record, which is a fact about the column's contents.</li>
 *   <li><strong>THE SCOPE.</strong> The idempotency record is tenant-scoped and
 *       RLS-protected like everything else — a property of the policy.</li>
 * </ol>
 *
 * <p><strong>AND WHY THE CONCURRENCY TEST FIRES ALL FIVE AT ONCE.</strong> A test that
 * runs the requests one after another proves nothing about the race — the second request
 * would find the first's record and replay it, which is the easy path. The race only
 * exists when all five requests are in flight before any of them commits, so the test
 * holds them at a barrier and releases them together.
 */
@Testcontainers
class IdempotencyModuleIT {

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

    /**
     * The tenant the CURRENT test is scoped to.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private SessionService sessionService;

    private IdempotencyService idempotencyService;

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

        FlywayFactory factory = new FlywayFactory();
        Map<String, Flyway> flyways = factory.schemaFlyways(ownerDataSources, properties);
        flyways.get("client").migrate();
        flyways.get("session").migrate();

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(properties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");
    }

    @BeforeEach
    void setUp() {
        GatewayProperties gatewayProperties = new GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        JdbcTemplate sessionTemplate = new JdbcTemplate(sessionDataSource);
        JdbcTemplate clientTemplate = new JdbcTemplate(clientDataSource);

        SessionTenantScope tenantScope =
                new SessionTenantScope(sessionTemplate, gatewayProperties);

        ClientTenantScope clientTenantScope =
                new ClientTenantScope(clientTemplate, gatewayProperties);

        EncryptionProperties encryptionProperties = new EncryptionProperties();
        encryptionProperties.setMasterKey(Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        FieldEncryptionService encryption = new FieldEncryptionService(encryptionProperties);

        SessionProperties sessionProperties = new SessionProperties();
        sessionProperties.setWebBaseUrl("http://localhost:3000");

        sessionService = new SessionService(sessionTemplate, clientTemplate, tenantScope,
                clientTenantScope, sessionProperties, encryption);

        IdempotencyRepository repository = new IdempotencyRepository(sessionTemplate);
        IdempotencyProperties idempotencyProperties = new IdempotencyProperties();

        idempotencyService = new IdempotencyService(repository, tenantScope, encryption,
                idempotencyProperties, sessionProperties, sessionService::createWithinScope);
    }

    // -------------------------------------------------------------------------
    //  The repeated key returns the ORIGINAL session
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a repeated key returns the ORIGINAL session — the same sessionId")
    void aRepeatedKeyReturnsTheOriginalSession() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = idempotencyService
                .create(tenant, "key-001", new SessionRequests.CreateSession("CUST-001", null))
                .session();

        SessionResponses.CreatedSession second = idempotencyService
                .create(tenant, "key-001", new SessionRequests.CreateSession("CUST-001", null))
                .session();

        assertThat(second.sessionId()).isEqualTo(first.sessionId());
    }

    @Test
    @DisplayName("a repeated key returns the ORIGINAL handoff code and URL")
    void aRepeatedKeyReturnsTheOriginalHandoffCodeAndUrl() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = idempotencyService
                .create(tenant, "key-002", new SessionRequests.CreateSession("CUST-002", null))
                .session();

        SessionResponses.CreatedSession second = idempotencyService
                .create(tenant, "key-002", new SessionRequests.CreateSession("CUST-002", null))
                .session();

        // THE SAME CODE. The bank handed this code to the customer once; a retry must not
        // produce a second code, or the customer has two and no way to tell which is theirs.
        assertThat(second.handoffCode()).isEqualTo(first.handoffCode());
        assertThat(second.handoffUrl()).isEqualTo(first.handoffUrl());

        // THE EXPIRY IS COMPARED AT THE RESOLUTION THE DATABASE KEEPS.
        //
        // Postgres stores a timestamptz at MICROSECOND resolution, and the first
        // response's expiry is the in-memory Instant — which carries nanoseconds. The
        // replay's expiry comes back from the column, so it has been rounded to the
        // nearest microsecond.
        //
        // Comparing the two exactly would fail on a difference of less than a
        // microsecond, which is not a defect in anything — it is the database's
        // resolution. The assertion is that they are the same instant to within a
        // microsecond.
        assertThat(java.time.Duration.between(first.expiresAt(), second.expiresAt()).abs())
                .isLessThanOrEqualTo(java.time.Duration.ofNanos(1000));
    }

    @Test
    @DisplayName("a repeated key creates NO SECOND session row")
    void aRepeatedKeyCreatesNoSecondSessionRow() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        idempotencyService.create(tenant, "key-003",
                new SessionRequests.CreateSession("CUST-003", null));
        idempotencyService.create(tenant, "key-003",
                new SessionRequests.CreateSession("CUST-003", null));

        // THE COUNT IS THE POINT. The replay must not have created anything.
        Integer sessions = queryInt(
                "SELECT count(*) FROM session.kyc_sessions WHERE customer_reference = 'CUST-003'");
        assertThat(sessions).isEqualTo(1);
    }

    @Test
    @DisplayName("a repeated key does NOT reset the original's progress")
    void aRepeatedKeyDoesNotResetTheOriginalsProgress() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = idempotencyService
                .create(tenant, "key-004", new SessionRequests.CreateSession("CUST-004", null))
                .session();

        // Move the session on — a step was completed, a token was replaced.
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET status = 'ACCEPTED', current_step = "
                            + "'PHONE_OTP', current_step_index = 3, updated_at = now() "
                            + "WHERE id = '" + first.sessionId() + "'");
        }

        SessionResponses.CreatedSession replayed = idempotencyService
                .create(tenant, "key-004", new SessionRequests.CreateSession("CUST-004", null))
                .session();

        // The replay returns the SAME session — and it does not resurrect it. The row's
        // status is the session's own, and the replay did not write to it.
        assertThat(replayed.sessionId()).isEqualTo(first.sessionId());
        assertThat(queryString("SELECT status FROM session.kyc_sessions WHERE id = '"
                + first.sessionId() + "'")).isEqualTo("ACCEPTED");
        assertThat(queryString("SELECT current_step_index FROM session.kyc_sessions WHERE id = '"
                + first.sessionId() + "'")).isEqualTo("3");
    }

    // -------------------------------------------------------------------------
    //  The scope — (tenant, key)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the SAME key from TWO different tenants is TWO different requests")
    void theSameKeyFromTwoDifferentTenantsIsTwoDifferentRequests() throws SQLException {
        UUID tenantA = seedTenantWithPublishedConfig();
        UUID tenantB = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = idempotencyService
                .create(tenantA, "shared-key", new SessionRequests.CreateSession("CUST-A", null))
                .session();

        SessionResponses.CreatedSession second = idempotencyService
                .create(tenantB, "shared-key", new SessionRequests.CreateSession("CUST-B", null))
                .session();

        // DIFFERENT SESSIONS. The key is scoped to the tenant, so tenant B's request is
        // not a replay of tenant A's.
        assertThat(second.sessionId()).isNotEqualTo(first.sessionId());
        assertThat(second.handoffCode()).isNotEqualTo(first.handoffCode());
    }

    @Test
    @DisplayName("the session role canNOT read another tenant's idempotency record")
    void theSessionRoleCannotReadAnotherTenantsIdempotencyRecord() throws SQLException {
        UUID tenantA = seedTenantWithPublishedConfig();
        UUID tenantB = seedTenantWithPublishedConfig();

        idempotencyService.create(tenantA, "private-key",
                new SessionRequests.CreateSession("CUST-A", null));

        Integer count = queryAsAppRoleFor(tenantB,
                "SELECT count(*) FROM session.idempotency_keys WHERE idempotency_key = "
                        + "'private-key'");

        assertThat(count).isZero();
    }

    // -------------------------------------------------------------------------
    //  The body mismatch — a 409
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a key reused for a DIFFERENT body is refused")
    void aKeyReusedForADifferentBodyIsRefused() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        idempotencyService.create(tenant, "key-005",
                new SessionRequests.CreateSession("CUST-005", null));

        assertThatThrownBy(() -> idempotencyService.create(tenant, "key-005",
                new SessionRequests.CreateSession("CUST-005-DIFFERENT", null)))
                .isInstanceOf(IdempotencyExceptions.KeyReused.class);
    }

    @Test
    @DisplayName("a key reused for a DIFFERENT EMAIL is refused")
    void aKeyReusedForADifferentEmailIsRefused() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        idempotencyService.create(tenant, "key-006",
                new SessionRequests.CreateSession("CUST-006", "one@example.com"));

        assertThatThrownBy(() -> idempotencyService.create(tenant, "key-006",
                new SessionRequests.CreateSession("CUST-006", "two@example.com")))
                .isInstanceOf(IdempotencyExceptions.KeyReused.class);
    }

    @Test
    @DisplayName("a key reused for the SAME body in a DIFFERENT CASE is a replay, not a "
            + "conflict")
    void aKeyReusedForTheSameBodyInADifferentCaseIsAReplay() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = idempotencyService
                .create(tenant, "key-007",
                        new SessionRequests.CreateSession("CUST-007", "Customer@Example.COM"))
                .session();

        // The email is normalised before it is fingerprinted, because the platform
        // normalises it before storing it — so these are the same request.
        SessionResponses.CreatedSession second = idempotencyService
                .create(tenant, "key-007",
                        new SessionRequests.CreateSession("CUST-007", "customer@example.com"))
                .session();

        assertThat(second.sessionId()).isEqualTo(first.sessionId());
    }

    @Test
    @DisplayName("a refused key mismatch creates NO second session")
    void aRefusedKeyMismatchCreatesNoSecondSession() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        idempotencyService.create(tenant, "key-008",
                new SessionRequests.CreateSession("CUST-008", null));

        assertThatThrownBy(() -> idempotencyService.create(tenant, "key-008",
                new SessionRequests.CreateSession("CUST-008-OTHER", null)))
                .isInstanceOf(IdempotencyExceptions.KeyReused.class);

        Integer sessions = queryInt(
                "SELECT count(*) FROM session.kyc_sessions WHERE customer_reference = 'CUST-008'");
        assertThat(sessions).isEqualTo(1);
    }

    // -------------------------------------------------------------------------
    //  The concurrency — the mandated test
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("FIVE CONCURRENT requests with the same key create ONE session")
    void fiveConcurrentRequestsWithTheSameKeyCreateOneSession() throws Exception {
        UUID tenant = seedTenantWithPublishedConfig();

        int callers = 5;

        ExecutorService pool = Executors.newFixedThreadPool(callers);

        // THE BARRIER. Every thread waits here until all five have arrived, so they are
        // released into the race together. Without it, the first thread would finish
        // before the fifth had even started, and the test would prove only the easy
        // sequential path.
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch go = new CountDownLatch(1);

        List<Future<IdempotencyService.CreatedSession>> futures = new ArrayList<>();

        try {
            for (int index = 0; index < callers; index++) {
                final int caller = index;

                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);

                    // EVERY CALLER SENDS THE SAME REQUEST — the same customer
                    // reference, the same key. That is what a RETRY IS: the bank
                    // firing the same call again because it did not get an answer.
                    //
                    // WHY THE SAME CUSTOMER REFERENCE DOES NOT CONFOUND THE PROOF.
                    //
                    // The five session INSERTs would all carry the same customer
                    // reference, and V1's partial unique index
                    // idx_kyc_sessions_active_customer would refuse four of them.
                    //
                    // BUT ONLY THE WINNER EVER REACHES THE SESSION INSERT. The claim
                    // comes FIRST, and the claim's unique constraint on
                    // (client_id, idempotency_key) refuses the other four before they
                    // get there. So the customer index never fires — the idempotency
                    // constraint is the only thing that decides the race.
                    //
                    // THIS TEST ALONE CANNOT PROVE IT, THOUGH, AND THAT IS WHY THE
                    // NEXT TEST EXISTS. Deleting the idempotency constraint does not
                    // make THIS test fail: the customer index refuses the four losers,
                    // the idempotency service catches that violation and replays the
                    // winner's record, and the outcome is the same either way. The
                    // proof needs requests the customer index cannot touch — see
                    // fiveConcurrentRequestsWithTheSameKeyAndDifferentBodiesCollapseToOneSession.
                    return idempotencyService.create(tenant, "concurrent-key",
                            new SessionRequests.CreateSession("CUST-CONCURRENT", null));
                }));
            }

            // Wait for all five to be parked at the barrier, then release them.
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            // EVERY CALLER GETS A SESSION ID, AND THEY ARE ALL THE SAME ONE.
            //
            // No caller is refused. The losers do not get an error — they get the
            // winner's session. That is the task's "handle the violation by reading the
            // stored response", and it is what makes the feature usable: a bank that
            // fires five retries at once gets five copies of the same answer, not one
            // answer and four failures.
            List<UUID> sessionIds = new ArrayList<>();
            List<String> codes = new ArrayList<>();

            for (Future<IdempotencyService.CreatedSession> future : futures) {
                IdempotencyService.CreatedSession result = future.get(30, TimeUnit.SECONDS);
                sessionIds.add(result.session().sessionId());
                codes.add(result.session().handoffCode());
            }

            assertThat(sessionIds).hasSize(callers);
            assertThat(sessionIds).allMatch(id -> id.equals(sessionIds.get(0)));
            assertThat(codes).allMatch(code -> code.equals(codes.get(0)));
        } finally {
            pool.shutdownNow();
        }

        // AND EXACTLY ONE SESSION ROW EXISTS. This is the assertion the task asks for,
        // and it is the one a mock could not make.
        //
        Integer sessions = queryInt(
                "SELECT count(*) FROM session.kyc_sessions WHERE customer_reference = "
                        + "'CUST-CONCURRENT'");
        assertThat(sessions).isEqualTo(1);

        // AND EXACTLY ONE IDEMPOTENCY RECORD.
        Integer records = queryInt(
                "SELECT count(*) FROM session.idempotency_keys WHERE idempotency_key = "
                        + "'concurrent-key'");
        assertThat(records).isEqualTo(1);
    }

    @Test
    @DisplayName("FIVE CONCURRENT requests with DIFFERENT keys create FIVE sessions")
    void fiveConcurrentRequestsWithDifferentKeysCreateFiveSessions() throws Exception {
        UUID tenant = seedTenantWithPublishedConfig();

        int callers = 5;

        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch go = new CountDownLatch(1);

        List<Future<IdempotencyService.CreatedSession>> futures = new ArrayList<>();

        try {
            for (int index = 0; index < callers; index++) {
                final int caller = index;

                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);

                    return idempotencyService.create(tenant, "distinct-key-" + caller,
                            new SessionRequests.CreateSession("CUST-DISTINCT-" + caller, null));
                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            List<UUID> sessionIds = new ArrayList<>();
            for (Future<IdempotencyService.CreatedSession> future : futures) {
                sessionIds.add(future.get(30, TimeUnit.SECONDS).session().sessionId());
            }

            assertThat(sessionIds).doesNotHaveDuplicates();
        } finally {
            pool.shutdownNow();
        }

        Integer sessions = queryInt(
                "SELECT count(*) FROM session.kyc_sessions WHERE customer_reference LIKE "
                        + "'CUST-DISTINCT-%'");
        assertThat(sessions).isEqualTo(callers);
    }

    @Test
    @DisplayName("FIVE CONCURRENT requests with the same key and DIFFERENT bodies create ONE "
            + "session and refuse the other four — and NOTHING but the idempotency constraint "
            + "can produce that")
    void fiveConcurrentRequestsWithTheSameKeyAndDifferentBodiesCollapseToOneSession()
            throws Exception {
        UUID tenant = seedTenantWithPublishedConfig();

        int callers = 5;

        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch go = new CountDownLatch(1);

        List<Future<IdempotencyService.CreatedSession>> futures = new ArrayList<>();

        try {
            for (int index = 0; index < callers; index++) {
                final int caller = index;

                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);

                    // THE SAME KEY, AND A DIFFERENT CUSTOMER REFERENCE EACH TIME.
                    //
                    // THIS IS THE TEST THAT PROVES THE CONSTRAINT, AND IT EXISTS BECAUSE
                    // THE MANDATED TEST ALONE CANNOT.
                    //
                    // The mandated test fires the SAME request five times, so all five
                    // carry the same customer reference. That means V1's partial unique
                    // index — idx_kyc_sessions_active_customer, "one active session per
                    // (tenant, customerReference)" — ALSO collapses them. Deleting the
                    // idempotency constraint does not make the mandated test fail, because
                    // the customer index is doing the work the test claims to be proving.
                    //
                    // A test that passes with the mechanism it claims to prove deleted is
                    // not testing that mechanism. So the references are made DISTINCT
                    // here, and the customer index CANNOT fire — no two of these requests
                    // could ever collide on the customer. The only thing left that can
                    // collapse five requests into one session is the idempotency
                    // constraint on (client_id, idempotency_key).
                    //
                    // AND THE BODIES DIFFER, SO THE LOSERS ARE REFUSED WITH A 409 rather
                    // than replayed. That is the spec's rule — "if the request body
                    // differs from the original for the same key, that is a client error" —
                    // and it is the stricter outcome: the key is one request's, and a
                    // different body does not get that request's answer.
                    return idempotencyService.create(tenant, "shared-key-collapsing",
                            new SessionRequests.CreateSession("CUST-SHARED-" + caller, null));
                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            // EXACTLY ONE CALLER WON. The other four are refused with a conflict,
            // because the key was already used for a different body.
            List<UUID> won = new ArrayList<>();
            int refused = 0;

            for (Future<IdempotencyService.CreatedSession> future : futures) {
                try {
                    won.add(future.get(30, TimeUnit.SECONDS).session().sessionId());
                } catch (ExecutionException e) {
                    assertThat(e.getCause())
                            .isInstanceOf(IdempotencyExceptions.KeyReused.class);
                    refused++;
                }
            }

            assertThat(won).hasSize(1);
            assertThat(refused).isEqualTo(callers - 1);

            // AND EXACTLY ONE SESSION ROW — despite five different customer references
            // having been asked for. With the constraint removed, this would be five.
            Integer sessions = queryInt(
                    "SELECT count(*) FROM session.kyc_sessions WHERE customer_reference LIKE "
                            + "'CUST-SHARED-%' AND client_id = '" + tenant + "'");
            assertThat(sessions).isEqualTo(1);

            // AND EXACTLY ONE IDEMPOTENCY RECORD, carrying the winner's session.
            Integer records = queryInt(
                    "SELECT count(*) FROM session.idempotency_keys WHERE idempotency_key = "
                            + "'shared-key-collapsing' AND client_id = '"
                            + tenant + "'");
            assertThat(records).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    //  The stored record
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the stored handoff code is ENCRYPTED — never in plaintext")
    void theStoredHandoffCodeIsEncrypted() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession created = idempotencyService
                .create(tenant, "key-009", new SessionRequests.CreateSession("CUST-009", null))
                .session();

        byte[] stored = queryBytes(
                "SELECT handoff_code_ciphertext FROM session.idempotency_keys WHERE "
                        + "idempotency_key = 'key-009'");

        assertThat(stored).isNotNull();
        // The ciphertext does NOT contain the plaintext.
        assertThat(new String(stored, java.nio.charset.StandardCharsets.UTF_8))
                .doesNotContain(created.handoffCode());
    }

    @Test
    @DisplayName("the record stores the request's FINGERPRINT, not the request body")
    void theRecordStoresTheFingerprintNotTheBody() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        idempotencyService.create(tenant, "key-010",
                new SessionRequests.CreateSession("CUST-010", "customer@example.com"));

        String fingerprint = queryString(
                "SELECT request_fingerprint FROM session.idempotency_keys WHERE "
                        + "idempotency_key = 'key-010'");

        // It is a SHA-256 hex digest, and it is not the email.
        assertThat(fingerprint).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(fingerprint).doesNotContain("customer@example.com");
    }

    @Test
    @DisplayName("the record expires after TWENTY-FOUR HOURS")
    void theRecordExpiresAfterTwentyFourHours() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        idempotencyService.create(tenant, "key-011",
                new SessionRequests.CreateSession("CUST-011", null));

        java.time.Instant expiry = queryInstant(
                "SELECT expires_at FROM session.idempotency_keys WHERE idempotency_key = "
                        + "'key-011'");

        java.time.Duration window = java.time.Duration.between(java.time.Instant.now(), expiry);
        assertThat(window).isBetween(java.time.Duration.ofHours(23),
                java.time.Duration.ofHours(24).plusMinutes(1));
    }

    @Test
    @DisplayName("an EXPIRED record is treated as absent — the key may be used again")
    void anExpiredRecordIsTreatedAsAbsent() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = idempotencyService
                .create(tenant, "key-012", new SessionRequests.CreateSession("CUST-012", null))
                .session();

        // Move the record's expiry into the past.
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.idempotency_keys SET expires_at = now() - interval '1 "
                            + "minute' WHERE idempotency_key = 'key-012'");
        }

        // THE SAME KEY NOW CREATES A NEW SESSION. The TTL is enforced by the read, and
        // the read is what decides whether a key is live.
        //
        // Note that the customer reference is different — the same reference would hit the
        // "one active session per customer" rule, which is task 8.6's, not this task's.
        SessionResponses.CreatedSession second = idempotencyService
                .create(tenant, "key-012", new SessionRequests.CreateSession("CUST-012-NEW", null))
                .session();

        assertThat(second.sessionId()).isNotEqualTo(first.sessionId());
    }

    // -------------------------------------------------------------------------
    //  No key at all
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("NO key means the ordinary behaviour — every request creates a session")
    void noKeyMeansTheOrdinaryBehaviour() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = idempotencyService
                .create(tenant, null, new SessionRequests.CreateSession("CUST-013", null))
                .session();

        SessionResponses.CreatedSession second = idempotencyService
                .create(tenant, null, new SessionRequests.CreateSession("CUST-013-2", null))
                .session();

        assertThat(second.sessionId()).isNotEqualTo(first.sessionId());

        // AND NO IDEMPOTENCY RECORD WAS WRITTEN FOR THIS TENANT.
        //
        // The count is scoped to the tenant, and it has to be: the owner connection in
        // these tests is the Testcontainers superuser, and a superuser bypasses RLS
        // entirely — so an unscoped count would see every other test's records too.
        Integer records = queryInt(
                "SELECT count(*) FROM session.idempotency_keys WHERE client_id = '"
                        + tenant + "'");
        assertThat(records).isZero();
    }

    @Test
    @DisplayName("an EMPTY key is refused — it is not treated as no key at all")
    void anEmptyKeyIsRefused() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        assertThatThrownBy(() -> idempotencyService.create(tenant, "   ",
                new SessionRequests.CreateSession("CUST-014", null)))
                .isInstanceOf(IdempotencyExceptions.InvalidKey.class);
    }

    @Test
    @DisplayName("an over-long key is refused")
    void anOverLongKeyIsRefused() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        String tooLong = "k".repeat(256);

        assertThatThrownBy(() -> idempotencyService.create(tenant, tooLong,
                new SessionRequests.CreateSession("CUST-015", null)))
                .isInstanceOf(IdempotencyExceptions.InvalidKey.class);
    }

    @Test
    @DisplayName("a key with surrounding WHITESPACE is the same key")
    void aKeyWithSurroundingWhitespaceIsTheSameKey() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = idempotencyService
                .create(tenant, "key-016", new SessionRequests.CreateSession("CUST-016", null))
                .session();

        SessionResponses.CreatedSession second = idempotencyService
                .create(tenant, "  key-016  ", new SessionRequests.CreateSession("CUST-016", null))
                .session();

        assertThat(second.sessionId()).isEqualTo(first.sessionId());
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Seeds a tenant WITH a published configuration version — the precondition for a
     * session.
     */
    private UUID seedTenantWithPublishedConfig() throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");

            UUID versionId = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + versionId + "', '" + tenant + "', 1, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, step_type, "
                            + "enabled, required, position, depends_on) VALUES ('" + tenant
                            + "', '" + versionId + "', 'PHONE_OTP', true, true, 0, '[]'::jsonb)");
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
    }

    /**
     * Reads a string as the OWNER, with the current tenant stated.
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
     * Reads an integer as the OWNER, with the current tenant stated.
     */
    private Integer queryInt(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    /**
     * Reads an instant as the OWNER, with the current tenant stated.
     */
    private java.time.Instant queryInstant(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getTimestamp(1).toInstant();
            }
        }
    }

    /**
     * Reads a byte array as the OWNER, with the current tenant stated.
     */
    private byte[] queryBytes(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getBytes(1);
            }
        }
    }

    /**
     * Counts rows as the APP ROLE, for a SPECIFIC tenant.
     */
    private Integer queryAsAppRoleFor(UUID tenant, String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }
}
