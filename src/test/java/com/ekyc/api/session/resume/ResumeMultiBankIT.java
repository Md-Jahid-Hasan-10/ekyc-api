package com.ekyc.api.session.resume;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.record.RecordTenantScope;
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
import com.ekyc.api.session.step.SessionStepRepository;
import com.ekyc.api.session.step.StepEngine;
import com.ekyc.api.session.step.StepRegistry;
import com.ekyc.contracts.domain.StepType;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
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
 * THE CUSTOMER WHO MAY CHOOSE BETWEEN TWO BANKS.
 *
 * <p><strong>WHY THIS IS A SEPARATE SUITE.</strong> The one-bank case is already proven by
 * {@code FixedOtpAndResumeIT} — a phone bound to one abandoned session continues at the
 * first incomplete step, and no duplicate is created. What was NOT proven, and what this
 * suite is about, is the case the platform used to get wrong: a phone bound to unfinished
 * applications in MORE THAN ONE bank. The old behaviour took the newest candidate and
 * stopped, so the customer was silently moved into one bank's journey and never told
 * another existed.
 *
 * <p><strong>WHY A REAL DATABASE AND NOT A MOCK.</strong> Every property here is a
 * statement about the DATABASE:
 *
 * <ol>
 *   <li><strong>The names cross the schema boundary.</strong> {@code client.clients.name}
 *       lives on the client schema, the customer path lives in the session module, and the
 *       session role holds no SELECT on the table. Only the real function — and the real
 *       grant — can answer.</li>
 *   <li><strong>The function answers only for the ids it is given.</strong> That is a fact
 *       about the query, and a mock of it would prove nothing.</li>
 *   <li><strong>FORCE ROW LEVEL SECURITY is real.</strong> {@code client.clients} has it,
 *       so a direct read on a connection with no tenant would return zero rows SILENTLY —
 *       which looks exactly like "this number has nothing in".</li>
 * </ol>
 *
 * <p><strong>AND WHY THE APP ROLE AND NOT THE SUPERUSER.</strong> The superuser sees every
 * row regardless of the policy, so a test that ran as the superuser would not be testing
 * the boundary — and the boundary is the whole of this change.
 */
@Testcontainers
class ResumeMultiBankIT {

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

    private static final String RECORD_ROLE = "ekyc_record_view";

    private static final String RECORD_ROLE_PASSWORD = "ekyc_local_dev";

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private static DataSource recordDataSource;

    private SessionService sessionService;

    private ResumeService resumeService;

    private ResumeContinuationService continuationService;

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
        for (String schema : properties.resolvedMigratedSchemas()) {
            flyways.get(schema).migrate();
        }

        flyways.get(SchemaDataSourceProperties.RECORD_MIGRATION_LOCATION).migrate();

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(properties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");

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

        sessionService = wiring.sessionService();

        ResumeProperties resumeProperties = new ResumeProperties();
        resumeProperties.setLinkTtl(Duration.ofHours(24));
        resumeProperties.setOtpTtl(Duration.ofHours(24));
        resumeProperties.setMaxAttempts(5);
        resumeProperties.setMaxResends(3);
        resumeProperties.setResendWindow(Duration.ofHours(1));

        OtpProperties otpProperties = new OtpProperties();
        otpProperties.setFixedEnabled(true);
        otpProperties.setFixedValue(FIXED_CODE);

        resumeService = new ResumeService(
                new ResumeRepository(sessionTemplate),
                new NoopSender(),
                new OtpCodeGenerator(),
                resumeProperties,
                tenantScope,
                wiring.sessionProperties(),
                otpProperties);

        StepEngine stepEngine = new StepEngine(
                new StepRegistry(),
                new SessionStepRepository(sessionTemplate),
                tenantScope);

        // THE CLIENT-NAMES REPOSITORY IS BUILT ON THE SESSION POOL.
        //
        // That is the whole point: the session role has no grant on the client schema's
        // tables, and it reaches the names through the one function it may call. If the
        // repository were built on the client pool instead, this suite would prove
        // something the customer path does not actually do.
        continuationService = new ResumeContinuationService(
                new ResumeRepository(sessionTemplate), stepEngine, tenantScope,
                new ApplicationStatusRepository(new JdbcTemplate(recordDataSource)),
                new RecordTenantScope(new JdbcTemplate(recordDataSource), gatewayProperties),
                new ResumeClientNamesRepository(sessionTemplate));
    }

    // -------------------------------------------------------------------------
    //  The choice list
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a phone with ONE unfinished application has ONE choice")
    void aPhoneWithOneApplicationHasOneChoice() throws SQLException {
        UUID bank = seedTenant("Dhaka Bank");
        UUID sessionId = createSession(bank, "CUST-ONE-BANK");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");
        setStatus(sessionId, "ABANDONED");

        List<ResumeContinuationService.BankChoice> choices =
                continuationService.choicesFor(phone());

        assertThat(choices).hasSize(1);
        assertThat(choices.get(0).clientId()).isEqualTo(bank);
        assertThat(choices.get(0).displayName()).isEqualTo("Dhaka Bank");
    }

    @Test
    @DisplayName("a phone with unfinished applications in TWO banks is offered BOTH")
    void aPhoneWithTwoApplicationsIsOfferedBoth() throws SQLException {
        UUID bankA = seedTenant("Dhaka Bank");
        UUID sessionA = createSession(bankA, "CUST-TWO-A");

        bindPhone(sessionA, phone());
        completeStep(sessionA, "PHONE_OTP");
        setStatus(sessionA, "ABANDONED");

        UUID bankB = seedTenant("Chittagong Bank");
        UUID sessionB = createSession(bankB, "CUST-TWO-B");

        bindPhone(sessionB, phone());
        completeStep(sessionB, "PHONE_OTP");
        setStatus(sessionB, "ABANDONED");

        List<ResumeContinuationService.BankChoice> choices =
                continuationService.choicesFor(phone());

        assertThat(choices).hasSize(2);
        assertThat(choices).extracting(ResumeContinuationService.BankChoice::displayName)
                .containsExactly("Chittagong Bank", "Dhaka Bank");
        assertThat(choices).extracting(ResumeContinuationService.BankChoice::clientId)
                .containsExactlyInAnyOrder(bankA, bankB);
    }

    @Test
    @DisplayName("the choice list names ONLY the banks the number has something in")
    void theChoiceListNamesOnlyTheBanksWithSomethingIn() throws SQLException {
        UUID bankWithSomething = seedTenant("Dhaka Bank");
        UUID sessionId = createSession(bankWithSomething, "CUST-ONLY-ONE");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");
        setStatus(sessionId, "ABANDONED");

        // A BANK THE NUMBER HAS NOTHING IN. It exists, it has a name, and the number
        // must not be able to learn that it exists.
        seedTenant("Unrelated Bank");

        List<ResumeContinuationService.BankChoice> choices =
                continuationService.choicesFor(phone());

        assertThat(choices).hasSize(1);
        assertThat(choices).extracting(ResumeContinuationService.BankChoice::displayName)
                .containsExactly("Dhaka Bank");
    }

    @Test
    @DisplayName("a number bound to NOTHING has NO choices")
    void aNumberBoundToNothingHasNoChoices() throws SQLException {
        seedTenant("Dhaka Bank");

        assertThat(continuationService.choicesFor(unknownPhone())).isEmpty();
    }

    @Test
    @DisplayName("a bank whose application is DECIDED is not a choice")
    void aDecidedApplicationIsNotAChoice() throws SQLException {
        UUID bank = seedTenant("Dhaka Bank");
        UUID sessionId = createSession(bank, "CUST-DECIDED");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");
        setStatus(sessionId, "PENDING_MAKER");

        // THE APPLICATION IS WITH THE BANK. There is nothing to pick up, so the bank is
        // not offered — offering it would be offering a choice that ends in a refusal.
        assertThat(continuationService.choicesFor(phone())).isEmpty();
    }

    @Test
    @DisplayName("a bank whose application has EXPIRED is not a choice")
    void anExpiredApplicationIsNotAChoice() throws SQLException {
        UUID bank = seedTenant("Dhaka Bank");
        UUID sessionId = createSession(bank, "CUST-EXPIRED");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");
        setStatus(sessionId, "ABANDONED");
        expireSession(sessionId);

        assertThat(continuationService.choicesFor(phone())).isEmpty();
    }

    @Test
    @DisplayName("TWO applications in ONE bank are ONE choice")
    void twoApplicationsInOneBankAreOneChoice() throws SQLException {
        UUID bank = seedTenant("Dhaka Bank");

        UUID first = createSession(bank, "CUST-HISTORY-1");
        bindPhone(first, phone());
        completeStep(first, "PHONE_OTP");
        setStatus(first, "PENDING_MAKER");

        UUID second = createSession(bank, "CUST-HISTORY-2");
        bindPhone(second, phone());
        completeStep(second, "PHONE_OTP");
        setStatus(second, "ABANDONED");

        // THE CUSTOMER CHOOSES A BANK, NOT AN APPLICATION. So the bank appears once.
        List<ResumeContinuationService.BankChoice> choices =
                continuationService.choicesFor(phone());

        assertThat(choices).hasSize(1);
        assertThat(choices.get(0).clientId()).isEqualTo(bank);
    }

    @Test
    @DisplayName("the choice list is ALPHABETICAL, because the name is the only guide")
    void theChoiceListIsAlphabetical() throws SQLException {
        for (String name : List.of("Zulu Bank", "Alpha Bank", "Mike Bank")) {
            UUID bank = seedTenant(name);
            UUID sessionId = createSession(bank, "CUST-ORDER-" + name);

            bindPhone(sessionId, phone());
            completeStep(sessionId, "PHONE_OTP");
            setStatus(sessionId, "ABANDONED");
        }

        List<ResumeContinuationService.BankChoice> choices =
                continuationService.choicesFor(phone());

        assertThat(choices).extracting(ResumeContinuationService.BankChoice::displayName)
                .containsExactly("Alpha Bank", "Mike Bank", "Zulu Bank");
    }

    // -------------------------------------------------------------------------
    //  The choice is honoured
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("choosing a bank continues in THAT bank")
    void choosingABankContinuesInThatBank() throws SQLException {
        UUID bankA = seedTenant("Dhaka Bank");
        UUID sessionA = createSession(bankA, "CUST-CHOOSE-A");

        bindPhone(sessionA, phone());
        completeStep(sessionA, "PHONE_OTP");
        setStatus(sessionA, "ABANDONED");

        UUID bankB = seedTenant("Chittagong Bank");
        UUID sessionB = createSession(bankB, "CUST-CHOOSE-B");

        bindPhone(sessionB, phone());
        completeStep(sessionB, "PHONE_OTP");
        setStatus(sessionB, "ABANDONED");

        // THE CUSTOMER PICKS CHITTAGONG. So the continuation is made in Chittagong's
        // journey — not in the newest one, and not in the one the platform would have
        // picked for them.
        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone(), bankB);

        assertThat(continuation.resumable()).isTrue();
        assertThat(continuation.session().sessionId()).isEqualTo(sessionB);
    }

    @Test
    @DisplayName("naming a bank the number has NOTHING IN finds NOTHING")
    void namingABankWithNothingInFindsNothing() throws SQLException {
        UUID bank = seedTenant("Dhaka Bank");
        UUID sessionId = createSession(bank, "CUST-NOT-MINE");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");
        setStatus(sessionId, "ABANDONED");

        UUID someoneElse = seedTenant("Someone Else's Bank");

        // THE CHOSEN BANK NARROWS THE SEARCH AND CANNOT WIDEN IT. Naming a bank the
        // number has nothing in reaches no journey — so it cannot be used to continue
        // somebody else's application.
        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone(), someoneElse);

        assertThat(continuation.resumable()).isFalse();
    }

    @Test
    @DisplayName("choosing NOTHING continues the newest live application")
    void choosingNothingContinuesTheNewestLiveApplication() throws SQLException {
        UUID bankA = seedTenant("Dhaka Bank");
        UUID sessionA = createSession(bankA, "CUST-NEWEST-A");

        bindPhone(sessionA, phone());
        completeStep(sessionA, "PHONE_OTP");
        setStatus(sessionA, "ABANDONED");

        UUID bankB = seedTenant("Chittagong Bank");
        UUID sessionB = createSession(bankB, "CUST-NEWEST-B");

        bindPhone(sessionB, phone());
        completeStep(sessionB, "PHONE_OTP");
        setStatus(sessionB, "ABANDONED");

        // NO CHOSEN BANK — which is the case for a number with one application. The
        // newest live journey wins, exactly as it always did.
        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone());

        assertThat(continuation.resumable()).isTrue();
        assertThat(continuation.session().sessionId()).isEqualTo(sessionB);
    }

    @Test
    @DisplayName("the continuation still reaches the FIRST step that is NOT complete")
    void theContinuationStillReachesTheFirstIncompleteStep() throws SQLException {
        UUID bankA = seedTenant("Dhaka Bank");
        UUID sessionA = createSession(bankA, "CUST-STEPS-A");

        bindPhone(sessionA, phone());
        completeStep(sessionA, "PHONE_OTP");
        completeStep(sessionA, "BRANCH_DETAILS");
        setStatus(sessionA, "ABANDONED");

        UUID bankB = seedTenant("Chittagong Bank");
        UUID sessionB = createSession(bankB, "CUST-STEPS-B");

        bindPhone(sessionB, phone());
        completeStep(sessionB, "PHONE_OTP");
        setStatus(sessionB, "ABANDONED");

        // THE CHOSEN BANK'S OWN PROGRESS. Chittagong has done one step; Dhaka has done
        // two. So the customer who chose Chittagong is asked for the second step, not
        // the third — their choice is honoured down to the step.
        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(phone(), bankB);

        assertThat(continuation.resumable()).isTrue();
        assertThat(continuation.progress().nextStep().type()).isEqualTo(StepType.BRANCH_DETAILS);
    }

    // -------------------------------------------------------------------------
    //  The proof
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the choices are behind the CODE, and a wrong code is refused")
    void theChoicesAreBehindTheCode() throws SQLException {
        UUID bank = seedTenant("Dhaka Bank");
        UUID sessionId = createSession(bank, "CUST-PROOF");

        bindPhone(sessionId, phone());
        completeStep(sessionId, "PHONE_OTP");
        setStatus(sessionId, "ABANDONED");

        resumeService.issueContinuationOtp(phone());

        // A WRONG CODE IS REFUSED, and the refusal happens in the resume module —
        // before the choices are ever built.
        assertThatThrownBy(() -> resumeService.verifyContinuationOtp(phone(), "999999"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo("session.resume_otp_invalid");

        // THE RIGHT CODE IS ACCEPTED, and only then are the banks named.
        resumeService.verifyContinuationOtp(phone(), FIXED_CODE);

        assertThat(continuationService.choicesFor(phone())).hasSize(1);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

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
     * A sender that sends nothing.
     *
     * <p><strong>IN FIXED MODE NOTHING IS SENT TO ANYONE.</strong> A send here would put
     * 111111 in a real customer's inbox — a code every customer of every bank would
     * accept.
     */
    private static final class NoopSender implements OtpSender {
        @Override
        public void send(OtpChannel channel, String recipient, String code, String purpose) {
            // Deliberately empty. See the note above.
        }
    }

    private UUID createSession(UUID tenant, String reference) {
        return sessionService.create(tenant, new SessionRequests.CreateSession(reference, null))
                .sessionId();
    }

    /**
     * Seeds a tenant with a published configuration carrying the three steps the journey
     * uses, and the bank name the choice list will show.
     */
    private UUID seedTenant(String bankName) throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection()) {
            // THE BANK NAME IS BOUND, NOT CONCATENATED.
            //
            // One of the names in this suite is "Someone Else's Bank" — and an
            // apostrophe in a concatenated string literal is a broken statement, not a
            // bank name. The fixture writes with a prepared statement so a name is just
            // a name.
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO client.clients (id, name, environment, status) "
                            + "VALUES (?, ?, 'SANDBOX', 'ACTIVE')")) {
                statement.setObject(1, tenant);
                statement.setString(2, bankName);
                statement.executeUpdate();
            }

            UUID version = UUID.randomUUID();

            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO client.config_versions (id, client_id, version, status, "
                            + "payload, published_at) VALUES (?, ?, 1, 'PUBLISHED', "
                            + "'{}'::jsonb, now())")) {
                statement.setObject(1, version);
                statement.setObject(2, tenant);
                statement.executeUpdate();
            }

            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) "
                            + "VALUES (?, ?, ?, true, true, ?, '[]'::jsonb)")) {
                for (String step : List.of("PHONE_OTP", "BRANCH_DETAILS", "ID_VERIFICATION")) {
                    statement.setObject(1, tenant);
                    statement.setObject(2, version);
                    statement.setString(3, step);
                    statement.setInt(4, positionOf(step));
                    statement.executeUpdate();
                }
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
     * NULL {@code completed_at}.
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
                    "UPDATE session.kyc_sessions SET expires_at = now() - interval '1 day' "
                            + "WHERE id = '" + sessionId + "'");
        }
    }

    /**
     * A connection as the superuser, for the fixture writes.
     */
    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
