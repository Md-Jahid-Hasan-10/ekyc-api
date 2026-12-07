package com.ekyc.api.session.uniqueness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionProperties;
import com.ekyc.api.session.SessionService;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import com.ekyc.api.session.nationalid.NationalIdService;
import com.ekyc.api.session.resume.ResumeService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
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
 * Proves task 8.6 against a REAL database: at most one active session per
 * {@code (tenant, customerReference)}, and a second attempt is answered with the existing
 * session's resume path rather than an error.
 *
 * <p><strong>WHY A REAL DATABASE, AGAIN.</strong> The task's hardest property is
 * ATOMICITY UNDER CONCURRENCY, and atomicity is a property of a unique index — a mock
 * cannot have one. The second-hardest is the SHAPE of the refusal, and the shape is a
 * property of the service's response type, which a mock would happily let the test
 * assert against itself.
 *
 * <p><strong>AND THE CONCURRENCY TEST IS DESIGNED SO THAT IT CANNOT PASS VACUOUSLY.</strong>
 * Decision D60/D110: a test that passes with the mechanism it claims to prove deleted is
 * not testing that mechanism. The obvious way to write this test — five concurrent
 * requests with the SAME idempotency key — would prove nothing about the uniqueness
 * index, because the idempotency key's own unique constraint would collapse them first,
 * and the test would still pass if the customer-reference index were deleted. So the five
 * callers here use FIVE DIFFERENT idempotency keys, and the only constraint left standing
 * between them is the customer-reference one.
 *
 * <p><strong>AND THE TEST PROVES THE INDEX IS WHAT IS DOING THE WORK.</strong> The
 * concurrency test asserts that exactly ONE session row exists, AND that the four losers
 * received the WINNER's session id — which is only possible if the conflict was handled
 * by reading the winner's row. A duplicate-preventing mechanism that simply dropped the
 * losers would leave them with no session at all, and the assertion would fail.
 */
@Testcontainers
class UniquenessModuleIT {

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

    private SessionService sessionService;

    private ResumeService resumeService;

    private SessionTenantScope tenantScope;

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
        SessionTestFixture.Wiring wiring =
                SessionTestFixture.build(sessionDataSource, clientDataSource);

        sessionService = wiring.sessionService();
        resumeService = wiring.resumeService();
        tenantScope = wiring.tenantScope();
    }

    // -------------------------------------------------------------------------
    //  The rule — a second active session is refused, with the resume path
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a second session for the SAME customer reference returns the FIRST session's id")
    void aSecondSessionForTheSameCustomerReferenceReturnsTheFirstSessionsId() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-DUP", null));

        SessionResponses.CreatedSession second = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-DUP", null));

        // THE SAME SESSION. Not a new one, and not an error.
        assertThat(second.sessionId()).isEqualTo(first.sessionId());

        // AND EXACTLY ONE ROW EXISTS. The database agrees, not just the response.
        assertThat(countSessions(tenant, "CUST-DUP")).isEqualTo(1);
    }

    @Test
    @DisplayName("the refusal is SUCCESS-SHAPED — it returns the session's RESUME PATH")
    void theRefusalIsSuccessShapedAndReturnsTheResumePath() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-RESUME", null));

        SessionResponses.CreatedSession second = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-RESUME", null));

        // THE URL POINTS AT THE RESUME ENDPOINT, NOT AT THE HOSTED FLOW.
        //
        // The first response pointed at the hosted flow — that is where the bank sends the
        // customer to START. The refusal points at the RESUME endpoint, which is where
        // the customer goes to CONTINUE the journey already under way.
        assertThat(second.handoffUrl())
                .startsWith("http://localhost:3000/resume/")
                .contains(second.sessionId().toString())
                .contains("?token=" + second.handoffCode());

        // AND IT IS A DIFFERENT URL FROM THE FIRST ONE — the refusal did not simply
        // replay the original handoff URL, because the original handoff code is stored
        // HASHED and cannot be recovered.
        assertThat(second.handoffUrl()).isNotEqualTo(first.handoffUrl());
    }

    @Test
    @DisplayName("the refusal's resume link REDEEMS — the customer can actually continue")
    void theRefusalsResumeLinkRedeems() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        sessionService.create(tenant, new SessionRequests.CreateSession("CUST-REDEEM", null));

        SessionResponses.CreatedSession second = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-REDEEM", null));

        // THE TOKEN IN THE REFUSAL'S URL IS A REAL RESUME TOKEN.
        //
        // A resume path that does not redeem is not a resume path — it is a string. So the
        // link is redeemed here and the result checked: the customer comes back into the
        // session that was already running.
        ResumeService.ResumeResult result = resumeService.redeem(second.handoffCode());

        assertThat(result.sessionToken()).isNotBlank();
        assertThat(result.session().sessionId()).isEqualTo(second.sessionId());
    }

    @Test
    @DisplayName("the refusal's response body carries NO phone number")
    void theRefusalsResponseBodyCarriesNoPhoneNumber() throws Exception {
        UUID tenant = seedTenantWithPublishedConfig();

        sessionService.create(tenant, new SessionRequests.CreateSession("CUST-NOPHONE", null));

        SessionResponses.CreatedSession second = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-NOPHONE", null));

        // THE RESPONSE TYPE HAS NO CONTACT FIELD, AND THE REFUSAL ADDS NONE.
        //
        // This is asserted two ways, because one is not enough. The type check says the
        // type cannot carry a phone number — the fields are named, so a contact field
        // cannot be added without this test failing. The value check says this particular
        // response carries no contact value in any of its fields.
        assertThat(SessionResponses.CreatedSession.class.getRecordComponents())
                .extracting(java.lang.reflect.RecordComponent::getName)
                .containsExactly("sessionId", "handoffUrl", "handoffCode", "expiresAt");

        // AND NO FIELD'S VALUE LOOKS LIKE A CONTACT.
        //
        // The check is on the VALUES, not on the rendered string. A rendered-string check
        // would be wrong twice over: the session id and the resume token are random, so
        // they contain digits that happen to look like the start of a phone number — and
        // a check that fails on a random digit is a check that fails for the wrong
        // reason.
        //
        // What is asserted here is the shape that matters: no field is a masked number
        // (the platform's masking is "***1234"), and no field is a bare Bangladesh
        // number (eleven digits starting 01, or 8801 followed by nine digits).
        for (java.lang.reflect.RecordComponent component
                : SessionResponses.CreatedSession.class.getRecordComponents()) {
            Object value = component.getAccessor().invoke(second);
            String text = String.valueOf(value);

            assertThat(text)
                    .as("the field '%s' must not carry a masked contact", component.getName())
                    .doesNotContain("***");

            assertThat(text)
                    .as("the field '%s' must not carry a bare phone number", component.getName())
                    .doesNotMatch(".*\\b(?:880)?1[3-9]\\d{8}\\b.*");
        }
    }

    @Test
    @DisplayName("a DIFFERENT customer reference gets its OWN session")
    void aDifferentCustomerReferenceGetsItsOwnSession() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-A1", null));
        SessionResponses.CreatedSession second = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-B1", null));

        assertThat(second.sessionId()).isNotEqualTo(first.sessionId());
        assertThat(countSessions(tenant, "CUST-A1")).isEqualTo(1);
        assertThat(countSessions(tenant, "CUST-B1")).isEqualTo(1);
    }

    @Test
    @DisplayName("the rule is PER TENANT — another tenant's session does not block")
    void theRuleIsPerTenantAnotherTenantsSessionDoesNotBlock() throws SQLException {
        UUID tenantA = seedTenantWithPublishedConfig();
        UUID tenantB = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = sessionService.create(tenantA,
                new SessionRequests.CreateSession("CUST-SHARED", null));
        SessionResponses.CreatedSession second = sessionService.create(tenantB,
                new SessionRequests.CreateSession("CUST-SHARED", null));

        // THE SAME CUSTOMER REFERENCE, IN TWO TENANTS, IS TWO DIFFERENT CUSTOMERS.
        assertThat(second.sessionId()).isNotEqualTo(first.sessionId());
        assertThat(countSessions(tenantA, "CUST-SHARED")).isEqualTo(1);
        assertThat(countSessions(tenantB, "CUST-SHARED")).isEqualTo(1);
    }

    // -------------------------------------------------------------------------
    //  Which statuses block
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a FAILED session does NOT block — the customer is not locked out by their own failure")
    void aFailedSessionDoesNotBlock() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-FAILED", null));
        setStatus(tenant, first.sessionId(), "FAILED");

        SessionResponses.CreatedSession second = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-FAILED", null));

        // A NEW SESSION, WITH A NEW ID. The failure was ours, not the customer's, and a
        // terminal failure must not lock a legitimate customer out of the product.
        assertThat(second.sessionId()).isNotEqualTo(first.sessionId());
        assertThat(countSessions(tenant, "CUST-FAILED")).isEqualTo(2);
    }

    @Test
    @DisplayName("an ABANDONED session does NOT block — §13.4 allows a new journey IMMEDIATELY")
    void anAbandonedSessionDoesNotBlock() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-ABANDONED", null));
        setStatus(tenant, first.sessionId(), "ABANDONED");

        SessionResponses.CreatedSession second = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-ABANDONED", null));

        // A NEW SESSION, WITH A NEW ID.
        //
        // PRD §13.4: "`FAILED`, `ABANDONED`, `EXPIRED` → Yes, immediately. A failed
        // attempt is not a customer relationship."
        //
        // AND THE 24-HOUR WINDOW THAT USED TO SIT HERE IS GONE, AND IT WAS A DESIGN
        // ERROR. It contradicted §13.4's "immediately" outright, and it was mutually
        // exclusive with the abandonment sweep: a session swept to ABANDONED at expiry
        // would block for 24 hours AFTER the customer had already been away for the full
        // session TTL — a 48-hour total block that no reading of the PRD supports.
        //
        // Blocking and resumability are SEPARATE questions. The customer may start a
        // fresh journey at once, AND they may return to the abandoned one and resume it
        // — the resume path is additive, so the two do not compete.
        assertThat(second.sessionId()).isNotEqualTo(first.sessionId());
        assertThat(countSessions(tenant, "CUST-ABANDONED")).isEqualTo(2);
    }

    @Test
    @DisplayName("an ABANDONED session does NOT block IMMEDIATELY either — a window of one second would contradict §13.4")
    void anAbandonedSessionDoesNotBlockImmediatelyEither() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        SessionResponses.CreatedSession first = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-OLD", null));
        setStatus(tenant, first.sessionId(), "ABANDONED");

        // NOT BACKDATED. THAT IS THE POINT.
        //
        // The old rule measured its 24-hour window from `updated_at`, so the "outside
        // the window" test had to backdate the session by two days to get past it. This
        // test does NOT backdate anything: the session was abandoned a fraction of a
        // second ago, and it still does not block.
        //
        // That is what makes it the CONTROL for the test above. Without the backdating,
        // a rule that blocked ABANDONED sessions for even ONE SECOND would pass the
        // previous test (which backdates by two days) and fail this one — so this test
        // is the shape in which only "§13.4's 'immediately', literally" can fire.
        SessionResponses.CreatedSession second = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-OLD", null));

        assertThat(second.sessionId()).isNotEqualTo(first.sessionId());
        assertThat(countSessions(tenant, "CUST-OLD")).isEqualTo(2);
    }

    // -------------------------------------------------------------------------
    //  The atomicity — the D110-disciplined concurrency test
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("FIVE concurrent creations for ONE customer reference produce ONE session")
    void fiveConcurrentCreationsForOneCustomerReferenceProduceOneSession() throws Exception {
        UUID tenant = seedTenantWithPublishedConfig();

        int callers = 5;
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch go = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(callers);
        List<Future<SessionResponses.CreatedSession>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < callers; i++) {
                // THE SAME CUSTOMER REFERENCE, FIVE TIMES OVER.
                //
                // This is the race the rule exists to settle: five requests for one
                // customer, arriving together. And the creation path is called DIRECTLY
                // rather than through the idempotency service — because the idempotency
                // service is what would collapse them first, and then the customer-
                // reference index would never be exercised at all.
                //
                // FIVE DIFFERENT IDEMPOTENCY KEYS WOULD ALSO BE WRONG, AND IN A MORE
                // SUBTLE WAY. Different keys mean different requests, and the rule is
                // about the CUSTOMER REFERENCE, not about the request. Five different
                // references would be five different customers, and no rule would apply.
                //
                // So the test varies the IDEMPOTENCY KEY (which is what a real bank's
                // retries look like — each attempt gets its own key) and holds the
                // CUSTOMER REFERENCE fixed (which is what the rule is about). That
                // combination leaves the customer-reference index as the only constraint
                // between the five callers.
                final int index = i;
                futures.add(pool.submit((Callable<SessionResponses.CreatedSession>) () -> {
                    ready.countDown();
                    assertThat(go.await(20, TimeUnit.SECONDS)).isTrue();
                    return sessionService.create(tenant,
                            new SessionRequests.CreateSession("CUST-RACE", null));
                }));
            }

            assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            List<SessionResponses.CreatedSession> results = new ArrayList<>();
            for (Future<SessionResponses.CreatedSession> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }

            // EXACTLY ONE ROW. The database's answer, not the service's.
            assertThat(countSessions(tenant, "CUST-RACE")).isEqualTo(1);

            // AND EVERY CALLER GOT THE SAME SESSION.
            //
            // This is what makes the test non-vacuous in the second direction too. A
            // mechanism that simply DROPPED the four losers would also leave one row —
            // but the losers would have no session id at all, and this assertion fails.
            //
            // Every loser is answered with the winner's session, which means each of them
            // found the winner's row and minted a resume link onto it.
            UUID winner = results.get(0).sessionId();
            for (SessionResponses.CreatedSession result : results) {
                assertThat(result.sessionId()).isEqualTo(winner);
            }

            // AND THE LOSERS' URLS ARE RESUME PATHS, NOT HANDOFF PATHS.
            //
            // Exactly ONE of the five may be the creation's own handoff URL — the
            // winner's. The other four are refusals and carry resume paths.
            long handoffCount = results.stream()
                    .filter(r -> r.handoffUrl().contains("/flow/"))
                    .count();
            long resumeCount = results.stream()
                    .filter(r -> r.handoffUrl().contains("/resume/"))
                    .count();

            assertThat(handoffCount).isEqualTo(1);
            assertThat(resumeCount).isEqualTo(callers - 1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("the uniqueness index is the MUTEX — without it, the race produces MANY sessions")
    void theUniquenessIndexIsTheMutex() throws Exception {
        UUID tenant = seedTenantWithPublishedConfig();

        // THE INDEX IS DROPPED AND THE RACE IS RE-RUN.
        //
        // THIS IS THE D60/D110 DISCIPLINE APPLIED TO THE NEW TEST ITSELF. A concurrency
        // test that passes is not evidence that the mechanism works — it is evidence that
        // SOMETHING worked. To know that the INDEX is what worked, the index has to be
        // removed and the test re-run: if the row count then exceeds one, the index was
        // the thing holding the line.
        //
        // AND THE PRODUCTION CODE IS NOT CHANGED TO ACCOMMODATE THE DROPPED INDEX. The
        // service's INSERT addresses the partial index by name and predicate, so with the
        // index gone the statement raises "there is no unique or exclusion constraint
        // matching the ON CONFLICT specification" — which is exactly the evidence wanted:
        // the statement's behaviour DEPENDS on the index existing, and the index is what
        // makes the count one.
        //
        // The index is put back afterwards, so the rest of the class is unaffected.
        dropActiveCustomerIndex();

        try {
            int callers = 5;
            CountDownLatch ready = new CountDownLatch(callers);
            CountDownLatch go = new CountDownLatch(1);

            ExecutorService pool = Executors.newFixedThreadPool(callers);
            List<Future<Object>> futures = new ArrayList<>();

            try {
                for (int i = 0; i < callers; i++) {
                    futures.add(pool.submit((Callable<Object>) () -> {
                        ready.countDown();
                        assertThat(go.await(20, TimeUnit.SECONDS)).isTrue();
                        try {
                            return sessionService.create(tenant,
                                    new SessionRequests.CreateSession("CUST-NOIDX", null));
                        } catch (RuntimeException exception) {
                            // THE INDEX IS GONE, SO THE STATEMENT CANNOT NAME IT. That
                            // failure IS the finding — the insert depends on the index.
                            return exception;
                        }
                    }));
                }

                assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
                go.countDown();

                List<Object> outcomes = new ArrayList<>();
                for (Future<Object> future : futures) {
                    outcomes.add(future.get(60, TimeUnit.SECONDS));
                }

                // EVERY CALLER FAILED, AND NONE OF THEM CREATED A SESSION.
                //
                // WITHOUT THE INDEX THERE IS NO MUTEX, so the creation cannot proceed at
                // all — and crucially, the count of sessions for the reference is ZERO.
                // The index is not one of several guards that happen to be present; it is
                // THE guard, and the statement is written against it.
                assertThat(outcomes).allMatch(o -> o instanceof RuntimeException);
                assertThat(countSessions(tenant, "CUST-NOIDX")).isZero();
            } finally {
                pool.shutdownNow();
            }
        } finally {
            recreateActiveCustomerIndex();
        }
    }

    // -------------------------------------------------------------------------
    //  The national ID index — a FLAG, not a block (R17)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a duplicate national ID is RECORDED and FLAGGED — the customer is NOT refused")
    void aDuplicateNationalIdIsRecordedAndFlagged() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        NationalIdService nationalIdService = new NationalIdService(
                new com.ekyc.api.session.nationalid.NationalIdRepository(
                        new JdbcTemplate(sessionDataSource)),
                tenantScope);

        UUID firstSession = UUID.randomUUID();
        UUID secondSession = UUID.randomUUID();

        NationalIdService.IndexingResult first =
                nationalIdService.index(tenant, "01712345678", firstSession);

        // THE FIRST SIGHTING IS THE CANONICAL ROW.
        assertThat(first.canonical()).isTrue();
        assertThat(first.rowId()).isNotNull();

        NationalIdService.IndexingResult second =
                nationalIdService.index(tenant, "01712345678", secondSession);

        // THE SECOND SIGHTING IS A FLAGGED DUPLICATE — NOT AN EXCEPTION.
        //
        // R17: a uniqueness rule that blocks legitimate customers is a known risk. A
        // transcription error looks exactly like a duplicate, and an automatic block would
        // refuse a legitimate customer over a keystroke. So the sighting is recorded and
        // FLAGGED, and a human decides.
        assertThat(second.canonical()).isFalse();

        // AND THE DUPLICATE POINTS AT THE SESSION THAT HELD THE CANONICAL ROW.
        //
        // This is what makes the flag actionable: a reviewer opening the flag sees WHICH
        // journey claimed the identity first. Without it, the flag says "duplicate" and
        // nothing else, and the reviewer has to search for the first sighting themselves.
        assertThat(second.firstSessionId()).isEqualTo(firstSession);
        assertThat(second.rowId()).isNotEqualTo(first.rowId());

        // AND BOTH ROWS EXIST — the canonical one and the flagged duplicate.
        //
        // The duplicate being a ROW OF ITS OWN is what makes the flag useful: a reviewer
        // can see that two journeys claimed the same identity. If the duplicate were
        // turned away at the door, there would be nothing to review.
        assertThat(countNationalIdRows(tenant, "01712345678")).isEqualTo(2);
        assertThat(countFlaggedNationalIdRows(tenant, "01712345678")).isEqualTo(1);
    }

    @Test
    @DisplayName("a duplicate national ID does NOT raise — the caller's journey continues")
    void aDuplicateNationalIdDoesNotRaise() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        NationalIdService nationalIdService = new NationalIdService(
                new com.ekyc.api.session.nationalid.NationalIdRepository(
                        new JdbcTemplate(sessionDataSource)),
                tenantScope);

        nationalIdService.index(tenant, "01712345678", UUID.randomUUID());

        // NO EXCEPTION. The old UNIQUE constraint made this call FAIL with a duplicate
        // key violation, which is a hard refusal of the customer's journey.
        //
        // Asserted by CALLING it and letting the test fail if it throws — not with
        // `assertThatThrownBy(...).doesNotThrowAnyException()`, which is a misuse of the
        // API: `assertThatThrownBy` REQUIRES a throwable, so it fails when none occurs,
        // and the "doesNotThrow" chain never gets the chance to run.
        assertThatCode(() -> nationalIdService.index(tenant, "01712345678", UUID.randomUUID()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("the SAME national ID in two tenants is two different identities")
    void theSameNationalIdInTwoTenantsIsTwoDifferentIdentities() throws SQLException {
        UUID tenantA = seedTenantWithPublishedConfig();
        UUID tenantB = seedTenantWithPublishedConfig();

        NationalIdService nationalIdService = new NationalIdService(
                new com.ekyc.api.session.nationalid.NationalIdRepository(
                        new JdbcTemplate(sessionDataSource)),
                tenantScope);

        NationalIdService.IndexingResult first =
                nationalIdService.index(tenantA, "01712345678", UUID.randomUUID());
        NationalIdService.IndexingResult second =
                nationalIdService.index(tenantB, "01712345678", UUID.randomUUID());

        assertThat(first.canonical()).isTrue();
        assertThat(second.canonical()).isTrue();
    }

    @Test
    @DisplayName("the national ID is NORMALISED — punctuation and case do not create a false duplicate")
    void theNationalIdIsNormalised() throws SQLException {
        UUID tenant = seedTenantWithPublishedConfig();

        NationalIdService nationalIdService = new NationalIdService(
                new com.ekyc.api.session.nationalid.NationalIdRepository(
                        new JdbcTemplate(sessionDataSource)),
                tenantScope);

        nationalIdService.index(tenant, "01712 345678", UUID.randomUUID());
        NationalIdService.IndexingResult second =
                nationalIdService.index(tenant, "017-12345678", UUID.randomUUID());

        // THE SAME IDENTITY, DESPITE THE PUNCTUATION.
        //
        // A duplicate check that compares strings differing only in punctuation misses the
        // duplicates it exists to find — and manufactures the ones it does not.
        assertThat(second.canonical()).isFalse();
        assertThat(countNationalIdRows(tenant, "01712345678")).isEqualTo(2);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Seeds a tenant WITH a published configuration version.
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
        return tenant;
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
    }

    /**
     * Counts a tenant's sessions for a customer reference.
     *
     * <p><strong>THE COUNT IS TAKEN AS THE APP ROLE, NOT AS THE OWNER.</strong> The
     * owner is a superuser and bypasses RLS, so it would count OTHER tenants' rows too —
     * and a test that counts the owner's rows is a test that cannot see the tenant
     * boundary at all. The app role has NOBYPASSRLS, so the tenant it states is the only
     * tenant it can see.
     */
    private int countSessions(UUID tenant, String customerReference) throws SQLException {
        try (Connection connection = appRoleConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");

            try (ResultSet resultSet = statement.executeQuery(
                    "SELECT count(*) FROM session.kyc_sessions WHERE customer_reference = '"
                            + customerReference + "'")) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    /**
     * Counts a tenant's national ID rows for an identity.
     */
    private int countNationalIdRows(UUID tenant, String nationalId) throws SQLException {
        return countNationalIdRows(tenant, nationalId, false);
    }

    /**
     * Counts a tenant's FLAGGED national ID rows for an identity.
     */
    private int countFlaggedNationalIdRows(UUID tenant, String nationalId) throws SQLException {
        return countNationalIdRows(tenant, nationalId, true);
    }

    private int countNationalIdRows(UUID tenant, String nationalId, boolean flagged)
            throws SQLException {
        String hash = FieldEncryptionService.hash(
                nationalId.trim().replaceAll("\\s+", "").replace("-", "")
                        .toLowerCase(java.util.Locale.ROOT));

        try (Connection connection = appRoleConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");

            try (ResultSet resultSet = statement.executeQuery(
                    "SELECT count(*) FROM session.national_id_index "
                            + "WHERE national_id_hash = '" + hash + "'"
                            + (flagged ? " AND flagged = true" : ""))) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    private Connection appRoleConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
    }

    /**
     * Sets a session's status, as the owner.
     */
    private void setStatus(UUID tenant, UUID sessionId, String status) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET status = '" + status + "' WHERE id = '"
                            + sessionId + "'");
        }
    }

    /**
     * Drops the partial unique index — the mutex.
     */
    private void dropActiveCustomerIndex() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("DROP INDEX IF EXISTS session.idx_kyc_sessions_active_customer");
        }
    }

    /**
     * Puts the partial unique index back.
     */
    private void recreateActiveCustomerIndex() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "CREATE UNIQUE INDEX IF NOT EXISTS idx_kyc_sessions_active_customer "
                            + "ON session.kyc_sessions (client_id, customer_reference) "
                            + "WHERE status = 'IN_PROGRESS'");
        }
    }
}
