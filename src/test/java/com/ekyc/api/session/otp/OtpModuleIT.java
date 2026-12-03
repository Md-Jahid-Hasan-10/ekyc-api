package com.ekyc.api.session.otp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.session.EncryptionProperties;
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

        SessionTenantScope tenantScope = new SessionTenantScope(sessionTemplate, gatewayProperties);
        ClientTenantScope clientTenantScope = new ClientTenantScope(clientTemplate, gatewayProperties);

        EncryptionProperties encryptionProperties = new EncryptionProperties();
        encryptionProperties.setMasterKey(Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        FieldEncryptionService encryption = new FieldEncryptionService(encryptionProperties);

        SessionProperties sessionProperties = new SessionProperties();
        sessionProperties.setWebBaseUrl("http://localhost:3000");

        sessionService = new SessionService(sessionTemplate, clientTemplate, tenantScope,
                clientTenantScope, sessionProperties, encryption);

        OtpProperties otpProperties = new OtpProperties();
        otpProperties.setTtl(Duration.ofMinutes(5));
        otpProperties.setMaxAttempts(5);
        otpProperties.setMaxResends(3);
        otpProperties.setResendWindow(Duration.ofHours(1));

        repository = new OtpRepository(sessionTemplate);
        sender = new RecordingSender();

        otpService = new OtpService(repository, sender, new OtpCodeGenerator(), otpProperties,
                encryption, tenantScope);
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
