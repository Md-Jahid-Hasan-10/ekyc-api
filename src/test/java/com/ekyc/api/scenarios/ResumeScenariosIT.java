package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionProperties;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.otp.OtpChannel;
import com.ekyc.api.session.otp.OtpCodeGenerator;
import com.ekyc.api.session.otp.OtpSender;
import com.ekyc.api.session.resume.ResumeProperties;
import com.ekyc.api.session.resume.ResumeRepository;
import com.ekyc.api.session.resume.ResumeService;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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
 * The resume-side mandatory scenarios — #6, #7, #21 and #22.
 *
 * <p><strong>THEY ARE TOGETHER BECAUSE THEY ARE ONE FEATURE, AND THE FEATURE IS THE
 * PHONE NUMBER.</strong>
 *
 * <p>The resume path exists because a customer on a shared handset may close the browser
 * halfway through. The platform sends a link, and if the link does not arrive the customer
 * falls back to an OTP on the phone number. That design creates a hazard the PRD names
 * directly: a phone number is <em>not</em> a credential, and treating it as one would let
 * anyone who knows a customer's number take over their journey. So four scenarios govern
 * the edges of that feature:
 *
 * <ul>
 *   <li><strong>#6</strong> — a reused, expired, or attempt-exhausted resume OTP is
 *       refused. The OTP is the credential, so the credential's own lifecycle is what
 *       protects the journey.</li>
 *   <li><strong>#7</strong> — resuming with a phone number ALONE is refused. Issuing a
 *       code is not resuming.</li>
 *   <li><strong>#21</strong> — a session pinned to a config version keeps it across a
 *       resume. A resume must not re-read the configuration, or the customer's journey
 *       changes shape mid-flight.</li>
 *   <li><strong>#22</strong> — the duplicate-session check does not reveal whether a phone
 *       number exists. This is the ENUMERATION guard, and it is the scenario that decides
 *       whether this feature is safe to ship at all.</li>
 * </ul>
 *
 * <p><strong>AND WHY THIS IS NOT A COPY OF {@code ResumeModuleIT}.</strong> The module
 * suite proves each mechanism: the link redeems once, the budget is five, the resend
 * budget is three, the version is pinned. This file asserts the SCENARIOS — and the gap
 * it closes is specific:
 *
 * <ul>
 *   <li><strong>#7 AND #22 ARE ASSERTED TOGETHER, BECAUSE THEY ARE THE SAME CLAIM FROM
 *       TWO SIDES.</strong> #7 says the phone number alone resumes nothing. #22 says the
 *       platform must not reveal whether a phone number exists. A refusal that names
 *       "no session for this number" satisfies #7 and breaks #22 — the refusal ITSELF is
 *       the leak. So the two are asserted in one test, and the assertion is that the
 *       UNKNOWN number gets the SAME treatment as the KNOWN one. That is the shape where
 *       only the mechanism can fire: if the platform refused the unknown number
 *       differently, this test goes red; and it cannot pass by refusing both numbers,
 *       because the known one must still work.</li>
 *   <li><strong>#6'S THREE REFUSALS ARE THREE DIFFERENT MECHANISMS.</strong> The module
 *       suite proves them separately; the scenario asserts them together, on the SAME OTP,
 *       because that is what "reused, expired, or attempt-exhausted" means — three
 *       attacks on one credential.</li>
 *   <li><strong>#21 IS ASSERTED ON THE PIN, NOT ON THE STEP LIST ALONE.</strong> The
 *       version id AND the steps must both survive, and the control is a NEW session,
 *       which must get the NEW version — so the pin is doing something.</li>
 * </ul>
 *
 * <p><strong>THE TENANT IS A REAL ONE, AND IT IS NOT THE SUPERUSER.</strong>
 * {@code ekyc_session_app} is NOSUPERUSER and NOBYPASSRLS.
 */
@Testcontainers
class ResumeScenariosIT {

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

    private static final AtomicInteger PHONE_COUNTER = new AtomicInteger();

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private SessionTestFixture.Wiring wiring;

    private ResumeService resumeService;

    private RecordingSender sender;

    /**
     * This test's phone number. Memoised, because it has to be the SAME number every
     * time — the hash of the number is what binds the session to the challenge, and a
     * helper that returned a different number on each call would bind one number and
     * look up another.
     */
    private String testPhone;

    /**
     * A phone number bound to NO session at all.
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
    void setUp() {
        GatewayProperties gatewayProperties = new GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        wiring = SessionTestFixture.build(sessionDataSource, clientDataSource);

        SessionProperties sessionProperties = new SessionProperties();
        sessionProperties.setWebBaseUrl("http://localhost:3000");

        ResumeProperties resumeProperties = new ResumeProperties();
        resumeProperties.setLinkTtl(Duration.ofHours(24));
        resumeProperties.setOtpTtl(Duration.ofHours(24));
        resumeProperties.setMaxAttempts(5);
        resumeProperties.setMaxResends(3);
        resumeProperties.setResendWindow(Duration.ofHours(1));

        sender = new RecordingSender();

        resumeService = new ResumeService(
                new ResumeRepository(wiring.sessionTemplate()),
                sender,
                new OtpCodeGenerator(),
                resumeProperties,
                wiring.tenantScope(),
                sessionProperties);
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #6 — A REUSED, EXPIRED, OR ATTEMPT-EXHAUSTED RESUME OTP IS REFUSED
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#6 — a reused, expired, or attempt-exhausted resume OTP is refused")
    void aReusedExpiredOrExhaustedResumeOtpIsRefused() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-S6");

        bindPhone(sessionId, phone());

        // --- THE OTP IS ISSUED. ----------------------------------------------
        resumeService.issueOtp(phone());
        String code = sender.lastCode();

        // --- THE CONTROL: THE CODE WORKS ONCE. --------------------------------
        //
        // Without this, every refusal below would pass against a platform that refused
        // every code — and a platform that refused every code would leave no customer able
        // to resume.
        ResumeService.ResumeResult first = resumeService.verifyOtp(phone(), code);

        assertThat(first.sessionToken())
                .as("the control: the OTP must work the FIRST time it is verified")
                .isNotBlank();
        assertThat(first.session().sessionId()).isEqualTo(sessionId);

        // --- THE REUSE: THE SAME CODE AGAIN. -----------------------------------
        //
        // The code has already been spent. Presenting it again must be refused — a code
        // that worked twice would be a credential that outlives its own use, and anyone
        // who had seen it (an SMS gateway, a shoulder-surfer) could resume the journey
        // after the legitimate customer.
        assertThatThrownBy(() -> resumeService.verifyOtp(phone(), code))
                .as("SCENARIO #6 FAILED: a REUSED resume OTP must be refused")
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((SessionExceptions.Unprocessable) thrown).getCode())
                        .isIn(ResumeService.RESUME_OTP_INVALID, ResumeService.RESUME_INVALID));

        // --- THE ATTEMPT BUDGET: FIVE WRONG CODES, THEN THE LOCK. ------------
        //
        // The budget is the defence against a caller guessing codes. Six digits is a
        // million possibilities, and an unlimited attempt budget turns that into a
        // million tries per second.
        //
        // A FRESH code, because the previous one is spent — and a spent code would not
        // count against the budget of the code that replaced it.
        resumeService.issueOtp(phone());
        String codeTwo = sender.lastCode();

        for (int attempt = 1; attempt <= 5; attempt++) {
            assertThatThrownBy(() -> resumeService.verifyOtp(phone(), "000000"))
                    .as("SCENARIO #6 FAILED: attempt %d of a wrong code must be refused",
                            attempt)
                    .isInstanceOf(SessionExceptions.Unprocessable.class)
                    .satisfies(thrown -> assertThat(
                            ((SessionExceptions.Unprocessable) thrown).getCode())
                            .isEqualTo(ResumeService.RESUME_OTP_INVALID));
        }

        // AND THE SIXTH IS THE LOCK — A DIFFERENT REFUSAL.
        //
        // This is the D140 point: the budget's refusal must be DISTINGUISHABLE from a
        // wrong-code refusal, because the platform's response differs. A caller that is
        // locked out needs to be told so; a caller that mistyped needs to be told that.
        // And if the sixth attempt returned the same refusal as the first, the budget
        // would be indistinguishable from "still guessing".
        assertThatThrownBy(() -> resumeService.verifyOtp(phone(), "000000"))
                .as("SCENARIO #6 FAILED: the attempt budget must be enforced at five, and the "
                        + "sixth attempt must be a LOCK")
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((SessionExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(ResumeService.RESUME_OTP_LOCKED));

        // AND THE REAL CODE DOES NOT WORK ANY MORE EITHER.
        //
        // The lock is on the CHANNEL, not on the attempt count. If the correct code
        // still worked after the lock, the lock would only slow a guesser down rather
        // than stopping one.
        assertThatThrownBy(() -> resumeService.verifyOtp(phone(), codeTwo))
                .as("SCENARIO #6 FAILED: once the channel is LOCKED, the CORRECT code must not "
                        + "work either — otherwise the lock is only a speed bump")
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((SessionExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(ResumeService.RESUME_OTP_LOCKED));
    }

    @Test
    @DisplayName("#6 — an EXPIRED resume OTP is refused")
    void anExpiredResumeOtpIsRefused() throws Exception {
        // THE TTL IS ZERO, SO THE CODE IS EXPIRED THE MOMENT IT IS ISSUED.
        //
        // This is a real configuration — a deployment with a zero OTP TTL is a
        // misconfiguration, and the platform must refuse the code rather than accept it —
        // and it is the only way to prove the expiry WITHOUT moving the clock and
        // WITHOUT rewriting the row.
        //
        // The alternatives were both rejected:
        //
        //   * Rewriting `expires_at` under the row would prove something the platform
        //     never does — production sets the expiry at issue and never rewrites it. It
        //     would also be a different mechanism (a rewritten row) than the one under
        //     test (a comparison against now).
        //
        //   * Sleeping for the window to close would work, but it makes the suite slow
        //     and flaky — a loaded CI machine can overshoot a short sleep, and a test
        //     whose result depends on the machine's speed is a test that will flake.
        //
        // A ZERO TTL puts the expiry exactly at the issue instant, so the comparison
        // `!current.expiresAt().isAfter(now)` is true at once, with no timing dependency
        // and no rewriting.
        ResumeService expiringService = resumeServiceWithOtpTtl(Duration.ZERO);

        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-S6-EXP");

        bindPhone(sessionId, phone());

        expiringService.issueOtp(phone());
        String code = sender.lastCode();

        assertThatThrownBy(() -> expiringService.verifyOtp(phone(), code))
                .as("SCENARIO #6 FAILED: an EXPIRED resume OTP must be refused")
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((SessionExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(ResumeService.RESUME_OTP_INVALID));

        // AND THE CONTROL — THE REFUSAL WAS THE EXPIRY, NOT A BLANKET REFUSAL.
        //
        // A fresh service with a real TTL must still resume the session, so the refusal
        // above is the EXPIRY and not "the platform refuses every resume OTP".
        resumeService.issueOtp(phone());

        ResumeService.ResumeResult live = resumeService.verifyOtp(phone(), sender.lastCode());

        assertThat(live.sessionToken())
                .as("the control: a LIVE OTP must still resume the session")
                .isNotBlank();
        assertThat(live.session().sessionId()).isEqualTo(sessionId);
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #7 AND #22 — THE PHONE NUMBER ALONE, AND THE ENUMERATION GUARD
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#7 and #22 — a phone number alone resumes nothing, and the platform does "
            + "not reveal whether it exists")
    void aPhoneNumberAloneResumesNothingAndTheExistenceIsNotRevealed() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-S7-S22");

        bindPhone(sessionId, phone());

        // --- #7: THE PHONE NUMBER ALONE RESUMES NOTHING. ----------------------
        //
        // The token is the credential. Issuing a code does not mint one, and the
        // session's stored token is untouched.
        String tokenBefore = queryString(tenant,
                "SELECT session_token_hash FROM session.kyc_sessions WHERE id = '" + sessionId
                        + "'");

        resumeService.issueOtp(phone());

        String tokenAfter = queryString(tenant,
                "SELECT session_token_hash FROM session.kyc_sessions WHERE id = '" + sessionId
                        + "'");

        assertThat(tokenAfter)
                .as("SCENARIO #7 FAILED: a phone number alone must not resume anything — "
                        + "issuing a code must not change the session's token")
                .isEqualTo(tokenBefore);

        // --- #22: THE UNKNOWN NUMBER GETS THE SAME TREATMENT. ----------------
        //
        // THIS IS THE D140 SHAPE, AND IT IS THE POINT OF THE SCENARIO.
        //
        // The two claims pull in opposite directions. #7 says the phone number alone
        // must not resume. #22 says the platform must not reveal whether the number
        // exists. A refusal that names "no session for this number" SATISFIES #7 and
        // BREAKS #22 — because the refusal itself is the disclosure.
        //
        // So the assertion is not "the unknown number is refused" and not "the known
        // number is allowed". It is that the two are INDISTINGUISHABLE — same shape, same
        // fields, same TTL, and the unknown number still gets a message.
        //
        // And it cannot pass by refusing both: the known number must still work, which
        // is asserted at the end.
        ResumeService.ResumeCodeIssued known = resumeService.issueOtp(phone());
        ResumeService.ResumeCodeIssued unknown = resumeService.issueOtp(unknownPhone());

        assertThat(unknown.ttl())
                .as("SCENARIO #22 FAILED: the unknown number's TTL must be the SAME as the known "
                        + "number's — a different TTL is a timing oracle, and a caller can "
                        + "count the difference. Known %s, unknown %s", known.ttl(), unknown.ttl())
                .isEqualTo(known.ttl());

        assertThat(unknown.expiresAt())
                .as("SCENARIO #22 FAILED: the unknown number must get a real expiry — a null "
                        + "expiry is itself a signal")
                .isNotNull();

        // AND THE MESSAGE WAS STILL SENT.
        //
        // If the platform only texted KNOWN numbers, the absence of an SMS would be the
        // answer — and a caller could send "send me a code" for a thousand numbers and
        // count the SMSs. This is the difference between "the number exists" and "the
        // number exists AND belongs to a live session", and the platform must not make
        // it.
        assertThat(sender.sent())
                .as("SCENARIO #22 FAILED: the unknown number must still receive a message — "
                        + "otherwise the silence IS the disclosure")
                .contains(unknownPhone());

        // AND THE CONTROL: THE KNOWN NUMBER STILL WORKS.
        //
        // Without this, the test would pass against a platform that refuses every
        // number — which satisfies both #7 and #22 and leaves no customer able to
        // resume.
        //
        // The code is taken for THE KNOWN NUMBER, not for the last recipient. The last
        // recipient is the UNKNOWN number — and the unknown number has no session, so a
        // code verified against it would be refused for the wrong reason and the control
        // would prove nothing.
        ResumeService.ResumeResult resumed =
                resumeService.verifyOtp(phone(), sender.codeFor(phone()));

        assertThat(resumed.sessionToken())
                .as("the control: the KNOWN number must still resume the session. If this "
                        + "fails, the platform is refusing every number, and the equality "
                        + "assertions above prove nothing")
                .isNotBlank();
        assertThat(resumed.session().sessionId()).isEqualTo(sessionId);
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #21 — THE PINNED CONFIG VERSION SURVIVES A RESUME
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#21 — a session pinned to a config version keeps it across a resume")
    void aSessionPinnedToAConfigVersionKeepsItAcrossAResume() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-S21");

        // THE VERSION THE SESSION STARTED UNDER.
        UUID versionOne = publishedVersion(tenant);

        assertThat(queryString(tenant, "SELECT config_version_id FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'")).isEqualTo(versionOne.toString());

        // THE TENANT REPUBLISHES — the ordinary thing a bank does while a customer is
        // halfway through a journey.
        republishAsVersionTwo(tenant);

        // THE CONTROL: A NEW SESSION GETS THE NEW VERSION.
        //
        // Without this, the pin assertion below would pass against a platform that
        // pinned EVERY session to the first version it ever saw — which is not a pin, it
        // is a freeze.
        UUID newSessionId = createSession(tenant, "CUST-S21-AFTER");
        UUID versionTwo = publishedVersion(tenant);

        assertThat(versionTwo)
                .as("the tenant must have republished — otherwise the pin proves nothing")
                .isNotEqualTo(versionOne);
        assertThat(queryString(tenant, "SELECT config_version_id FROM session.kyc_sessions "
                + "WHERE id = '" + newSessionId + "'")).isEqualTo(versionTwo.toString());

        // THE RESUME.
        String url = resumeService.issueLink(tenant, sessionId, "SMS");
        ResumeService.ResumeResult result = resumeService.redeem(tokenFrom(url));

        // THE PIN SURVIVES THE RESUME.
        assertThat(result.session().configVersionId())
                .as("SCENARIO #21 FAILED: the resumed session must still be pinned to version "
                        + "%s, but it reports %s", versionOne, result.session().configVersionId())
                .isEqualTo(versionOne);

        assertThat(queryString(tenant, "SELECT config_version_id FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'"))
                .as("SCENARIO #21 FAILED: the resume must not have rewritten the session's pin")
                .isEqualTo(versionOne.toString());

        // AND THE STEPS SURVIVE TOO.
        //
        // The version id alone is not the claim — the claim is that the customer is still
        // judged by the journey they started. A resume that re-copied the configuration
        // would leave the version id alone (the column is not rewritten) while changing
        // the steps, and the customer would be asked a question the new version asks and
        // the old one did not.
        assertThat(queryString(tenant, "SELECT step_type FROM session.session_steps WHERE "
                + "session_id = '" + sessionId + "' ORDER BY position LIMIT 1"))
                .as("SCENARIO #21 FAILED: the session's steps must be the PINNED version's steps")
                .isEqualTo("PHONE_OTP");

        assertThat(queryInt(tenant, "SELECT count(*) FROM session.session_steps WHERE "
                + "session_id = '" + sessionId + "'"))
                .as("SCENARIO #21 FAILED: the resume must not have re-copied the configuration "
                        + "— a new version's extra step must not appear on the old session")
                .isEqualTo(1);
    }

    // -------------------------------------------------------------------------
    //  THE FIXTURE
    // -------------------------------------------------------------------------

    /**
     * Builds a resume service with a different OTP TTL.
     *
     * <p>The TTL is the only thing that changes — the service is otherwise the same
     * object the platform builds, over the same repository, the same scope and the same
     * sender.
     *
     * @param otpTtl the TTL to configure
     * @return the service
     */
    private ResumeService resumeServiceWithOtpTtl(Duration otpTtl) {
        ResumeProperties resumeProperties = new ResumeProperties();
        resumeProperties.setLinkTtl(Duration.ofHours(24));
        resumeProperties.setOtpTtl(otpTtl);
        resumeProperties.setMaxAttempts(5);
        resumeProperties.setMaxResends(3);
        resumeProperties.setResendWindow(Duration.ofHours(1));

        SessionProperties sessionProperties = new SessionProperties();
        sessionProperties.setWebBaseUrl("http://localhost:3000");

        return new ResumeService(
                new ResumeRepository(wiring.sessionTemplate()),
                sender,
                new OtpCodeGenerator(),
                resumeProperties,
                wiring.tenantScope(),
                sessionProperties);
    }

    /**
     * Reads the token out of a resume URL.
     *
     * @param url the resume URL
     * @return the token it carries
     */
    private static String tokenFrom(String url) {
        int marker = url.indexOf("token=");
        assertThat(marker).as("the resume URL must carry its token: %s", url)
                .isGreaterThanOrEqualTo(0);
        return url.substring(marker + "token=".length());
    }

    /**
     * This test's phone number.
     *
     * @return the number
     */
    private String phone() {
        if (testPhone == null) {
            testPhone = "017" + String.format("%08d", PHONE_COUNTER.incrementAndGet());
        }
        return testPhone;
    }

    /**
     * A phone number bound to NO session at all.
     *
     * @return the number
     */
    private String unknownPhone() {
        if (testUnknownPhone == null) {
            testUnknownPhone = "099" + String.format("%08d", PHONE_COUNTER.incrementAndGet());
        }
        return testUnknownPhone;
    }

    /**
     * A sender that captures what it was asked to send.
     */
    private static final class RecordingSender implements OtpSender {

        private final Map<String, String> codes = new LinkedHashMap<>();

        @Override
        public void send(OtpChannel channel, String recipient, String code, String purpose) {
            codes.put(recipient, code);
        }

        /**
         * The code sent to the most recent recipient.
         *
         * @return the code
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
         * Every recipient a message was sent to.
         *
         * @return the recipients
         */
        List<String> sent() {
            return List.copyOf(codes.keySet());
        }

        /**
         * The code sent to a particular recipient.
         *
         * @param recipient the recipient
         * @return the code
         */
        String codeFor(String recipient) {
            String code = codes.get(recipient);
            if (code == null) {
                throw new IllegalStateException("Nothing was sent to " + recipient);
            }
            return code;
        }
    }

    /**
     * Creates a session for the tenant.
     *
     * @param tenant   the tenant
     * @param reference the customer's reference
     * @return the session id
     */
    private UUID createSession(UUID tenant, String reference) {
        return wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession(reference, null)).sessionId();
    }

    /**
     * Seeds a tenant with a published configuration carrying a PHONE_OTP step.
     *
     * @return the tenant
     * @throws Exception if the seed fails
     */
    private UUID seedTenant() throws Exception {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");

            UUID version = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + version + "', '" + tenant + "', 1, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + version + "', 'PHONE_OTP', true, true, 0, "
                            + "'[]'::jsonb)");
        }

        return tenant;
    }

    /**
     * The tenant's currently published configuration version.
     *
     * @param tenant the tenant
     * @return the version id
     * @throws SQLException if the read fails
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
     * <p>The new version carries an EXTRA step, so the pin can be told apart from a
     * freeze — and so a resume that re-copied the configuration would be visible.
     *
     * @param tenant the tenant
     * @throws Exception if the publish fails
     */
    private void republishAsVersionTwo(UUID tenant) throws Exception {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");

            statement.executeUpdate(
                    "UPDATE client.config_versions SET status = 'ARCHIVED' WHERE client_id = '"
                            + tenant + "' AND status = 'PUBLISHED'");

            UUID version = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + version + "', '" + tenant + "', 2, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + version + "', 'PHONE_OTP', true, true, 0, "
                            + "'[]'::jsonb)");
            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + version + "', 'EMAIL_OTP', true, false, 1, "
                            + "'[]'::jsonb)");
        }
    }

    /**
     * Binds a phone number to the session, as the OTP step would.
     *
     * @param sessionId the session
     * @param phone     the phone number
     * @throws Exception if the write fails
     */
    private void bindPhone(UUID sessionId, String phone) throws Exception {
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
     * Reads a string as the owner, with the tenant stated.
     *
     * @param tenant the tenant
     * @param sql    the query
     * @return the value
     * @throws SQLException if the read fails
     */
    private String queryString(UUID tenant, String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getString(1);
            }
        }
    }

    /**
     * Reads an integer as the owner, with the tenant stated.
     *
     * @param tenant the tenant
     * @param sql    the query
     * @return the value
     * @throws SQLException if the read fails
     */
    private int queryInt(UUID tenant, String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
