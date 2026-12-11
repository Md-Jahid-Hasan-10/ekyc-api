package com.ekyc.api.session.resume;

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
import com.ekyc.api.session.otp.OtpChannel;
import com.ekyc.api.session.otp.OtpCodeGenerator;
import com.ekyc.api.session.otp.OtpSender;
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
 * Proves task 8.4 against a REAL database.
 *
 * <p><strong>WHY A REAL DATABASE AND NOT A MOCK.</strong> Four of this task's properties
 * are statements about the DATABASE, and no mock can show any of them:
 *
 * <ol>
 *   <li><strong>The resume token is SINGLE-USE.</strong> That is the {@code used_at IS
 *       NULL} predicate in the redemption's WHERE clause, and the uniqueness of the
 *       redemption is a property of the row lock Postgres takes on the UPDATE.</li>
 *   <li><strong>The attempt budget is enforced by the database.</strong> The counter is on
 *       the row and the increment is in the same statement as the check.</li>
 *   <li><strong>The phone lookup works with NO tenant set.</strong> The caller has no
 *       credential, so {@code app.client_id} has never been set — and the forced RLS
 *       policy would match no rows. Only the SECURITY DEFINER function can answer it.</li>
 *   <li><strong>The config version is PINNED.</strong> The pin is a column on the session
 *       row and a copy of the step rows; both are facts about tables.</li>
 * </ol>
 *
 * <p><strong>AND WHY THE APP ROLE AND NOT THE SUPERUSER.</strong> {@code ekyc_session_app}
 * is NOSUPERUSER and NOBYPASSRLS. The superuser would see every row regardless of the
 * policy, so testing as the superuser would prove nothing about the boundary — and the
 * boundary is the whole point of a module that holds a customer's phone number.
 */
@Testcontainers
class ResumeModuleIT {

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

    private ResumeService resumeService;

    /**
     * The sender that captures what it was asked to send, so a test can read the code.
     */
    private RecordingSender sender;

    /**
     * The tenant the CURRENT test is scoped to.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    /**
     * The counter behind the per-test phone numbers.
     */
    private static final java.util.concurrent.atomic.AtomicInteger PHONE_COUNTER =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * This test's phone number. Memoised, because it has to be the SAME number every
     * time the test asks for it — the hash of the number is what binds the session to the
     * challenge, and a helper that returned a different number on each call would bind
     * one number and look up another.
     */
    private String testPhone;

    /**
     * This test's unknown phone number. Memoised for the same reason.
     */
    private String testUnknownPhone;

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

        SessionTestFixture.Wiring wiring =
                SessionTestFixture.build(sessionDataSource, clientDataSource);

        JdbcTemplate sessionTemplate = wiring.sessionTemplate();
        SessionTenantScope tenantScope = wiring.tenantScope();
        SessionProperties sessionProperties = wiring.sessionProperties();

        sessionService = wiring.sessionService();

        ResumeProperties resumeProperties = new ResumeProperties();
        resumeProperties.setLinkTtl(Duration.ofHours(24));
        resumeProperties.setOtpTtl(Duration.ofHours(24));
        resumeProperties.setMaxAttempts(5);
        resumeProperties.setMaxResends(3);
        resumeProperties.setResendWindow(Duration.ofHours(1));

        sender = new RecordingSender();

        resumeService = new ResumeService(
                new ResumeRepository(sessionTemplate),
                sender,
                new OtpCodeGenerator(),
                resumeProperties,
                tenantScope,
                sessionProperties);
    }

    // -------------------------------------------------------------------------
    //  The resume LINK — single-use
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a resume link redeems ONCE — the second click is REFUSED")
    void aResumeLinkRedeemsOnce() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-LINK");

        String url = resumeService.issueLink(tenant, sessionId, "SMS");
        String token = tokenFrom(url);

        // THE FIRST CLICK WORKS.
        ResumeService.ResumeResult result = resumeService.redeem(token);
        assertThat(result.sessionToken()).isNotBlank();
        assertThat(result.session().sessionId()).isEqualTo(sessionId);

        // THE SECOND CLICK IS REFUSED. "SINGLE-USE" is not a comment — it is the second
        // call failing.
        assertThatThrownBy(() -> resumeService.redeem(token))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(ResumeService.RESUME_INVALID);
    }

    @Test
    @DisplayName("the second click does NOT create a second valid session")
    void theSecondClickDoesNotCreateASecondValidSession() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-SECOND");

        String url = resumeService.issueLink(tenant, sessionId, "SMS");
        String token = tokenFrom(url);

        ResumeService.ResumeResult first = resumeService.redeem(token);

        // THE SECOND CALL IS REFUSED — and the session still carries ONLY the FIRST
        // token's hash. There is never a second live credential for one session.
        assertThatThrownBy(() -> resumeService.redeem(token))
                .isInstanceOf(SessionExceptions.Unprocessable.class);

        String stored = queryString("SELECT session_token_hash FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'");
        assertThat(stored).isEqualTo(FieldEncryptionService.hash(first.sessionToken()));
        assertThat(stored).isNotEqualTo(FieldEncryptionService.hash(token));
    }

    @Test
    @DisplayName("the resume token is SPENT in the DATABASE — used_at is set")
    void theResumeTokenIsSpentInTheDatabase() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-SPENT");

        String url = resumeService.issueLink(tenant, sessionId, "SMS");
        resumeService.redeem(tokenFrom(url));

        // THE SPEND IS A FACT ABOUT THE ROW. The service's refusal is not the only
        // enforcement — the redemption's WHERE clause requires `used_at IS NULL`, so the
        // mutex is in the database.
        assertThat(queryString("SELECT used_at::text FROM session.resume_tokens "
                + "WHERE session_id = '" + sessionId + "'")).isNotBlank();
    }

    @Test
    @DisplayName("an UNKNOWN token is refused with the SAME message as a spent one")
    void anUnknownTokenIsRefusedWithTheSameMessage() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-UNKNOWN");

        String url = resumeService.issueLink(tenant, sessionId, "SMS");
        String token = tokenFrom(url);
        resumeService.redeem(token);

        // THE TWO CASES ARE ONE ANSWER. A caller who could tell them apart could learn
        // whether a token ever existed — and the token space is a credential space.
        String spent = refusalMessage(() -> resumeService.redeem(token));
        String unknown = refusalMessage(() -> resumeService.redeem("not-a-real-token"));

        assertThat(spent).isEqualTo(unknown);
    }

    @Test
    @DisplayName("an EXPIRED link is refused")
    void anExpiredLinkIsRefused() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-EXPIRED");

        String url = resumeService.issueLink(tenant, sessionId, "SMS");
        String token = tokenFrom(url);

        // THE LINK IS AGED PAST ITS TTL, AS THE CLOCK WOULD.
        expireToken(sessionId);

        assertThatThrownBy(() -> resumeService.redeem(token))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(ResumeService.RESUME_INVALID);
    }

    @Test
    @DisplayName("a COMPLETED session cannot be resumed — scenario #6")
    void aCompletedSessionCannotBeResumed() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-DONE");

        String url = resumeService.issueLink(tenant, sessionId, "SMS");
        String token = tokenFrom(url);

        // THE SESSION COMPLETES. Its status is the authority, and it is no longer live.
        completeSession(sessionId);

        assertThatThrownBy(() -> resumeService.redeem(token))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(ResumeService.RESUME_INVALID);

        // AND NO FRESH TOKEN WAS MINTED. The completed session keeps the token it had.
        String stored = queryString("SELECT session_token_hash FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'");
        assertThat(stored).isNotEqualTo(FieldEncryptionService.hash(token));
    }

    // -------------------------------------------------------------------------
    //  The OTP fallback
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a resume code verifies and resumes the session")
    void aResumeCodeVerifiesAndResumesTheSession() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-OTP");

        bindPhone(sessionId, phone());

        resumeService.issueOtp(phone());
        String code = sender.lastCode();

        ResumeService.ResumeResult result = resumeService.verifyOtp(phone(), code);

        assertThat(result.sessionToken()).isNotBlank();
        assertThat(result.session().sessionId()).isEqualTo(sessionId);
    }

    @Test
    @DisplayName("the attempt budget is enforced at FIVE, and then the phone+session is LOCKED")
    void theAttemptBudgetIsEnforcedAtFive() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-BUDGET");

        bindPhone(sessionId, phone());
        resumeService.issueOtp(phone());

        for (int attempt = 1; attempt <= 5; attempt++) {
            assertThatThrownBy(() -> resumeService.verifyOtp(phone(), "000000"))
                    .isInstanceOf(SessionExceptions.Unprocessable.class)
                    .extracting(exception ->
                            ((SessionExceptions.Unprocessable) exception).getCode())
                    .isEqualTo(ResumeService.RESUME_OTP_INVALID);
        }

        // THE SIXTH IS REFUSED AS LOCKED. The budget is a real lock, not a count.
        assertThatThrownBy(() -> resumeService.verifyOtp(phone(), "000000"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .hasMessageContaining("Too many incorrect codes")
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(ResumeService.RESUME_OTP_LOCKED);
    }

    @Test
    @DisplayName("the budget is enforced by the DATABASE — the counter is on the row")
    void theBudgetIsEnforcedByTheDatabase() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-DBBUDGET");

        bindPhone(sessionId, phone());
        resumeService.issueOtp(phone());

        for (int attempt = 1; attempt <= 5; attempt++) {
            assertThatThrownBy(() -> resumeService.verifyOtp(phone(), "000000"))
                    .isInstanceOf(SessionExceptions.Unprocessable.class);
        }

        assertThat(queryString("SELECT attempts FROM session.resume_otp_challenges "
                + "WHERE session_id = '" + sessionId + "'")).isEqualTo("5");
    }

    @Test
    @DisplayName("a RESEND replaces the old code — the old code stops working")
    void aResendReplacesTheOldCode() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-RESEND");

        bindPhone(sessionId, phone());

        resumeService.issueOtp(phone());
        String firstCode = sender.lastCode();

        resumeService.issueOtp(phone());
        String secondCode = sender.lastCode();

        assertThat(secondCode).isNotEqualTo(firstCode);

        // AND THE OLD CODE NO LONGER WORKS. "One live code" has to be a guarantee rather
        // than a claim.
        assertThatThrownBy(() -> resumeService.verifyOtp(phone(), firstCode))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(ResumeService.RESUME_OTP_INVALID);
    }

    @Test
    @DisplayName("the RESEND budget is THREE per hour")
    void theResendBudgetIsThreePerHour() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-RESENDS");

        bindPhone(sessionId, phone());

        // THE FIRST ISSUE IS NOT A RESEND. Three resends are allowed after it; the
        // fourth is refused.
        resumeService.issueOtp(phone());

        for (int resend = 1; resend <= 3; resend++) {
            resumeService.issueOtp(phone());
        }

        assertThatThrownBy(() -> resumeService.issueOtp(phone()))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(ResumeService.RESUME_OTP_RESEND_LIMIT);
    }

    // -------------------------------------------------------------------------
    //  Scenario #7 and #22 — the phone number alone, and the enumeration guard
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a phone number ALONE resumes NOTHING — scenario #7")
    void aPhoneNumberAloneResumesNothing() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-ALONE");

        bindPhone(sessionId, phone());

        // THE PHONE NUMBER IS NOT A CREDENTIAL. Issuing a code does not resume anything,
        // and the session's token is untouched.
        String before = queryString("SELECT session_token_hash FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'");

        resumeService.issueOtp(phone());

        String after = queryString("SELECT session_token_hash FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'");

        assertThat(after).isEqualTo(before);
    }

    @Test
    @DisplayName("an UNKNOWN phone gets the SAME treatment as a known one — scenario #22")
    void anUnknownPhoneGetsTheSameTreatment() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-GUARD");

        bindPhone(sessionId, phone());

        // THE KNOWN PHONE.
        ResumeService.ResumeCodeIssued known = resumeService.issueOtp(phone());

        // THE UNKNOWN PHONE.
        ResumeService.ResumeCodeIssued unknown = resumeService.issueOtp(unknownPhone());

        // THE SAME SHAPE, THE SAME FIELDS, THE SAME TTL. Nothing in the response says
        // whether the phone is bound to a session.
        assertThat(unknown.ttl()).isEqualTo(known.ttl());
        assertThat(unknown.expiresAt()).isNotNull();

        // AND THE UNKNOWN PHONE STILL GOT A MESSAGE. If the send only happened for a
        // known phone, the absence of an SMS would itself be the answer — and a caller
        // could send "send me a code" for a thousand numbers and count the SMSs.
        assertThat(sender.sent()).contains(unknownPhone());
    }

    @Test
    @DisplayName("a COMPLETED session's phone is not a candidate — the lookup is scoped to LIVE sessions")
    void aCompletedSessionsPhoneIsNotACandidate() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-COMPLETED");

        bindPhone(sessionId, phone());
        completeSession(sessionId);

        // NO CHALLENGE IS CREATED, because the session is not resumable. The function
        // returns only IN_PROGRESS, non-expired sessions.
        resumeService.issueOtp(phone());

        assertThat(queryInt("SELECT count(*) FROM session.resume_otp_challenges "
                + "WHERE session_id = '" + sessionId + "'")).isZero();
    }

    // -------------------------------------------------------------------------
    //  Scenario #21 — the config version is PINNED across a resume
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the config version stays PINNED across a resume — scenario #21")
    void theConfigVersionStaysPinnedAcrossAResume() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-PINNED");

        // THE SESSION WAS CREATED UNDER VERSION 3. Its steps were copied at creation.
        UUID versionThree = publishedVersion(tenant);
        assertThat(queryString("SELECT config_version_id FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'")).isEqualTo(versionThree.toString());

        assertThat(queryString("SELECT step_type FROM session.session_steps WHERE session_id = '"
                + sessionId + "' ORDER BY position LIMIT 1")).isEqualTo("PHONE_OTP");

        // THE TENANT REPUBLISHES. Version 4 is published and version 3 is archived — the
        // ordinary thing a bank does while a customer is halfway through a journey.
        republishAsVersionFour(tenant);

        // THE NEW SESSIONS GET VERSION 4. So the pin is doing something.
        UUID newSessionId = createSession(tenant, "CUST-AFTER");
        assertThat(queryString("SELECT config_version_id FROM session.kyc_sessions "
                + "WHERE id = '" + newSessionId + "'")).isNotEqualTo(versionThree.toString());

        // AND THE RESUME DOES NOT CHANGE THE ORIGINAL SESSION'S PIN.
        String url = resumeService.issueLink(tenant, sessionId, "SMS");
        ResumeService.ResumeResult result = resumeService.redeem(tokenFrom(url));

        // THE PINNED VERSION IS STILL VERSION 3.
        assertThat(result.session().configVersionId()).isEqualTo(versionThree);
        assertThat(queryString("SELECT config_version_id FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'")).isEqualTo(versionThree.toString());

        // AND THE SESSION'S STEPS ARE STILL VERSION 3's STEPS. This is the assertion
        // that matters: the resume did not re-copy the configuration, so the customer is
        // still judged by the version they started under.
        assertThat(queryString("SELECT step_type FROM session.session_steps WHERE session_id = '"
                + sessionId + "' ORDER BY position LIMIT 1")).isEqualTo("PHONE_OTP");
        assertThat(queryInt("SELECT count(*) FROM session.session_steps WHERE session_id = '"
                + sessionId + "'")).isEqualTo(1);
    }

    @Test
    @DisplayName("the config version stays PINNED across an OTP resume — scenario #21")
    void theConfigVersionStaysPinnedAcrossAnOtpResume() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-PINNED-OTP");

        UUID versionThree = publishedVersion(tenant);

        bindPhone(sessionId, phone());

        // REPUBLISH BEFORE THE RESUME, so the resume happens under a different published
        // version than the session was created under.
        republishAsVersionFour(tenant);

        resumeService.issueOtp(phone());
        String code = sender.lastCode();

        ResumeService.ResumeResult result = resumeService.verifyOtp(phone(), code);

        assertThat(result.session().configVersionId()).isEqualTo(versionThree);
        assertThat(queryString("SELECT config_version_id FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'")).isEqualTo(versionThree.toString());
    }

    // -------------------------------------------------------------------------
    //  The RLS boundary
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("another tenant's resume token is INVISIBLE — the boundary holds")
    void anotherTenantsResumeTokenIsInvisible() throws SQLException {
        UUID tenantA = seedTenant();
        UUID tenantB = seedTenant();
        UUID sessionId = createSession(tenantA, "CUST-RLS");

        resumeService.issueLink(tenantA, sessionId, "SMS");

        // READING AS TENANT B. The RLS policy hides the rows, so there is nothing to
        // find. It is a silent empty rather than an error — the fail-closed shape.
        Integer visible = queryIntAs("SELECT count(*) FROM session.resume_tokens "
                + "WHERE session_id = '" + sessionId + "'", tenantB);

        assertThat(visible).isZero();
    }

    @Test
    @DisplayName("another tenant's resume challenge is INVISIBLE — the boundary holds")
    void anotherTenantsResumeChallengeIsInvisible() throws SQLException {
        UUID tenantA = seedTenant();
        UUID tenantB = seedTenant();
        UUID sessionId = createSession(tenantA, "CUST-RLS-OTP");

        bindPhone(sessionId, phone());
        resumeService.issueOtp(phone());

        Integer visible = queryIntAs("SELECT count(*) FROM session.resume_otp_challenges "
                + "WHERE session_id = '" + sessionId + "'", tenantB);

        assertThat(visible).isZero();
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * A phone number that belongs to THIS test and no other.
     *
     * <p><strong>EVERY TEST NEEDS ITS OWN PHONE NUMBER, AND THIS IS WHY.</strong> The
     * phone lookup is a PRE-TENANT lookup — it returns every live session carrying that
     * phone hash, across every tenant — because the caller has no credential and the
     * tenant is not known. So a shared phone number would make one test's session a
     * CANDIDATE for another test's request.
     *
     * <p>That is not a hypothetical tidiness issue. The first version of this file used
     * one number throughout, and the resend-budget test spent the budget on a challenge
     * that belonged to a DIFFERENT test's session — so the next test's very first
     * {@code issueOtp} was refused as "too many codes have been sent", and six tests
     * failed for a reason that had nothing to do with what they were testing.
     *
     * <p>The number is derived from a counter, so it is a valid number and a different
     * one every time.
     */
    private String phone() {
        if (this.testPhone == null) {
            this.testPhone = "017" + String.format("%08d", PHONE_COUNTER.incrementAndGet());
        }
        return this.testPhone;
    }

    /**
     * A phone number that is bound to NO session at all.
     */
    private String unknownPhone() {
        if (this.testUnknownPhone == null) {
            this.testUnknownPhone =
                    "099" + String.format("%08d", PHONE_COUNTER.incrementAndGet());
        }
        return this.testUnknownPhone;
    }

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
         * Every recipient.
         */
        List<String> sent() {
            return List.copyOf(codes.keySet());
        }
    }

    /**
     * The refusal's message, for comparing two refusals.
     */
    private String refusalMessage(Runnable call) {
        try {
            call.run();
        } catch (SessionExceptions.Unprocessable exception) {
            return exception.getMessage();
        }
        throw new AssertionError("The call was expected to be refused.");
    }

    /**
     * The token out of a resume URL.
     */
    private String tokenFrom(String url) {
        int mark = url.indexOf("?token=");
        assertThat(mark).isPositive();
        return url.substring(mark + "?token=".length());
    }

    private UUID createSession(UUID tenant, String reference) {
        return sessionService.create(tenant, new SessionRequests.CreateSession(reference, null))
                .sessionId();
    }

    /**
     * Seeds a tenant with a published configuration carrying a PHONE_OTP step.
     *
     * <p><strong>THREE VERSIONS ARE PUBLISHED, IN ORDER, SO THE PIN TEST HAS SOMETHING TO
     * REPUBLISH OVER.</strong> The pin test needs a session created under one version and
     * a tenant that later publishes another, so the seed publishes version 1, archives it
     * and publishes version 2, and the pin test republishes as version 3.
     */
    private UUID seedTenant() throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");

            UUID versionOne = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + versionOne + "', '" + tenant + "', 1, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + versionOne + "', 'PHONE_OTP', true, true, 0, "
                            + "'[]'::jsonb)");

            // VERSION 2, AND VERSION 1 IS ARCHIVED. The ordinary lifecycle.
            UUID versionTwo = UUID.randomUUID();
            statement.executeUpdate(
                    "UPDATE client.config_versions SET status = 'ARCHIVED' WHERE id = '"
                            + versionOne + "'");
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + versionTwo + "', '" + tenant + "', 2, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + versionTwo + "', 'PHONE_OTP', true, true, 0, "
                            + "'[]'::jsonb)");
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    /**
     * The tenant's currently published configuration version.
     */
    private UUID publishedVersion(UUID tenant) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            try (ResultSet resultSet = statement.executeQuery(
                    "SELECT id FROM client.config_versions WHERE client_id = '" + tenant
                            + "' AND status = 'PUBLISHED' ORDER BY version DESC LIMIT 1")) {
                resultSet.next();
                return (UUID) resultSet.getObject(1);
            }
        }
    }

    /**
     * Publishes a NEW version and archives the current one.
     *
     * <p><strong>THE NEW VERSION CARRIES A DIFFERENT STEP LIST.</strong> The pin test has
     * to be able to tell the two apart, so version 3 carries an EMAIL_OTP step that
     * version 2 did not have. If the resume re-read the configuration, the session's
     * steps would change — and the test would fail.
     */
    private void republishAsVersionFour(UUID tenant) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");

            statement.executeUpdate(
                    "UPDATE client.config_versions SET status = 'ARCHIVED' WHERE client_id = '"
                            + tenant + "' AND status = 'PUBLISHED'");

            UUID versionThree = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + versionThree + "', '" + tenant + "', 3, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + versionThree + "', 'PHONE_OTP', true, true, 0, "
                            + "'[]'::jsonb)");
            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + versionThree + "', 'EMAIL_OTP', true, false, 1, "
                            + "'[]'::jsonb)");
        }
    }

    /**
     * Binds a phone number to the session, as the OTP step would.
     */
    private void bindPhone(UUID sessionId, String phone) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET phone_hash = '"
                            + FieldEncryptionService.hash(phone)
                            + "', phone_masked = '***" + phone.substring(phone.length() - 4)
                            + "' WHERE id = '" + sessionId + "'");
        }
    }

    /**
     * Ages the session's resume token past its expiry.
     */
    private void expireToken(UUID sessionId) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.resume_tokens SET expires_at = now() - interval '1 minute' "
                            + "WHERE session_id = '" + sessionId + "'");
        }
    }

    /**
     * Completes the session, so its status is no longer IN_PROGRESS.
     *
     * <p><strong>{@code ACCEPTED}, NOT {@code COMPLETED}.</strong> The status vocabulary is
     * the schema's: {@code IN_PROGRESS}, {@code FAILED}, {@code ABANDONED},
     * {@code PENDING_MAKER}, {@code PENDING_CHECKER}, {@code ACCEPTED}, {@code REJECTED}.
     * A finished journey is {@code ACCEPTED} — the customer's verification was accepted.
     *
     * <p><strong>AND THIS IS A FIXTURE, NOT A DESCRIPTION OF PRODUCTION.</strong> No
     * production code writes {@code ACCEPTED} onto {@code session.kyc_sessions}. The
     * session row is set to {@code PENDING_MAKER} at submission and nothing has written it
     * since — the bank's decision moves {@code workflow.kyc_applications.status} and the
     * session column stays where it was. So this UPDATE stands in for a transition that
     * production does not make, and a test that needs a decided session must write the row
     * itself.
     *
     * <p><strong>THE CUSTOMER-FACING ANSWER DOES NOT DEPEND ON THAT COLUMN ANYWAY.</strong>
     * The resume reports the APPLICATION's status, read across the schema boundary — see
     * {@code ApplicationStatusRepository}. The session column is the fallback for a session
     * that has no application at all. So a fixture that writes {@code ACCEPTED} here is
     * testing the fallback, and the scenario that proves the real behaviour is
     * {@code ResumeStatusScenariosIT}.
     */
    private void completeSession(UUID sessionId) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET status = 'ACCEPTED' WHERE id = '"
                            + sessionId + "'");
        }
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
     * Reads an integer as the APP ROLE, with a SPECIFIC tenant stated.
     *
     * <p><strong>THE APP ROLE AND NOT THE OWNER, AND THIS IS THE WHOLE POINT OF THE
     * TEST.</strong> The owner is the container's superuser, and a superuser BYPASSES row
     * level security — {@code FORCE ROW LEVEL SECURITY} forces the policy on the table's
     * owner but does not override a superuser's bypass. So a superuser sees every row no
     * matter which tenant is stated, and an RLS test run as the superuser asserts
     * nothing about the boundary.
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
     */
    private Connection appConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), "ekyc_session_app",
                "ekyc_local_dev");
    }
}
