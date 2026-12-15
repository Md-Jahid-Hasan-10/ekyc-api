package com.ekyc.api.session.duplicate;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.session.EncryptionProperties;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionService;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.otp.OtpChannel;
import com.ekyc.api.session.otp.OtpCodeGenerator;
import com.ekyc.api.session.otp.OtpProperties;
import com.ekyc.api.session.otp.OtpSender;
import com.ekyc.api.session.otp.OtpService;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.LinkedHashMap;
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
 * Proves the one-KYC-per-bank rule against a REAL database.
 *
 * <p><strong>WHY A REAL DATABASE AND NOT A MOCK.</strong> Three of the rule's properties
 * are statements about the DATABASE, and no mock could show them:
 *
 * <ol>
 *   <li><strong>THE UNIQUE INDEX EXISTS AND HOLDS.</strong> The rule's backstop is a
 *       partial unique index on {@code (client_id, national_phone_hash)}, and only the
 *       database can prove it refuses a second row.</li>
 *   <li><strong>THE SUPERSEDED PREDICATE IS PART OF THE INDEX.</strong> A superseded
 *       shell must NOT hold the number against the live journey — and that is a property
 *       of the index's {@code WHERE} clause.</li>
 *   <li><strong>THE NATIONAL FORM IS THE SAME PERSON.</strong> {@code +8801…} and
 *       {@code 01…} must collide, and only the stored hashes can show it.</li>
 * </ol>
 *
 * <p><strong>AND WHY THE APP ROLE AND NOT THE SUPERUSER.</strong> {@code ekyc_session_app}
 * is NOSUPERUSER and NOBYPASSRLS. The superuser would see every tenant's rows, so testing
 * as the superuser would prove nothing about the boundary — and the boundary is the whole
 * point of a rule about one bank's customers.
 */
@Testcontainers
class OneKycPerBankIT {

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

    private RecordingSender sender;

    /**
     * The tenant the CURRENT test is scoped to.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    /**
     * A counter that gives every test a DIFFERENT number.
     *
     * <p>Two tests sharing a number would make one test's evidence another's — and the
     * rule is about a number, so the number is the thing that must not be shared.
     */
    private static final java.util.concurrent.atomic.AtomicInteger NUMBER_SEQUENCE =
            new java.util.concurrent.atomic.AtomicInteger();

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

        sessionService = wiring.sessionService();

        OtpProperties otpProperties = new OtpProperties();
        otpProperties.setTtl(Duration.ofMinutes(5));
        otpProperties.setMaxAttempts(5);
        otpProperties.setMaxResends(3);
        otpProperties.setResendWindow(Duration.ofHours(1));

        sender = new RecordingSender();

        com.ekyc.api.session.SessionOutboxWriter outboxWriter =
                new com.ekyc.api.session.SessionOutboxWriter(sessionTemplate,
                        gatewayProperties);

        // THE DUPLICATE RULE IS WIRED IN, EXACTLY AS PRODUCTION WIRES IT.
        //
        // The service is built the way the Spring context builds it — with the rule
        // present — so this test exercises the real wiring rather than a stand-in.
        DuplicateKycRepository duplicateRepository =
                new DuplicateKycRepository(sessionTemplate);

        KycDuplicateProperties duplicateProperties = new KycDuplicateProperties();

        DuplicateKycService duplicateService =
                new DuplicateKycService(duplicateRepository, duplicateProperties);

        otpService = new OtpService(
                new com.ekyc.api.session.otp.OtpRepository(sessionTemplate),
                sender,
                new OtpCodeGenerator(),
                otpProperties,
                encryption,
                tenantScope,
                new com.ekyc.api.session.step.SessionStepRepository(sessionTemplate),
                outboxWriter,
                duplicateService);
    }

    // -------------------------------------------------------------------------
    //  The rule
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a SECOND session for the same number at the same bank is NOT started")
    void aSecondSessionForTheSameNumberAtTheSameBankIsNotStarted() throws SQLException {
        UUID tenant = seedTenant();
        String number = nextNumber();

        // THE FIRST JOURNEY. The number is proved, and the journey lives.
        UUID first = createSession(tenant, "CUST-FIRST");
        proveNumber(tenant, first, number);

        assertThat(sessionStatus(first)).isEqualTo("IN_PROGRESS");

        // THE SECOND JOURNEY FOR THE SAME NUMBER AT THE SAME BANK. The customer proves
        // the number again — and the platform does NOT start a second application. The
        // unfinished one is REUSED, because a customer who has not finished must be able
        // to finish, not be turned away.
        UUID second = createSession(tenant, "CUST-SECOND");

        OtpService.OtpOutcome outcome = otpService.verifyOutcome(tenant, second,
                OtpChannel.PHONE, issueCode(tenant, second, number));

        assertThat(outcome.refusal()).isNull();

        // AND THE CUSTOMER IS TAKEN TO THEIR EXISTING JOURNEY, NOT THE NEW ONE.
        assertThat(outcome.existingSessionId()).isEqualTo(first);

        // AND THE NEW ONE IS SUPERSEDED, SO NO DUPLICATE APPLICATION REMAINS.
        assertThat(sessionStatus(second)).isEqualTo("SUPERSEDED");

        // AND THERE IS EXACTLY ONE APPLICATION FOR THIS NUMBER AT THIS BANK.
        assertThat(liveSessionsFor(tenant, number)).hasSize(1);
    }

    @Test
    @DisplayName("the same number MAY open a KYC at a DIFFERENT bank")
    void theSameNumberMayOpenAKycAtADifferentBank() throws SQLException {
        UUID firstBank = seedTenant();
        String number = nextNumber();

        UUID first = createSession(firstBank, "CUST-BANK-ONE");
        proveNumber(firstBank, first, number);

        // A SECOND BANK. The rule is scoped to the bank, so this is not the same
        // relationship and the customer is allowed.
        UUID secondBank = seedTenant();
        UUID second = createSession(secondBank, "CUST-BANK-TWO");

        OtpService.OtpOutcome outcome = otpService.verifyOutcome(secondBank, second,
                OtpChannel.PHONE, issueCode(secondBank, second, number));

        assertThat(outcome.refusal()).isNull();
        assertThat(sessionStatus(second)).isEqualTo("IN_PROGRESS");
    }

    @Test
    @DisplayName("a SUBMITTED application blocks a new KYC, and names the status")
    void aSubmittedApplicationBlocksANewKycAndNamesTheStatus() throws SQLException {
        UUID tenant = seedTenant();
        String number = nextNumber();

        UUID first = createSession(tenant, "CUST-SUBMITTED");
        proveNumber(tenant, first, number);

        // THE BANK TAKES THE APPLICATION. The status is one of the blocking ones, and
        // the customer must be told which.
        setSessionStatus(first, "PENDING_MAKER");

        UUID second = createSession(tenant, "CUST-AFTER-SUBMIT");

        OtpService.OtpOutcome outcome = otpService.verifyOutcome(tenant, second,
                OtpChannel.PHONE, issueCode(tenant, second, number));

        assertThat(outcome.refusal()).isNotNull();
        assertThat(outcome.refusal().getCode())
                .isEqualTo(DuplicateKycService.KYC_ALREADY_COMPLETED);
        assertThat(outcome.refusal().getDetails().get("status")).isEqualTo("PENDING_MAKER");
    }

    @Test
    @DisplayName("a fresh link for a number with an UNFINISHED KYC REUSES it and leaves no duplicate")
    void aFreshLinkForANumberWithAnUnfinishedKycReusesItAndLeavesNoDuplicate()
            throws SQLException {

        UUID tenant = seedTenant();
        String number = nextNumber();

        // THE CUSTOMER'S EXISTING JOURNEY, WITH PROGRESS IN IT.
        UUID live = createSession(tenant, "CUST-LIVE");
        proveNumber(tenant, live, number);

        // THE TENANT ADMIN SENDS A FRESH LINK. The customer opens it and proves the
        // same number again — and the platform must NOT start a second journey.
        UUID fresh = createSession(tenant, "CUST-FRESH");

        OtpService.OtpOutcome outcome = otpService.verifyOutcome(tenant, fresh,
                OtpChannel.PHONE, issueCode(tenant, fresh, number));

        // NO REFUSAL. The customer is not turned away — they are moved to their own
        // unfinished journey.
        assertThat(outcome.refusal()).isNull();

        // AND THEY ARE TOLD WHICH JOURNEY TO CONTINUE, WITH A CREDENTIAL FOR IT.
        assertThat(outcome.existingSessionId()).isEqualTo(live);
        assertThat(outcome.existingSessionToken()).isNotNull();

        // AND THE FRESH SHELL IS SUPERSEDED, SO NO DUPLICATE REMAINS.
        assertThat(sessionStatus(fresh)).isEqualTo("SUPERSEDED");
        assertThat(sessionStatus(live)).isEqualTo("IN_PROGRESS");

        // AND THERE IS EXACTLY ONE LIVE JOURNEY FOR THIS NUMBER AT THIS BANK.
        assertThat(liveSessionsFor(tenant, number)).hasSize(1);
    }

    @Test
    @DisplayName("the FRESH credential works on the live journey, and the old one does not")
    void theFreshCredentialWorksOnTheLiveJourneyAndTheOldOneDoesNot()
            throws SQLException {

        UUID tenant = seedTenant();
        String number = nextNumber();

        UUID live = createSession(tenant, "CUST-CRED");
        proveNumber(tenant, live, number);

        UUID fresh = createSession(tenant, "CUST-CRED-FRESH");

        OtpService.OtpOutcome outcome = otpService.verifyOutcome(tenant, fresh,
                OtpChannel.PHONE, issueCode(tenant, fresh, number));

        String freshToken = outcome.existingSessionToken();
        assertThat(freshToken).isNotNull();

        // THE LIVE JOURNEY NOW CARRIES THE FRESH CREDENTIAL'S HASH.
        String storedHash = queryString("SELECT session_token_hash FROM session.kyc_sessions "
                + "WHERE id = '" + live + "'");

        assertThat(storedHash).isEqualTo(FieldEncryptionService.hash(freshToken));

        // AND IT IS NOT THE SHELL'S TOKEN. The shell is superseded, and its credential
        // must not work for the live journey.
        assertThat(storedHash).isNotEqualTo(FieldEncryptionService.hash(
                queryString("SELECT session_token_hash FROM session.kyc_sessions "
                        + "WHERE id = '" + fresh + "'")));
    }

    @Test
    @DisplayName("the country code does not make a second person: +8801… and 01… are ONE number")
    void theCountryCodeDoesNotMakeASecondPerson() throws SQLException {
        UUID tenant = seedTenant();

        // THE SAME NUMBER, WRITTEN TWO WAYS.
        String national = nextNumber();
        String withCountryCode = "+880" + national;

        UUID first = createSession(tenant, "CUST-NATIONAL");
        proveNumber(tenant, first, national);

        UUID second = createSession(tenant, "CUST-INTERNATIONAL");

        OtpService.OtpOutcome outcome = otpService.verifyOutcome(tenant, second,
                OtpChannel.PHONE, issueCode(tenant, second, withCountryCode));

        // THE RULE FIRED, BECAUSE IT IS THE SAME PERSON — and it fired as a REUSE,
        // because the first journey is unfinished and a customer who has not finished
        // must be able to finish rather than be turned away.
        assertThat(outcome.refusal()).isNull();
        assertThat(outcome.existingSessionId()).isEqualTo(first);
        assertThat(sessionStatus(second)).isEqualTo("SUPERSEDED");

        // AND THERE IS EXACTLY ONE APPLICATION FOR THIS PERSON AT THIS BANK.
        assertThat(liveSessionsFor(tenant, national)).hasSize(1);
    }

    @Test
    @DisplayName("the DATABASE refuses a second live journey for the same number at the same bank")
    void theDatabaseRefusesASecondLiveJourneyForTheSameNumberAtTheSameBank()
            throws SQLException {

        UUID tenant = seedTenant();
        String number = nextNumber();

        UUID first = createSession(tenant, "CUST-INDEX-ONE");
        proveNumber(tenant, first, number);

        // THE CONSTRAINT IS THE BACKSTOP, AND ONLY THE DATABASE CAN PROVE IT.
        //
        // The service check is what makes the refusal LIKELY and clear; the binding
        // table's unique constraint is what makes it IMPOSSIBLE. A concurrent
        // double-registration slips past the service check and is caught here.
        String nationalHash = FieldEncryptionService.hash(
                NationalPhoneNormaliser.toNationalForm(number));

        assertThat(nationalHash).isNotBlank();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.executeUpdate("SET LOCAL app.client_id = '" + tenant + "'");

            int inserted = statement.executeUpdate(
                    "INSERT INTO session.kyc_phone_bindings (client_id, "
                            + "national_phone_hash, session_id, created_at, updated_at) "
                            + "VALUES ('" + tenant + "', '" + nationalHash + "', '"
                            + first + "', now(), now())");

            // THE INSERT WAS REFUSED. Postgres raises a unique-violation, and the
            // statement did not write a row.
            assertThat(inserted).isEqualTo(0);
        } catch (SQLException expected) {
            assertThat(expected.getMessage())
                    .contains("uq_kyc_phone_bindings_client_number");
        }
    }

    @Test
    @DisplayName("a SUPERSEDED journey does NOT hold the number against a new one")
    void aSupersededJourneyDoesNotHoldTheNumberAgainstANewOne() throws SQLException {
        UUID tenant = seedTenant();
        String number = nextNumber();

        UUID first = createSession(tenant, "CUST-SUPERSEDED");
        proveNumber(tenant, first, number);

        // THE FIRST JOURNEY IS SUPERSEDED — the shape a fresh link leaves behind.
        setSessionStatus(first, "SUPERSEDED");

        // A NEW JOURNEY FOR THE SAME NUMBER MUST BE ALLOWED, because the rule's lookup
        // excludes superseded sessions.
        UUID second = createSession(tenant, "CUST-AFTER-SUPERSEDED");

        OtpService.OtpOutcome outcome = otpService.verifyOutcome(tenant, second,
                OtpChannel.PHONE, issueCode(tenant, second, number));

        assertThat(outcome.refusal()).isNull();
        assertThat(sessionStatus(second)).isEqualTo("IN_PROGRESS");
    }

    @Test
    @DisplayName("the rule is decided on the PROVED number, and the EMAIL channel is not covered")
    void theRuleIsDecidedOnTheProvedNumberAndTheEmailChannelIsNotCovered() throws SQLException {
        UUID tenant = seedTenantWithEmailStep();
        String number = nextNumber();

        UUID first = createSession(tenant, "CUST-EMAIL");
        proveNumber(tenant, first, number);

        // THE EMAIL CHANNEL. The rule is about MOBILE NUMBERS, and an email address is
        // not one — so the same customer may verify their email on a second journey.
        UUID second = createSession(tenant, "CUST-EMAIL-TWO");

        otpService.issueForEmail(tenant, second, "customer@example.test");
        String code = sender.codeFor("customer@example.test");

        OtpService.OtpOutcome outcome = otpService.verifyOutcome(tenant, second,
                OtpChannel.EMAIL, code);

        assertThat(outcome.refusal()).isNull();
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Proves a number on a session: issues the code AND submits it.
     *
     * <p><strong>THE CODE IS THE PROOF, AND THE PROOF IS WHAT BINDS THE NUMBER.</strong>
     * The rule is decided only after the customer has shown they own the number, and the
     * binding — the record that this number is this customer's at this bank — is written
     * at exactly that moment. So a journey that has only ASKED for a code has not proved
     * anything, and the rule cannot see it.
     *
     * <p><strong>AND THE SENDER IS ASKED FOR THE NORMALISED NUMBER.</strong> The sender
     * records the address it was given, and the address the platform sends to is the
     * contact form — the digits, without the {@code +}. So the code is read back under
     * that form, and not under the way the test happened to write it.
     *
     * @param tenant    the tenant
     * @param sessionId the session
     * @param number    the number, as the customer typed it
     * @return the outcome of the verification
     */
    private OtpService.OtpOutcome proveNumber(UUID tenant, UUID sessionId, String number) {
        String code = issueCode(tenant, sessionId, number);

        return otpService.verifyOutcome(tenant, sessionId, OtpChannel.PHONE, code);
    }

    /**
     * Issues a code for a number, and returns it — WITHOUT submitting it.
     *
     * <p><strong>THIS IS FOR THE JOURNEY THAT IS ABOUT TO BE REFUSED.</strong> A customer
     * who is going to be told "you already have a KYC here" must still submit their code
     * — the platform may only decide the rule AFTER the proof — so the test issues the
     * code and then submits it itself, and reads the refusal.
     *
     * @param tenant    the tenant
     * @param sessionId the session
     * @param number    the number, as the customer typed it
     * @return the code that was sent
     */
    private String issueCode(UUID tenant, UUID sessionId, String number) {
        otpService.issueForPhone(tenant, sessionId, number);
        return sender.codeFor(digitsOf(number));
    }

    /**
     * The digits of a number, which is the contact form the platform sends to.
     */
    private static String digitsOf(String number) {
        return number.replaceAll("\\D", "");
    }

    /**
     * A number that no other test uses.
     *
     * <p>The last eight digits come from a counter, so two tests never collide — and a
     * collision would make one test's evidence another's.
     */
    private static String nextNumber() {
        return String.format("017%08d", NUMBER_SEQUENCE.incrementAndGet());
    }

    private UUID createSession(UUID tenant, String reference) {
        return sessionService.create(tenant, new SessionRequests.CreateSession(reference, null))
                .sessionId();
    }

    private List<UUID> liveSessionsFor(UUID tenant, String number) throws SQLException {
        String nationalHash = FieldEncryptionService.hash(
                NationalPhoneNormaliser.toNationalForm(number));

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SET LOCAL app.client_id = '" + tenant + "'");

            ResultSet rows = statement.executeQuery(
                    "SELECT session_id FROM session.kyc_phone_bindings WHERE client_id = '"
                            + tenant + "' AND national_phone_hash = '" + nationalHash
                            + "'");

            java.util.List<UUID> ids = new java.util.ArrayList<>();

            while (rows.next()) {
                ids.add(rows.getObject("session_id", UUID.class));
            }

            return ids;
        }
    }

    private String sessionStatus(UUID sessionId) throws SQLException {
        return queryString("SELECT status FROM session.kyc_sessions WHERE id = '"
                + sessionId + "'");
    }

    /**
     * Puts a session into a status the bank would have put it in.
     *
     * <p>THE BANK'S DECISION IS NOT THE PLATFORM'S TO MAKE, so the test writes it
     * directly — the platform's rule reads the status, and the rule is what is under
     * test here, not the bank review that produces the status.
     */
    private void setSessionStatus(UUID sessionId, String status) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE session.kyc_sessions SET status = '" + status
                    + "' WHERE id = '" + sessionId + "'");
        }
    }

    private String queryString(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            UUID tenant = CURRENT_TENANT.get();

            if (tenant != null) {
                statement.execute("SELECT set_config('app.client_id', '" + tenant
                        + "', false)");
            }

            ResultSet rows = statement.executeQuery(sql);

            if (rows.next()) {
                return rows.getString(1);
            }

            return null;
        }
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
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
     * Seeds a tenant whose configuration ALSO carries an optional EMAIL_OTP step.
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

    private UUID queryUuid(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            UUID tenant = CURRENT_TENANT.get();

            if (tenant != null) {
                statement.execute("SELECT set_config('app.client_id', '" + tenant
                        + "', false)");
            }

            ResultSet rows = statement.executeQuery(sql);

            if (rows.next()) {
                return rows.getObject(1, UUID.class);
            }

            return null;
        }
    }

    /**
     * The sender that captures what it was asked to send, so a test can read the code.
     */
    private static final class RecordingSender implements OtpSender {

        private final Map<String, String> codes = new LinkedHashMap<>();

        @Override
        public void send(OtpChannel channel, String recipient, String code, String purpose) {
            codes.put(recipient, code);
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
    }
}
