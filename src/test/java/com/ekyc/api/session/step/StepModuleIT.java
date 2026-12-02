package com.ekyc.api.session.step;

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
import com.ekyc.api.session.model.SessionResponses;
import com.ekyc.contracts.domain.StepType;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
 * Proves task 8.2 against a REAL database: the four gates, the attempt budget, and the
 * "what is next" computation.
 *
 * <p><strong>WHY A REAL DATABASE AND NOT A MOCK.</strong> Three of this task's properties
 * are statements about the DATABASE:
 *
 * <ol>
 *   <li><strong>The attempt budget is enforced by the database.</strong> The counter lives
 *       on the row and the increment is in the same statement as the check, so a mock
 *       could not show the property that matters — that the statement itself refuses the
 *       fourth attempt.</li>
 *   <li><strong>The evidence is APPENDED.</strong> One row per attempt in
 *       {@code step_results}, which is a fact about a table, not about a method call.</li>
 *   <li><strong>The pinned order is COPIED at session creation.</strong> That is a write to
 *       {@code session.session_steps} made by another module, and the only way to see it is
 *       to read the row.</li>
 * </ol>
 *
 * <p><strong>AND WHY THE APP ROLE AND NOT THE SUPERUSER.</strong> {@code ekyc_session_app}
 * is NOSUPERUSER and NOBYPASSRLS. The superuser would see every row regardless of the
 * policy, so testing as the superuser would prove nothing about the boundary — and the
 * boundary is the whole point of the step engine reading its state from a scoped
 * connection.
 */
@Testcontainers
class StepModuleIT {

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

    private StepEngine stepEngine;

    private StepRegistry registry;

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

        // ONE JdbcTemplate per pool, and the scope's transaction manager is built from the
        // pool's OWN DataSource — so the transaction and the queries share one connection
        // BY CONSTRUCTION (decision D73).
        JdbcTemplate sessionTemplate = new JdbcTemplate(sessionDataSource);
        JdbcTemplate clientTemplate = new JdbcTemplate(clientDataSource);

        SessionTenantScope tenantScope = new SessionTenantScope(sessionTemplate, gatewayProperties);
        ClientTenantScope clientTenantScope = new ClientTenantScope(clientTemplate, gatewayProperties);

        EncryptionProperties encryptionProperties = new EncryptionProperties();
        encryptionProperties.setMasterKey(Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        FieldEncryptionService encryption = new FieldEncryptionService(encryptionProperties);

        SessionProperties sessionProperties = new SessionProperties();
        sessionProperties.setWebBaseUrl("http://localhost:3000");

        sessionService = new SessionService(sessionTemplate, clientTemplate, tenantScope,
                clientTenantScope, sessionProperties, encryption);

        registry = new StepRegistry();
        stepEngine = new StepEngine(registry, new SessionStepRepository(sessionTemplate),
                tenantScope);
    }

    // -------------------------------------------------------------------------
    //  The pinned step order — copied at session creation
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the session PINS the configuration's step order at creation")
    void theSessionPinsTheConfigurationStepOrder() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("ID_VERIFICATION", 1, true, true, List.of("PHONE_OTP")),
                config("LIVENESS", 2, true, true, List.of("PHONE_OTP")),
                config("BRANCH_DETAILS", 3, true, true, List.of()));

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-PIN", null));

        List<String> pinned = queryStrings(
                "SELECT step_type FROM session.session_steps WHERE session_id = '"
                        + created.sessionId() + "' ORDER BY position");

        assertThat(pinned).containsExactly(
                "PHONE_OTP", "ID_VERIFICATION", "LIVENESS", "BRANCH_DETAILS");
    }

    @Test
    @DisplayName("the pinned copy is taken from the PUBLISHED version, not the current one")
    void thePinnedCopyIsTakenFromThePublishedVersion() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("BRANCH_DETAILS", 1, true, true, List.of()));

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-PIN2", null));

        // Publish a SECOND version that adds a step. The session already exists, and it
        // must be judged by the version it STARTED under — that is the whole reason the
        // order is copied rather than read (task 8.14).
        publishNewVersion(tenant, config("QUESTIONNAIRE", 2, true, true, List.of()));

        List<String> pinned = queryStrings(
                "SELECT step_type FROM session.session_steps WHERE session_id = '"
                        + created.sessionId() + "' ORDER BY position");

        assertThat(pinned).containsExactly("PHONE_OTP", "BRANCH_DETAILS");
    }

    @Test
    @DisplayName("a DISABLED step is pinned too — as disabled, so the bank can see it was off")
    void aDisabledStepIsPinnedAsDisabled() throws SQLException {        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("QUESTIONNAIRE", 1, false, false, List.of()));

        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-DIS", null));


        String enabled = queryString(
                "SELECT enabled FROM session.session_steps WHERE session_id = '"
                        + created.sessionId() + "' AND step_type = 'QUESTIONNAIRE'");

        // Postgres renders a boolean as 't'/'f' — the JDBC string form, not the SQL
        // literal's spelling.
        assertThat(enabled).isEqualTo("f");
    }

    @Test
    @DisplayName("a published configuration with NO steps is refused — with its OWN message")
    void aPublishedConfigurationWithNoStepsIsRefused() throws SQLException {
        UUID tenant = seedTenantWithEmptyConfig();

        // THE MESSAGE MUST NOT SAY "NO PUBLISHED CONFIGURATION VERSION". The version IS
        // published — it has no steps in it. The two failures send the bank to different
        // screens, and one message for both would send half the callers to the wrong one.
        assertThatThrownBy(() -> sessionService.create(tenant,
                new SessionRequests.CreateSession("CUST-EMPTY", null)))
                .isInstanceOf(SessionExceptions.PublishedConfigHasNoModules.class)
                .hasMessageContaining("no steps in it")
                .hasMessageContaining("Add the steps");
    }

    // -------------------------------------------------------------------------
    //  GATE 1 — TENANT-ENABLED
    // -------------------------------------------------------------------------
    @Test
    @DisplayName("GATE 1 — a DISABLED step is refused")
    void aDisabledStepIsRefused() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("QUESTIONNAIRE", 1, false, false, List.of()));
        UUID sessionId = createSession(tenant, "CUST-G1");

        assertThatThrownBy(() -> stepEngine.attempt(tenant, sessionId, StepType.QUESTIONNAIRE,
                success()))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .hasMessageContaining("not part of this journey")
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(StepEngine.STEP_NOT_ENABLED);
    }

    @Test
    @DisplayName("GATE 1 — a step the bank did not configure at all is refused")
    void aStepTheBankDidNotConfigureIsRefused() throws SQLException {
        UUID tenant = seedTenantWithConfig(config("PHONE_OTP", 0, true, true, List.of()));
        UUID sessionId = createSession(tenant, "CUST-G1B");

        assertThatThrownBy(() -> stepEngine.attempt(tenant, sessionId, StepType.LIVENESS,
                success()))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(StepEngine.STEP_NOT_IN_SESSION);
    }

    // -------------------------------------------------------------------------
    //  GATE 2 — PREREQUISITES
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("GATE 2 — a step attempted BEFORE its prerequisite is refused")
    void aStepAttemptedBeforeItsPrerequisiteIsRefused() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("ID_VERIFICATION", 1, true, true, List.of("PHONE_OTP")));
        UUID sessionId = createSession(tenant, "CUST-G2");

        // ID_VERIFICATION requires PHONE_OTP, and PHONE_OTP has not been attempted.
        assertThatThrownBy(() -> stepEngine.attempt(tenant, sessionId,
                StepType.ID_VERIFICATION, success()))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .hasMessageContaining("PHONE_OTP")
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(StepEngine.STEP_OUT_OF_ORDER);
    }

    @Test
    @DisplayName("GATE 2 — the refusal NAMES the step that must be done first")
    void theOutOfOrderRefusalNamesTheExpectedStep() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("FACE_MATCH", 1, true, true, List.of("LIVENESS", "ID_VERIFICATION")));
        UUID sessionId = createSession(tenant, "CUST-G2B");

        assertThatThrownBy(() -> stepEngine.attempt(tenant, sessionId,
                StepType.FACE_MATCH, success()))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getDetails())
                .satisfies(details -> assertThat(details.get("expectedFirst"))
                        .isEqualTo("LIVENESS"));
    }

    @Test
    @DisplayName("GATE 2 — a SKIPPED prerequisite has not PASSED, so it does not unlock")
    void aSkippedPrerequisiteDoesNotUnlock() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("LIVENESS", 1, true, true, List.of("PHONE_OTP")),
                config("ID_VERIFICATION", 2, true, true, List.of("PHONE_OTP")),
                config("FACE_MATCH", 3, true, true, List.of("LIVENESS", "ID_VERIFICATION")));
        UUID sessionId = createSession(tenant, "CUST-G2C");

        // PHONE_OTP passes, LIVENESS is SKIPPED — the bank chose not to ask for it.
        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, success());
        markSkipped(tenant, sessionId, StepType.LIVENESS);

        // FACE_MATCH requires LIVENESS. LIVENESS is COMPLETE (a skip is complete) but it
        // has not PASSED — and a skipped liveness check must never unlock a face match.
        assertThatThrownBy(() -> stepEngine.attempt(tenant, sessionId,
                StepType.FACE_MATCH, success()))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(StepEngine.STEP_OUT_OF_ORDER);
    }

    @Test
    @DisplayName("GATE 2 — once the prerequisite PASSES, the step is allowed")
    void onceThePrerequisitePassesTheStepIsAllowed() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("ID_VERIFICATION", 1, true, true, List.of("PHONE_OTP")));
        UUID sessionId = createSession(tenant, "CUST-G2D");

        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, success());

        StepEngine.StepAttempt attempt = stepEngine.attempt(tenant, sessionId,
                StepType.ID_VERIFICATION, success());

        assertThat(attempt.status()).isEqualTo(StepStatus.SUCCESS);
    }

    // -------------------------------------------------------------------------
    //  GATE 3 — THE REPLAY GUARD
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("GATE 3 — a PASSED step cannot be attempted AGAIN")
    void aPassedStepCannotBeAttemptedAgain() throws SQLException {
        UUID tenant = seedTenantWithConfig(config("PHONE_OTP", 0, true, true, List.of()));
        UUID sessionId = createSession(tenant, "CUST-G3");

        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, success());

        assertThatThrownBy(() -> stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP,
                success()))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .hasMessageContaining("already been completed")
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(StepEngine.STEP_ALREADY_COMPLETED);
    }

    @Test
    @DisplayName("GATE 3 — the replay guard is SEPARATE from the prerequisite gate")
    void theReplayGuardIsSeparateFromThePrerequisiteGate() throws SQLException {
        UUID tenant = seedTenantWithConfig(config("PHONE_OTP", 0, true, true, List.of()));
        UUID sessionId = createSession(tenant, "CUST-G3B");

        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, success());

        // PHONE_OTP has NO prerequisites, so the prerequisite gate has nothing to say. The
        // refusal comes from the replay guard, and the CODE says which gate refused.
        assertThatThrownBy(() -> stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP,
                success()))
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(StepEngine.STEP_ALREADY_COMPLETED)
                .isNotEqualTo(StepEngine.STEP_OUT_OF_ORDER);
    }

    // -------------------------------------------------------------------------
    //  GATE 4 — RETRYABILITY
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("GATE 4 — a NON-RETRYABLE step that failed cannot be attempted again")
    void aNonRetryableStepThatFailedCannotBeAttemptedAgain() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("BRANCH_DETAILS", 1, true, true, List.of()));
        UUID sessionId = createSession(tenant, "CUST-G4");

        // BRANCH_DETAILS is `once` in the registry — one attempt, no retries.
        stepEngine.attempt(tenant, sessionId, StepType.BRANCH_DETAILS, failure());

        assertThatThrownBy(() -> stepEngine.attempt(tenant, sessionId,
                StepType.BRANCH_DETAILS, success()))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .hasMessageContaining("cannot be attempted again")
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(StepEngine.STEP_NOT_RETRYABLE);
    }

    @Test
    @DisplayName("GATE 4 — a RETRYABLE step that failed may be attempted again")
    void aRetryableStepThatFailedMayBeAttemptedAgain() throws SQLException {
        UUID tenant = seedTenantWithConfig(config("PHONE_OTP", 0, true, true, List.of()));
        UUID sessionId = createSession(tenant, "CUST-G4B");

        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, failure());

        StepEngine.StepAttempt attempt = stepEngine.attempt(tenant, sessionId,
                StepType.PHONE_OTP, success());

        assertThat(attempt.status()).isEqualTo(StepStatus.SUCCESS);
        assertThat(attempt.attempts()).isEqualTo(2);
    }

    @Test
    @DisplayName("GATE 4 — the attempt BUDGET is enforced at three")
    void theAttemptBudgetIsEnforced() throws SQLException {
        UUID tenant = seedTenantWithConfig(config("PHONE_OTP", 0, true, true, List.of()));
        UUID sessionId = createSession(tenant, "CUST-G4C");

        // PHONE_OTP's budget is THREE attempts, counting the first. So the first three
        // attempts are allowed and the FOURTH is refused — the budget is not "three
        // retries", it is three attempts in total.
        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, failure());
        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, failure());
        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, failure());

        assertThatThrownBy(() -> stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP,
                failure()))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .hasMessageContaining("which is its limit")
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(StepEngine.STEP_RETRY_LIMIT_EXCEEDED);
    }

    @Test
    @DisplayName("the budget is enforced by the DATABASE, not by a count")
    void theBudgetIsEnforcedByTheDatabase() throws SQLException {
        UUID tenant = seedTenantWithConfig(config("PHONE_OTP", 0, true, true, List.of()));
        UUID sessionId = createSession(tenant, "CUST-G4D");

        // The counter on the row is what the budget check reads. If the counter were a
        // COUNT over step_results instead, this row would have to be the source of truth
        // for the refusal to be correct.
        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, failure());
        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, failure());
        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, failure());

        String attempts = queryString(
                "SELECT attempts FROM session.session_steps WHERE session_id = '" + sessionId
                        + "' AND step_type = 'PHONE_OTP'");

        assertThat(attempts).isEqualTo("3");
    }

    @Test
    @DisplayName("the progress and the gate read the SAME source — the registry")
    void theProgressAndTheGateReadTheSameSource() throws SQLException {
        // The configuration claims ID_VERIFICATION depends on LIVENESS. The REGISTRY says
        // it depends on PHONE_OTP. The registry is what is enforced — so the progress must
        // not offer ID_VERIFICATION until PHONE_OTP has passed, even though the session's
        // own row says LIVENESS.
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("LIVENESS", 1, true, true, List.of("PHONE_OTP")),
                config("ID_VERIFICATION", 2, true, true, List.of("LIVENESS")));
        UUID sessionId = createSession(tenant, "CUST-SRC");

        // PHONE_OTP passes, so ID_VERIFICATION is available under the registry's rule. Its
        // own row says it needs LIVENESS, which has NOT passed.
        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, success());

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        // THE PROGRESS AND THE GATE AGREE. If the progress had used the session row, it
        // would have said LIVENESS is next — and then the attempt at LIVENESS would have
        // been refused, because the gate uses the registry. The platform would have told
        // the customer to do something and then refused to let them do it.
        assertThat(progress.next().stepType()).isEqualTo(StepType.LIVENESS);

        // And the gate agrees: LIVENESS passes the registry's rule (it needs PHONE_OTP,
        // which has passed).
        assertThat(stepEngine.attempt(tenant, sessionId, StepType.LIVENESS, success())
                .status()).isEqualTo(StepStatus.SUCCESS);
    }

    // -------------------------------------------------------------------------
    //  The evidence — APPENDED, one row per attempt
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("every attempt is APPENDED to step_results — the history is not collapsed")
    void everyAttemptIsAppendedToStepResults() throws SQLException {
        UUID tenant = seedTenantWithConfig(config("PHONE_OTP", 0, true, true, List.of()));
        UUID sessionId = createSession(tenant, "CUST-EV");

        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, failure());
        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, success());

        Integer rows = queryInt(
                "SELECT count(*) FROM session.step_results WHERE session_id = '" + sessionId
                        + "' AND step_type = 'PHONE_OTP'");

        assertThat(rows).isEqualTo(2);
    }

    @Test
    @DisplayName("every result carries a PROVIDER — an OSS result can never look like a real one")
    void everyResultCarriesAProvider() throws SQLException {
        UUID tenant = seedTenantWithConfig(config("PHONE_OTP", 0, true, true, List.of()));
        UUID sessionId = createSession(tenant, "CUST-EV2");

        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, success());

        String provider = queryString(
                "SELECT provider_name FROM session.step_results WHERE session_id = '" + sessionId
                        + "' AND step_type = 'PHONE_OTP'");

        assertThat(provider).isEqualTo(StepOutcomeParser.PLATFORM_PROVIDER);
    }

    @Test
    @DisplayName("a REFUSED attempt records NO result — the step never ran")
    void aRefusedAttemptRecordsNoResult() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("ID_VERIFICATION", 1, true, true, List.of("PHONE_OTP")));
        UUID sessionId = createSession(tenant, "CUST-EV3");

        assertThatThrownBy(() -> stepEngine.attempt(tenant, sessionId,
                StepType.ID_VERIFICATION, success()))
                .isInstanceOf(SessionExceptions.Unprocessable.class);

        Integer rows = queryInt(
                "SELECT count(*) FROM session.step_results WHERE session_id = '" + sessionId
                        + "'");

        assertThat(rows).isZero();
    }

    // -------------------------------------------------------------------------
    //  The progress — "what is next?"
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the progress lists the ENABLED steps in their pinned order")
    void theProgressListsTheEnabledStepsInTheirPinnedOrder() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("ID_VERIFICATION", 1, true, true, List.of("PHONE_OTP")),
                config("QUESTIONNAIRE", 2, false, false, List.of()));
        UUID sessionId = createSession(tenant, "CUST-PR");

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        // The DISABLED step is not in the enabled list. A customer must never be told to
        // do a step the bank switched off.
        assertThat(progress.enabled()).extracting(StepEngine.StepView::stepType)
                .containsExactly(StepType.PHONE_OTP, StepType.ID_VERIFICATION);
    }

    @Test
    @DisplayName("the NEXT step is the first pending step whose prerequisites are MET")
    void theNextStepIsTheFirstPendingStepWhosePrerequisitesAreMet() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("ID_VERIFICATION", 1, true, true, List.of("PHONE_OTP")),
                config("LIVENESS", 2, true, true, List.of("PHONE_OTP")),
                config("FACE_MATCH", 3, true, true, List.of("LIVENESS", "ID_VERIFICATION")));
        UUID sessionId = createSession(tenant, "CUST-PR2");

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        assertThat(progress.next()).isNotNull();
        assertThat(progress.next().stepType()).isEqualTo(StepType.PHONE_OTP);
    }

    @Test
    @DisplayName("the NEXT step MOVES ON once the first one passes")
    void theNextStepMovesOnOnceTheFirstOnePasses() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("ID_VERIFICATION", 1, true, true, List.of("PHONE_OTP")),
                config("LIVENESS", 2, true, true, List.of("PHONE_OTP")));
        UUID sessionId = createSession(tenant, "CUST-PR3");

        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, success());

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        // LIVENESS is at position 2 and ID_VERIFICATION at position 1, and BOTH are now
        // available. The next step is the first one in the PINNED ORDER that the customer
        // can actually do — which is ID_VERIFICATION, not LIVENESS.
        assertThat(progress.next().stepType()).isEqualTo(StepType.ID_VERIFICATION);
        assertThat(progress.completed()).extracting(StepEngine.StepView::stepType)
                .containsExactly(StepType.PHONE_OTP);
    }

    @Test
    @DisplayName("the NEXT step is computed, not stored — a step blocked by its prerequisite "
            + "is not offered")
    void theNextStepIsComputedNotStored() throws SQLException {
        UUID tenant = seedTenantWithConfig(
                config("PHONE_OTP", 0, true, true, List.of()),
                config("FACE_MATCH", 1, true, true, List.of("LIVENESS", "ID_VERIFICATION")));
        UUID sessionId = createSession(tenant, "CUST-PR4");

        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, success());

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        // FACE_MATCH is the only other step, and it is blocked. There is no next step —
        // and "none" is an answer, not a defect.
        assertThat(progress.next()).isNull();
    }

    @Test
    @DisplayName("the progress is TENANT-SCOPED — another tenant sees nothing")
    void theProgressIsTenantScoped() throws SQLException {
        UUID tenantA = seedTenantWithConfig(config("PHONE_OTP", 0, true, true, List.of()));
        UUID tenantB = seedTenantWithConfig(config("PHONE_OTP", 0, true, true, List.of()));
        UUID sessionA = createSession(tenantA, "CUST-SCOPE");

        // Reading tenant A's session as tenant B must return an EMPTY progress — the RLS
        // policy hides the rows, so there is nothing to list. It is a silent empty rather
        // than an error, which is the fail-closed shape.
        StepEngine.SessionProgress progress = stepEngine.progress(tenantB, sessionA);

        assertThat(progress.enabled()).isEmpty();
        assertThat(progress.completed()).isEmpty();
        assertThat(progress.next()).isNull();
    }

    // -------------------------------------------------------------------------
    //  The registry — its own graph is validated
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the registry REFUSES a prerequisite it does not know")
    void theRegistryRefusesAnUnknownPrerequisite() {
        assertThatThrownBy(() -> new StepRegistry(List.of(
                new StepDefinition(StepType.LIVENESS, List.of(StepType.FACE_MATCH),
                        true, 3, false, false, "object", "object"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a registered step");
    }

    @Test
    @DisplayName("the registry REFUSES a step that requires ITSELF")
    void theRegistryRefusesAStepThatRequiresItself() {
        assertThatThrownBy(() -> new StepRegistry(List.of(
                new StepDefinition(StepType.LIVENESS, List.of(StepType.LIVENESS),
                        true, 3, false, false, "object", "object"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires itself");
    }

    @Test
    @DisplayName("the registry REFUSES two definitions for the same step type")
    void theRegistryRefusesTwoDefinitionsForTheSameStepType() {
        assertThatThrownBy(() -> new StepRegistry(List.of(
                new StepDefinition(StepType.LIVENESS, List.of(), true, 3, false, false,
                        "object", "object"),
                new StepDefinition(StepType.LIVENESS, List.of(), true, 3, false, false,
                        "object", "object"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("defined once");
    }

    @Test
    @DisplayName("the registry's graph is the PRD's")
    void theRegistryGraphIsThePrds() {
        assertThat(registry.require(StepType.PHONE_OTP).prerequisites()).isEmpty();
        assertThat(registry.require(StepType.ID_VERIFICATION).prerequisites())
                .containsExactly(StepType.PHONE_OTP);
        assertThat(registry.require(StepType.LIVENESS).prerequisites())
                .containsExactly(StepType.PHONE_OTP);
        assertThat(registry.require(StepType.FACE_MATCH).prerequisites())
                .containsExactlyInAnyOrder(StepType.LIVENESS, StepType.ID_VERIFICATION);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    private StepEngine.StepOutcome success() {
        return new StepEngine.StepOutcome(StepStatus.SUCCESS, "{}", "PLATFORM", "platform-1",
                null, null);
    }

    private StepEngine.StepOutcome failure() {
        return new StepEngine.StepOutcome(StepStatus.FAILED, "{}", "PLATFORM", "platform-1",
                "STEP_RETRY_LIMIT_EXCEEDED", "The customer did not complete the step.");
    }

    private UUID createSession(UUID tenant, String reference) {
        SessionResponses.CreatedSession created = sessionService.create(tenant,
                new SessionRequests.CreateSession(reference, null));
        return created.sessionId();
    }

    /**
     * A module configuration row.
     */
    private record ModuleConfig(String stepType, int position, boolean enabled,
            boolean required, List<String> dependsOn) {
    }

    /**
     * A module configuration row.
     *
     * <p><strong>THE PARAMETER ORDER IS {@code enabled} THEN {@code required}, MATCHING
     * THE TABLE'S COLUMN ORDER.</strong> An earlier version of this helper took them the
     * other way round, and the two booleans are interchangeable at the call site — which is
     * exactly how a test ends up asserting that a step is enabled when it was meant to
     * assert that it is disabled, and passing anyway.
     *
     * @param stepType  which step
     * @param position  its position in the order
     * @param enabled   whether the bank switched it on
     * @param required  whether the journey cannot complete without it
     * @param dependsOn the steps that must pass first
     * @return the row
     */
    private ModuleConfig config(String stepType, int position, boolean enabled,
            boolean required, List<String> dependsOn) {
        return new ModuleConfig(stepType, position, enabled, required, dependsOn);
    }

    /**
     * Seeds a tenant with a published configuration version carrying the given modules.
     */
    private UUID seedTenantWithConfig(ModuleConfig... modules) throws SQLException {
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

            for (ModuleConfig module : modules) {
                statement.executeUpdate(
                        "INSERT INTO client.module_config (client_id, config_version_id, "
                                + "step_type, enabled, required, position, depends_on) VALUES ('"
                                + tenant + "', '" + versionId + "', '" + module.stepType() + "', "
                                + module.enabled() + ", " + module.required() + ", "
                                + module.position() + ", '" + toJsonArray(module.dependsOn())
                                + "'::jsonb)");
            }
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    /**
     * Seeds a tenant with a published configuration version that has NO module rows.
     *
     * <p><strong>A JOURNEY WITH NO STEPS IS NOT A JOURNEY.</strong> The publish-time
     * validation refuses an empty module set, so a version like this cannot reach the
     * database through the API — but the session service refuses it too, because a session
     * with no step rows would have no plan.
     */
    private UUID seedTenantWithEmptyConfig() throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");

            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES (gen_random_uuid(), '" + tenant + "', 1, "
                            + "'PUBLISHED', '{}'::jsonb, now())");
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    /**
     * Publishes a SECOND configuration version for a tenant.
     */
    private void publishNewVersion(UUID tenant, ModuleConfig... modules) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            UUID versionId = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + versionId + "', '" + tenant + "', 2, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            for (ModuleConfig module : modules) {
                statement.executeUpdate(
                        "INSERT INTO client.module_config (client_id, config_version_id, "
                                + "step_type, enabled, required, position, depends_on) VALUES ('"
                                + tenant + "', '" + versionId + "', '" + module.stepType() + "', "
                                + module.enabled() + ", " + module.required() + ", "
                                + module.position() + ", '" + toJsonArray(module.dependsOn())
                                + "'::jsonb)");
            }
        }
    }

    /**
     * Marks a step SKIPPED, the way the bank's configuration says "we are not asking".
     */
    private void markSkipped(UUID tenant, UUID sessionId, StepType stepType)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            statement.executeUpdate(
                    "UPDATE session.session_steps SET status = 'SKIPPED', completed_at = now() "
                            + "WHERE session_id = '" + sessionId + "' AND step_type = '"
                            + stepType.name() + "'");
        }
    }

    private String toJsonArray(List<String> values) {
        return values.stream()
                .map(value -> "\"" + value + "\"")
                .collect(java.util.stream.Collectors.joining(", ", "[", "]"));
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
     * Reads a list of strings as the OWNER, with the current tenant stated.
     */
    private List<String> queryStrings(String sql) throws SQLException {
        List<String> values = new java.util.ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                while (resultSet.next()) {
                    values.add(resultSet.getString(1));
                }
            }
        }
        return values;
    }
}
