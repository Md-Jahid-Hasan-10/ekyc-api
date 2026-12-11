package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.client.ClientAuditService;
import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.client.KycStepsService;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import com.ekyc.api.session.step.StepEngine;
import com.ekyc.api.session.step.StepRegistry;
import com.ekyc.api.session.step.SessionStepRepository;
import com.ekyc.api.session.step.StepStatus;
import com.ekyc.contracts.config.ModuleConfig;
import com.ekyc.contracts.domain.StepType;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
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
 * The tenant's KYC-steps setting, seen from the CUSTOMER's side.
 *
 * <p><strong>WHY THIS IS A SCENARIO AND NOT A MODULE TEST.</strong> The setting is one
 * table in the {@code client} schema; the customer sees it in a table in the {@code
 * session} schema. The claim this file proves is a claim about the SEAM: the admin's
 * toggle reaches the customer's journey, and it reaches it as a SNAPSHOT — a session keeps
 * the steps it started with, even after the admin changes the setting.
 *
 * <p><strong>THE THREE CLAIMS, AND EACH ONE HAS A CASE THAT A WRONG FIX WOULD BREAK.</strong>
 *
 * <ol>
 *   <li><strong>A NEW SESSION USES THE NEW SETTING.</strong> The control case: a tenant
 *       whose setting is "all eight" gets eight steps, and one whose setting is "three"
 *       gets three — in the platform's fixed order, not the order the admin sent.</li>
 *   <li><strong>AN EXISTING SESSION KEEPS ITS OWN LIST.</strong> A session created before
 *       the change keeps every step it had. This is the claim that the SNAPSHOT exists
 *       for, and it is the one a "read the setting at step-attempt time" implementation
 *       breaks.</li>
 *   <li><strong>A DISABLED STEP CANNOT BE ATTEMPTED, AND DOES NOT STRAND ITS
 *       DEPENDENTS.</strong> NID_VERIFICATION is a prerequisite of
 *       CUSTOMER_INFORMATION in the registry. A tenant that switches NID off must not
 *       leave a customer stranded on a step they can never reach — and that is the case
 *       a naive "filter the enabled steps out of the prerequisite graph" implementation
 *       gets wrong in the other direction, by letting a step be attempted before the one
 *       it depends on.</li>
 * </ol>
 *
 * <p><strong>THE TENANT IS A REAL ONE, AND IT IS NOT THE SUPERUSER.</strong>
 * {@code ekyc_session_app} is NOSUPERUSER and NOBYPASSRLS, so the RLS policies are real
 * for it. The superuser would see every tenant's rows and would prove nothing.
 */
@Testcontainers
class KycStepsScenariosIT {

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

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private SessionTestFixture.Wiring wiring;

    private StepEngine stepEngine;

    private KycStepsService kycStepsService;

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
        wiring = SessionTestFixture.build(sessionDataSource, clientDataSource);

        stepEngine = new StepEngine(
                new StepRegistry(),
                new SessionStepRepository(wiring.sessionTemplate()),
                wiring.tenantScope());

        com.ekyc.api.gateway.GatewayProperties gatewayProperties =
                new com.ekyc.api.gateway.GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        ClientTenantScope clientTenantScope = new ClientTenantScope(
                wiring.clientTemplate(), gatewayProperties);

        kycStepsService = new KycStepsService(
                wiring.clientTemplate(), clientTenantScope,
                new ClientAuditService(wiring.clientTemplate(), clientTenantScope));
    }

    // -------------------------------------------------------------------------
    //  A NEW SESSION USES THE NEW SETTING
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a NEW session shows ONLY the tenant's enabled steps, in the fixed order")
    void aNewSessionShowsOnlyTheEnabledSteps() throws Exception {
        UUID tenant = seedTenantWithAllEightSteps();

        // THE ADMIN TURNS THREE STEPS OFF.
        kycStepsService.update(tenant,
                List.of("PHONE_OTP", "BRANCH_DETAILS", "CUSTOMER_INFORMATION"), actorId());

        SessionResponses.CreatedSession created = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-STEPS-1", null));

        StepEngine.SessionProgress progress =
                stepEngine.progress(tenant, created.sessionId());

        assertThat(progress.enabledSteps())
                .extracting(StepEngine.StepView::type)
                .containsExactly(
                        StepType.PHONE_OTP,
                        StepType.BRANCH_DETAILS,
                        StepType.CUSTOMER_INFORMATION);

        assertThat(progress.progress().total())
                .as("the progress counts the REAL steps — three, not eight")
                .isEqualTo(3);
    }

    @Test
    @DisplayName("the CONTROL — a tenant that changed nothing gets all eight steps")
    void anUnchangedTenantGetsAllEightSteps() throws Exception {
        UUID tenant = seedTenantWithAllEightSteps();

        SessionResponses.CreatedSession created = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-STEPS-CONTROL", null));

        StepEngine.SessionProgress progress =
                stepEngine.progress(tenant, created.sessionId());

        assertThat(progress.enabledSteps())
                .extracting(StepEngine.StepView::type)
                .containsExactly(
                        StepType.PHONE_OTP,
                        StepType.BRANCH_DETAILS,
                        StepType.NID_VERIFICATION,
                        StepType.CUSTOMER_INFORMATION,
                        StepType.ACCOUNT_TYPE,
                        StepType.ACCOUNT_INFORMATION,
                        StepType.NOMINEE_INFORMATION,
                        StepType.SERVICE_ENROLLMENT);

        assertThat(progress.progress().total()).isEqualTo(8);
    }

    // -------------------------------------------------------------------------
    //  AN EXISTING SESSION KEEPS ITS OWN LIST
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a session created BEFORE the change KEEPS its own step list")
    void anExistingSessionKeepsItsOwnList() throws Exception {
        UUID tenant = seedTenantWithAllEightSteps();

        // THE SESSION IS CREATED FIRST, while the setting is still "all eight".
        SessionResponses.CreatedSession existing = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-STEPS-BEFORE", null));

        assertThat(stepEngine.progress(tenant, existing.sessionId()).enabledSteps())
                .hasSize(8);

        // NOW THE ADMIN CHANGES THE SETTING.
        kycStepsService.update(tenant, List.of("PHONE_OTP"), actorId());

        // AND THE EXISTING SESSION IS UNCHANGED — this is the whole point of the
        // snapshot. A customer who started under one set of rules is judged by those
        // rules, and a half-finished journey is never changed underneath them.
        assertThat(stepEngine.progress(tenant, existing.sessionId()).enabledSteps())
                .as("a session keeps the steps it started with, even after the admin "
                        + "changes the setting")
                .hasSize(8);

        // AND A NEW SESSION USES THE NEW SETTING.
        SessionResponses.CreatedSession fresh = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-STEPS-AFTER", null));

        assertThat(stepEngine.progress(tenant, fresh.sessionId()).enabledSteps())
                .extracting(StepEngine.StepView::type)
                .containsExactly(StepType.PHONE_OTP);
    }

    // -------------------------------------------------------------------------
    //  A DISABLED STEP
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a DISABLED step cannot be attempted")
    void aDisabledStepCannotBeAttempted() throws Exception {
        UUID tenant = seedTenantWithAllEightSteps();

        kycStepsService.update(tenant,
                List.of("PHONE_OTP", "BRANCH_DETAILS"), actorId());

        SessionResponses.CreatedSession created = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-STEPS-DISABLED", null));

        assertThatThrownBy(() -> stepEngine.attempt(tenant, created.sessionId(),
                StepType.NID_VERIFICATION, passed()))
                .as("a step the tenant switched off is not a step the customer may do")
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((SessionExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(StepEngine.STEP_NOT_ENABLED));
    }

    @Test
    @DisplayName("a DISABLED step does NOT strand its dependents — the journey continues")
    void aDisabledStepDoesNotStrandItsDependents() throws Exception {
        // THE CASE THAT A NAIVE FIX BREAKS.
        //
        // The registry says CUSTOMER_INFORMATION requires NID_VERIFICATION. With NID
        // switched off, a customer can never pass NID — so a customer would be stuck on
        // CUSTOMER_INFORMATION forever, with the platform saying "the NID_VERIFICATION step
        // must be completed first" for a step the tenant has taken out of the journey
        // entirely.
        //
        // The prerequisite is only a requirement when the prerequisite is IN the journey.
        // A step the tenant has removed is not a requirement with no answer — it is not a
        // question.
        UUID tenant = seedTenantWithAllEightSteps();

        kycStepsService.update(tenant,
                List.of("PHONE_OTP", "BRANCH_DETAILS", "CUSTOMER_INFORMATION",
                        "ACCOUNT_TYPE", "ACCOUNT_INFORMATION", "NOMINEE_INFORMATION",
                        "SERVICE_ENROLLMENT"),
                actorId());

        SessionResponses.CreatedSession created = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-STEPS-CHAIN", null));

        // THE CUSTOMER DOES THE PHONE, AND THE BRANCH.
        assertThat(stepEngine.attempt(tenant, created.sessionId(),
                StepType.PHONE_OTP, passed()).status())
                .isEqualTo(StepStatus.SUCCESS);
        assertThat(stepEngine.attempt(tenant, created.sessionId(),
                StepType.BRANCH_DETAILS, passed()).status())
                .isEqualTo(StepStatus.SUCCESS);

        // AND THE NEXT STEP IS CUSTOMER_INFORMATION — not a refusal saying that NID must
        // be completed first.
        StepEngine.SessionProgress progress =
                stepEngine.progress(tenant, created.sessionId());

        assertThat(progress.nextStep())
                .as("the journey must continue past the step the tenant removed")
                .isNotNull();
        assertThat(progress.nextStep().type()).isEqualTo(StepType.CUSTOMER_INFORMATION);

        // AND THE CUSTOMER CAN ACTUALLY COMPLETE IT.
        assertThat(stepEngine.attempt(tenant, created.sessionId(),
                StepType.CUSTOMER_INFORMATION, customerInformation()).status())
                .isEqualTo(StepStatus.SUCCESS);
    }

    @Test
    @DisplayName("a prerequisite the bank NEVER OFFERED is still unmet — only a SWITCHED "
            + "OFF one is satisfied")
    void aPrerequisiteTheBankNeverOfferedIsStillUnmet() throws Exception {
        // THE CONTROL FOR THE RULE ABOVE, AND IT IS A DIFFERENT FACT.
        //
        // "A prerequisite that is not in the journey is satisfied" and "a prerequisite the
        // tenant switched off is satisfied" are not the same rule, and the difference
        // matters. A step the tenant SWITCHED OFF is pinned with `enabled = false` — the
        // session still carries the row, and its absence is deliberate. A step the bank
        // NEVER CONFIGURED has no row at all, and its absence is a WITHHOLDING: the bank
        // published a journey whose dependent can never run.
        //
        // If the platform treated a withheld prerequisite as a satisfied one, then a bank
        // whose configuration listed CUSTOMER_INFORMATION without ever listing
        // NID_VERIFICATION would hand the customer a screen that claims to be filled from
        // an identity check that was never performed — and the platform would be the one
        // that let it happen.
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

            // THE PHONE, AND THE CUSTOMER'S PARTICULARS — AND NO IDENTITY CHECK. The
            // bank's configuration never mentions NID_VERIFICATION, so no row for it is
            // ever pinned.
            insertModule(statement, tenant, version, "PHONE_OTP", 0, true, true, List.of());
            insertModule(statement, tenant, version, "CUSTOMER_INFORMATION", 1, true, true,
                    List.of("NID_VERIFICATION"));
        }

        SessionResponses.CreatedSession created = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-STEPS-WITHHELD", null));

        assertThat(stepEngine.attempt(tenant, created.sessionId(),
                StepType.PHONE_OTP, passed()).status())
                .isEqualTo(StepStatus.SUCCESS);

        // THE REFUSAL NAMES THE STEP THAT WAS WITHHELD.
        assertThatThrownBy(() -> stepEngine.attempt(tenant, created.sessionId(),
                StepType.CUSTOMER_INFORMATION, customerInformation()))
                .as("a prerequisite the bank never offered is WITHHELD, not satisfied")
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((SessionExceptions.Unprocessable) thrown).getDetails())
                        .containsEntry("expectedFirst", "NID_VERIFICATION"));

        // AND THE PLATFORM DOES NOT OFFER IT AS THE NEXT STEP EITHER — the gate and the
        // offer must answer alike, or the platform would tell the customer to do
        // something it then refuses.
        assertThat(stepEngine.progress(tenant, created.sessionId()).nextStep())
                .as("the journey must not offer a step whose prerequisite was withheld")
                .isNull();
    }

    @Test
    @DisplayName("a step that is IN the journey is still required IN ORDER")
    void aStepInTheJourneyIsStillRequiredInOrder() throws Exception {
        // THE OTHER DIRECTION, AND IT MATTERS AS MUCH.
        //
        // "A disabled prerequisite is satisfied" must not become "a prerequisite is
        // satisfied". If the fix had been "ignore the prerequisites when the step is
        // disabled", then a customer could jump to SERVICE_ENROLLMENT without doing
        // NOMINEE_INFORMATION — which is a DIFFERENT and WORSE bug: the journey would stop
        // being a journey.
        //
        // So the control case is: with everything enabled, the order is still enforced.
        UUID tenant = seedTenantWithAllEightSteps();

        SessionResponses.CreatedSession created = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-STEPS-ORDER", null));

        assertThat(stepEngine.attempt(tenant, created.sessionId(),
                StepType.PHONE_OTP, passed()).status())
                .isEqualTo(StepStatus.SUCCESS);

        assertThatThrownBy(() -> stepEngine.attempt(tenant, created.sessionId(),
                StepType.SERVICE_ENROLLMENT, passed()))
                .as("a step whose prerequisite is IN the journey and has NOT passed must "
                        + "still be refused")
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((SessionExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(StepEngine.STEP_OUT_OF_ORDER));
    }

    @Test
    @DisplayName("a PHONE-ONLY journey is completable — the OTP, then nothing else")
    void aPhoneOnlyJourneyIsCompletable() throws Exception {
        UUID tenant = seedTenantWithAllEightSteps();

        kycStepsService.update(tenant, List.of("PHONE_OTP"), actorId());

        SessionResponses.CreatedSession created = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-STEPS-PHONE", null));

        assertThat(stepEngine.attempt(tenant, created.sessionId(),
                StepType.PHONE_OTP, passed()).status())
                .isEqualTo(StepStatus.SUCCESS);

        StepEngine.SessionProgress progress =
                stepEngine.progress(tenant, created.sessionId());

        assertThat(progress.enabledSteps()).hasSize(1);
        assertThat(progress.progress().total()).isEqualTo(1);
        assertThat(progress.progress().completed()).isEqualTo(1);
        assertThat(progress.nextStep())
                .as("there is nothing left to do")
                .isNull();
    }

    @Test
    @DisplayName("the index of a step is its position in the ENABLED LIST, not its old one")
    void theIndexOfAStepIsItsPositionInTheEnabledList() throws Exception {
        // THE DEFECT THIS PINS.
        //
        // The web does `setViewingIndex(response.nextStep.index)` — it treats the index as
        // a position in the array of enabled steps it received. So the index the server
        // sends has to be an index into THAT array.
        //
        // It was not. The index was the step's POSITION in the published configuration —
        // a number from 0 to 7 that names where the step sits in the platform's
        // eight-step order. With NID_VERIFICATION (position 2) switched off, the enabled
        // list came back as positions 0, 1, 3, 4, 5, 6, 7 — and the customer who had just
        // done the branch was told the next step was index 3, which in the client's
        // SEVEN-element array is ACCOUNT_TYPE, not CUSTOMER_INFORMATION. The customer
        // would have been shown the wrong screen, and the server would have refused
        // whatever they submitted to it.
        //
        // The position is not thrown away — it is what the journey's ORDER is — but it is
        // not the index. The index is the position in the list the customer is actually
        // walking.
        UUID tenant = seedTenantWithAllEightSteps();

        kycStepsService.update(tenant,
                List.of("PHONE_OTP", "BRANCH_DETAILS", "CUSTOMER_INFORMATION",
                        "ACCOUNT_TYPE", "ACCOUNT_INFORMATION", "NOMINEE_INFORMATION",
                        "SERVICE_ENROLLMENT"),
                actorId());

        SessionResponses.CreatedSession created = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-STEPS-INDEX", null));

        StepEngine.SessionProgress progress =
                stepEngine.progress(tenant, created.sessionId());

        // THE ENABLED LIST IS CONTIGUOUS FROM ZERO.
        assertThat(progress.enabledSteps())
                .extracting(StepEngine.StepView::index)
                .as("the indices must index the enabled list the client received")
                .containsExactly(0, 1, 2, 3, 4, 5, 6);

        // AND THE NEXT STEP'S INDEX IS THE INDEX OF THAT STEP IN THE LIST.
        assertThat(stepEngine.attempt(tenant, created.sessionId(),
                StepType.PHONE_OTP, passed()).status())
                .isEqualTo(StepStatus.SUCCESS);
        assertThat(stepEngine.attempt(tenant, created.sessionId(),
                StepType.BRANCH_DETAILS, passed()).status())
                .isEqualTo(StepStatus.SUCCESS);

        StepEngine.SessionProgress afterBranch =
                stepEngine.progress(tenant, created.sessionId());

        assertThat(afterBranch.nextStep()).isNotNull();
        assertThat(afterBranch.nextStep().type()).isEqualTo(StepType.CUSTOMER_INFORMATION);
        assertThat(afterBranch.nextStep().index())
                .as("the index must be CUSTOMER_INFORMATION's own index in the enabled "
                        + "list — the client's array position — not its old configuration "
                        + "position")
                .isEqualTo(2);

        // AND THE CLIENT'S OWN LOOKUP LANDS ON THE RIGHT STEP. This is the shape the web
        // actually performs: `steps[nextStep.index]`.
        int index = afterBranch.nextStep().index();
        assertThat(afterBranch.enabledSteps().get(index).type())
                .as("the web indexes the enabled list by this number, so it must land on "
                        + "the step the server named")
                .isEqualTo(StepType.CUSTOMER_INFORMATION);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * A tenant whose published configuration carries all eight steps, and whose own
     * KYC-steps setting says all eight are on.
     */
    private UUID seedTenantWithAllEightSteps() throws SQLException {
        UUID seeded = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + seeded + "', 'Bank " + seeded + "', 'SANDBOX', 'ACTIVE')");

            UUID version = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + version + "', '" + seeded + "', 1, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            // ALL EIGHT ARE REQUIRED AND ENABLED — the production shape, which is what
            // the demo seeder publishes. The tenant's OWN setting is what takes steps
            // out of the journey, and the session table refuses a step that is both
            // required and disabled.
            insertModule(statement, seeded, version, "PHONE_OTP", 0, true, true, List.of());
            insertModule(statement, seeded, version, "BRANCH_DETAILS", 1, true, true,
                    List.of());
            insertModule(statement, seeded, version, "NID_VERIFICATION", 2, true, true,
                    List.of("PHONE_OTP"));
            insertModule(statement, seeded, version, "CUSTOMER_INFORMATION", 3, true, true,
                    List.of("NID_VERIFICATION"));
            insertModule(statement, seeded, version, "ACCOUNT_TYPE", 4, true, true,
                    List.of("CUSTOMER_INFORMATION"));
            insertModule(statement, seeded, version, "ACCOUNT_INFORMATION", 5, true, true,
                    List.of("ACCOUNT_TYPE"));
            insertModule(statement, seeded, version, "NOMINEE_INFORMATION", 6, true, true,
                    List.of("ACCOUNT_INFORMATION"));
            insertModule(statement, seeded, version, "SERVICE_ENROLLMENT", 7, true, true,
                    List.of("NOMINEE_INFORMATION"));
        }

        // THE TENANT'S OWN SETTING — all eight on. The migration backfilled the tenants
        // that existed when it ran, so a tenant seeded HERE has no rows; the platform's
        // default is all eight on, and that is what the absence means.
        return seeded;
    }

    private void insertModule(Statement statement, UUID tenant, UUID version, String stepType,
            int position, boolean required, boolean enabled, List<String> dependsOn)
            throws SQLException {

        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < dependsOn.size(); i++) {
            if (i > 0) {
                json.append(", ");
            }
            json.append('"').append(dependsOn.get(i)).append('"');
        }
        json.append(']');

        statement.executeUpdate(
                "INSERT INTO client.module_config (client_id, config_version_id, "
                        + "step_type, enabled, required, position, depends_on) VALUES ('"
                        + tenant + "', '" + version + "', '" + stepType + "', "
                        + enabled + ", " + required + ", " + position + ", '"
                        + json + "'::jsonb)");
    }

    private UUID actorId() {
        return UUID.fromString("22222222-2222-2222-2222-222222222222");
    }

    /**
     * A passing outcome.
     *
     * @return the outcome
     */
    private static StepEngine.StepOutcome passed() {
        return new StepEngine.StepOutcome(StepStatus.SUCCESS, "{}", "TEST_PROVIDER", "v1",
                null, null);
    }

    /**
     * A passing outcome carrying the customer's particulars.
     *
     * @return the outcome
     */
    private static StepEngine.StepOutcome customerInformation() {
        return new StepEngine.StepOutcome(StepStatus.SUCCESS, """
                {"fullName":"A Customer","fatherName":"A Father","motherName":"A Mother",
                 "dateOfBirth":"1990-01-01","profession":"Salaried",
                 "sourceOfFunds":"Salary","presentAddress":"An Address"}
                """, "TEST_PROVIDER", "v1", null, null);
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
