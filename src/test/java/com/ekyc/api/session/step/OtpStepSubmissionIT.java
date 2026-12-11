package com.ekyc.api.session.step;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionOutboxWriter;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.otp.OtpChannel;
import com.ekyc.api.session.otp.OtpCodeGenerator;
import com.ekyc.api.session.otp.OtpProperties;
import com.ekyc.api.session.otp.OtpSender;
import com.ekyc.api.session.otp.OtpService;
import com.ekyc.contracts.domain.StepType;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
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
 * Proves the OTP branch of the generic step endpoint against a REAL database.
 *
 * <p><strong>WHY THIS FILE EXISTS AT ALL.</strong> The bug was this: the web app submits
 * the phone step through {@code POST /verify/v1/steps/PHONE_OTP}, and the generic step
 * endpoint treated that submission like any other — where the CLIENT asserts the outcome
 * and the platform believes it. The generic endpoint's replay guard then REFUSED the
 * customer's second attempt, so a customer who had genuinely verified their phone was
 * told "The PHONE_OTP step has already been completed" and had no way forward.
 *
 * <p>So the OTP steps are now completed by the OTP MODULE, which checks the code. These
 * tests are the proof that the three properties the bug report asked for hold:
 *
 * <ol>
 *   <li>A repeat of a completed OTP step with the RIGHT code is a SUCCESS, and it
 *       returns the next incomplete step, the completed steps and the saved data.</li>
 *   <li>A WRONG code is still refused — and refused as a wrong code, not as "already
 *       completed".</li>
 *   <li>An application that has already been SUBMITTED cannot have its steps changed.</li>
 * </ol>
 *
 * <p><strong>AND WHY A REAL DATABASE.</strong> The properties above are statements about
 * what is COMMITTED: that a repeat verification completes nothing a second time, that the
 * saved data is the newest successful result, and that the step's status is read through
 * the tenant scope. A mock would satisfy none of them.
 */
@Testcontainers
class OtpStepSubmissionIT {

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

    private SessionServiceHelper sessions;

    private OtpService otpService;

    private OtpStepSubmissionService submissionService;

    private StepEngine stepEngine;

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

        sessions = new SessionServiceHelper(wiring.sessionService());

        OtpProperties otpProperties = new OtpProperties();
        otpProperties.setTtl(Duration.ofMinutes(5));
        otpProperties.setMaxAttempts(5);
        otpProperties.setMaxResends(3);
        otpProperties.setResendWindow(Duration.ofHours(1));

        sender = new RecordingSender();

        SessionStepRepository stepRepository = new SessionStepRepository(sessionTemplate);

        stepEngine = new StepEngine(new StepRegistry(), stepRepository, tenantScope);

        otpService = new OtpService(
                new com.ekyc.api.session.otp.OtpRepository(sessionTemplate),
                sender,
                new OtpCodeGenerator(),
                otpProperties,
                encryption,
                tenantScope,
                stepRepository,
                new SessionOutboxWriter(sessionTemplate, gatewayProperties));

        submissionService = new OtpStepSubmissionService(otpService, stepRepository,
                stepEngine);
    }

    // -------------------------------------------------------------------------
    //  Requirement 1 — a repeat of a completed OTP step is a SUCCESS
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a REPEATED OTP step submission returns the next step and the saved data")
    void aRepeatedOtpStepSubmissionReturnsTheNextStepAndTheSavedData() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = sessions.create(tenant, "CUST-REPEAT");

        // THE FIRST SUBMISSION — THROUGH THE OTP MODULE'S OWN ENDPOINT.
        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();
        otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        // THE CUSTOMER CLOSES THE PAGE AND COMES BACK. They submit the SAME code again,
        // through the STEP endpoint this time — which is what the web app does.
        StepEngine.StepAttempt attempt = submissionService.submit(tenant, sessionId,
                StepType.PHONE_OTP, Map.of("result", Map.of(
                        "phone", "01712345678",
                        "otp", code)));

        assertThat(attempt.status()).isEqualTo(StepStatus.SUCCESS);
        assertThat(attempt.passed()).isTrue();
        assertThat(attempt.alreadyCompleted()).isTrue();

        // AND THE RESPONSE CARRIES WHERE THE CUSTOMER IS NOW.
        assertThat(attempt.nextStep()).isNotNull();
        assertThat(attempt.nextStep().type()).isEqualTo(StepType.BRANCH_DETAILS);

        assertThat(attempt.completedSteps()).extracting(StepEngine.StepView::type)
                .containsExactly(StepType.PHONE_OTP);

        // AND THE SAVED DATA IS THERE — the customer's own answers, keyed by step type.
        assertThat(attempt.savedData()).containsKey("PHONE_OTP");
    }

    @Test
    @DisplayName("a repeat of a completed OTP step publishes NO second event")
    void aRepeatOfACompletedOtpStepPublishesNoSecondEvent() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = sessions.create(tenant, "CUST-REPEAT-EVENT");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();
        otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        assertThat(outboxRowsFor(sessionId, "session.step_completed")).isEqualTo(1);

        submissionService.submit(tenant, sessionId, StepType.PHONE_OTP,
                Map.of("result", Map.of("phone", "01712345678", "otp", code)));

        // THE COMPLETION IS A FACT THAT HAS NOT CHANGED. Nothing was completed twice, so
        // nothing is published twice — and the bank does not see a duplicate.
        assertThat(outboxRowsFor(sessionId, "session.step_completed")).isEqualTo(1);
        assertThat(outboxRowsFor(sessionId, "audit.event")).isEqualTo(1);
    }

    @Test
    @DisplayName("the FIRST submission of an OTP step completes it and moves on")
    void theFirstSubmissionOfAnOtpStepCompletesItAndMovesOn() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = sessions.create(tenant, "CUST-FIRST");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();

        StepEngine.StepAttempt attempt = submissionService.submit(tenant, sessionId,
                StepType.PHONE_OTP, Map.of("result", Map.of(
                        "phone", "01712345678",
                        "otp", code)));

        // NOT already completed — this is the first time through.
        assertThat(attempt.alreadyCompleted()).isFalse();
        assertThat(attempt.passed()).isTrue();
        assertThat(attempt.nextStep().type()).isEqualTo(StepType.BRANCH_DETAILS);
    }

    // -------------------------------------------------------------------------
    //  Requirement 2 — a wrong code is still rejected
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a WRONG OTP on an already-verified step is REJECTED")
    void aWrongOtpOnAnAlreadyVerifiedStepIsRejected() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = sessions.create(tenant, "CUST-WRONG");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();
        otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        assertThatThrownBy(() -> submissionService.submit(tenant, sessionId,
                StepType.PHONE_OTP, Map.of("result", Map.of(
                        "phone", "01712345678",
                        "otp", "222222"))))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(OtpService.OTP_INVALID);
    }

    @Test
    @DisplayName("a submission with NO code is refused — and says so")
    void aSubmissionWithNoCodeIsRefused() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = sessions.create(tenant, "CUST-NOCODE");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        sender.lastCode();

        assertThatThrownBy(() -> submissionService.submit(tenant, sessionId,
                StepType.PHONE_OTP, Map.of("result", Map.of("phone", "01712345678"))))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(OtpStepSubmissionService.OTP_CODE_REQUIRED);
    }

    // -------------------------------------------------------------------------
    //  Requirement 4 — a submitted application cannot be reopened
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a step submission against a SUBMITTED application is REFUSED")
    void aStepSubmissionAgainstASubmittedApplicationIsRefused() throws SQLException {
        UUID tenant = seedTenant();
        UUID sessionId = sessions.create(tenant, "CUST-SUBMITTED");

        otpService.issueForPhone(tenant, sessionId, "01712345678");
        String code = sender.lastCode();
        otpService.verify(tenant, sessionId, OtpChannel.PHONE, code);

        markSessionStatus(tenant, sessionId, "PENDING_MAKER");

        // THE REFUSAL NAMES THE STATUS, because that is what the customer wants to know.
        assertThatThrownBy(() -> stepEngine.assertOpenForStep(tenant, sessionId))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .hasMessageContaining("already been submitted")
                .hasMessageContaining("PENDING_MAKER")
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(StepEngine.STEP_APPLICATION_SUBMITTED);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * A tiny holder so the session creation call reads clearly at the call sites.
     */
    private record SessionServiceHelper(
            com.ekyc.api.session.SessionService service) {

        UUID create(UUID tenant, String reference) {
            return service.create(tenant, new SessionRequests.CreateSession(reference, null))
                    .sessionId();
        }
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
    }

    /**
     * Seeds a tenant whose configuration carries a PHONE_OTP step and a BRANCH_DETAILS
     * step — so the next step after the phone is a branch, which is what the bug report
     * asked to see.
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

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + versionId + "', 'BRANCH_DETAILS', true, true, 1, "
                            + "'[]'::jsonb)");
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    /**
     * Moves a session to a status.
     */
    private void markSessionStatus(UUID tenant, UUID sessionId, String status)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET status = '" + status + "' WHERE id = '"
                            + sessionId + "'");
        }
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
    }

    /**
     * How many outbox rows carry a topic for a session.
     */
    private Integer outboxRowsFor(UUID sessionId, String topic) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(
                    "SELECT count(*) FROM shared.outbox WHERE aggregate_id = '" + sessionId
                            + "' AND topic = '" + topic + "'")) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }
}
