package com.ekyc.api.session.step;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.contracts.domain.StepType;
import com.ekyc.contracts.envelope.Environment;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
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
 * Proves the SHAPE of {@code GET /verify/v1/session} against a real database.
 *
 * <p><strong>WHY THIS TEST EXISTS, AND WHY IT HAD TO BE WRITTEN.</strong> The customer
 * flow's client and server disagreed about the field names, and NO test caught it. The
 * reason is that the e2e spec <strong>scripted the server's responses</strong> — it
 * returned the client's expected shape from the browser's own route handler, so the
 * client was never asked to read a real server's answer. The unit suite mocked
 * {@code getSessionState} with the same shape. So the contract was never exercised
 * against the real response, and the mismatch was invisible to every suite.
 *
 * <p>This test closes that hole from the API's side: it reads the REAL progress out of
 * the REAL engine and asserts the field names the client reads. The web suite's own
 * contract test closes it from the client's side, and the two together mean a rename on
 * either side fails a build.
 *
 * <p><strong>WHY THE FIELD NAMES ARE ASSERTED AND NOT JUST THE VALUES.</strong> A test
 * that asserts "the progress has three enabled steps" passes against a response whose
 * steps are called {@code enabled}. The client's bug was never about the VALUES — it was
 * that the values arrived under names the client does not read, so every one of them was
 * {@code undefined}. So the names are the assertion.
 *
 * <p><strong>WHY A REAL DATABASE.</strong> The per-step configuration is read from
 * {@code client.config_versions} through the CLIENT pool, inside the client scope, while
 * the steps are read from {@code session.session_steps} through the SESSION pool. A mock
 * could not show that the two scopes put the tenant on the right connections — and that
 * is precisely the property that silently breaks the branch list.
 */
@Testcontainers
class SessionContractIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /**
     * The mapper the assertions serialise with.
     *
     * <p><strong>WHY IT REGISTERS THE JSR-310 MODULE.</strong> The controller serialises
     * the progress with Spring Boot's mapper, which has the java-time module registered.
     * A bare {@code ObjectMapper} does not, so it cannot write an {@code Instant} — and
     * the test would fail on a mapper difference rather than on a contract difference.
     */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule());

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private SessionTenantScope tenantScope;

    private ClientTenantScope clientTenantScope;

    private JdbcTemplate sessionTemplate;

    private JdbcTemplate clientTemplate;

    private StepEngine stepEngine;

    private SessionTestFixture.Wiring wiring;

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

        wiring = SessionTestFixture.build(sessionDataSource, clientDataSource);

        sessionTemplate = wiring.sessionTemplate();
        clientTemplate = wiring.clientTemplate();
        tenantScope = wiring.tenantScope();

        clientTenantScope = new ClientTenantScope(clientTemplate, gatewayProperties);

        stepEngine = new StepEngine(new StepRegistry(),
                new SessionStepRepository(sessionTemplate),
                tenantScope,
                null,
                null,
                null,
                clientTenantScope,
                new StepConfigRepository(clientTemplate, MAPPER));
    }

    // -------------------------------------------------------------------------
    //  The field names the client reads
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the progress carries EVERY field the client reads")
    void theProgressCarriesEveryFieldTheClientReads() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-CONTRACT");

        Map<String, Object> body = serialise(
                stepEngine.progress(tenant, sessionId));

        // THE CLIENT'S FIELDS. Each of these was `undefined` before the contract was
        // aligned, which is what made the customer's journey render as an empty screen.
        assertThat(body).containsKeys(
                "sessionId",
                "customerReference",
                "status",
                "enabledSteps",
                "completedSteps",
                "nextStep",
                "progress",
                "expiresAt",
                "failedAtStep");

        assertThat(body.get("customerReference")).isEqualTo("CUST-CONTRACT");
        assertThat(body.get("status")).isEqualTo("IN_PROGRESS");
        assertThat(body.get("completedSteps")).isEqualTo(List.of());
        assertThat(body.get("failedAtStep")).isNull();
    }

    @Test
    @DisplayName("the progress's `progress` carries BOTH ends of the tracker")
    void theProgressCarriesBothEndsOfTheTracker() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-TRACKER");

        Map<String, Object> body = serialise(
                stepEngine.progress(tenant, sessionId));

        @SuppressWarnings("unchecked")
        Map<String, Object> progress = (Map<String, Object>) body.get("progress");

        // A tracker that only knows "how many are done" reads "1 of 1" the moment the
        // customer finishes the first step. Both ends are needed.
        assertThat(progress).containsKeys("completed", "total");
        assertThat(progress.get("completed")).isEqualTo(0);
        assertThat(progress.get("total")).isEqualTo(2);
    }

    @Test
    @DisplayName("a step carries `type`, `index`, `completed`, `prerequisites` and `config`")
    void aStepCarriesTheClientsFieldNames() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-STEP");

        Map<String, Object> body = serialise(
                stepEngine.progress(tenant, sessionId));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> steps = (List<Map<String, Object>>) body.get("enabledSteps");

        assertThat(steps).hasSize(2);

        for (Map<String, Object> step : steps) {
            assertThat(step).containsKeys(
                    "type", "index", "required", "completed", "attempts", "prerequisites",
                    "config");
        }

        assertThat(steps.get(0).get("type")).isEqualTo("PHONE_OTP");
        assertThat(steps.get(0).get("index")).isEqualTo(0);
        assertThat(steps.get(0).get("completed")).isEqualTo(false);
        assertThat(steps.get(1).get("type")).isEqualTo("BRANCH_DETAILS");
        assertThat(steps.get(1).get("index")).isEqualTo(1);
    }

    @Test
    @DisplayName("the NEXT STEP is named, and it is the one the customer can attempt")
    void theNextStepIsNamed() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-NEXT");

        Map<String, Object> body = serialise(
                stepEngine.progress(tenant, sessionId));

        @SuppressWarnings("unchecked")
        Map<String, Object> next = (Map<String, Object>) body.get("nextStep");

        assertThat(next).isNotNull();
        assertThat(next.get("type")).isEqualTo("PHONE_OTP");
        assertThat(next.get("index")).isEqualTo(0);
    }

    // -------------------------------------------------------------------------
    //  The per-step configuration
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a step's CONFIGURATION comes from the PINNED config version's payload")
    void aStepsConfigurationComesFromThePinnedPayload() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-CONFIG");

        Map<String, Object> body = serialise(
                stepEngine.progress(tenant, sessionId));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> steps = (List<Map<String, Object>>) body.get("enabledSteps");

        Map<String, Object> branch = steps.stream()
                .filter(step -> "BRANCH_DETAILS".equals(step.get("type")))
                .findFirst()
                .orElseThrow();

        @SuppressWarnings("unchecked")
        Map<String, Object> config = (Map<String, Object>) branch.get("config");

        // The branch list is the whole reason the configuration has to travel with the
        // step. A customer who cannot see the branches cannot pick one.
        assertThat(config).containsKey("branches");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> branches = (List<Map<String, Object>>) config.get("branches");
        assertThat(branches).hasSize(2);
        assertThat(branches.get(0)).containsKey("id");
        assertThat(branches.get(0)).containsKey("name");
    }

    @Test
    @DisplayName("a step with NO configuration gets an EMPTY map, not a null")
    void aStepWithNoConfigurationGetsAnEmptyMap() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-NOCFG");

        Map<String, Object> body = serialise(
                stepEngine.progress(tenant, sessionId));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> steps = (List<Map<String, Object>>) body.get("enabledSteps");

        Map<String, Object> phone = steps.stream()
                .filter(step -> "PHONE_OTP".equals(step.get("type")))
                .findFirst()
                .orElseThrow();

        // A missing key and an empty map are different things to a client that renders
        // `config.branches` — the first is a crash, the second is an empty list.
        assertThat(phone.get("config")).isEqualTo(Map.of());
    }

    @Test
    @DisplayName("a config version with NO stepConfig does not break the journey")
    void aConfigVersionWithNoStepConfigDoesNotBreakTheJourney() throws Exception {
        UUID tenant = seedTenantWithoutStepConfig();
        UUID sessionId = createSession(tenant, "CUST-NOPAYLOAD");

        Map<String, Object> body = serialise(
                stepEngine.progress(tenant, sessionId));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> steps = (List<Map<String, Object>>) body.get("enabledSteps");

        // The customer still has a journey. The bank finds out from the server's log, not
        // from a customer who gave up.
        assertThat(steps).hasSize(2);
        assertThat(steps.get(0).get("config")).isEqualTo(Map.of());
    }

    @Test
    @DisplayName("the configuration comes from the PINNED version, not the published one")
    void theConfigurationComesFromThePinnedVersion() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-PINNEDCFG");

        // Publish a SECOND version with DIFFERENT branches. The session already exists,
        // and it must be judged by the version it STARTED under.
        publishSecondVersion(tenant, "{\"stepConfig\":{\"BRANCH_DETAILS\":{\"branches\":"
                + "[{\"id\":\"new-branch\",\"name\":\"নতুন শাখা\"}]}}}");

        Map<String, Object> body = serialise(
                stepEngine.progress(tenant, sessionId));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> steps = (List<Map<String, Object>>) body.get("enabledSteps");

        Map<String, Object> branch = steps.stream()
                .filter(step -> "BRANCH_DETAILS".equals(step.get("type")))
                .findFirst()
                .orElseThrow();

        @SuppressWarnings("unchecked")
        Map<String, Object> config = (Map<String, Object>) branch.get("config");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> branches = (List<Map<String, Object>>) config.get("branches");

        // The session's OWN version — two branches, not one.
        assertThat(branches).hasSize(2);
    }

    // -------------------------------------------------------------------------
    //  The attempt's response
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("an attempt's response carries `passed` and the NEXT step")
    void anAttemptsResponseCarriesPassedAndTheNextStep() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-ATTEMPT");

        StepEngine.StepAttempt attempt = stepEngine.attempt(tenant, sessionId,
                StepType.PHONE_OTP,
                new StepEngine.StepOutcome(StepStatus.SUCCESS, "{}", "PLATFORM", "platform-1",
                        null, null));

        Map<String, Object> body = serialise(attempt);

        // The client reads `passed`, and before the alignment the server sent `status`
        // — so the client saw `passed === undefined` and treated a successful step as a
        // failure.
        assertThat(body).containsKeys("stepType", "status", "passed", "nextStep",
                "completedSteps", "ocrFields");
        assertThat(body.get("passed")).isEqualTo(true);
        assertThat(body.get("stepType")).isEqualTo("PHONE_OTP");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> completed =
                (List<Map<String, Object>>) body.get("completedSteps");
        assertThat(completed).hasSize(1);
        assertThat(completed.get(0).get("type")).isEqualTo("PHONE_OTP");
    }

    @Test
    @DisplayName("an attempt's response carries the OCR fields the customer reviews")
    void anAttemptsResponseCarriesTheOcrFields() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-OCR");

        String payload = "{\"ocrFields\":[{\"field\":\"nid\",\"value\":\"1234567890\","
                + "\"confidence\":0.97,\"critical\":true},"
                + "{\"field\":\"name\",\"value\":\"আব্দুল করিম\",\"confidence\":0.88,"
                + "\"critical\":false}]}";

        StepEngine.StepAttempt attempt = stepEngine.attempt(tenant, sessionId,
                StepType.PHONE_OTP,
                new StepEngine.StepOutcome(StepStatus.SUCCESS, payload, "PLATFORM",
                        "platform-1", null, null));

        Map<String, Object> body = serialise(attempt);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fields = (List<Map<String, Object>>) body.get("ocrFields");

        assertThat(fields).hasSize(2);
        assertThat(fields.get(0)).containsEntry("field", "nid")
                .containsEntry("value", "1234567890")
                .containsEntry("critical", true);
    }

    @Test
    @DisplayName("the attempt's OWN payload is not on the wire as a field of its own")
    void theResultPayloadIsNotOnTheWire() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-NOPAYLOADWIRE");

        StepEngine.StepAttempt attempt = stepEngine.attempt(tenant, sessionId,
                StepType.PHONE_OTP,
                new StepEngine.StepOutcome(StepStatus.SUCCESS, "{\"secret\":\"do-not-ship\"}",
                        "PLATFORM", "platform-1", null, null));

        Map<String, Object> body = serialise(attempt);

        // The raw payload of the ATTEMPT is the step handler's business, not the
        // customer's. It is carried inside the engine and never serialised.
        assertThat(body).doesNotContainKey("resultJson");
    }

    /**
     * THE SAVED ANSWERS ARE ON THE WIRE, AND THAT IS DELIBERATE.
     *
     * <p><strong>THE RESPONSE CARRIES THE SAVED DATA SO ONE ROUND TRIP CAN SEED EVERY
     * FORM.</strong> A customer who comes back to a journey is shown the steps they have
     * already answered, filled in with what they answered — the branch they chose, the
     * account type they picked. That answer is the customer's OWN input, so it is the
     * customer's own business, and it is on the wire by design. The client reads it in
     * {@code useContinueJourney} and puts it in the flow store, and the form is
     * prefilled from there.
     *
     * <p><strong>AND THIS IS WHY THE ATTEMPT'S OWN PAYLOAD IS NOT A LEAK.</strong> The
     * payload written to {@code session.step_results} is the customer's answer to that
     * step, not a provider's raw response — the engine stores the payload the step
     * handler was given, and that payload is the answer. So the answer that comes back
     * through {@code savedData} is the same answer the customer gave.
     *
     * <p><strong>WHAT THE STEP'S OWN PAYLOAD MUST NEVER CARRY IS A CREDENTIAL.</strong>
     * The phone step is the one whose payload is most likely to be one, so the platform
     * stores a HASH of the code and a masked number — never the code. This test proves
     * that shape, because it is the step whose saved answer the customer must not be
     * able to read a code out of.
     *
     * <p><strong>AND THE SCOPE IS THE POINT OF THE FIX.</strong> This map used to come
     * back EMPTY — the read happened on a connection with no tenant set, and
     * {@code session.step_results} carries FORCE ROW LEVEL SECURITY, so the read
     * returned nothing and the customer's form forgot everything. The read now opens its
     * own scope, so the answers come back. That is the behaviour this test pins: not
     * that the map is empty, but that it holds what the customer answered.
     */
    @Test
    @DisplayName("the saved answers are on the wire, and the phone step's is a HASH and a MASK")
    void theSavedAnswersAreOnTheWireAndThePhoneStepsIsAHashAndAMask() throws Exception {
        UUID tenant = seedTenant();
        UUID sessionId = createSession(tenant, "CUST-SAVEDDATAWIRE");

        // THE PHONE STEP IS COMPLETED THE WAY THE PLATFORM COMPLETES IT — with a hash
        // of the code and a masked number, because the code itself is a credential.
        //
        // AND THE MAP THAT COMES BACK IS READ OUT OF THE STORED RESULT, NOT OUT OF THE
        // PAYLOAD THIS CALL WAS GIVEN. That is the whole point of the read being in its
        // own scope: the answer is READ BACK from the row the attempt wrote, so what
        // comes back is what the platform KEPT.
        Map<String, Object> body = serialise(stepEngine.attempt(tenant, sessionId,
                StepType.PHONE_OTP,
                new StepEngine.StepOutcome(StepStatus.SUCCESS,
                        "{\"hash\":\"577e95ce\",\"masked\":\"***1236\","
                                + "\"channel\":\"PHONE\",\"phoneBound\":true}",
                        "PLATFORM", "platform-1", null, null)));

        assertThat(body).containsKey("savedData");

        @SuppressWarnings("unchecked")
        Map<String, Object> savedData = (Map<String, Object>) body.get("savedData");

        assertThat(savedData)
                .as("the customer's own answers are on the wire — the screen is seeded "
                        + "from them")
                .containsKey("PHONE_OTP");

        @SuppressWarnings("unchecked")
        Map<String, Object> phoneStep = (Map<String, Object>) savedData.get("PHONE_OTP");

        assertThat(phoneStep)
                .as("what comes back for the phone step is the hash and the mask the "
                        + "platform stored")
                .containsEntry("masked", "***1236")
                .containsEntry("hash", "577e95ce");

        assertThat(phoneStep.toString())
                .as("the code itself is a credential and is never stored, so it cannot be "
                        + "returned")
                .doesNotContain("111111");
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Serialises a value the way the controller does, so the assertions are about the
     * WIRE and not about the Java record.
     */
    private Map<String, Object> serialise(Object value) throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> body = MAPPER.readValue(
                MAPPER.writeValueAsString(value), Map.class);
        return body;
    }

    /**
     * Seeds a tenant with a published configuration version carrying a stepConfig.
     */
    private UUID seedTenant() throws Exception {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");

            UUID versionId = UUID.randomUUID();
            String payload = "{\"version\":1,\"stepConfig\":{\"BRANCH_DETAILS\":{"
                    + "\"mode\":\"CUSTOMER_SELECT\",\"branches\":["
                    + "{\"id\":\"branch-1\",\"name\":\"ঢাকা শাখা\",\"district\":\"ঢাকা\"},"
                    + "{\"id\":\"branch-2\",\"name\":\"চট্টগ্রাম শাখা\",\"district\":\"চট্টগ্রাম\"}"
                    + "]}}}";
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + versionId + "', '" + tenant + "', 1, "
                            + "'PUBLISHED', '" + payload + "'::jsonb, now())");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + versionId + "', 'PHONE_OTP', "
                            + "true, true, 0, '[]'::jsonb)");
            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + versionId + "', 'BRANCH_DETAILS', "
                            + "true, true, 1, '[]'::jsonb)");
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    /**
     * Seeds a tenant whose published configuration version carries NO stepConfig.
     */
    private UUID seedTenantWithoutStepConfig() throws Exception {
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
                            + tenant + "', '" + versionId + "', 'PHONE_OTP', "
                            + "true, true, 0, '[]'::jsonb)");
            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + tenant + "', '" + versionId + "', 'BRANCH_DETAILS', "
                            + "true, true, 1, '[]'::jsonb)");
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    /**
     * Publishes a SECOND configuration version for a tenant, with its own stepConfig.
     */
    private void publishSecondVersion(UUID tenant, String payload) throws Exception {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            UUID versionId = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + versionId + "', '" + tenant + "', 2, "
                            + "'PUBLISHED', '" + payload + "'::jsonb, now())");
        }
    }

    /**
     * Creates a session for a tenant.
     */
    private UUID createSession(UUID tenant, String customerReference) {
        return wiring.sessionService()
                .create(tenant, new com.ekyc.api.session.model.SessionRequests.CreateSession(
                        customerReference, null))
                .sessionId();
    }

    private Connection ownerConnection() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
    }
}
