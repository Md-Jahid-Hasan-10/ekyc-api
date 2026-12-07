package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.record.KycRecord;
import com.ekyc.api.record.RecordRepository;
import com.ekyc.api.record.RecordTenantScope;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import com.ekyc.api.session.step.StepEngine;
import com.ekyc.api.session.step.StepEngine.StepOutcome;
import com.ekyc.api.session.step.StepRegistry;
import com.ekyc.api.session.step.StepStatus;
import com.ekyc.api.session.step.SessionStepRepository;
import com.ekyc.contracts.domain.StepType;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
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
 * Scenarios #9 and #10 — the session's terminal status, PRODUCED BY PRODUCTION CODE and
 * read back through the bank's merged view.
 *
 * <p><strong>WHY THIS FILE EXISTS, AND WHY IT IS NOT A DUPLICATE OF
 * {@code RecordViewIT}.</strong>
 *
 * <p>{@code RecordViewIT} proves the merged view PROJECTS a FAILED or ABANDONED record
 * correctly — but it writes those fixtures as the DB OWNER, by hand. It proves the read
 * projection. It does not prove that anything in the platform ever PRODUCES those
 * states.
 *
 * <p><strong>AND NOTHING DID.</strong> That was the finding:
 *
 * <ul>
 *   <li>{@code UniquenessRepository.insertSession} hardcoded {@code 'IN_PROGRESS'}, so
 *       {@code ABANDONED} was READ by the uniqueness rule and never WRITTEN by anything.
 *       The property class's own javadoc admitted it: "nothing in the codebase sets
 *       ABANDONED today — would be a column with no writer".</li>
 *   <li>{@code StepEngine} wrote only {@code session_steps} and {@code step_results}. It
 *       never touched {@code session.kyc_sessions} at all, so a step that failed
 *       definitively left the journey reading IN_PROGRESS.</li>
 *   <li>{@code session.kyc_sessions} had NO {@code failed_at_step} column, and the view
 *       projected the APPLICATION's value only. So a pre-review FAILED session — which
 *       by definition has no application — produced a bank-visible record with
 *       {@code failedAtStep = NULL}.</li>
 * </ul>
 *
 * <p><strong>THE BANK WAS TOLD THE CUSTOMER FAILED BUT NOT WHY.</strong> PRD §24.7
 * scenario #9 requires "a bank-visible FAILED record with {@code failedAtStep}". That
 * requirement was not met. This file is what proves it is now.
 *
 * <p><strong>THE WRITES GO THROUGH PRODUCTION CODE. THAT IS THE WHOLE POINT.</strong> The
 * FAILED status is produced by {@link StepEngine}; the ABANDONED status is produced by
 * the abandonment sweep. The assertions then read the MERGED VIEW through the
 * {@code ekyc_record_view} role — the same role the bank reads through.
 *
 * <p><strong>AND EVERY MECHANISM IS PROVEN BY REMOVING IT.</strong> Decision D110. The
 * breaks this file was put through are listed on each test.
 */
@Testcontainers
class TerminalStatusScenariosIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String SESSION_ROLE = "ekyc_session_app";

    private static final String SESSION_ROLE_PASSWORD = "ekyc_local_dev";

    private static final String CLIENT_ROLE = "ekyc_client_app";

    private static final String CLIENT_ROLE_PASSWORD = "ekyc_local_dev";

    private static final String RECORD_ROLE = "ekyc_record_view";

    private static final String RECORD_ROLE_PASSWORD = "ekyc_local_dev";

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private static RecordRepository recordRepository;

    private static RecordTenantScope recordScope;

    private SessionTestFixture.Wiring wiring;

    private StepEngine stepEngine;

    private UUID tenant;

    @BeforeAll
    static void wire() {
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

        Map<String, Flyway> flyways =
                new FlywayFactory().schemaFlyways(ownerDataSources, properties);

        // BOTH SCHEMAS ARE MIGRATED, AND THE ORDER IS THE DECLARED ORDER.
        //
        // The merged view joins `session.kyc_sessions` with `workflow.kyc_applications`,
        // and Postgres resolves a view's references when the view is CREATED — so the
        // record location has to migrate LAST. `RecordViewIT` documents this at lines
        // 119-132, and this file follows the same ordering rather than inventing one.
        for (String schema : properties.resolvedMigratedSchemas()) {
            flyways.get(schema).migrate();
        }

        flyways.get(SchemaDataSourceProperties.RECORD_MIGRATION_LOCATION).migrate();

        // THE APP ROLES.
        SchemaDataSourceProperties appProperties = new SchemaDataSourceProperties();
        appProperties.setUrl(POSTGRES.getJdbcUrl());
        appProperties.setOwnerUsername(SESSION_ROLE);
        appProperties.setOwnerPassword(SESSION_ROLE_PASSWORD);
        appProperties.setOwnerUsernames(Map.of(
                "session", SESSION_ROLE,
                "client", CLIENT_ROLE));
        appProperties.setOwnerPasswords(Map.of(
                "session", SESSION_ROLE_PASSWORD,
                "client", CLIENT_ROLE_PASSWORD));

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(appProperties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");

        // THE RECORD ROLE — THE BANK'S OWN POOL.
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

        JdbcTemplate recordTemplate = new JdbcTemplate(recordDataSources.get("record"));

        recordRepository = new RecordRepository(recordTemplate);
        recordScope = new RecordTenantScope(recordTemplate, gatewayProperties());
    }

    private static com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        var properties = new com.ekyc.api.gateway.GatewayProperties();
        properties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return properties;
    }

    @BeforeEach
    void setUp() throws Exception {
        wiring = SessionTestFixture.build(sessionDataSource, clientDataSource);
        tenant = seedTenant();

        // THE STEP ENGINE, WIRED WITH THE TERMINAL-STATUS SERVICE.
        //
        // The terminal-status service is the collaborator that marks the session FAILED
        // when a step fails definitively. It is passed here, in the production wiring, so
        // this test exercises the same shape the application uses.
        stepEngine = new StepEngine(
                new StepRegistry(),
                new SessionStepRepository(wiring.sessionTemplate()),
                wiring.tenantScope(),
                null,
                wiring.terminalStatusService());
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #9 — A FAILED PRE-REVIEW STEP PRODUCES A BANK-VISIBLE FAILED RECORD
    //  WITH failedAtStep
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#9 — a failed pre-review step produces a FAILED record with failedAtStep")
    void aFailedPreReviewStepProducesABankVisibleFailedRecordWithFailedAtStep() {
        // THE JOURNEY.
        SessionResponses.CreatedSession session = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S9", null));

        // THE FAILURE — THROUGH PRODUCTION CODE.
        //
        // `BRANCH_DETAILS` is the one step the registry declares `retryable=false,
        // maxAttempts=1`, so failing it once is DEFINITIVE: the step cannot be attempted
        // again, so the journey is over.
        //
        // The point of the whole file is this line: the failure is produced by
        // `StepEngine`, not by a hand-written UPDATE.
        stepEngine.attempt(tenant, session.sessionId(), StepType.BRANCH_DETAILS,
                failedOutcome("BRANCH_DETAILS"));

        // THE SESSION ROW SAYS FAILED, AND SAYS WHICH STEP.
        //
        // Read as the tenant, inside the scope — the same way production reads it.
        var terminal = wiring.tenantScope().inScope(tenant,
                () -> wiring.terminalStatusService()
                        .findTerminalState(tenant, session.sessionId()));

        assertThat(terminal)
                .as("SCENARIO #9 FAILED: the session row must say FAILED")
                .isPresent();
        assertThat(terminal.get().status())
                .as("SCENARIO #9 FAILED: a definitively failed step must end the journey")
                .isEqualTo("FAILED");
        assertThat(terminal.get().failedAtStep())
                .as("SCENARIO #9 FAILED: the session must record WHICH step failed")
                .isEqualTo("BRANCH_DETAILS");

        // AND THE BANK SEES IT.
        KycRecord record = readRecord(session.sessionId());

        assertThat(record)
                .as("SCENARIO #9 FAILED: the bank must see the failed attempt at all")
                .isNotNull();
        assertThat(record.status())
                .as("SCENARIO #9 FAILED: the bank's record must say FAILED")
                .isEqualTo(com.ekyc.api.workflow.model.KycApplication.Status.FAILED);
        assertThat(record.failedAtStep())
                .as("SCENARIO #9 FAILED: the bank's record must carry `failedAtStep` — a "
                        + "FAILED record with a NULL failedAtStep tells the bank the "
                        + "customer failed but not why")
                .isEqualTo("BRANCH_DETAILS");
        assertThat(record.applicationId())
                .as("a pre-review failure has NO application — that is what makes this "
                        + "the interesting case")
                .isNull();

        // D110 BREAKS THIS TEST MUST SURVIVE — and go red without:
        //   * the `markFailed` UPDATE        -> the session stays IN_PROGRESS
        //   * the view's COALESCE fallback   -> failedAtStep is NULL
        //   * `security_invoker = true`      -> a cross-tenant read leaks
    }

    @Test
    @DisplayName("#9 — a retryable step that fails ONCE does NOT end the journey")
    void aRetryableStepThatFailsOnceDoesNotEndTheJourney() {
        // THE D140 CONTROL, AND IT MATTERS MORE THAN IT LOOKS.
        //
        // Every step in the registry is `retryable=true, maxAttempts=3` EXCEPT
        // `BRANCH_DETAILS`. So `PHONE_OTP` failing once leaves TWO attempts — the customer
        // may well pass it next time.
        //
        // A rule that marked the session FAILED on ANY failure would end a journey that is
        // still live, and the bank would read "FAILED" for a customer who is about to
        // succeed. This test is the shape where only the "DEFINITIVELY failed" rule can
        // fire — and it is the control that proves the previous test is testing what it
        // claims to.
        SessionResponses.CreatedSession session = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S9-RETRY", null));

        stepEngine.attempt(tenant, session.sessionId(), StepType.PHONE_OTP,
                failedOutcome("PHONE_OTP"));

        var terminal = wiring.tenantScope().inScope(tenant,
                () -> wiring.terminalStatusService()
                        .findTerminalState(tenant, session.sessionId()));

        assertThat(terminal).isPresent();
        assertThat(terminal.get().status())
                .as("SCENARIO #9 FAILED: a retryable step that failed ONCE must NOT end the "
                        + "journey — the customer has two attempts left")
                .isEqualTo("IN_PROGRESS");
        assertThat(terminal.get().failedAtStep())
                .as("a session that has not ended has no failed step")
                .isNull();
    }

    @Test
    @DisplayName("#9 — exhausting a retryable step's budget DOES end the journey")
    void exhaustingARetryableStepsBudgetEndsTheJourney() {
        // THE OTHER BRANCH OF "DEFINITIVELY FAILED".
        //
        // `PHONE_OTP` is retryable with three attempts. The session must NOT be FAILED
        // after one or two failures, and MUST be FAILED after the third — and the third
        // attempt must be the one that writes it.
        SessionResponses.CreatedSession session = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S9-EXHAUST", null));

        // TWO FAILURES. The journey is still live.
        stepEngine.attempt(tenant, session.sessionId(), StepType.PHONE_OTP,
                failedOutcome("PHONE_OTP"));
        stepEngine.attempt(tenant, session.sessionId(), StepType.PHONE_OTP,
                failedOutcome("PHONE_OTP"));

        var afterTwo = wiring.tenantScope().inScope(tenant,
                () -> wiring.terminalStatusService()
                        .findTerminalState(tenant, session.sessionId()));

        assertThat(afterTwo.get().status())
                .as("SCENARIO #9 FAILED: after two of three attempts the journey is still live")
                .isEqualTo("IN_PROGRESS");

        // THE THIRD FAILURE. The budget is spent.
        stepEngine.attempt(tenant, session.sessionId(), StepType.PHONE_OTP,
                failedOutcome("PHONE_OTP"));

        var afterThree = wiring.tenantScope().inScope(tenant,
                () -> wiring.terminalStatusService()
                        .findTerminalState(tenant, session.sessionId()));

        assertThat(afterThree.get().status())
                .as("SCENARIO #9 FAILED: the third failure spends the budget, so the journey "
                        + "is over")
                .isEqualTo("FAILED");
        assertThat(afterThree.get().failedAtStep())
                .as("SCENARIO #9 FAILED: the bank must be told which step exhausted the budget")
                .isEqualTo("PHONE_OTP");

        KycRecord record = readRecord(session.sessionId());

        assertThat(record.failedAtStep())
                .as("SCENARIO #9 FAILED: the bank's record must carry the failed step")
                .isEqualTo("PHONE_OTP");
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #10 — AN ABANDONED SESSION PRODUCES A BANK-VISIBLE ABANDONED RECORD
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#10 — an expired session is swept to ABANDONED and the bank sees it")
    void anExpiredSessionIsSweptToAbandonedAndTheBankSeesIt() throws Exception {
        // THE SESSION, AND THEN TIME PASSES.
        SessionResponses.CreatedSession session = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S10", null));

        expireSession(session.sessionId());

        // THE SWEEP, CALLED DIRECTLY.
        //
        // Not through the scheduler — a test that waits for a timer is a test that either
        // takes a minute or is flaky. The sweep's LOGIC is what is under test, and the
        // scheduler is a thin caller over it.
        int abandoned = wiring.terminalStatusService()
                .abandonExpiredSessions(Instant.now(), 100);

        assertThat(abandoned)
                .as("SCENARIO #10 FAILED: the sweep must abandon the expired session")
                .isEqualTo(1);

        // THE SESSION ROW SAYS ABANDONED.
        var terminal = wiring.tenantScope().inScope(tenant,
                () -> wiring.terminalStatusService()
                        .findTerminalState(tenant, session.sessionId()));

        assertThat(terminal.get().status())
                .as("SCENARIO #10 FAILED: an expired session must be ABANDONED")
                .isEqualTo("ABANDONED");
        assertThat(terminal.get().failedAtStep())
                .as("an abandoned session has NO failed step — the customer stopped, nothing "
                        + "was decided")
                .isNull();

        // AND THE BANK SEES IT.
        KycRecord record = readRecord(session.sessionId());

        assertThat(record)
                .as("SCENARIO #10 FAILED: the bank must see the abandoned attempt")
                .isNotNull();
        assertThat(record.status())
                .as("SCENARIO #10 FAILED: the bank's record must say ABANDONED")
                .isEqualTo(com.ekyc.api.workflow.model.KycApplication.Status.ABANDONED);
        assertThat(record.applicationId())
                .as("an abandoned attempt never reached submission, so it has no application")
                .isNull();

        // D110 BREAKS THIS TEST MUST SURVIVE:
        //   * the sweep's expired predicate   -> nothing is swept
        //   * the sweep function              -> the UPDATE matches zero rows
    }

    @Test
    @DisplayName("#10 — the sweep does NOT abandon a session that has not expired")
    void theSweepDoesNotAbandonALiveSession() {
        // THE CONTROL.
        //
        // A sweep that abandoned EVERYTHING would satisfy the test above and be useless.
        // A live session is a journey in progress, and it must stay IN_PROGRESS.
        SessionResponses.CreatedSession session = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S10-LIVE", null));

        int abandoned = wiring.terminalStatusService()
                .abandonExpiredSessions(Instant.now(), 100);

        assertThat(abandoned)
                .as("SCENARIO #10 FAILED: a live session must not be swept")
                .isEqualTo(0);

        var terminal = wiring.tenantScope().inScope(tenant,
                () -> wiring.terminalStatusService()
                        .findTerminalState(tenant, session.sessionId()));

        assertThat(terminal.get().status())
                .as("SCENARIO #10 FAILED: a live session must stay IN_PROGRESS")
                .isEqualTo("IN_PROGRESS");
    }

    @Test
    @DisplayName("#10 — the abandoned customer's resume link STILL works")
    void theAbandonedCustomersResumeLinkStillWorks() throws Exception {
        // THE REGRESSION THIS WHOLE TASK HAD TO AVOID.
        //
        // PRD §5.5: "The customer may abandon at any point. They can return later and
        // resume."
        //
        // The resume link exists PRECISELY for the customer who walked away. So if the
        // sweep marks a session ABANDONED and the resume path then refuses to redeem it,
        // the platform has broken a live PRD promise — and it would have broken it for
        // EVERY abandoned customer.
        //
        // Before this task, the resume path required `status = 'IN_PROGRESS'` and nothing
        // ever wrote ABANDONED, so the bug was invisible. Writing ABANDONED made it real.
        SessionResponses.CreatedSession session = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S10-RESUME", null));

        // THE RESUME LINK, ISSUED BEFORE THE ABANDONMENT.
        //
        // `resumePathFor` writes a resume TOKEN, and the table carries a default-deny
        // RLS policy — so the call has to happen inside the tenant scope, exactly as
        // the uniqueness rule does it when it refuses a creation. Issuing it outside
        // the scope fails with "new row violates row-level security policy", which is
        // the database doing its job and the test doing it wrong.
        //
        // THE TOKEN IS TAKEN FROM THE RECORD, NOT PARSED OUT OF THE URL. The URL is
        // `/resume/{sessionId}?token={token}` — the token is a QUERY PARAMETER, not
        // the last path segment — and the record carries it in the clear alongside the
        // URL precisely so that a caller does not have to parse it.
        var resumeLink = wiring.tenantScope().inScope(tenant,
                () -> wiring.uniquenessService()
                        .resumePathFor(tenant,
                                new com.ekyc.api.session.uniqueness.UniquenessRepository
                                        .BlockingSession(
                                        session.sessionId(), "IN_PROGRESS",
                                        Instant.now().plusSeconds(3600),
                                        Instant.now(), Instant.now())));

        String token = resumeLink.token();

        expireSession(session.sessionId());
        wiring.terminalStatusService().abandonExpiredSessions(Instant.now(), 100);

        // THE SESSION IS ABANDONED — PROVEN FIRST, so a green redemption cannot be
        // explained by the sweep not having run.
        var terminal = wiring.tenantScope().inScope(tenant,
                () -> wiring.terminalStatusService()
                        .findTerminalState(tenant, session.sessionId()));

        assertThat(terminal.get().status())
                .as("the precondition: the session really is ABANDONED")
                .isEqualTo("ABANDONED");

        // THE LINK REDEEMS.
        //
        // `redeem` THROWS on a refusal rather than returning an empty result — so a green
        // test here means the redemption genuinely succeeded, and a refusal would fail
        // the test with the refusal's own message.
        var result = wiring.resumeService().redeem(token);

        assertThat(result)
                .as("SCENARIO #10 FAILED: the abandoned customer's resume link MUST still "
                        + "work — PRD §5.5 says they can return later and resume, and the "
                        + "link exists precisely for them")
                .isNotNull();
        assertThat(result.session().sessionId())
                .as("the link resumes the SAME journey, not a new one")
                .isEqualTo(session.sessionId());

        // AND THE SESSION IS LIVE AGAIN.
        var afterResume = wiring.tenantScope().inScope(tenant,
                () -> wiring.terminalStatusService()
                        .findTerminalState(tenant, session.sessionId()));

        assertThat(afterResume.get().status())
                .as("a resumed session is LIVE again — the customer came back")
                .isEqualTo("IN_PROGRESS");

        // D110 BREAK THIS TEST MUST SURVIVE:
        //   * `status IN ('IN_PROGRESS','ABANDONED')` in replaceSessionToken -> the link
        //     stops redeeming
    }

    @Test
    @DisplayName("#10 — an ABANDONED session does NOT block a new journey (PRD §13.4)")
    void anAbandonedSessionDoesNotBlockANewJourney() throws Exception {
        // PRD §13.4: "`FAILED`, `ABANDONED`, `EXPIRED` → Yes, immediately."
        //
        // AND THE WINDOW THAT USED TO CONTRADICT IT IS GONE. It blocked a new journey
        // for 24 hours, and it was mutually exclusive with the sweep: a session swept at
        // expiry would block for 24 hours AFTER the customer had already been away for
        // the full session TTL — a 48-hour total block no PRD reading supports.
        SessionResponses.CreatedSession abandoned = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S10-BLOCK", null));

        expireSession(abandoned.sessionId());
        wiring.terminalStatusService().abandonExpiredSessions(Instant.now(), 100);

        SessionResponses.CreatedSession second = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S10-BLOCK", null));

        assertThat(second.sessionId())
                .as("SCENARIO #10 FAILED: an ABANDONED session must not block a new journey "
                        + "— PRD §13.4 allows it IMMEDIATELY")
                .isNotEqualTo(abandoned.sessionId());

        assertThat(second.handoffUrl())
                .as("the new creation is a handoff URL, not a resume path")
                .startsWith("http://localhost:3000/flow/");
    }

    // -------------------------------------------------------------------------
    //  THE VIEW IS STILL TENANT-SCOPED AFTER THE REPLACEMENT
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the replaced record view is still TENANT-SCOPED")
    void theReplacedRecordViewIsStillTenantScoped() {
        // THE DANGEROUS LINE, PROVEN BY BEHAVIOUR.
        //
        // `record/V2` REPLACES the view with `CREATE OR REPLACE VIEW`, and
        // `CREATE OR REPLACE VIEW` does NOT preserve the view's options — it resets them
        // to the ones in the new command. So a replacement that omitted
        // `WITH (security_invoker = true)` would silently restore "runs as its owner",
        // and a view that runs as its owner BYPASSES the base tables' row-level security.
        //
        // The failure would be catastrophic and silent: `pg_policies` would still show an
        // ordinary policy on each table, and the view would return EVERY TENANT'S ROWS to
        // every authenticated bank.
        //
        // So this reads the view with NO tenant context and requires ZERO ROWS — not an
        // error, and not every row.
        JdbcTemplate recordTemplate = new JdbcTemplate(recordDataSourceForRole());

        Integer count = recordTemplate.queryForObject(
                "SELECT count(*) FROM workflow.kyc_record_view", Integer.class);

        assertThat(count)
                .as("the replaced view must still honour row-level security — reading it "
                        + "with no tenant context must return ZERO rows, not every tenant's")
                .isZero();
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * A failed outcome for a step.
     */
    private StepOutcome failedOutcome(String stepType) {
        return new StepOutcome(StepStatus.FAILED, "{}", "MOCK", "1.0",
                "provider.rejected", "the provider rejected the " + stepType + " step");
    }

    /**
     * Reads the bank's merged view for one session, as the bank reads it.
     */
    private KycRecord readRecord(UUID sessionId) {
        Optional<KycRecord> record = recordScope.inScope(tenant,
                () -> recordRepository.findBySession(tenant, sessionId));
        return record.orElse(null);
    }

    /**
     * Expires a session, so the sweep will find it.
     */
    private void expireSession(UUID sessionId) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET expires_at = now() - interval '1 hour' "
                            + "WHERE id = '" + sessionId + "'");
        }
    }

    /**
     * A connection as the database owner — for FIXTURES only.
     */
    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /**
     * A pool for the record role, used by the isolation assertion.
     */
    private static DataSource recordDataSourceForRole() {
        SchemaDataSourceProperties recordProperties = new SchemaDataSourceProperties();
        recordProperties.setUrl(POSTGRES.getJdbcUrl());
        recordProperties.setPassword(RECORD_ROLE_PASSWORD);
        recordProperties.setUsernames(Map.of(
                "record", RECORD_ROLE,
                "workflow", RECORD_ROLE,
                "session", RECORD_ROLE));

        return new SchemaDataSourceConfig().schemaDataSources(recordProperties).get("record");
    }

    /**
     * Seeds a tenant with a published configuration carrying a PHONE_OTP step and a
     * BRANCH_DETAILS step.
     *
     * <p><strong>BOTH STEPS ARE HERE FOR A REASON.</strong>
     *
     * <p>{@code BRANCH_DETAILS} is the registry's one non-retryable step
     * ({@code retryable=false, maxAttempts=1}), so failing it once is DEFINITIVE — that
     * is what the primary #9 test needs.
     *
     * <p>{@code PHONE_OTP} is the registry's ordinary step ({@code retryable=true,
     * maxAttempts=3}), so failing it once is NOT definitive — that is what the D140
     * control needs, and what the budget-exhaustion test needs three of.
     *
     * @return the tenant
     * @throws Exception if the seed fails
     */
    private UUID seedTenant() throws Exception {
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

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + seeded + "', '" + version + "', 'PHONE_OTP', true, true, 0, "
                            + "'[]'::jsonb)");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + seeded + "', '" + version + "', 'BRANCH_DETAILS', true, true, 1, "
                            + "'[]'::jsonb)");
        }

        return seeded;
    }
}
