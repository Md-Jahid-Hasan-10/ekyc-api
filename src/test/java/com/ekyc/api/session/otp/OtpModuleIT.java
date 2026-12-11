package com.ekyc.api.session.otp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.session.EncryptionProperties;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionProperties;
import com.ekyc.api.session.SessionService;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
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
 * Proves task 8.3 against a REAL database: the attempt budget, the unique constraint, the
 * expiry, and the RLS boundary.
 *
 * <p><strong>WHY A REAL DATABASE AND NOT A MOCK.</strong> Three of this task's properties
 * are statements about the DATABASE:
 *
 * <ol>
 *   <li><strong>The attempt budget is enforced by the database.</strong> The counter lives
 *       on the row and the increment is in the same statement as the check, so a mock
 *       could not show the property that matters — that the statement itself refuses the
 *       sixth attempt.</li>
 *   <li><strong>There is at most ONE live challenge per (session, channel).</strong> That
 *       is the UNIQUE constraint, and it is what makes "issue a new code" an upsert
 *       rather than an insert.</li>
 *   <li><strong>The evidence is APPENDED.</strong> One row per attempt in
 *       {@code otp_attempts}, which is a fact about a table.</li>
 * </ol>
 *
 * <p><strong>AND WHY THE APP ROLE AND NOT THE SUPERUSER.</strong> {@code ekyc_session_app}
 * is NOSUPERUSER and NOBYPASSRLS. The superuser would see every row regardless of the
 * policy, so testing as the superuser would prove nothing about the boundary — and the
 * boundary is the whole point of a module that holds a customer's phone number.
 */
@Testcontainers
class OtpModuleIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private SessionService sessionService;

    private OtpService otpService;

    private OtpRepository repository;

    /**
     * The sender that captures what it was asked to send, so a test can read the code.
     */
    private RecordingSender sender;

    /**
     * The tenant the CURRENT test is scoped to.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "session", POSTGRES.getUsername(),
                "client", POSTGRES.getUsername(),
                "shared", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "session", POSTGRES.getPassword(),
                "client", POSTGRES.getPassword(),
                "shared", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        FlywayFactory factory = new FlywayFactory();
        Map<String, Flyway> flyways = factory.schemaFlyways(ownerDataSources, properties);
        flyways.get("client").migrate();
        flyways.get("session").migrate();
        // THE OUTBOX LIVES IN `shared`, AND THE SESSION'S GRANT ON IT LIVES IN THE
        // SHARED SCHEMA'S OWN MIGRATIONS — so `shared` migrates AFTER `session`,
        // exactly as the production runner does. Without it the step event's insert
        // would fail for want of a table, and the test below would fail for the wrong
        // reason.
        flyways.get("shared").migrate();

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(properties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");
    }

    @BeforeEach
    void setUp() {
        GatewayProperties gatewayProperties = new GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        SessionTestFixture.Wiring wiring =
                SessionTestFixture.build(sessionDataSource, clientDataSource);

        JdbcTemplate sessionTemplate = wiring.sessionTemplate();
        SessionTenantScope tenantScope = wiring.tenantScope();
        FieldEncryptionService encryption = wiring.encryption();

        sessionService = wiring.sessionService();

        OtpProperties otpProperties = new OtpProperties();
        otpProperties.setTtl(Duration.ofMinutes(5));
        otpProperties.setMaxAttempts(5);
        otpProperties.setMaxResends(3);
        otpProperties.setResendWindow(Duration.ofHours(1));

        repository = new OtpRepository(sessionTemplate);
        sender = new RecordingSender();

        // THE OUTBOX WRITER, ON THE SESSION POOL.
        //
        // The outbox lives in `shared` and the session in `session`, and the writer
        // cannot be on the shared pool without breaking the outbox's atomicity — so the
        // session role is granted INSERT on `shared.outbox` and the write happens on the
        // session pool, inside the caller's transaction.
        //
        // The writer is passed to the OTP service HERE, explicitly, because the OTP
        // service completes the OTP steps itself and so is the only thing that can
        // publish their completion. A service constructed with the seven-argument
        // constructor has no writer and publishes nothing — which is why this test
        // builds it the way production builds it.
        com.ekyc.api.session.SessionOutboxWriter outboxWriter =
                new com.ekyc.api.session.SessionOutboxWriter(sessionTemplate,
                        gatewayProperties);

        otpService = new OtpService(repository, sender, new OtpCodeGenerator(), otpProperties,
                encryption, tenantScope,
                new com.ekyc.api.session.step.SessionStepRepository(sessionTemplate),
                outboxWriter);
    }

    // -------------------------------------------------------------------------
    //  The happy path
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a verified code CONFIRMS the contact on the session")
    void aVerifiedCodeConfirmsTheContactOnTheSession() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-OK");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();

        OtpService.OtpVerified verified =
                otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        assertThat(verified.channel()).isEqualTo(OtpChannel.PHONE);
        assertThat(verified.masked()).isEqualTo("***5678");

        // THE CONTACT IS ON THE SESSION ROW.
        assertThat(queryString("SELECT phone_masked FROM session.kyc_sessions WHERE id = '"
                + sessionId + "'")).isEqualTo("***5678");
    }

    @Test
    @DisplayName("a verified code COMPLETES its step — the journey can continue")
    void aVerifiedCodeCompletesItsStep() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-STEP");

        // THE STEP STARTS PENDING.
        assertThat(queryString("SELECT status FROM session.session_steps "
                + "WHERE session_id = '" + sessionId + "' AND step_type = 'PHONE_OTP'"))
                .isEqualTo("PENDING");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();
        otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        // THE STEP IS NOW SUCCESS. This is the assertion that was MISSING, and its
        // absence is why the defect shipped: every test in the module was green while
        // the customer was permanently blocked.
        //
        // The step engine's prerequisite gate reads `status = 'SUCCESS'` from THIS
        // table. Without the row, a customer who had proved they own their phone
        // number was told "the PHONE_OTP step must be completed first" when they
        // attempted the next step.
        assertThat(queryString("SELECT status FROM session.session_steps "
                + "WHERE session_id = '" + sessionId + "' AND step_type = 'PHONE_OTP'"))
                .isEqualTo("SUCCESS");

        // AND THE STEP CARRIES ITS EVIDENCE: one result row, and it says the contact
        // was VERIFIED — never the contact itself.
        assertThat(queryInt("SELECT count(*) FROM session.step_results "
                + "WHERE session_id = '" + sessionId + "' AND step_type = 'PHONE_OTP'"))
                .isEqualTo(1);

        String result = queryString("SELECT result::text FROM session.step_results "
                + "WHERE session_id = '" + sessionId + "' AND step_type = 'PHONE_OTP'");

        // THE RESULT SAYS THE CONTACT WAS BOUND. The field name is the one the STEP
        // REGISTRY declares for PHONE_OTP — `phoneBound` — and task 9.6 reads that field
        // to decide whether an address may be delivered to. So the field name is a
        // CONTRACT, not a detail.
        //
        // Postgres normalises the JSON's key order, so the assertion is on the VALUE and
        // not on the key order — the key order is the database's business.
        assertThat(result).contains("\"phoneBound\": true").contains("\"channel\": \"PHONE\"");
        assertThat(result).doesNotContain("01712345678");
    }

    @Test
    @DisplayName("a verified code PUBLISHES the step completion to the outbox")
    void aVerifiedCodePublishesTheStepCompletionToTheOutbox() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-EVENT");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();
        otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        // THE STEP COMPLETION IS AN EVENT, AND IT IS ON TWO TOPICS.
        //
        // Two rows, because there are two consumers with two different subscriptions: the
        // audit consumer reads `audit.event` and nothing else, and the webhook consumer
        // reads the domain topic. Publishing to only one of them looks exactly like
        // "the consumer is broken" when it is only misrouted.
        assertThat(outboxRowsFor(sessionId, "session.step_completed")).isEqualTo(1);
        assertThat(outboxRowsFor(sessionId, "audit.event")).isEqualTo(1);
    }

    @Test
    @DisplayName("the step event names the STEP, and carries no customer contact")
    void theStepEventNamesTheStepAndCarriesNoCustomerContact()
            throws SQLException, java.io.IOException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-EVENT-BODY");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();
        otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        String payload = queryString("SELECT payload::text FROM shared.outbox "
                + "WHERE aggregate_id = '" + sessionId + "' "
                + "AND topic = 'session.step_completed'");

        com.fasterxml.jackson.databind.JsonNode envelope =
                com.ekyc.contracts.ContractMapper.mapper().readTree(payload);

        assertThat(envelope.get("eventType").asText()).isEqualTo("session.step_completed");
        assertThat(envelope.get("clientId").asText()).isEqualTo(tenant.toString());

        // THE STEP IS NAMED. The bank has to know WHICH step completed — an event that
        // says "a step completed" is useless to a bank running a configurable journey.
        assertThat(envelope.get("payload").get("stepType").asText()).isEqualTo("PHONE_OTP");
        assertThat(envelope.get("payload").get("status").asText()).isEqualTo("SUCCESS");

        // PRD §15: the contact itself never leaves.
        //
        // Asserted on the PARSED payload, so the check is about the fields that are
        // there — not about a word that happens not to appear in the serialised text.
        assertThat(envelope.get("payload").has("phoneNumber")).isFalse();
        assertThat(payload).doesNotContain("01712345678");
    }

    @Test
    @DisplayName("a REPLAYED verification on the DIRECT endpoint is REFUSED, and "
            + "publishes no second event")
    void aReplayedVerificationOfTheDirectOtpEndpointIsRefusedAndPublishesNoSecondEvent()
            throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-REPLAY");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();
        otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        assertThat(outboxRowsFor(sessionId, "session.step_completed")).isEqualTo(1);

        // THE SAME CODE, AGAIN.
        //
        // The code is SPENT — a challenge is marked verified once, and a second
        // verification of the same code finds no live challenge to admit. So the replay
        // is refused before it can complete anything.
        //
        // And because the event is written ONLY when the completion actually HAPPENED,
        // a refused replay writes nothing. The two properties are asserted separately,
        // because either alone would be satisfiable by accident: a refusal that still
        // wrote an event would be a duplicate the bank would see twice, and a silent
        // success that wrote no event would be a missing fact.
        //
        // THE DIRECT ENDPOINT IS A CREDENTIAL CHECK, AND A SPENT CODE IS SPENT. That is
        // the right behaviour for it, and it is unchanged.
        assertThatThrownBy(() -> otpService.verify(tenant, sessionId, OtpChannel.PHONE, code))
                .isInstanceOf(SessionExceptions.Unprocessable.class);

        assertThat(outboxRowsFor(sessionId, "session.step_completed")).isEqualTo(1);
        assertThat(outboxRowsFor(sessionId, "audit.event")).isEqualTo(1);
    }

    @Test
    @DisplayName("a replay of the RIGHT code is DISTINGUISHED from a WRONG code")
    void aReplayOfTheRightCodeIsDistinguishedFromAWrongCode() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-REPLAY-DISTINCT");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();
        otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        // THE RIGHT CODE, AGAIN.
        //
        // This is NOT a wrong code, and the platform must not say it is. The customer's
        // code was correct and has been spent; the contact stands. So the outcome says
        // "already confirmed" and carries NO refusal.
        OtpService.OtpOutcome right = otpService.verifyOutcome(tenant, sessionId,
                OtpChannel.PHONE, code);

        assertThat(right.refusal()).isNull();
        assertThat(right.alreadyConfirmed()).isTrue();
        assertThat(right.masked()).isNotNull();

        // A WRONG CODE, ON THE SAME ALREADY-VERIFIED CHANNEL.
        //
        // A wrong code is a wrong code, and it is refused — and the refusal says so
        // truthfully. This is the pair that proves the platform is not lying: the right
        // code is not refused, and the wrong one is.
        OtpService.OtpOutcome wrong = otpService.verifyOutcome(tenant, sessionId,
                OtpChannel.PHONE, "222222");

        assertThat(wrong.refusal()).isNotNull();
        assertThat(wrong.refusal().getCode()).isEqualTo(OtpService.OTP_INVALID);
        assertThat(wrong.alreadyConfirmed()).isFalse();

        // AND NOTHING WAS PUBLISHED A SECOND TIME. The completion is a fact that has not
        // changed.
        assertThat(outboxRowsFor(sessionId, "session.step_completed")).isEqualTo(1);
        assertThat(outboxRowsFor(sessionId, "audit.event")).isEqualTo(1);
    }

    @Test
    @DisplayName("a WRONG code on an ALREADY-VERIFIED channel is COUNTED against the budget")
    void aWrongCodeOnAnAlreadyVerifiedChannelIsCountedAgainstTheBudget()
            throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-REPLAY-BUDGET");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();
        otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        // THE BUDGET IS FIVE. Four wrong codes on the spent channel, and the fifth is
        // refused as LOCKED rather than as a wrong code — because the budget is spent and
        // that is the more useful thing to tell the customer.
        for (int attempt = 0; attempt < 4; attempt++) {
            OtpService.OtpOutcome wrong = otpService.verifyOutcome(tenant, sessionId,
                    OtpChannel.PHONE, "222222");
            assertThat(wrong.refusal()).isNotNull();
            assertThat(wrong.refusal().getCode()).isEqualTo(OtpService.OTP_INVALID);
        }

        OtpService.OtpOutcome locked = otpService.verifyOutcome(tenant, sessionId,
                OtpChannel.PHONE, "222222");

        assertThat(locked.refusal()).isNotNull();
        assertThat(locked.refusal().getCode()).isEqualTo(OtpService.OTP_LOCKED);
    }

    @Test
    @DisplayName("a verified code does NOT complete a step the tenant DISABLED")
    void aVerifiedCodeDoesNotCompleteADisabledStep() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-DISABLED");

        // THE TENANT DISABLES THE STEP after the session was created.
        //
        // THE STEP IS NOT REQUIRED, so the schema's
        // `ck_session_steps_required_not_disabled` permits it. A REQUIRED step cannot be
        // disabled — the schema refuses that, which is the right refusal: a journey with
        // a required-but-disabled step can never complete, so the state is not storable.
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.session_steps SET enabled = false, required = false "
                            + "WHERE session_id = '" + sessionId + "' AND step_type = 'PHONE_OTP'");
        }

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();
        otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        // The step is NOT completed, and NO result row is appended — a result for a step
        // that did not complete would be evidence of something that did not happen.
        assertThat(queryString("SELECT status FROM session.session_steps "
                + "WHERE session_id = '" + sessionId + "' AND step_type = 'PHONE_OTP'"))
                .isEqualTo("PENDING");

        assertThat(queryInt("SELECT count(*) FROM session.step_results "
                + "WHERE session_id = '" + sessionId + "' AND step_type = 'PHONE_OTP'"))
                .isZero();
    }

    @Test
    @DisplayName("a verified EMAIL code COMPLETES the EMAIL_OTP step")
    void aVerifiedEmailCodeCompletesTheEmailStep() throws SQLException {
        UUID tenant = seedTenantWithEmailStep();
        UUID sessionId = createSession(tenant, "CUST-EMAILSTEP");

        otpService.issueForEmail(tenant, sessionId, "customer@example.com");
        String code = sender.codeFor("customer@example.com");
        otpService.verify(tenant, sessionId, OtpChannel.EMAIL, code);

        assertThat(queryString("SELECT status FROM session.session_steps "
                + "WHERE session_id = '" + sessionId + "' AND step_type = 'EMAIL_OTP'"))
                .isEqualTo("SUCCESS");

        // THE SUCCESS FIELD IS THE ONE THE REGISTRY DECLARES — `emailBound`. Task 9.6
        // reads that field to decide whether the address may be delivered to, so the
        // field name is a CONTRACT and not a detail.
        String result = queryString("SELECT result::text FROM session.step_results "
                + "WHERE session_id = '" + sessionId + "' AND step_type = 'EMAIL_OTP'");

        assertThat(result).contains("\"emailBound\": true");
        assertThat(result).doesNotContain("customer@example.com");
    }

    @Test
    @DisplayName("an email that was NEVER verified leaves NO step result — 9.6 must skip it")
    void anUnverifiedEmailLeavesNoStepResult() throws SQLException {
        UUID tenant = seedTenantWithEmailStep();
        UUID sessionId = createSession(tenant, "CUST-UNVERIFIED");

        // THE SESSION CARRIES AN EMAIL, BUT THE TENANT NEVER ENABLED THE EMAIL_OTP
        // STEP FOR IT — so the address is an UNVERIFIED CLAIM.
        //
        // The address is still stored (encrypted and hashed, never in plaintext), which
        // is correct: storing a claim is not the same as proving it.
        otpService.issueForEmail(tenant, sessionId, "customer@example.com");
        String code = sender.codeFor("customer@example.com");

        // THE CODE IS NEVER SUBMITTED. The email stays an unverified claim.
        assertThat(queryInt("SELECT count(*) FROM session.step_results "
                + "WHERE session_id = '" + sessionId + "' AND step_type = 'EMAIL_OTP'"))
                .isZero();

        assertThat(queryString("SELECT status FROM session.session_steps "
                + "WHERE session_id = '" + sessionId + "' AND step_type = 'EMAIL_OTP'"))
                .isNotEqualTo("SUCCESS");

        // AND THE ADDRESS IS STILL THERE, IN ITS THREE FORMS — but only the masked form
        // is readable without the key.
        assertThat(queryString("SELECT customer_email_masked FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'")).isEqualTo("c***@example.com");
    }

    @Test
    @DisplayName("the phone is stored HASHED, ENCRYPTED and MASKED — never in plaintext")
    void thePhoneIsStoredHashedEncryptedAndMasked() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-STORE");

        otpService.issueForPhone(tenant, sessionId, "01712345678");

        // The HASH is there.
        assertThat(queryString("SELECT phone_hash FROM session.kyc_sessions WHERE id = '"
                + sessionId + "'")).isNotBlank();

        // The MASKED form is there.
        assertThat(queryString("SELECT phone_masked FROM session.kyc_sessions WHERE id = '"
                + sessionId + "'")).isEqualTo("***5678");

        // AND THERE IS NO PLAINTEXT COLUMN. The check is on the COLUMN LIST, not on a
        // value — a dump of the row must not contain the number in the clear, and the
        // only way to guarantee that is for no such column to exist.
        assertThat(columnNames("kyc_sessions"))
                .noneMatch(name -> name.equals("phone")
                        || name.equals("phone_plaintext")
                        || name.equals("phone_number"));
    }

    @Test
    @DisplayName("the CODE is stored HASHED — never in plaintext")
    void theCodeIsStoredHashed() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-HASH");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();

        String stored = queryString("SELECT code_hash FROM session.otp_challenges "
                + "WHERE session_id = '" + sessionId + "'");

        assertThat(stored).isNotEqualTo(code);
        assertThat(stored).isEqualTo(
                com.ekyc.api.session.FieldEncryptionService.hash(code));
    }

    // -------------------------------------------------------------------------
    //  The attempt budget — enforced by the DATABASE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the attempt budget is enforced at FIVE, and then the channel is LOCKED")
    void theAttemptBudgetIsEnforcedAtFive() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-BUDGET");

        otpService.issueForPhone(tenant, sessionId, "01712345678");

        // FIVE wrong codes are allowed. The SIXTH is refused as locked.
        for (int attempt = 1; attempt <= 5; attempt++) {
            assertThatThrownBy(() -> otpService.verify(tenant, sessionId, OtpChannel.PHONE,
                    "000000"))
                    .isInstanceOf(SessionExceptions.Unprocessable.class)
                    .extracting(exception ->
                            ((SessionExceptions.Unprocessable) exception).getCode())
                    .isEqualTo(OtpService.OTP_INVALID);
        }

        assertThatThrownBy(() -> otpService.verify(tenant, sessionId, OtpChannel.PHONE,
                "000000"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .hasMessageContaining("Too many incorrect codes")
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(OtpService.OTP_LOCKED);
    }

    @Test
    @DisplayName("the budget is enforced by the DATABASE, not by a count")
    void theBudgetIsEnforcedByTheDatabase() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-DBBUDGET");

        otpService.issueForPhone(tenant, sessionId, "01712345678");

        for (int attempt = 1; attempt <= 5; attempt++) {
            assertThatThrownBy(() -> otpService.verify(tenant, sessionId, OtpChannel.PHONE,
                    "000000"))
                    .isInstanceOf(SessionExceptions.Unprocessable.class);
        }

        // THE COUNTER ON THE ROW IS WHAT THE BUDGET CHECK READS. If the budget were a
        // COUNT over otp_attempts instead, this row would have to be the source of truth
        // for the refusal to be correct.
        assertThat(queryString("SELECT attempts FROM session.otp_challenges WHERE session_id = '"
                + sessionId + "'")).isEqualTo("5");
    }

    // -------------------------------------------------------------------------
    //  The expiry
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("an EXPIRED code is refused with its own message")
    void anExpiredCodeIsRefusedWithItsOwnMessage() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-EXP");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();

        // THE CODE IS AGED PAST ITS TTL, AS THE CLOCK WOULD.
        expireChallenge(sessionId);

        assertThatThrownBy(() -> otpService.verify(tenant, sessionId, OtpChannel.PHONE, code))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .hasMessageContaining("expired")
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(OtpService.OTP_EXPIRED);
    }

    // -------------------------------------------------------------------------
    //  ONE live challenge per (session, channel)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("issuing a new code REPLACES the old one — the old code stops working")
    void issuingANewCodeReplacesTheOldOne() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-REPL");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String firstCode = sender.lastCode();

        // A RESEND replaces the challenge.
        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String secondCode = sender.lastCode();

        assertThat(secondCode).isNotEqualTo(firstCode);

        // THERE IS STILL ONLY ONE LIVE CHALLENGE.
        assertThat(queryInt("SELECT count(*) FROM session.otp_challenges WHERE session_id = '"
                + sessionId + "'")).isEqualTo(1);

        // AND THE OLD CODE NO LONGER WORKS. A customer who lost the first code must not be
        // able to make the first code work as well — otherwise "single live code" is a
        // claim rather than a guarantee.
        assertThatThrownBy(() -> otpService.verify(tenant, sessionId, OtpChannel.PHONE,
                firstCode))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(OtpService.OTP_INVALID);
    }

    @Test
    @DisplayName("the PHONE and EMAIL channels have SEPARATE challenges")
    void thePhoneAndEmailChannelsHaveSeparateChallenges() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-CHAN");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        otpService.issueForEmail(tenant, sessionId, "customer@example.com");

        assertThat(queryInt("SELECT count(*) FROM session.otp_challenges WHERE session_id = '"
                + sessionId + "'")).isEqualTo(2);

        // AND THE PHONE'S CODE DOES NOT VERIFY THE EMAIL CHANNEL. The channels have
        // separate budgets, so a code from one must not spend the other's.
        String phoneCode = sender.codeFor("01712345678");

        assertThatThrownBy(() -> otpService.verify(tenant, sessionId, OtpChannel.EMAIL,
                phoneCode))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(OtpService.OTP_INVALID);
    }

    // -------------------------------------------------------------------------
    //  The evidence
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("every attempt is APPENDED to otp_attempts — the history is not collapsed")
    void everyAttemptIsAppendedToOtpAttempts() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-EV");

        otpService.issueForPhone(tenant, sessionId, "01712345678");

        // TWO WRONG CODES, AND EACH ONE IS REFUSED.
        //
        // The refusal is the point — a wrong code does not return, it throws — and the
        // attempt is still APPENDED before the refusal is raised. That is what makes the
        // log a history of attempts rather than a history of successes.
        assertThatThrownBy(() -> otpService.verify(tenant, sessionId, OtpChannel.PHONE,
                "000000"))
                .isInstanceOf(SessionExceptions.Unprocessable.class);
        assertThatThrownBy(() -> otpService.verify(tenant, sessionId, OtpChannel.PHONE,
                "111111"))
                .isInstanceOf(SessionExceptions.Unprocessable.class);

        // TWO attempts against the code, plus the issue itself.
        assertThat(queryInt("SELECT count(*) FROM session.otp_attempts WHERE session_id = '"
                + sessionId + "'")).isEqualTo(3);
    }

    @Test
    @DisplayName("the attempt log records the SUCCESS as well as the failures")
    void theAttemptLogRecordsTheSuccessAsWellAsTheFailures() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-SUCC");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();

        assertThatThrownBy(() -> otpService.verify(tenant, sessionId, OtpChannel.PHONE,
                "000000"))
                .isInstanceOf(SessionExceptions.Unprocessable.class);
        otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        assertThat(queryInt("SELECT count(*) FROM session.otp_attempts WHERE session_id = '"
                + sessionId + "' AND success = true")).isEqualTo(1);
        assertThat(queryInt("SELECT count(*) FROM session.otp_attempts WHERE session_id = '"
                + sessionId + "' AND success = false")).isEqualTo(2);
    }

    // -------------------------------------------------------------------------
    //  The RLS boundary
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("another tenant's session is INVISIBLE — the challenge cannot be read")
    void anotherTenantsSessionIsInvisible() throws SQLException {
        UUID tenantA = seedTenant();
        UUID tenantB = seedTenant();
        UUID sessionId = createSession(tenantA, "CUST-RLS");

        otpService.issueForPhone(tenantA, sessionId, "01712345678");

        // READING AS TENANT B. The RLS policy hides the rows, so there is nothing to
        // find. It is a silent empty rather than an error — the fail-closed shape.
        Integer visible = queryIntAs("SELECT count(*) FROM session.otp_challenges "
                + "WHERE session_id = '" + sessionId + "'", tenantB);

        assertThat(visible).isZero();
    }

    // -------------------------------------------------------------------------
    //  The email channel
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a verified EMAIL code confirms the email on the session")
    void aVerifiedEmailCodeConfirmsTheEmailOnTheSession() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-EMAIL");

        otpService.issueForEmail(tenant, sessionId, "customer@example.com");
        String code = sender.lastCode();

        OtpService.OtpVerified verified =
                otpService.verify(tenant, sessionId, OtpChannel.EMAIL, code);

        assertThat(verified.masked()).isEqualTo("c***@example.com");
        assertThat(queryString("SELECT customer_email_masked FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'")).isEqualTo("c***@example.com");
    }

    @Test
    @DisplayName("a MALFORMED email is refused and NOTHING is sent")
    void aMalformedEmailIsRefusedAndNothingIsSent() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-BADMAIL");

        assertThatThrownBy(() -> otpService.issueForEmail(tenant, sessionId, "nope"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(OtpService.OTP_INVALID_CONTACT);

        assertThat(sender.sent()).isEmpty();
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * A sender that captures what it was asked to send.
     */
    private static final class RecordingSender implements OtpSender {

        private final Map<String, String> codes = new java.util.LinkedHashMap<>();

        @Override
        public void send(OtpChannel channel, String recipient, String code, String purpose) {
            codes.put(recipient, code);
        }

        /**
         * The code sent to the most recent recipient.
         */
        String lastCode() {
            if (codes.isEmpty()) {
                throw new IllegalStateException("Nothing was sent.");
            }
            String last = null;
            for (String key : codes.keySet()) {
                last = key;
            }
            return codes.get(last);
        }

        /**
         * The code sent to a particular recipient.
         */
        String codeFor(String recipient) {
            String code = codes.get(recipient);
            if (code == null) {
                throw new IllegalStateException("Nothing was sent to " + recipient + ".");
            }
            return code;
        }

        /**
         * Every recipient.
         */
        List<String> sent() {
            return List.copyOf(codes.keySet());
        }
    }

    private UUID createSession(UUID tenant, String reference) {
        SessionResponsesHelper helper = new SessionResponsesHelper();
        return helper.create(sessionService, tenant, reference);
    }

    /**
     * A tiny holder so the session creation call reads clearly at the call sites.
     */
    private static final class SessionResponsesHelper {

        UUID create(SessionService service, UUID tenant, String reference) {
            return service.create(tenant, new SessionRequests.CreateSession(reference, null))
                    .sessionId();
        }
    }

    /**
     * Seeds a tenant with a published configuration carrying a PHONE_OTP step.
     */
    private UUID seedTenant() throws SQLException {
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
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + versionId + "', 'PHONE_OTP', true, true, 0, "
                            + "'[]'::jsonb)");
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    /**
     * Seeds a tenant whose configuration carries an optional EMAIL_OTP step.
     *
     * <p><strong>THE EMAIL STEP IS OPTIONAL, AND A TENANT MAY ENABLE OR DISABLE IT.</strong>
     * It is enabled here so the EMAIL path can be exercised end to end — the step
     * exists, the challenge is written, the code is verified and the step completes.
     */
    private UUID seedTenantWithEmailStep() throws SQLException {
        UUID tenant = seedTenant();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            UUID versionId = queryUuid(
                    "SELECT id FROM client.config_versions WHERE client_id = '"
                            + tenant + "' AND status = 'PUBLISHED' LIMIT 1");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + versionId + "', 'EMAIL_OTP', true, false, 1, "
                            + "'[]'::jsonb)");
        }

        return tenant;
    }

    /**
     * Reads a UUID as the OWNER, with the current tenant stated.
     */
    private UUID queryUuid(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");
            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return (UUID) resultSet.getObject(1);
            }
        }
    }

    /**
     * Ages the session's challenge past its expiry.
     */
    private void expireChallenge(UUID sessionId) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.otp_challenges SET expires_at = now() - interval '1 minute' "
                            + "WHERE session_id = '" + sessionId + "'");
        }
    }

    /**
     * The column names of a table.
     */
    private List<String> columnNames(String table) throws SQLException {
        List<String> names = new java.util.ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT column_name FROM information_schema.columns "
                                + "WHERE table_schema = 'session' AND table_name = '" + table
                                + "'")) {
            while (resultSet.next()) {
                names.add(resultSet.getString(1));
            }
        }
        return names;
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
    }

    /**
     * Counts the outbox rows for one session on one topic.
     */
    private Integer outboxRowsFor(UUID sessionId, String topic) throws SQLException {
        return queryInt("SELECT count(*) FROM shared.outbox WHERE aggregate_id = '"
                + sessionId + "' AND topic = '" + topic + "'");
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
     * Reads an integer as the APP ROLE, with a SPECIFIC tenant stated.
     *
     * <p><strong>THE APP ROLE AND NOT THE OWNER, AND THIS IS THE WHOLE POINT OF THE
     * TEST.</strong> The owner is the container's superuser, and a superuser BYPASSES row
     * level security — {@code FORCE ROW LEVEL SECURITY} forces the policy on the table's
     * owner but does not override a superuser's bypass. So a superuser sees every row no
     * matter which tenant is stated, and an RLS test run as the superuser asserts
     * nothing about the boundary.
     *
     * <p>This was a measured failure: the test read as the owner and found the row, and
     * the failure was in the TEST rather than in the policy. The class javadoc had said
     * all along that the app role was the only role that could prove the boundary.
     *
     * <p>{@code ekyc_session_app} is NOSUPERUSER and NOBYPASSRLS, so the policy applies
     * to it, and stating a different tenant's id makes the rows invisible. That is the
     * fail-closed shape the boundary is supposed to have.
     *
     * @param sql    the statement
     * @param tenant the tenant to state
     * @return the first column of the first row
     */
    private Integer queryIntAs(String sql, UUID tenant) throws SQLException {
        try (Connection connection = appConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    /**
     * A connection as the SESSION APP ROLE — the role the API actually runs as.
     *
     * <p>This role is NOSUPERUSER and NOBYPASSRLS, so the row-level security policies
     * apply to it. That is what makes it the right role for a boundary test.
     */
    private Connection appConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), "ekyc_session_app",
                "ekyc_local_dev");
    }
}
