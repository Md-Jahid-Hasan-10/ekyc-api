package com.ekyc.api.session.dashboard;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.ekyc.api.gateway.ApiKeyResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the tenant administrator's session door — the one that starts a customer's
 * journey and hands the administrator a link.
 *
 * <p><strong>WHAT THIS FILE GUARDS.</strong> Three things, and they are the three that
 * could each go wrong in a way nobody would notice:
 *
 * <ol>
 *   <li><strong>THE TENANT COMES FROM THE TOKEN.</strong> There is no tenant in the path
 *       and none in the body, so a caller who tried to name another bank would be naming
 *       a field that does not exist. The test proves it by sending one anyway.</li>
 *   <li><strong>ONLY AN ADMINISTRATOR MAY OPEN THE DOOR.</strong> A MAKER, a CHECKER and
 *       the platform administrator all get a 403; an anonymous caller gets a 401. A maker
 *       who could open this door could start a customer's journey at a bank they merely
 *       work for.</li>
 *   <li><strong>THE TRAIL RECORDS THE ACT AND NOT THE CREDENTIAL.</strong> The audit row
 *       names the session and the customer reference. It must not carry the handoff code
 *       — the code is the customer's only way in, and the trail is a table that operators
 *       back up and compliance staff read.</li>
 * </ol>
 *
 * <p><strong>THE BANK'S OWN FLOW IS PROVED STILL WORKING IN THE SAME FILE.</strong> The new
 * door is a SECOND way in, and a second way in is exactly how a change breaks the first.
 * So the API-key route is exercised here too, against the same tenant and the same
 * configuration — and its handoff URL is asserted to be the same shape the customer
 * journey has always used.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class DashboardSessionIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String PASSWORD = "a-long-enough-password";

    private static final UUID BANK = UUID.fromString("77777777-7777-7777-7777-777777777777");

    private static final UUID OTHER_BANK =
            UUID.fromString("88888888-8888-8888-8888-888888888888");

    private static final UUID PLATFORM = UUID.fromString(
            "99999999-9999-9999-9999-999999999999");

    private static final String ADMIN = "session.admin@bank.test";

    private static final String MAKER = "session.maker@bank.test";

    private static final String CHECKER = "session.checker@bank.test";

    private static final String OTHER_ADMIN = "session.other.admin@bank.test";

    private static final String PLATFORM_ADMIN = "session.platform@platform.test";

    /**
     * The bank's API key, in plaintext.
     *
     * <p><strong>THE KEY IS FIXED BECAUSE THE HASH IS WHAT THE TABLE STORES.</strong> The
     * filter resolves a presented key by its SHA-256 hash, so the fixture inserts the hash
     * of a known plaintext and then presents the plaintext.
     */
    private static final String API_KEY = "ek_test_bank_key_0000000000000001";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestContainer.configure(registry);
        registry.add("ekyc.datasources.url", POSTGRES::getJdbcUrl);
        registry.add("ekyc.datasources.owner-username", POSTGRES::getUsername);
        registry.add("ekyc.datasources.owner-password", POSTGRES::getPassword);
        registry.add("ekyc.datasources.owner-usernames.shared", () -> "ekyc_shared_owner");
        registry.add("ekyc.datasources.owner-passwords.shared", () -> "ekyc_local_dev");
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl());
        registry.add("spring.datasource.username", () -> POSTGRES.getUsername());
        registry.add("spring.datasource.password", () -> POSTGRES.getPassword());

        // THE SECRET MUST BE SET. The filters fail closed without one, and a fail-closed
        // filter would make every assertion in this file pass for the wrong reason.
        registry.add("ekyc.jwt.secret", () -> IntegrationTestSecrets.JWT_SECRET);
        registry.add("ekyc.jwt.issuer", () -> "ekyc-api");
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        registry.add("ekyc.environment", () -> "SANDBOX");
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private com.ekyc.api.auth.PasswordService passwordService;

    private final ObjectMapper json = new ObjectMapper();

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {

            insertClient(connection, BANK, "Session Test Bank", "ACTIVE");
            insertClient(connection, OTHER_BANK, "Other Session Bank", "ACTIVE");
            insertClient(connection, PLATFORM, "The Platform", "ACTIVE");

            clearUsers(connection);
            clearSessions(connection);

            insertPublishedConfig(connection, BANK);
            insertPublishedConfig(connection, OTHER_BANK);

            insertApiKey(connection, BANK, API_KEY);

            insertUser(connection, BANK, ADMIN, "TENANT_ADMIN");
            insertUser(connection, BANK, MAKER, "MAKER");
            insertUser(connection, BANK, CHECKER, "CHECKER");
            insertUser(connection, OTHER_BANK, OTHER_ADMIN, "TENANT_ADMIN");
            insertUser(connection, PLATFORM, PLATFORM_ADMIN, "PLATFORM_ADMIN");
        }
    }

    private void clearUsers(Connection connection) throws SQLException {
        for (UUID clientId : List.of(BANK, OTHER_BANK, PLATFORM)) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM auth.user_roles WHERE client_id = ?")) {
                statement.setObject(1, clientId);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM auth.users WHERE client_id = ?")) {
                statement.setObject(1, clientId);
                statement.executeUpdate();
            }
        }
    }

    private void clearSessions(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM session.session_steps WHERE client_id IN (?, ?, ?)")) {
            statement.setObject(1, BANK);
            statement.setObject(2, OTHER_BANK);
            statement.setObject(3, PLATFORM);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM session.kyc_sessions WHERE client_id IN (?, ?, ?)")) {
            statement.setObject(1, BANK);
            statement.setObject(2, OTHER_BANK);
            statement.setObject(3, PLATFORM);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM client.client_change_audit WHERE client_id IN (?, ?, ?)")) {
            statement.setObject(1, BANK);
            statement.setObject(2, OTHER_BANK);
            statement.setObject(3, PLATFORM);
            statement.executeUpdate();
        }
    }

    private void insertClient(Connection connection, UUID clientId, String name, String status)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.clients (id, name, environment, status, contact_email)
                VALUES (?, ?, 'SANDBOX', ?, 'it@bank.test')
                ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, status = EXCLUDED.status
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, name);
            statement.setString(3, status);
            statement.executeUpdate();
        }
    }

    /**
     * Seeds a tenant with a PUBLISHED configuration version and one module.
     *
     * <p><strong>WITHOUT A PUBLISHED VERSION A SESSION CANNOT BE CREATED AT ALL.</strong>
     * The session pins the configuration it is verified under, so the door would refuse
     * with "no published configuration version" — a refusal about the FIXTURE, not about
     * the rule this file is proving.
     */
    private void insertPublishedConfig(Connection connection, UUID clientId) throws SQLException {
        // THE CONFIGURED VERSION IS DELETED AND REPLACED, NOT UPSERTED.
        //
        // The configuration's id is what the module rows point at, and an ON CONFLICT
        // DO UPDATE would keep the EXISTING row's id while the fixture went on using the
        // new one — so the module row would reference a version that was never inserted.
        // Deleting first makes the fixture's id the id in the table.
        try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM client.module_config WHERE client_id = ?
                """)) {
            statement.setObject(1, clientId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM client.config_versions WHERE client_id = ?
                """)) {
            statement.setObject(1, clientId);
            statement.executeUpdate();
        }

        UUID versionId = UUID.randomUUID();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.config_versions
                    (id, client_id, version, status, payload, published_at)
                VALUES (?, ?, 1, 'PUBLISHED', '{}'::jsonb, now())
                """)) {
            statement.setObject(1, versionId);
            statement.setObject(2, clientId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.module_config
                    (client_id, config_version_id, step_type, enabled, required, position,
                     depends_on)
                VALUES (?, ?, 'PHONE_OTP', true, true, 0, '[]'::jsonb)
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, versionId);
            statement.executeUpdate();
        }
    }

    /**
     * Takes a tenant's published journey AWAY.
     *
     * <p><strong>THIS IS HOW THE "NO JOURNEY" CONDITION IS REACHED NOW.</strong>
     * Onboarding publishes the platform's default journey for a new tenant, so a tenant
     * with nothing published cannot be produced by onboarding any more. The refusal is
     * still live in the door — a tenant whose journey was withdrawn, or one created
     * outside the onboarding flow, has no published version — so the test reaches it by
     * removing the journey instead of by skipping the seed.
     *
     * <p><strong>THE MODULE ROWS GO FIRST.</strong> The module rows point at the version
     * by id, so deleting the version first would leave them pointing at nothing.
     */
    private void deletePublishedConfig(Connection connection, UUID clientId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM client.module_config WHERE client_id = ?
                """)) {
            statement.setObject(1, clientId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM client.config_versions WHERE client_id = ?
                """)) {
            statement.setObject(1, clientId);
            statement.executeUpdate();
        }
    }

    private void insertApiKey(Connection connection, UUID clientId, String plaintext)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.api_keys
                    (id, client_id, key_prefix, key_hash, environment, status)
                VALUES (?, ?, ?, ?, 'SANDBOX', 'ACTIVE')
                ON CONFLICT (key_hash) DO UPDATE SET status = 'ACTIVE'
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setString(3, plaintext.substring(0, 12));
            statement.setString(4, ApiKeyResolver.hashKey(plaintext));
            statement.executeUpdate();
        }
    }

    private void insertUser(Connection connection, UUID clientId, String email, String role)
            throws SQLException {
        UUID userId = UUID.randomUUID();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.users
                    (id, client_id, email, password_hash, must_change_password, status)
                VALUES (?, ?, ?, ?, false, 'ACTIVE')
                """)) {
            statement.setObject(1, userId);
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.setString(4, passwordService.hash(PASSWORD));
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.user_roles (client_id, user_id, role)
                VALUES (?, ?, ?)
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, userId);
            statement.setString(3, role);
            statement.executeUpdate();
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  The door
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a tenant administrator creates a session and gets a working link")
    void aTenantAdministratorCreatesASessionAndGetsAWorkingLink() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-001\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        JsonNode data = dataOf(response);

        assertThat(data.get("sessionId").asText()).isNotBlank();
        assertThat(data.get("customerReference").asText()).isEqualTo("REF-001");
        assertThat(data.get("expiresAt").asText()).isNotBlank();

        String handoffUrl = data.get("handoffUrl").asText();

        assertThat(handoffUrl)
                .as("the link must be the customer's way in, and it must carry the flow path")
                .startsWith("http://localhost:5173/flow/")
                .contains("?code=");

        // THE SESSION IS THE CALLER'S OWN BANK'S SESSION.
        assertThat(sessionOwner(BANK, data.get("sessionId").asText())).isTrue();
        assertThat(sessionOwner(OTHER_BANK, data.get("sessionId").asText())).isFalse();
    }

    @Test
    @DisplayName("the link the administrator receives is the SAME link the customer opens")
    void theLinkTheAdministratorReceivesIsTheSameLinkTheCustomerOpens() throws Exception {
        String token = loginAs(ADMIN, BANK);

        JsonNode data = dataOf(post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-002\"}", token));

        String handoffUrl = data.get("handoffUrl").asText();
        String sessionId = data.get("sessionId").asText();

        assertThat(handoffUrl).contains("/flow/" + sessionId);

        // THE CODE IN THE LINK IS THE CODE THE CUSTOMER EXCHANGES. If the link's code and
        // the session's stored code disagree, the customer opens the link and is refused —
        // and the administrator sees no reason why.
        String code = handoffUrl.substring(handoffUrl.indexOf("code=") + 5);

        ResponseEntity<String> exchange = post("/api/v1/sessions/exchange",
                "{\"handoffCode\":\"" + code + "\"}", null);

        assertThat(exchange.getStatusCode())
                .as("the link the administrator sends must actually work")
                .isEqualTo(HttpStatus.OK);

        assertThat(dataOf(exchange).get("sessionToken").asText()).isNotBlank();
    }

    @Test
    @DisplayName("the response carries NO separate handoff code field")
    void theResponseCarriesNoSeparateHandoffCodeField() throws Exception {
        String token = loginAs(ADMIN, BANK);

        JsonNode data = dataOf(post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-003\"}", token));

        assertThat(data.has("handoffCode"))
                .as("a second copy of a live credential in a JSON body is a second place for "
                        + "it to leak from — and the link already carries it")
                .isFalse();
    }

    @Test
    @DisplayName("an absent customer reference is generated")
    void anAbsentCustomerReferenceIsGenerated() throws Exception {
        String token = loginAs(ADMIN, BANK);

        JsonNode data = dataOf(post("/dashboard/v1/kyc-sessions", "{}", token));

        String reference = data.get("customerReference").asText();

        assertThat(reference)
                .as("a session with no reference would break the uniqueness rule, which is "
                        + "keyed on (tenant, customerReference)")
                .startsWith("ADMIN-")
                .isNotBlank();
    }

    @Test
    @DisplayName("each click on Create link makes a NEW session")
    void eachClickOnCreateLinkMakesANewSession() throws Exception {
        String token = loginAs(ADMIN, BANK);

        // THE BUTTON SENDS NO REFERENCE — the administrator may type one, but the button
        // itself does not. So the platform mints a fresh reference each time, and each
        // click is a NEW session with a NEW link.
        JsonNode first = dataOf(post("/dashboard/v1/kyc-sessions", "{}", token));
        JsonNode second = dataOf(post("/dashboard/v1/kyc-sessions", "{}", token));

        assertThat(second.get("sessionId").asText())
                .as("the administrator clicked twice, so there are two sessions and two "
                        + "links — a customer who is sent the first link must not find the "
                        + "second customer's session behind it")
                .isNotEqualTo(first.get("sessionId").asText());

        assertThat(second.get("handoffUrl").asText())
                .isNotEqualTo(first.get("handoffUrl").asText());

        assertThat(second.get("customerReference").asText())
                .isNotEqualTo(first.get("customerReference").asText());
    }

    @Test
    @DisplayName("the SAME reference resumes the existing session rather than making a second")
    void theSameReferenceResumesTheExistingSessionRatherThanMakingASecond() throws Exception {
        String token = loginAs(ADMIN, BANK);

        JsonNode first = dataOf(post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-REPEAT\"}", token));
        JsonNode second = dataOf(post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-REPEAT\"}", token));

        assertThat(second.get("sessionId").asText())
                .as("the uniqueness rule is one ACTIVE session per (tenant, reference) — "
                        + "a second request for the same reference resumes the first, so "
                        + "the administrator's customer does not end up with two journeys")
                .isEqualTo(first.get("sessionId").asText());
    }

    @Test
    @DisplayName("a customer reference with illegal characters is refused")
    void aCustomerReferenceWithIllegalCharactersIsRefused() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"bad reference/with slashes\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("session.invalid_customer_reference");
    }

    // -------------------------------------------------------------------------
    //  The tenant that was just onboarded
    // -------------------------------------------------------------------------

    /**
     * A TENANT WITH NO JOURNEY GETS A CLEAR REFUSAL, NOT A 500.
     *
     * <p><strong>THIS IS THE SCENARIO THE DEFECT WAS MEASURED IN.</strong> A bank is
     * onboarded — the platform administrator creates it and invites its first
     * administrator — and that administrator's FIRST action in the console is "Start
     * session" → "Create link".
     *
     * <p><strong>AND A TENANT WITH NO PUBLISHED CONFIGURATION VERSION CANNOT START A
     * SESSION AT ALL.</strong> The session pins the configuration it is verified under,
     * so the door has nothing to pin and must refuse.
     *
     * <p><strong>BUT A NEWLY ONBOARDED BANK DOES NOT LAND HERE ANY MORE, AND THAT IS A
     * DELIBERATE CHANGE, NOT A REGRESSION.</strong> Onboarding now publishes the
     * platform's default journey for the tenant — see {@code DefaultJourneySeeder} — so
     * the administrator's first click WORKS. That is the fix: the bank was onboarded and
     * could do nothing with it, which is a gap in the ONBOARDING rather than in the
     * tenant. So this test no longer proves the refusal by onboarding a bank; it proves
     * it by taking the journey AWAY again, which is the only way to reach the condition
     * at all.
     *
     * <p><strong>AND THE REFUSAL ITSELF MUST STILL BE PROVEN, BECAUSE THE DOOR STILL HAS
     * IT.</strong> A tenant whose journey was withdrawn, or one created outside the
     * onboarding flow, has no published version — and the answer must be a 422 that
     * names the remedy, not a 500.
     *
     * <p><strong>BEFORE THE FIX, THAT CLICK ANSWERED 500.</strong> The console said "The
     * link could not be created. An unexpected error occurred." — in front of somebody
     * who had just been given a bank to run. After the fix it says 422 and names what
     * to do.
     */
    @Test
    @DisplayName("a tenant with no published journey gets a 422 that names what to do, not a 500")
    void aTenantWithNoJourneyGetsAFourTwentyTwoNotAFiveHundred() throws Exception {
        // THE TENANT IS CREATED THROUGH THE ONBOARDING FLOW — the platform
        // administrator's own route, which is what actually happens when a bank joins.
        JsonNode created = dataOf(post("/dashboard/v1/platform/tenants",
                """
                {"name":"Freshly Onboarded Bank",
                 "environment":"SANDBOX",
                 "contactEmail":"fresh@onboarded.test",
                 "adminEmail":"fresh.admin@onboarded.test"}
                """, platformToken()));

        UUID newBank = UUID.fromString(created.get("tenant").get("id").asText());
        String invitationToken = created.get("inviteToken").asText();

        // THE INVITEE ACCEPTS, AND THAT IS WHAT MAKES THEM THE BANK'S ADMINISTRATOR.
        ResponseEntity<String> accepted = post("/api/v1/auth/accept-invite",
                "{\"invitationToken\":\"" + invitationToken + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(accepted.getStatusCode())
                .as("the invitation must be accepted for this test to mean anything")
                .isEqualTo(HttpStatus.OK);

        String token = dataOf(accepted).get("accessToken").asText();

        // ONBOARDING GAVE THE BANK THE PLATFORM'S DEFAULT JOURNEY, SO THE CLICK WORKS —
        // and this is asserted in the test below. HERE THE JOURNEY IS TAKEN AWAY, so
        // the door has nothing to pin and the refusal is reachable at all.
        try (Connection connection = ownerConnection()) {
            deletePublishedConfig(connection, newBank);
        }

        // AND NOW THE CLICK OF THE ADMINISTRATOR'S LIFE.
        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-ONBOARDED\"}", token);

        assertThat(response.getStatusCode())
                .as("a tenant with no journey has broken a RULE, and a rule is not a "
                        + "platform fault")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response))
                .isEqualTo("session.no_published_config_version");

        assertThat(response.getBody())
                .as("the message must name the remedy, because this administrator has never "
                        + "seen the configuration editor and does not know that is what is "
                        + "missing")
                .contains("published configuration version")
                .doesNotContain("An unexpected error occurred");
    }

    /**
     * A NEWLY ONBOARDED BANK CAN START A SESSION IMMEDIATELY — NO CONFIGURATION FIRST.
     *
     * <p><strong>THIS IS THE FIX THAT LANDED AFTER THE DEFECT ABOVE WAS MEASURED.</strong>
     * Onboarding publishes the platform's default journey, so the administrator's first
     * click on "Create link" produces a link rather than a refusal. The bank was
     * onboarded and could do nothing with it, which was a gap in the ONBOARDING.
     *
     * <p><strong>AND THE BANK STILL OWNS ITS JOURNEY.</strong> The default is written
     * only for a tenant that has none, so this does not take the bank's own published
     * configuration away.
     */
    @Test
    @DisplayName("a bank onboarded just now can start a session WITHOUT configuring anything")
    void aBankOnboardedJustNowCanStartASessionWithoutConfiguringAnything() throws Exception {
        JsonNode created = dataOf(post("/dashboard/v1/platform/tenants",
                """
                {"name":"Onboarded And Ready Bank",
                 "environment":"SANDBOX",
                 "contactEmail":"ready@onboarded.test",
                 "adminEmail":"ready.admin@onboarded.test"}
                """, platformToken()));

        UUID newBank = UUID.fromString(created.get("tenant").get("id").asText());
        String invitationToken = created.get("inviteToken").asText();

        ResponseEntity<String> accepted = post("/api/v1/auth/accept-invite",
                "{\"invitationToken\":\"" + invitationToken + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        String token = dataOf(accepted).get("accessToken").asText();

        // NOTHING IS CONFIGURED BY HAND. The first click of the administrator's life.
        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-ONBOARDED-READY\"}", token);

        assertThat(response.getStatusCode())
                .as("the bank was onboarded and could do nothing with it — the first "
                        + "click must work")
                .isEqualTo(HttpStatus.CREATED);

        assertThat(dataOf(response).get("handoffUrl").asText())
                .as("the link is the customer's way in")
                .contains("/flow/")
                .contains("?code=");
    }

    /**
     * A NEWLY ONBOARDED BANK GETS A LINK ONCE IT HAS PUBLISHED A CONFIGURATION.
     *
     * <p><strong>THE REFUSAL MUST NOT BE A DEAD END.</strong> The condition is about the
     * bank not having published anything, so once it has, the same click must work — and
     * with the same shape of answer as any other configured bank. A fix that made the
     * unconfigured case a 422 and left the configured case broken would be a fix that
     * traded one failure for another.
     */
    @Test
    @DisplayName("a bank onboarded just now gets a link once it has published a journey")
    void aBankOnboardedJustNowGetsALinkOnceItHasPublishedAJourney() throws Exception {
        JsonNode created = dataOf(post("/dashboard/v1/platform/tenants",
                """
                {"name":"Onboarded Then Configured Bank",
                 "environment":"SANDBOX",
                 "contactEmail":"configured@onboarded.test",
                 "adminEmail":"configured.admin@onboarded.test"}
                """, platformToken()));

        UUID newBank = UUID.fromString(created.get("tenant").get("id").asText());
        String invitationToken = created.get("inviteToken").asText();

        ResponseEntity<String> accepted = post("/api/v1/auth/accept-invite",
                "{\"invitationToken\":\"" + invitationToken + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        String token = dataOf(accepted).get("accessToken").asText();

        // THE BANK CONFIGURES ITS JOURNEY. Publishing is what the platform's own console
        // does, and it is the step the refusal told the administrator to take.
        try (Connection connection = ownerConnection()) {
            insertPublishedConfig(connection, newBank);
        }

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-ONBOARDED-OK\"}", token);

        assertThat(response.getStatusCode())
                .as("the same click, after the remedy, must work")
                .isEqualTo(HttpStatus.CREATED);

        JsonNode data = dataOf(response);

        assertThat(data.get("handoffUrl").asText())
                .as("the link is the customer's way in")
                .contains("/flow/")
                .contains("?code=");

        assertThat(sessionOwner(newBank, data.get("sessionId").asText()))
                .as("the session belongs to the bank that started it")
                .isTrue();
    }

    /**
     * The platform administrator's own token.
     *
     * <p><strong>THE ONBOARDING ROUTE IS A PLATFORM ROUTE.</strong> It is the one route
     * that creates a bank, so it is the platform administrator's — and it is the way a
     * bank actually joins.
     */
    private String platformToken() throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/login",
                "{\"clientId\":\"" + PLATFORM + "\","
                        + "\"email\":\"" + PLATFORM_ADMIN + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("the platform administrator must be able to onboard a bank")
                .isEqualTo(HttpStatus.OK);

        return dataOf(response).get("accessToken").asText();
    }

    // -------------------------------------------------------------------------
    //  The tenant comes from the token
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a body naming ANOTHER tenant is ignored")
    void aBodyNamingAnotherTenantIsIgnored() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                """
                {"customerReference":"REF-OTHER","clientId":"%s"}
                """.formatted(OTHER_BANK), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        JsonNode data = dataOf(response);

        assertThat(sessionOwner(BANK, data.get("sessionId").asText()))
                .as("the session belongs to the CALLER's bank — the body named another "
                        + "bank and the body is not read for a tenant at all")
                .isTrue();

        assertThat(sessionOwner(OTHER_BANK, data.get("sessionId").asText())).isFalse();
    }

    @Test
    @DisplayName("an administrator at ONE bank cannot start a journey at ANOTHER")
    void anAdministratorAtOneBankCannotStartAJourneyAtAnother() throws Exception {
        String token = loginAs(OTHER_ADMIN, OTHER_BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-CROSS\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        JsonNode data = dataOf(response);

        assertThat(sessionOwner(OTHER_BANK, data.get("sessionId").asText())).isTrue();
        assertThat(sessionOwner(BANK, data.get("sessionId").asText())).isFalse();
    }

    // -------------------------------------------------------------------------
    //  Who may open the door
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a MAKER gets a 403")
    void aMakerGetsA403() throws Exception {
        String token = loginAs(MAKER, BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-MAKER\"}", token);

        assertThat(response.getStatusCode())
                .as("a maker works on cases; which customer a bank takes on is the "
                        + "administrator's decision")
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("a CHECKER gets a 403")
    void aCheckerGetsA403() throws Exception {
        String token = loginAs(CHECKER, BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-CHECKER\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("the platform administrator gets a 403")
    void thePlatformAdministratorGetsA403() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-PLATFORM\"}", token);

        assertThat(response.getStatusCode())
                .as("the platform administrator is not tied to one bank, so there is no bank "
                        + "whose customer this would be")
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("an unauthenticated caller gets a 401")
    void anUnauthenticatedCallerGetsA401() throws Exception {
        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-ANON\"}", null);

        assertThat(response.getStatusCode())
                .as("no credential, no door")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // -------------------------------------------------------------------------
    //  The bank's standing
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a bank that is NOT ACTIVE cannot start a customer's journey")
    void aBankThatIsNotActiveCannotStartACustomerJourney() throws Exception {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE client.clients SET status = 'SUSPENDED' WHERE id = ?")) {
            statement.setObject(1, BANK);
            statement.executeUpdate();
        }

        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-SUSPENDED\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.tenant_not_active");
    }

    // -------------------------------------------------------------------------
    //  The trail
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the creation is recorded in the trail")
    void theCreationIsRecordedInTheTrail() throws Exception {
        String token = loginAs(ADMIN, BANK);

        JsonNode data = dataOf(post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-AUDIT\"}", token));

        List<AuditRow> rows = auditRows(BANK);

        assertThat(rows)
                .as("the bank's compliance reviewer asks 'who started this customer's "
                        + "journey, and when?' — and the trail is where the answer lives")
                .hasSize(1);

        AuditRow row = rows.get(0);

        assertThat(row.changeType()).isEqualTo("SESSION_CREATED");
        assertThat(row.newValue()).contains("customerReference=REF-AUDIT");
        assertThat(row.newValue()).contains("sessionId=" + data.get("sessionId").asText());
        assertThat(row.actorType()).isEqualTo("STAFF_USER");
        assertThat(row.actorId()).isNotNull();
    }

    @Test
    @DisplayName("the trail carries NO handoff code")
    void theTrailCarriesNoHandoffCode() throws Exception {
        String token = loginAs(ADMIN, BANK);

        JsonNode data = dataOf(post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-NOCODE\"}", token));

        String handoffUrl = data.get("handoffUrl").asText();
        String code = handoffUrl.substring(handoffUrl.indexOf("code=") + 5);

        AuditRow row = auditRows(BANK).get(0);

        assertThat(row.newValue())
                .as("the code is the customer's only way in, for ten minutes, and the trail "
                        + "is a table operators back up and compliance staff read")
                .doesNotContain(code);

        assertThat(row.oldValue())
                .as("a creation has no old value — there was nothing before it")
                .isNull();
    }

    // -------------------------------------------------------------------------
    //  The bank's own flow still works
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the API-key flow still works and its handoff URL is unchanged")
    void theApiKeyFlowStillWorksAndItsHandoffUrlIsUnchanged() throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", API_KEY);

        ResponseEntity<String> response = rest.exchange("/api/v1/kyc-sessions",
                HttpMethod.POST,
                new HttpEntity<>("{\"customerReference\":\"REF-APIKEY\"}", headers),
                String.class);

        assertThat(response.getStatusCode())
                .as("the bank's server-to-server route must keep working alongside the new "
                        + "dashboard door")
                .isEqualTo(HttpStatus.CREATED);

        JsonNode data = dataOf(response);

        assertThat(data.get("handoffUrl").asText())
                .startsWith("http://localhost:5173/flow/")
                .contains("?code=");

        assertThat(data.has("handoffCode"))
                .as("the API-key route's own shape is unchanged — it returns the code, "
                        + "because the bank passes it to the customer through its own channel")
                .isTrue();
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Logs in and returns the access token.
     */
    private String loginAs(String email, UUID clientId) throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/login",
                "{\"clientId\":\"" + clientId + "\","
                        + "\"email\":\"" + email + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("the fixture must produce a user who can actually log in")
                .isEqualTo(HttpStatus.OK);

        return dataOf(response).get("accessToken").asText();
    }

    private boolean sessionOwner(UUID clientId, String sessionId) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM session.kyc_sessions "
                                + "WHERE id = ?::uuid AND client_id = ?")) {
            statement.setObject(1, UUID.fromString(sessionId));
            statement.setObject(2, clientId);
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getInt(1) > 0;
            }
        }
    }

    private List<AuditRow> auditRows(UUID clientId) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement("""
                        SELECT change_type, old_value, new_value, actor_id, actor_type
                        FROM client.client_change_audit
                        WHERE client_id = ?
                        ORDER BY changed_at DESC
                        """)) {
            statement.setObject(1, clientId);
            try (ResultSet resultSet = statement.executeQuery()) {
                java.util.List<AuditRow> rows = new java.util.ArrayList<>();
                while (resultSet.next()) {
                    rows.add(new AuditRow(
                            resultSet.getString("change_type"),
                            resultSet.getString("old_value"),
                            resultSet.getString("new_value"),
                            resultSet.getObject("actor_id", UUID.class),
                            resultSet.getString("actor_type")));
                }
                return rows;
            }
        }
    }

    private record AuditRow(
            String changeType,
            String oldValue,
            String newValue,
            UUID actorId,
            String actorType) {
    }

    private ResponseEntity<String> post(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers),
                String.class);
    }

    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }

    private String errorCodeOf(ResponseEntity<String> response) throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("code").asText();
    }
}
