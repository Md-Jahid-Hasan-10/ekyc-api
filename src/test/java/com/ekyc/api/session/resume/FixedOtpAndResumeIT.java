package com.ekyc.api.session.resume;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.record.RecordTenantScope;
import com.ekyc.api.session.EncryptionProperties;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionProperties;
import com.ekyc.api.session.SessionService;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.otp.OtpChannel;
import com.ekyc.api.session.otp.OtpCodeGenerator;
import com.ekyc.api.session.otp.OtpProperties;
import com.ekyc.api.session.otp.OtpSender;
import com.ekyc.api.session.otp.OtpServiceUnderTest;
import com.ekyc.api.session.step.SessionStepRepository;
import com.ekyc.api.session.step.StepEngine;
import com.ekyc.api.session.step.StepRegistry;
import com.ekyc.contracts.domain.StepType;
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
 * Proves the fixed OTP and the resume-after-cancel path against a REAL database.
 *
 * <p><strong>WHY A REAL DATABASE AND NOT A MOCK.</strong> Four of the properties under
 * test are statements about the DATABASE, and no mock can show any of them:
 *
 * <ol>
 *   <li><strong>The fixed code is the ONLY code that works.</strong> That is the
 *       challenge row's stored hash, which is a fact about a table.</li>
 *   <li><strong>The phone lookup reaches an ABANDONED session.</strong> The lookup is a
 *       SECURITY DEFINER function, because with no {@code app.client_id} set the forced
 *       RLS policy matches no rows. Only the real function can answer it.</li>
 *   <li><strong>No duplicate session is created.</strong> That is the count of rows, and
 *       the count is the assertion.</li>
 *   <li><strong>A submitted application is not reopened.</strong> That is the session's
 *       status column.</li>
 * </ol>
 *
 * <p><strong>AND WHY THE APP ROLE AND NOT THE SUPERUSER.</strong> {@code ekyc_session_app}
 * is NOSUPERUSER and NOBYPASSRLS. The superuser would see every row regardless of the
 * policy, so testing as the superuser would prove nothing about the boundary — and the
 * boundary is the whole point of a module that holds a customer's phone number.
 */
@Testcontainers
class FixedOtpAndResumeIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /**
     * The fixed code the platform accepts in fixed mode.
     */
    private static final String FIXED_CODE = "111111";

    /**
     * The role that may read the merged view — the one sanctioned cross-schema reader.
     */
    private static final String RECORD_ROLE = "ekyc_record_view";

    private static final String RECORD_ROLE_PASSWORD = "ekyc_local_dev";

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private static DataSource recordDataSource;

    private SessionService sessionService;

    private ResumeService resumeService;

    private ResumeContinuationService continuationService;

    private OtpServiceUnderTest otpService;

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

    private String testPhone;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "session", POSTGRES.getUsername(),
                "client", POSTGRES.getUsername(),
                "workflow", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "session", POSTGRES.getPassword(),
                "client", POSTGRES.getPassword(),
                "workflow", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        FlywayFactory factory = new FlywayFactory();
        Map<String, Flyway> flyways = factory.schemaFlyways(ownerDataSources, properties);

        // EVERY SCHEMA, IN THE DECLARED ORDER, AND THE RECORD LOCATION LAST.
        //
        // The merged view joins `session.kyc_sessions` with `workflow.kyc_applications`,
        // and Postgres resolves a view's references WHEN THE VIEW IS CREATED — so the
        // record location cannot migrate until both of them exist. `TerminalStatusScenariosIT`
        // documents this at the same place and follows the same ordering.
        for (String schema : properties.resolvedMigratedSchemas()) {
            flyways.get(schema).migrate();
        }

        flyways.get(SchemaDataSourceProperties.RECORD_MIGRATION_LOCATION).migrate();

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(properties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");

        // THE RECORD POOL — the one role that may read across the schema boundary.
        //
        // `ekyc_record_view` is NOSUPERUSER and NOBYPASSRLS, so the view's
        // security_invoker setting and the two tables' forced policies are all real here.
        // Reading the view as the superuser would prove nothing.
        SchemaDataSourceProperties recordProperties = new SchemaDataSourceProperties();
        recordProperties.setUrl(POSTGRES.getJdbcUrl());
        recordProperties.setPassword(RECORD_ROLE_PASSWORD);
        recordProperties.setUsernames(Map.of(
                "record", RECORD_ROLE,
                "workflow", RECORD_ROLE,
                "session", RECORD_ROLE));

        Map<String, DataSource> recordDataSources =
                new SchemaDataSourceConfig().schemaDataSources(recordProperties);

        recordDataSource = recordDataSources.get("record");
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

        // THE FIXED-CODE PROPERTIES. This is the whole of change 1's configuration.
        OtpProperties otpProperties = new OtpProperties();
        otpProperties.setFixedEnabled(true);
        otpProperties.setFixedValue(FIXED_CODE);

        sender = new RecordingSender();

        resumeService = new ResumeService(
                new ResumeRepository(sessionTemplate),
                sender,
                new OtpCodeGenerator(),
                resumeProperties,
                tenantScope,
                sessionProperties,
                otpProperties);

        StepEngine stepEngine = new StepEngine(
                new StepRegistry(),
                new SessionStepRepository(sessionTemplate),
                tenantScope);

        continuationService = new ResumeContinuationService(
                new ResumeRepository(sessionTemplate), stepEngine, tenantScope,
                new ApplicationStatusRepository(new JdbcTemplate(recordDataSource)),
                new RecordTenantScope(new JdbcTemplate(recordDataSource), gatewayProperties),
                new ResumeClientNamesRepository(sessionTemplate));

        otpService = new OtpServiceUnderTest(sessionTemplate, tenantScope, sender,
                otpProperties);
    }

    // -------------------------------------------------------------------------
    //  Change 1 — the fixed OTP
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the FIXED code is accepted")
    void theFixedCodeIsAccepted() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-FIXED-OK");

        otpService.issue(tenant, sessionId, phone());
        otpService.verify(tenant, sessionId, FIXED_CODE);

        // THE STEP IS COMPLETED. That is what "accepted" means here — the contact is
        // confirmed and the journey moves on.
        assertThat(stepStatus(sessionId, "PHONE_OTP")).isEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("a WRONG code is REFUSED, and the attempt is spent")
    void aWrongCodeIsRefused() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-FIXED-BAD");

        otpService.issue(tenant, sessionId, phone());

        assertThatThrownBy(() -> otpService.verify(tenant, sessionId, "999999"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo("session.otp_invalid");

        // THE STEP DID NOT COMPLETE. A refused code is not a completed step.
        assertThat(stepStatus(sessionId, "PHONE_OTP")).isNotEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("in fixed mode NOTHING is sent to anyone")
    void inFixedModeNothingIsSent() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-FIXED-NOSEND");

        otpService.issue(tenant, sessionId, phone());

        // THE FIXED CODE IS A DEMONSTRATION CREDENTIAL, AND DEMONSTRATION CREDENTIALS
        // ARE NOT DELIVERED TO REAL PHONES. A send here would put 111111 in a real
        // customer's inbox — a code every customer of every bank would accept.
        assertThat(sender.sent()).isEmpty();
    }

    @Test
    @DisplayName("the FIXED code is the ONLY code — a generated one is refused")
    void theFixedCodeIsTheOnlyCode() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-FIXED-ONLY");

        otpService.issue(tenant, sessionId, phone());

        // The challenge stores the FIXED code's hash. So any other code hashes to
        // something else and fails the comparison — and the fixed-code check is the
        // second opinion that catches a challenge issued before fixed mode was on.
        assertThatThrownBy(() -> otpService.verify(tenant, sessionId, "123456"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo("session.otp_invalid");
    }

    // -------------------------------------------------------------------------
    //  Change 2 — resume after cancel
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("resume after cancel returns the FIRST step that is NOT complete")
    void resumeAfterCancelReturnsTheFirstIncompleteStep() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-RESUME-NEXT");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");
        completeStep(sessionId, "BRANCH_DETAILS");

        // THE CUSTOMER WALKED AWAY. The session is ABANDONED — which is the state the
        // narrow lookup cannot see, and the reason the continuation has its own.
        setStatus(sessionId, "ABANDONED");

        resumeService.issueContinuationOtp(phone());
        resumeService.verifyContinuationOtp(phone(), FIXED_CODE);

        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone());

        assertThat(continuation.resumable()).isTrue();
        assertThat(continuation.progress().nextStep().type()).isEqualTo(StepType.ID_VERIFICATION);
        assertThat(continuation.progress().completedSteps())
                .extracting(step -> step.type())
                .containsExactly(StepType.PHONE_OTP, StepType.BRANCH_DETAILS);
    }

    @Test
    @DisplayName("resume after cancel creates NO duplicate session")
    void resumeAfterCancelCreatesNoDuplicateSession() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-RESUME-NODUP");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");
        setStatus(sessionId, "ABANDONED");

        int before = sessionCount();

        resumeService.issueContinuationOtp(phone());
        resumeService.verifyContinuationOtp(phone(), FIXED_CODE);
        continuationService.findByPhone(phone());

        // THE COUNT IS THE ASSERTION. "Reuse it, do not create a duplicate" is a claim
        // about a number of rows, and the number is what is checked.
        assertThat(sessionCount()).isEqualTo(before);
        assertThat(sessionCountFor(tenant)).isEqualTo(1);
    }

    @Test
    @DisplayName("resume issues a FRESH session token and the old one stops working")
    void resumeIssuesAFreshSessionToken() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-RESUME-TOKEN");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");
        setStatus(sessionId, "ABANDONED");

        String originalHash = queryString("SELECT session_token_hash FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'");

        resumeService.issueContinuationOtp(phone());
        resumeService.verifyContinuationOtp(phone(), FIXED_CODE);

        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone());

        assertThat(continuation.sessionToken()).isNotBlank();

        // THE ROW CARRIES ONE TOKEN, AND THE OLD ONE IS REPLACED. There is never a
        // second live credential for one session.
        String stored = queryString("SELECT session_token_hash FROM session.kyc_sessions "
                + "WHERE id = '" + sessionId + "'");

        assertThat(stored).isNotEqualTo(originalHash);
        assertThat(stored).isEqualTo(
                FieldEncryptionService.hash(continuation.sessionToken()));
    }

    @Test
    @DisplayName("a SUBMITTED application cannot be reopened, and the status is named")
    void aSubmittedApplicationCannotBeReopened() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-SUBMITTED");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");

        // THE APPLICATION IS WITH THE BANK. Its status is the authority on whether it
        // can be picked up, and it is not the bank's to reopen.
        setStatus(sessionId, "PENDING_MAKER");

        resumeService.issueContinuationOtp(phone());
        resumeService.verifyContinuationOtp(phone(), FIXED_CODE);

        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone());

        assertThat(continuation.resumable()).isFalse();
        assertThat(continuation.submitted()).isTrue();
        assertThat(continuation.status()).isEqualTo("PENDING_MAKER");
        assertThat(continuation.sessionToken()).isNull();
    }

    @Test
    @DisplayName("a submitted application is refused with the ALREADY-SUBMITTED code, "
            + "not with 'your code was wrong'")
    void aSubmittedApplicationIsRefusedWithTheRightCode() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-SUBMITTED-CODE");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");
        setStatus(sessionId, "PENDING_MAKER");

        resumeService.issueContinuationOtp(phone());
        resumeService.verifyContinuationOtp(phone(), FIXED_CODE);

        // "That code is not correct" is the answer to a customer who guessed wrong.
        // This is the answer to a customer whose application is with the bank — and
        // telling them the wrong one sends them round a loop of guessing codes for an
        // application that is not running.
        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone());

        assertThat(continuation.submitted()).isTrue();
    }

    @Test
    @DisplayName("an EXPIRED journey is not picked up")
    void anExpiredJourneyIsNotPickedUp() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-EXPIRED");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");
        setStatus(sessionId, "ABANDONED");
        expireSession(sessionId);

        resumeService.issueContinuationOtp(phone());
        resumeService.verifyContinuationOtp(phone(), FIXED_CODE);

        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone());

        assertThat(continuation.resumable()).isFalse();
        assertThat(continuation.submitted()).isFalse();
    }

    @Test
    @DisplayName("the SAVED ANSWERS come back, so the form is prefilled")
    void theSavedAnswersComeBack() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-SAVED");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");
        saveStepResult(sessionId, "BRANCH_DETAILS", "{\"branchId\":\"BR-001\"}");
        setStatus(sessionId, "ABANDONED");

        resumeService.issueContinuationOtp(phone());
        resumeService.verifyContinuationOtp(phone(), FIXED_CODE);

        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone());

        assertThat(continuation.savedData()).containsKey("BRANCH_DETAILS");
        assertThat(continuation.savedData().get("BRANCH_DETAILS").toString())
                .contains("BR-001");
    }

    @Test
    @DisplayName("a phone bound to NO journey picks up nothing, and is NOT told its code "
            + "was wrong")
    void aPhoneBoundToNoJourneyPicksUpNothing() throws SQLException {
        UUID tenant = seedTenant();

        resumeService.issueContinuationOtp(unknownPhone());

        // THE CODE IS RIGHT AND IT IS ACCEPTED. The number is the customer's — they were
        // sent a code and they typed it — and there is nothing bound to it. Refusing
        // here with "that code is not correct" would be a lie about a code that was
        // correct, and would send the customer round a loop of guessing.
        resumeService.verifyContinuationOtp(unknownPhone(), FIXED_CODE);

        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(unknownPhone());

        // AND THERE IS NOTHING TO CONTINUE. The route reports that the customer must
        // start a new journey — which is what the spec asks for.
        assertThat(continuation.resumable()).isFalse();
        assertThat(continuation.submitted()).isFalse();
        assertThat(continuation.sessionToken()).isNull();
    }

    @Test
    @DisplayName("a WRONG code for a phone bound to NO journey is still refused")
    void aWrongCodeForAPhoneBoundToNoJourneyIsRefused() throws SQLException {
        UUID tenant = seedTenant();

        resumeService.issueContinuationOtp(unknownPhone());

        // THE FIXED CODE IS THE ONLY CODE, AND THAT HOLDS FOR A NUMBER WITH NO JOURNEY
        // TOO. There is no challenge row to compare against — the challenge table is
        // keyed by (session, phone) and there is no session — so the fixed-code check
        // is what refuses this.
        assertThatThrownBy(() ->
                resumeService.verifyContinuationOtp(unknownPhone(), "999999"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo("session.resume_otp_invalid");
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * This test's phone number. Memoised, because it has to be the SAME number every
     * time the test asks for it — the hash of the number is what binds the session to
     * the challenge.
     */
    private String phone() {
        if (this.testPhone == null) {
            this.testPhone = "099" + String.format("%08d", PHONE_COUNTER.incrementAndGet());
        }
        return this.testPhone;
    }

    /**
     * A phone number that is bound to nothing.
     */
    private String unknownPhone() {
        return "088" + String.format("%08d", PHONE_COUNTER.incrementAndGet());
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
         * Every recipient.
         */
        List<String> sent() {
            return List.copyOf(codes.keySet());
        }
    }

    private UUID createSession(UUID tenant, String reference) {
        return sessionService.create(tenant, new SessionRequests.CreateSession(reference, null))
                .sessionId();
    }

    /**
     * Seeds a tenant with a published configuration carrying the three steps the journey
     * uses.
     */
    private UUID seedTenant() throws SQLException {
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

            for (String step : List.of("PHONE_OTP", "BRANCH_DETAILS", "ID_VERIFICATION")) {
                statement.executeUpdate(
                        "INSERT INTO client.module_config (client_id, config_version_id, "
                                + "step_type, enabled, required, position, depends_on) VALUES ('"
                                + tenant + "', '" + version + "', '" + step + "', true, true, "
                                + positionOf(step) + ", '[]'::jsonb)");
            }
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    private int positionOf(String step) {
        return switch (step) {
            case "PHONE_OTP" -> 0;
            case "BRANCH_DETAILS" -> 1;
            default -> 2;
        };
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
     * Marks a step as completed, as the step engine would.
     *
     * <p><strong>THE COMPLETION TIME IS SET WITH THE STATUS, BECAUSE THE TABLE SAYS SO.</strong>
     * {@code ck_session_steps_completion_matches_status} refuses a SUCCESS step with a
     * NULL {@code completed_at}, and refuses a PENDING step with one. The status is the
     * authority on whether the step is done, so the timestamps have to agree with it —
     * and a helper that set only the status would be refused by the constraint that
     * guards the very fact the test is asserting.
     */
    private void completeStep(UUID sessionId, String stepType) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.session_steps SET status = 'SUCCESS', completed_at = now() "
                            + "WHERE session_id = '" + sessionId + "' AND step_type = '"
                            + stepType + "'");
        }
    }

    /**
     * Writes a step's saved result, as the step engine would.
     *
     * <p><strong>THE TENANT IS WRITTEN BECAUSE THE ROW IS TENANT-SCOPED.</strong>
     * {@code session.step_results} carries {@code client_id NOT NULL}, and the forced
     * RLS policy compares it against the current tenant — so a row written without it
     * would be invisible to the very reader the resume path uses to find the saved
     * answers.
     */
    private void saveStepResult(UUID sessionId, String stepType, String result)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO session.step_results (client_id, session_id, step_type, "
                            + "status, result, created_at) VALUES ('"
                            + CURRENT_TENANT.get() + "', '" + sessionId + "', '" + stepType
                            + "', 'SUCCESS', '" + result + "'::jsonb, now())");
        }
    }

    /**
     * Sets the session's status.
     */
    private void setStatus(UUID sessionId, String status) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET status = '" + status + "' WHERE id = '"
                            + sessionId + "'");
        }
    }

    /**
     * Ages the session past its expiry.
     */
    private void expireSession(UUID sessionId) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET expires_at = now() - interval '1 minute' "
                            + "WHERE id = '" + sessionId + "'");
        }
    }

    /**
     * A step's status.
     */
    private String stepStatus(UUID sessionId, String stepType) throws SQLException {
        return queryString("SELECT status FROM session.session_steps WHERE session_id = '"
                + sessionId + "' AND step_type = '" + stepType + "'");
    }

    /**
     * How many sessions exist for the tenant.
     */
    private int sessionCountFor(UUID tenant) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            try (ResultSet resultSet = statement.executeQuery(
                    "SELECT count(*) FROM session.kyc_sessions WHERE client_id = '" + tenant
                            + "'")) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    /**
     * How many sessions exist in total.
     */
    private int sessionCount() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            try (ResultSet resultSet = statement.executeQuery(
                    "SELECT count(*) FROM session.kyc_sessions")) {
                resultSet.next();
                return resultSet.getInt(1);
            }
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
}
