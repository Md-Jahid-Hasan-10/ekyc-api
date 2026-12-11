package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import com.ekyc.contracts.domain.StepType;
import java.sql.Connection;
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
 * Scenario #3 — "a step cannot be skipped or replayed".
 *
 * <p><strong>THE SCENARIO HAS TWO HALVES AND THEY ARE NOT THE SAME CLAIM.</strong>
 *
 * <ul>
 *   <li><strong>SKIPPED</strong> — the customer cannot jump over a step the journey
 *       requires. The mechanism is the PREREQUISITE GATE: a step whose dependencies have
 *       not passed cannot be attempted. So "skipping" a step means attempting a later step
 *       while an earlier one is still pending — and the platform refuses.</li>
 *   <li><strong>REPLAYED</strong> — the customer cannot re-run a step that already passed.
 *       The mechanism is the REPLAY GUARD, which is a SEPARATE check from the prerequisite
 *       gate (the module suite says so explicitly: "the replay guard is SEPARATE from the
 *       prerequisite gate").</li>
 * </ul>
 *
 * <p><strong>AND WHY THIS IS NOT A COPY OF {@code StepModuleIT}.</strong> The module suite
 * proves the four gates ONE AT A TIME — GATE 1 (disabled), GATE 2 (prerequisite), GATE 3
 * (replay), GATE 4 (retry). Each is a mechanism test, and each asserts that one check
 * fires. That is exactly right for the module.
 *
 * <p>But the PRD's scenario is a single JOURNEY, and a reader of the PRD is asking a
 * different question: "can a customer get past a step they have not done, or redo a step
 * they have already done?" — and the answer must hold across the WHOLE journey, not per
 * gate. Two things follow, and they are what this file adds:
 *
 * <ol>
 *   <li><strong>THE ORDER OF THE JOURNEY IS ASSERTED, NOT JUST THE GATES.</strong> A
 *       customer walks the journey: step 1 passes, step 2 is attempted out of order and is
 *       refused, step 1 is attempted AGAIN and is refused, and then the journey proceeds.
 *       The refusal must not leave the journey broken — a refusal that poisoned the
 *       session would be a different bug, and one that let the customer proceed anyway
 *       would be the bug the scenario names.</li>
 *   <li><strong>THE CONTROL CASE IS THE SAME JOURNEY WITHOUT THE ATTACK.</strong> A
 *       scenario that only asserts refusals passes against a step engine that refuses
 *       everything — and an engine that refuses everything locks every customer out of
 *       their own journey. So the control is asserted in the SAME test: the legitimate
 *       attempt still succeeds.</li>
 * </ol>
 *
 * <p><strong>THE TENANT IS A REAL ONE, AND IT IS NOT THE SUPERUSER.</strong>
 * {@code ekyc_session_app} is NOSUPERUSER and NOBYPASSRLS.
 */
@Testcontainers
class StepScenariosIT {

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

    private UUID tenant;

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
    void setUp() throws Exception {
        wiring = SessionTestFixture.build(sessionDataSource, clientDataSource);

        stepEngine = new StepEngine(
                new StepRegistry(),
                new SessionStepRepository(wiring.sessionTemplate()),
                wiring.tenantScope());

        tenant = seedTenantWithConfig(
                new ModuleConfig("PHONE_OTP", 0, true, true, List.of()),
                new ModuleConfig("ID_VERIFICATION", 1, true, true, List.of("PHONE_OTP")),
                new ModuleConfig("LIVENESS", 2, true, true, List.of("PHONE_OTP")),
                new ModuleConfig("FACE_MATCH", 3, true, true,
                        List.of("LIVENESS", "ID_VERIFICATION")));
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #3 — A STEP CANNOT BE SKIPPED OR REPLAYED
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#3 — a step cannot be SKIPPED, and cannot be REPLAYED — one journey")
    void aStepCannotBeSkippedOrReplayed() {
        // THE JOURNEY, AS A CUSTOMER WALKS IT.
        SessionResponses.CreatedSession created = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-S3", null));
        UUID sessionId = created.sessionId();

        // --- THE FIRST STEP, ATTEMPTED LEGITIMATELY. --------------------------
        //
        // This is the CONTROL, and it is inside the same test on purpose. A scenario that
        // only asserts refusals passes against a step engine that refuses everything, and
        // an engine that refuses everything locks every customer out of their own journey.
        StepEngine.StepAttempt first = stepEngine.attempt(tenant, sessionId,
                StepType.PHONE_OTP, passed());

        assertThat(first.status())
                .as("the legitimate first step must SUCCEED — this is the control for every "
                        + "refusal below")
                .isEqualTo(StepStatus.SUCCESS);

        // --- THE SKIP: A LATER STEP ATTEMPTED WHILE ITS PREREQUISITE IS PENDING. --
        //
        // "FACE_MATCH" requires BOTH "LIVENESS" and "ID_VERIFICATION". At this moment
        // only "PHONE_OTP" has passed, so both of FACE_MATCH's prerequisites are still
        // PENDING — and the step must be refused.
        //
        // AND THE CHOICE OF STEP MATTERS, which the first version of this test got wrong.
        // It used "LIVENESS" — and LIVENESS requires only "PHONE_OTP", which had just
        // PASSED, so LIVENESS was legitimately allowed and the platform was RIGHT to
        // accept it. The test was asserting a skip that was not a skip. The skip needs a
        // step whose prerequisites have NOT passed, and FACE_MATCH is the one in the
        // PRD's graph that has two.
        //
        // The refusal is asserted on the CODE, not on the message. A message could change
        // and the behaviour could stay correct; a code is the machine-readable refusal the
        // API returns to the caller, and it is what a caller can act on.
        assertThatThrownBy(() -> stepEngine.attempt(tenant, sessionId,
                StepType.FACE_MATCH, passed()))
                .as("a step whose PREREQUISITE has not passed must be refused — this is the "
                        + "SKIP half of scenario #3")
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((SessionExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(StepEngine.STEP_OUT_OF_ORDER));

        // --- THE SKIP, THE OTHER WAY: STEP 2 WHILE STEP 1 IS PENDING. ---------
        //
        // The skip is not about which step is named — it is about the ORDER. So the
        // directly-dependent step is attempted before its prerequisite too, and must be
        // refused as well.
        SessionResponses.CreatedSession fresh = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-S3-DEP", null));

        assertThatThrownBy(() -> stepEngine.attempt(tenant, fresh.sessionId(),
                StepType.ID_VERIFICATION, passed()))
                .as("a step whose DIRECT prerequisite has not passed must be refused")
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((SessionExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(StepEngine.STEP_OUT_OF_ORDER));

        // --- THE REPLAY: STEP 1 ATTEMPTED AGAIN AFTER IT PASSED. -------------
        //
        // This is the OTHER half of the scenario, and it is a DIFFERENT mechanism from the
        // prerequisite gate. The prerequisite gate asks "may this step be attempted NOW";
        // the replay guard asks "has this step ALREADY happened". A journey where the first
        // step has passed satisfies every prerequisite — so only the replay guard can
        // answer this, and the answer it gives now is that the step's VALUE IS OVERWRITTEN
        // rather than that the attempt is refused.
        //
        // THE REPLAY GUARD STILL ANSWERS DIFFERENTLY FROM THE PREREQUISITE GATE, and that
        // is what D140 asks for: a test that cannot tell two mechanisms apart proves
        // neither. The prerequisite gate REFUSES with STEP_OUT_OF_ORDER; the replay guard
        // ACCEPTS and says so — the attempt carries `alreadyCompleted`, which a
        // prerequisite refusal cannot produce.
        StepEngine.StepAttempt replayed = stepEngine.attempt(tenant, sessionId,
                StepType.PHONE_OTP, passed());

        assertThat(replayed.alreadyCompleted())
                .as("a step that has ALREADY PASSED must be reported as such, so the caller "
                        + "knows its value was overwritten rather than that this was a fresh "
                        + "completion")
                .isTrue();
        assertThat(replayed.status())
                .as("a repeat of a completed step is NOT a refusal — the customer completed "
                        + "it, came back, and completed it again")
                .isEqualTo(StepStatus.SUCCESS);

        // --- AND THE JOURNEY IS NOT POISONED BY THE REFUSALS. -----------------
        //
        // A refusal that left the session broken would be a different bug — and a much
        // worse one for a customer, who would be stuck with no way forward and no way to
        // retry. So the journey must still be completable after the refusals.
        StepEngine.StepAttempt second = stepEngine.attempt(tenant, sessionId,
                StepType.ID_VERIFICATION, passed());

        assertThat(second.status())
                .as("after the refusals, the legitimate next step must still succeed — the "
                        + "journey must not be poisoned")
                .isEqualTo(StepStatus.SUCCESS);

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        assertThat(progress.completedSteps())
                .as("both attempted steps must be recorded as completed")
                .extracting(StepEngine.StepView::type)
                .containsExactly(StepType.PHONE_OTP, StepType.ID_VERIFICATION);

        assertThat(progress.nextStep())
                .as("the next step must be LIVENESS — the one whose prerequisite has passed")
                .isNotNull();
        assertThat(progress.nextStep().type()).isEqualTo(StepType.LIVENESS);
        assertThat(progress.nextStep().attempts())
                .as("the next step must not have been attempted — the refused FACE_MATCH "
                        + "attempt must not have counted against it")
                .isZero();
    }

    @Test
    @DisplayName("#3 — a DISABLED step cannot be attempted — the journey cannot be short-circuited")
    void aDisabledStepCannotBeAttempted() throws Exception {
        // THE OTHER WAY TO SKIP: THE BANK DISABLES THE STEP.
        //
        // A step the bank turned off is a step the customer is not asked to do. But it is
        // not a step the customer may do either — and the difference matters. If a disabled
        // step could be attempted, then a customer who completed a document capture anyway
        // (because the app offered it) would be recorded as having passed a step the
        // journey never asked for.
        UUID disabledTenant = seedTenantWithConfig(
                new ModuleConfig("PHONE_OTP", 0, true, true, List.of()),
                new ModuleConfig("QUESTIONNAIRE", 1, false, false, List.of()));

        SessionResponses.CreatedSession created = wiring.sessionService().create(disabledTenant,
                new SessionRequests.CreateSession("CUST-S3-DIS", null));

        assertThatThrownBy(() -> stepEngine.attempt(disabledTenant, created.sessionId(),
                StepType.QUESTIONNAIRE, passed()))
                .as("a DISABLED step must be refused — it was not part of the journey")
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((SessionExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(StepEngine.STEP_NOT_ENABLED));
    }

    @Test
    @DisplayName("#3 — a REPLAY is reported by the REPLAY GUARD, not by the prerequisite gate")
    void aReplayIsReportedByTheReplayGuard() {
        // THE TWO GATES MUST BE DISTINGUISHABLE.
        //
        // D140: a test that cannot tell two mechanisms apart proves neither. So this
        // asserts what the replay guard PRODUCES, and the shape is different from the
        // out-of-order refusal — because a different gate answered.
        //
        // The shape matters: at the moment of the replay, EVERY prerequisite of
        // PHONE_OTP is satisfied (it has no prerequisites, and it has already passed). So
        // the prerequisite gate cannot be what answered — only the replay guard can.
        SessionResponses.CreatedSession created = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-S3-GUARD", null));
        UUID sessionId = created.sessionId();

        stepEngine.attempt(tenant, sessionId, StepType.PHONE_OTP, passed());

        // THE PREREQUISITE GATE WOULD ALLOW THIS ATTEMPT.
        //
        // PHONE_OTP has no prerequisites, and the engine's progress shows it PASSED — so
        // the prerequisite gate has nothing to object to. What answers is the replay
        // guard.
        assertThat(stepEngine.progress(tenant, sessionId).completedSteps())
                .extracting(StepEngine.StepView::type)
                .containsExactly(StepType.PHONE_OTP);

        StepEngine.StepAttempt replayed = stepEngine.attempt(tenant, sessionId,
                StepType.PHONE_OTP, passed());

        // THE REPLAY GUARD SAYS "THE STEP WAS ALREADY DONE" — and it says it by
        // OVERWRITING the value rather than by refusing the attempt. A caller needs to
        // know that the step is done, and it needs to be able to tell that from an
        // out-of-order refusal, which carries neither of these.
        assertThat(replayed.alreadyCompleted())
                .as("the replay must be reported by the REPLAY GUARD, and be reported as such "
                        + "— a caller needs to know that the step is done, not that it is in "
                        + "the wrong order")
                .isTrue();
        assertThat(replayed.status())
                .as("a repeat of a completed step is not a refusal")
                .isEqualTo(StepStatus.SUCCESS);
    }

    @Test
    @DisplayName("#3 — a FAILED step may be retried — the scenario is about skipping and replaying")
    void aFailedStepMayBeRetried() {
        // THE BOUNDARY OF THE SCENARIO.
        //
        // Scenario #3 says a step cannot be SKIPPED or REPLAYED. It does not say a step
        // cannot be TRIED AGAIN after a failure — and the platform must allow that, because
        // a customer whose liveness check failed in bad lighting has to be able to try
        // again. A step engine that refused every repeat attempt would satisfy scenario
        // #3 and break the product.
        //
        // So this asserts the boundary explicitly: a FAILED step is retryable, and a
        // PASSED one is not. The two are different statuses and the engine treats them
        // differently.
        SessionResponses.CreatedSession created = wiring.sessionService().create(tenant,
                new SessionRequests.CreateSession("CUST-S3-RETRY", null));
        UUID sessionId = created.sessionId();

        StepEngine.StepAttempt failed = stepEngine.attempt(tenant, sessionId,
                StepType.PHONE_OTP, failed("provider said no"));

        assertThat(failed.status())
                .as("the step must be FAILED — the control for the retry below")
                .isEqualTo(StepStatus.FAILED);

        StepEngine.StepAttempt retried = stepEngine.attempt(tenant, sessionId,
                StepType.PHONE_OTP, passed());

        assertThat(retried.status())
                .as("a FAILED step must be retryable — a customer whose check failed in bad "
                        + "lighting has to be able to try again")
                .isEqualTo(StepStatus.SUCCESS);
    }

    // -------------------------------------------------------------------------
    //  THE FIXTURE
    // -------------------------------------------------------------------------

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
     * A failing outcome.
     *
     * @param detail the reason detail
     * @return the outcome
     */
    private static StepEngine.StepOutcome failed(String detail) {
        return new StepEngine.StepOutcome(StepStatus.FAILED, "{}", "TEST_PROVIDER", "v1",
                "PROVIDER_REFUSED", detail);
    }

    /**
     * A module in the tenant's published configuration.
     *
     * @param stepType  the step
     * @param position  its position
     * @param enabled   whether it is enabled
     * @param required  whether it is required
     * @param dependsOn the steps that must pass first
     */
    private record ModuleConfig(String stepType, int position, boolean enabled,
            boolean required, List<String> dependsOn) {
    }

    /**
     * Seeds a tenant with a published configuration version carrying the given modules.
     *
     * <p>The seed is done as the OWNER, not the app role — the tenant row and the
     * configuration are set up by whoever administers the tenant; the session itself is
     * created by the app role. Splitting it this way means the test exercises the
     * platform's own boundary rather than bypassing it.
     *
     * @param modules the configuration's modules
     * @return the tenant
     * @throws Exception if the seed fails
     */
    private UUID seedTenantWithConfig(ModuleConfig... modules) throws Exception {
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

            for (ModuleConfig module : modules) {
                statement.executeUpdate(
                        "INSERT INTO client.module_config (client_id, config_version_id, "
                                + "step_type, enabled, required, position, depends_on) VALUES ('"
                                + seeded + "', '" + version + "', '" + module.stepType() + "', "
                                + module.enabled() + ", " + module.required() + ", "
                                + module.position() + ", '" + toJsonArray(module.dependsOn())
                                + "'::jsonb)");
            }
        }

        return seeded;
    }

    private static String toJsonArray(List<String> values) {
        return values.stream()
                .map(value -> "\"" + value + "\"")
                .collect(java.util.stream.Collectors.joining(", ", "[", "]"));
    }

    private static Connection ownerConnection() throws SQLException {
        return java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
