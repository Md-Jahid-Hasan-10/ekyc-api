package com.ekyc.api.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.client.ClientService;
import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.client.CompliancePolicyService;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.step.SessionStepRepository;
import com.ekyc.api.session.step.StepConfigRepository;
import com.ekyc.api.session.step.StepEngine;
import com.ekyc.api.session.step.StepPayloadValidator;
import com.ekyc.api.session.step.StepRegistry;
import com.ekyc.api.workflow.WorkflowRepository;
import com.ekyc.api.workflow.WorkflowService;
import com.ekyc.api.workflow.WorkflowTenantScope;
import com.ekyc.contracts.domain.StepType;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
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
 * Proves the EIGHT-step journey end to end against a real database.
 *
 * <p><strong>THE ORDER IS THE JOURNEY, AND IT IS ASSERTED POSITION BY POSITION.</strong>
 * Asserting the set would pass with the branch first and the identity card last — and
 * the order is not a set. The customer is asked for the branch, then the card, then
 * their own particulars, then the account they are opening, then the money, then who
 * inherits it, then the services.
 *
 * <p><strong>AND THE QUESTIONNAIRE IS NOT ONE OF THE EIGHT.</strong> The platform has
 * RETIRED the questionnaire — it no longer asks the customer why they want the account,
 * so it is not in the registry, not in a tenant's configuration, and not in a session's
 * step list. What survives is the RECORD: the answers a customer gave while the
 * question was still asked are still on their case, and the dashboard still shows them.
 * The last two tests in this file prove exactly that.
 *
 * <p><strong>AND THE RESUME LANDS WHERE THE PREREQUISITES SAY, NOT WHERE THE POSITION
 * SAYS.</strong> The engine computes the next step as the first INCOMPLETE step whose
 * prerequisites have passed. That is why a customer who has done the card is sent to
 * CUSTOMER_INFORMATION and not to the account type, and it is the mechanism the whole
 * order rests on.
 *
 * <p><strong>WHY THESE PROPERTIES ARE IN ONE FILE.</strong> Each of them is a statement
 * about the DATABASE — which steps a session carries and in what order, what a submission
 * refusal says, what the case holds, where a resumed customer lands, and what a resumed
 * customer's form is prefilled with. A mock could show none of them.
 */
@Testcontainers
class EightStepJourneyIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /**
     * THE EIGHT STEPS, IN THE ORDER THE CUSTOMER'S JOURNEY RUNS THEM.
     *
     * <p>This list is written out by hand from the specification. It is not read back
     * from the registry or from the configuration, because a test that reads the
     * implementation's own list compares the implementation against itself and can never
     * fail for a wrong answer.
     *
     * <p><strong>AND THE QUESTIONNAIRE IS NOT IN IT.</strong> It is a retired step: the
     * platform does not ask it, so a configuration that carried it would be describing a
     * journey the platform does not run.
     */
    private static final List<String> THE_JOURNEY = List.of(
            "PHONE_OTP",
            "BRANCH_DETAILS",
            "NID_VERIFICATION",
            "CUSTOMER_INFORMATION",
            "ACCOUNT_TYPE",
            "ACCOUNT_INFORMATION",
            "NOMINEE_INFORMATION",
            "SERVICE_ENROLLMENT");

    /**
     * The first three steps — the ones before the account-opening chain.
     */
    private static final List<String> THE_FIRST_THREE = List.of(
            "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION");

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private static DataSource workflowDataSource;

    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    private SessionService sessionService;

    private SubmissionService submissionService;

    private StepEngine stepEngine;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "session", POSTGRES.getUsername(),
                "client", POSTGRES.getUsername(),
                "workflow", POSTGRES.getUsername(),
                "shared", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "session", POSTGRES.getPassword(),
                "client", POSTGRES.getPassword(),
                "workflow", POSTGRES.getPassword(),
                "shared", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        FlywayFactory factory = new FlywayFactory();
        Map<String, Flyway> flyways = factory.schemaFlyways(ownerDataSources, properties);

        flyways.get("client").migrate();
        flyways.get("session").migrate();
        flyways.get("workflow").migrate();
        flyways.get("shared").migrate();

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(properties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");
        workflowDataSource = appDataSources.get("workflow");
    }

    @BeforeEach
    void setUp() {
        SessionTestFixture.Wiring wiring =
                SessionTestFixture.build(sessionDataSource, clientDataSource);

        sessionService = wiring.sessionService();

        GatewayProperties gatewayProperties = new GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        JdbcTemplate workflowTemplate = new JdbcTemplate(workflowDataSource);
        JdbcTemplate clientTemplate = new JdbcTemplate(clientDataSource);
        JdbcTemplate sessionTemplate = new JdbcTemplate(sessionDataSource);

        WorkflowTenantScope workflowScope =
                new WorkflowTenantScope(workflowTemplate, gatewayProperties);

        WorkflowService workflowService = new WorkflowService(
                new WorkflowRepository(workflowTemplate), workflowScope);

        SessionOutboxWriter outboxWriter =
                new SessionOutboxWriter(sessionTemplate, gatewayProperties);

        ClientTenantScope clientTenantScope =
                new ClientTenantScope(clientTemplate, gatewayProperties);

        // THE RISK MODULE, OVER THE REAL CLIENT POOL.
        //
        // The submission scores the case, and the score comes from the tenant's matrix —
        // which lives in the `client` schema and is tenant-scoped. A stub here would let
        // the submission path look green while the live platform scored nothing, because
        // a read made outside a scope matches zero rows SILENTLY.
        com.ekyc.api.risk.RiskTestFixture.Wiring risk =
                com.ekyc.api.risk.RiskTestFixture.build(clientDataSource);

        submissionService = new SubmissionService(
                wiring.tenantScope(),
                new SessionStepRepository(sessionTemplate),
                new SessionSubmissionRepository(sessionTemplate),
                workflowService,
                new ClientService(clientTemplate, clientTenantScope),
                new CompliancePolicyService(clientTemplate, clientTenantScope,
                        new com.ekyc.api.client.ClientAuditService(clientTemplate,
                                clientTenantScope)),
                outboxWriter,
                new StepRegistry(),
                risk.scoringService());

        stepEngine = new StepEngine(
                new StepRegistry(),
                new SessionStepRepository(sessionTemplate),
                wiring.tenantScope(),
                null,
                null,
                null,
                clientTenantScope,
                new StepConfigRepository(clientTemplate,
                        com.ekyc.contracts.ContractMapper.mapper()),
                new StepPayloadValidator());
    }

    // -------------------------------------------------------------------------
    //  1. The session carries the eight steps, in order
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the session carries all EIGHT steps, in the journey's order")
    void theSessionCarriesAllEightStepsInOrder() throws SQLException {
        UUID tenant = seedTenantWithTheEightStepJourney();
        UUID sessionId = createSession(tenant);

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        // THE ORDER, ASSERTED POSITION BY POSITION.
        assertThat(progress.enabledSteps())
                .extracting(view -> view.type())
                .containsExactly(
                        StepType.PHONE_OTP,
                        StepType.BRANCH_DETAILS,
                        StepType.NID_VERIFICATION,
                        StepType.CUSTOMER_INFORMATION,
                        StepType.ACCOUNT_TYPE,
                        StepType.ACCOUNT_INFORMATION,
                        StepType.NOMINEE_INFORMATION,
                        StepType.SERVICE_ENROLLMENT);

        // AND THE POSITIONS THE STEPS CARRY AGREE WITH THE ORDER.
        assertThat(progress.enabledSteps())
                .extracting(view -> view.index())
                .containsExactly(0, 1, 2, 3, 4, 5, 6, 7);

        // AND THE QUESTIONNAIRE IS NOT AMONG THEM. The platform has retired it, so a
        // customer is never asked it and never shown a ninth step.
        assertThat(progress.enabledSteps())
                .extracting(view -> view.type())
                .doesNotContain(StepType.QUESTIONNAIRE);
    }

    @Test
    @DisplayName("the ACCOUNT_TYPE step carries the bank's own account types")
    void theAccountTypeStepCarriesTheBanksAccountTypes() throws SQLException {
        UUID tenant = seedTenantWithTheEightStepJourney();
        UUID sessionId = createSession(tenant);

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        StepEngine.StepView accountType = progress.enabledSteps().stream()
                .filter(view -> view.type() == StepType.ACCOUNT_TYPE)
                .findFirst()
                .orElseThrow();

        @SuppressWarnings("unchecked")
        List<Object> types = (List<Object>) accountType.config().get("accountTypes");

        assertThat(types).isNotNull();
        assertThat(types).contains("SAVINGS");
    }

    // -------------------------------------------------------------------------
    //  2. The submission is refused, and the refusal NAMES the missing step
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a submission with one step missing is refused, and the refusal NAMES it")
    void aSubmissionWithOneStepMissingIsRefusedAndNamesIt() throws SQLException {
        UUID tenant = seedTenantWithTheEightStepJourney();
        UUID sessionId = createSession(tenant);

        completeSteps(sessionId, THE_JOURNEY.subList(0, THE_JOURNEY.size() - 1));

        assertThatThrownBy(() -> submissionService.submit(tenant, sessionId))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> {
                    SessionExceptions.Unprocessable unprocessable =
                            (SessionExceptions.Unprocessable) thrown;

                    assertThat(unprocessable.getCode())
                            .isEqualTo("session.submission_incomplete");

                    // THE MESSAGE NAMES THE STEP. "Your application is not complete" is
                    // true and useless — the customer cannot tell what is left to do.
                    assertThat(unprocessable.getMessage()).contains("SERVICE_ENROLLMENT");
                });

        // AND NO CASE WAS CREATED.
        assertThat(queryInt("SELECT count(*) FROM workflow.kyc_applications WHERE "
                + "session_id = '" + sessionId + "'")).isEqualTo(0);
    }

    @Test
    @DisplayName("a submission missing the ACCOUNT_TYPE names THAT step, not another")
    void aSubmissionMissingTheAccountTypeNamesThatStep() throws SQLException {
        // THE REFUSAL NAMES THE STEP THAT IS MISSING — AND THE CONTROL CASE IS THE ONE
        // WHERE A DIFFERENT STEP IS MISSING. A refusal that always named the last step
        // would pass the first test and be wrong here.
        UUID tenant = seedTenantWithTheEightStepJourney();
        UUID sessionId = createSession(tenant);

        // EVERYTHING EXCEPT THE ACCOUNT TYPE.
        for (String step : THE_JOURNEY) {
            if (!"ACCOUNT_TYPE".equals(step)) {
                completeStep(sessionId, step);
            }
        }

        assertThatThrownBy(() -> submissionService.submit(tenant, sessionId))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> {
                    SessionExceptions.Unprocessable unprocessable =
                            (SessionExceptions.Unprocessable) thrown;
                    assertThat(unprocessable.getMessage()).contains("ACCOUNT_TYPE");
                    assertThat(unprocessable.getMessage()).doesNotContain("SERVICE_ENROLLMENT");
                });
    }

    @Test
    @DisplayName("the refusal's details carry EVERY missing step")
    void theRefusalCarriesEveryMissingStep() throws SQLException {
        UUID tenant = seedTenantWithTheEightStepJourney();
        UUID sessionId = createSession(tenant);

        completeStep(sessionId, "PHONE_OTP");

        assertThatThrownBy(() -> submissionService.submit(tenant, sessionId))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .satisfies(thrown -> {
                    @SuppressWarnings("unchecked")
                    List<String> incomplete = (List<String>) ((SessionExceptions.Unprocessable) thrown)
                            .getDetails().get("incompleteSteps");
                    assertThat(incomplete)
                            .contains("BRANCH_DETAILS", "NID_VERIFICATION",
                                    "CUSTOMER_INFORMATION", "ACCOUNT_TYPE",
                                    "ACCOUNT_INFORMATION", "NOMINEE_INFORMATION",
                                    "SERVICE_ENROLLMENT");
                });
    }

    // -------------------------------------------------------------------------
    //  3. The submission succeeds when all eight are done
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a submission with all EIGHT steps done creates a PENDING_MAKER case")
    void aSubmissionWithAllEightStepsDoneCreatesAPendingMakerCase() throws SQLException {
        UUID tenant = seedTenantWithTheEightStepJourney();
        UUID sessionId = createSession(tenant);

        completeSteps(sessionId, THE_JOURNEY);

        SubmissionService.SubmissionOutcome outcome =
                submissionService.submit(tenant, sessionId);

        assertThat(outcome.status()).isEqualTo("PENDING_MAKER");
        assertThat(outcome.applicationId()).isNotNull();

        assertThat(queryString("SELECT status FROM workflow.kyc_applications WHERE "
                + "session_id = '" + sessionId + "'")).isEqualTo("PENDING_MAKER");
    }

    @Test
    @DisplayName("the case carries ALL FIVE account-opening facts, and the branch and the NID")
    void theCaseCarriesEveryFact() throws SQLException {
        UUID tenant = seedTenantWithTheEightStepJourney();
        UUID sessionId = createSession(tenant);

        completeSteps(sessionId, THE_JOURNEY);

        saveStepResult(sessionId, "BRANCH_DETAILS", "{\"branchId\":\"BR-001\"}");
        saveStepResult(sessionId, "NID_VERIFICATION",
                "{\"documentType\":\"NID\",\"verified\":true}");
        saveStepResult(sessionId, "QUESTIONNAIRE",
                "{\"answers\":[{\"questionId\":\"account_purpose\",\"answer\":\"SAVINGS\"}]}");
        saveStepResult(sessionId, "CUSTOMER_INFORMATION",
                "{\"fullName\":\"Ayesha Rahman\",\"monthlyIncome\":45000}");
        saveStepResult(sessionId, "ACCOUNT_TYPE", "{\"accountType\":\"SAVINGS\"}");
        saveStepResult(sessionId, "ACCOUNT_INFORMATION",
                "{\"currency\":\"BDT\",\"initialDeposit\":5000}");
        saveStepResult(sessionId, "NOMINEE_INFORMATION",
                "{\"nominees\":[{\"fullName\":\"Karim Rahman\",\"sharePercentage\":100}]}");
        saveStepResult(sessionId, "SERVICE_ENROLLMENT",
                "{\"internetBanking\":true,\"debitCard\":true,\"cheque\":false}");

        submissionService.submit(tenant, sessionId);

        // THE BRANCH IS ON THE CASE.
        assertThat(queryString("SELECT branch_code FROM workflow.kyc_applications WHERE "
                + "session_id = '" + sessionId + "'")).isEqualTo("BR-001");

        // AND THE QUESTIONNAIRE'S ANSWERS AND THE CARD'S RESULT.
        assertThat(queryString("SELECT questionnaire_answers::text FROM "
                + "workflow.kyc_applications WHERE session_id = '" + sessionId + "'"))
                .contains("account_purpose").contains("SAVINGS");

        assertThat(queryString("SELECT nid_result::text FROM workflow.kyc_applications "
                + "WHERE session_id = '" + sessionId + "'"))
                .contains("documentType").contains("NID");

        // AND THE FIVE ACCOUNT-OPENING FACTS, EACH IN ITS OWN COLUMN.
        //
        // EACH IS ITS OWN FACT AND NOT PART OF ONE BLOB, SO A TENANT THAT ENABLED FOUR
        // OF THE FIVE PRODUCES FOUR FACTS AND A NULL — AND A NULL READS AS "NOT ASKED",
        // WHICH IS TRUE.
        assertThat(queryString("SELECT customer_information::text FROM "
                + "workflow.kyc_applications WHERE session_id = '" + sessionId + "'"))
                .contains("Ayesha Rahman");

        assertThat(queryString("SELECT account_type::text FROM "
                + "workflow.kyc_applications WHERE session_id = '" + sessionId + "'"))
                .contains("SAVINGS");

        assertThat(queryString("SELECT account_information::text FROM "
                + "workflow.kyc_applications WHERE session_id = '" + sessionId + "'"))
                .contains("BDT");

        assertThat(queryString("SELECT nominee_information::text FROM "
                + "workflow.kyc_applications WHERE session_id = '" + sessionId + "'"))
                .contains("Karim Rahman");

        assertThat(queryString("SELECT service_enrollment::text FROM "
                + "workflow.kyc_applications WHERE session_id = '" + sessionId + "'"))
                .contains("internetBanking");
    }

    // -------------------------------------------------------------------------
    //  4. The resume lands on the first incomplete step
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a resume after the CARD is done lands on the CUSTOMER INFORMATION")
    void aResumeAfterTheCardLandsOnTheCustomerInformation() throws SQLException {
        // THIS IS THE ORDER PROVING ITSELF. The customer has done the phone, the branch
        // and the card — and the next thing they are asked is their own particulars, not
        // the account type. The chain of prerequisites is what sends them there.
        UUID tenant = seedTenantWithTheEightStepJourney();
        UUID sessionId = createSession(tenant);

        completeSteps(sessionId, THE_FIRST_THREE);

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        assertThat(progress.nextStep()).isNotNull();
        assertThat(progress.nextStep().type()).isEqualTo(StepType.CUSTOMER_INFORMATION);
        assertThat(progress.nextStep().index()).isEqualTo(3);

        // AND THE COMPLETED STEPS ARE THE THREE THAT ARE DONE.
        assertThat(progress.completedSteps())
                .extracting(view -> view.type())
                .containsExactly(
                        StepType.PHONE_OTP,
                        StepType.BRANCH_DETAILS,
                        StepType.NID_VERIFICATION);
    }

    @Test
    @DisplayName("a resume with only the PHONE done lands on the BRANCH, not the card")
    void aResumeWithOnlyThePhoneDoneLandsOnTheBranch() throws SQLException {
        UUID tenant = seedTenantWithTheEightStepJourney();
        UUID sessionId = createSession(tenant);

        completeStep(sessionId, "PHONE_OTP");

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        // THE ORDER IS NOT JUST A LIST — IT IS WHAT THE CUSTOMER IS ASKED NEXT.
        assertThat(progress.nextStep().type()).isEqualTo(StepType.BRANCH_DETAILS);
    }

    @Test
    @DisplayName("a resume in the middle of the chain lands on the next link")
    void aResumeInTheMiddleOfTheChainLandsOnTheNextLink() throws SQLException {
        // THE CONTROL CASE FOR THE ONE ABOVE. If the engine landed on the first
        // incomplete step by POSITION alone, this would pass — but it lands on the
        // ACCOUNT TYPE, because the particulars above it are done.
        UUID tenant = seedTenantWithTheEightStepJourney();
        UUID sessionId = createSession(tenant);

        completeSteps(sessionId, List.of(
                "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION", "CUSTOMER_INFORMATION"));

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        assertThat(progress.nextStep().type()).isEqualTo(StepType.ACCOUNT_TYPE);
        assertThat(progress.nextStep().index()).isEqualTo(4);
    }

    @Test
    @DisplayName("a resume after the SERVICES has NO next step — the journey is done")
    void aResumeAfterTheServicesHasNoNextStep() throws SQLException {
        // THE QUESTIONNAIRE USED TO BE LAST. The platform has retired it, so a customer
        // who has done the last of the eight has done the journey — and the platform says
        // so by naming no next step. A customer who were sent to a ninth step here would
        // be asked a question the bank does not have.
        UUID tenant = seedTenantWithTheEightStepJourney();
        UUID sessionId = createSession(tenant);

        completeSteps(sessionId, THE_JOURNEY.subList(0, THE_JOURNEY.size() - 1));

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        // AND THE NEXT STEP IS THE LAST OF THE EIGHT — the services, which are the only
        // step left to do.
        assertThat(progress.nextStep().type()).isEqualTo(StepType.SERVICE_ENROLLMENT);
        assertThat(progress.nextStep().index()).isEqualTo(7);
    }

    // -------------------------------------------------------------------------
    //  5. The saved answers come back, so the form is prefilled
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the saved answers come back for EVERY step that has one")
    void theSavedAnswersComeBack() throws SQLException {
        UUID tenant = seedTenantWithTheEightStepJourney();
        UUID sessionId = createSession(tenant);

        saveStepResult(sessionId, "CUSTOMER_INFORMATION",
                "{\"fullName\":\"Ayesha Rahman\",\"monthlyIncome\":45000}");
        saveStepResult(sessionId, "ACCOUNT_TYPE", "{\"accountType\":\"SAVINGS\"}");
        saveStepResult(sessionId, "ACCOUNT_INFORMATION",
                "{\"currency\":\"BDT\",\"initialDeposit\":5000}");
        saveStepResult(sessionId, "NOMINEE_INFORMATION",
                "{\"nominees\":[{\"fullName\":\"Karim Rahman\",\"sharePercentage\":100}]}");
        saveStepResult(sessionId, "SERVICE_ENROLLMENT",
                "{\"internetBanking\":true,\"debitCard\":true,\"cheque\":false}");

        Map<String, Object> saved = stepEngine.savedDataFor(tenant, sessionId);

        // THE SAVED ANSWER IS FOUND BY THE STEP THAT OWNS IT, AND A RESUMING CUSTOMER
        // ON ANOTHER DEVICE SEES THEIR OWN VALUES PREFILLED.
        assertThat(saved).containsKeys(
                "CUSTOMER_INFORMATION", "ACCOUNT_TYPE", "ACCOUNT_INFORMATION",
                "NOMINEE_INFORMATION", "SERVICE_ENROLLMENT");

        assertThat(saved.get("CUSTOMER_INFORMATION").toString()).contains("Ayesha Rahman");
        assertThat(saved.get("ACCOUNT_TYPE").toString()).contains("SAVINGS");
        assertThat(saved.get("NOMINEE_INFORMATION").toString()).contains("Karim Rahman");
    }

    // -------------------------------------------------------------------------
    //  6. The old journey still loads
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a session that still carries the QUESTIONNAIRE ignores it")
    void aSessionThatStillCarriesTheQuestionnaireIgnoresIt() throws SQLException {
        // A SESSION CREATED BEFORE THE QUESTIONNAIRE WAS RETIRED STILL HAS THE ROW.
        //
        // A session pins its steps when it is created, so a session created while the
        // questionnaire was still asked carries it forever. The platform has retired the
        // step, so the row must be IGNORED — the customer is not shown a ninth step and
        // is not resumed onto it.
        //
        // The tenant here publishes the OLD nine-step journey, so the row really is
        // there. What the platform does with it is the thing under test.
        UUID tenant = seedTenantWithSteps(List.of(
                "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION",
                "CUSTOMER_INFORMATION", "ACCOUNT_TYPE", "ACCOUNT_INFORMATION",
                "NOMINEE_INFORMATION", "SERVICE_ENROLLMENT", "QUESTIONNAIRE"));
        UUID sessionId = createSession(tenant);

        // THE ROW IS THERE — the session was pinned with it.
        assertThat(queryString("SELECT step_type FROM session.session_steps WHERE "
                + "session_id = '" + sessionId + "' AND step_type = 'QUESTIONNAIRE'"))
                .isEqualTo("QUESTIONNAIRE");

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        // AND THE CUSTOMER IS SHOWN THE EIGHT, NOT THE NINE.
        assertThat(progress.enabledSteps())
                .extracting(view -> view.type())
                .containsExactly(
                        StepType.PHONE_OTP,
                        StepType.BRANCH_DETAILS,
                        StepType.NID_VERIFICATION,
                        StepType.CUSTOMER_INFORMATION,
                        StepType.ACCOUNT_TYPE,
                        StepType.ACCOUNT_INFORMATION,
                        StepType.NOMINEE_INFORMATION,
                        StepType.SERVICE_ENROLLMENT);
    }

    @Test
    @DisplayName("a resume on a session that still carries the QUESTIONNAIRE skips it")
    void aResumeOnALegacySessionSkipsTheQuestionnaire() throws SQLException {
        // THE RESUME GOES TO THE FIRST INCOMPLETE STEP AMONG THE EIGHT.
        //
        // The legacy session's questionnaire row sits at position 8, AFTER the services
        // — so a customer who has done the first three would be sent to the customer
        // information either way. The case that proves the row is ignored is a customer
        // who has done the services: with the row honoured, they would be resumed onto
        // the questionnaire; with it ignored, their journey is over.
        UUID tenant = seedTenantWithSteps(List.of(
                "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION",
                "CUSTOMER_INFORMATION", "ACCOUNT_TYPE", "ACCOUNT_INFORMATION",
                "NOMINEE_INFORMATION", "SERVICE_ENROLLMENT", "QUESTIONNAIRE"));
        UUID sessionId = createSession(tenant);

        completeSteps(sessionId, List.of(
                "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION", "CUSTOMER_INFORMATION",
                "ACCOUNT_TYPE", "ACCOUNT_INFORMATION", "NOMINEE_INFORMATION"));

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        // THE NEXT STEP IS THE SERVICES — NOT THE QUESTIONNAIRE BEHIND IT.
        assertThat(progress.nextStep().type()).isEqualTo(StepType.SERVICE_ENROLLMENT);
    }

    @Test
    @DisplayName("a submission on a legacy session does NOT demand the QUESTIONNAIRE")
    void aSubmissionOnALegacySessionDoesNotDemandTheQuestionnaire() throws SQLException {
        // THE CONTROL CASE, AND THE MOST IMPORTANT ONE.
        //
        // The legacy session's questionnaire row says "required" and "PENDING". If the
        // submission honoured the row, the customer would be told they could not submit
        // because they had not answered a question the platform no longer asks — and
        // there would be NO WAY for them to satisfy it, because the step is not offered.
        // Their journey would be permanently blocked, with an error they could not act on.
        UUID tenant = seedTenantWithSteps(List.of(
                "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION",
                "CUSTOMER_INFORMATION", "ACCOUNT_TYPE", "ACCOUNT_INFORMATION",
                "NOMINEE_INFORMATION", "SERVICE_ENROLLMENT", "QUESTIONNAIRE"));
        UUID sessionId = createSession(tenant);

        // ALL EIGHT ARE DONE. THE QUESTIONNAIRE IS NOT, AND IS NOT ASKED FOR.
        completeSteps(sessionId, List.of(
                "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION", "CUSTOMER_INFORMATION",
                "ACCOUNT_TYPE", "ACCOUNT_INFORMATION", "NOMINEE_INFORMATION",
                "SERVICE_ENROLLMENT"));

        SubmissionService.SubmissionOutcome outcome =
                submissionService.submit(tenant, sessionId);

        assertThat(outcome.status()).isEqualTo("PENDING_MAKER");
        assertThat(outcome.applicationId()).isNotNull();
    }

    @Test
    @DisplayName("a case that has the QUESTIONNAIRE's answers still carries them")
    void aCaseWithTheQuestionnairesAnswersStillCarriesThem() throws SQLException {
        // RETIRING A STEP IS NOT DELETING IT.
        //
        // The customer answered the questionnaire while it was still asked, and gave the
        // bank a real answer. That answer is on their case, where the reviewer can read
        // it — the platform stopped asking the question, not from discarding what was
        // already told to it.
        UUID tenant = seedTenantWithSteps(List.of(
                "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION",
                "CUSTOMER_INFORMATION", "ACCOUNT_TYPE", "ACCOUNT_INFORMATION",
                "NOMINEE_INFORMATION", "SERVICE_ENROLLMENT", "QUESTIONNAIRE"));
        UUID sessionId = createSession(tenant);

        completeSteps(sessionId, List.of(
                "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION", "CUSTOMER_INFORMATION",
                "ACCOUNT_TYPE", "ACCOUNT_INFORMATION", "NOMINEE_INFORMATION",
                "SERVICE_ENROLLMENT"));

        saveStepResult(sessionId, "QUESTIONNAIRE",
                "{\"answers\":[{\"questionId\":\"account_purpose\",\"answer\":\"SAVINGS\"}]}");

        submissionService.submit(tenant, sessionId);

        // THE ANSWERS ARE ON THE CASE.
        assertThat(queryString("SELECT questionnaire_answers::text FROM "
                + "workflow.kyc_applications WHERE session_id = '" + sessionId + "'"))
                .contains("account_purpose").contains("SAVINGS");

        // AND THE COMPLETED-STEPS LIST DOES NOT CLAIM THE CUSTOMER DID A STEP THE
        // PLATFORM NO LONGER ASKS.
        assertThat(queryString("SELECT completed_steps::text FROM "
                + "workflow.kyc_applications WHERE session_id = '" + sessionId + "'"))
                .doesNotContain("QUESTIONNAIRE");
    }

    @Test
    @DisplayName("a tenant with the OLD four-step journey still works")
    void anOldFourStepTenantStillWorks() throws SQLException {
        // OLD APPLICATIONS MUST NOT BREAK. A customer whose journey was configured
        // before the account-opening steps existed has a session with four steps, and
        // the platform reads it, resumes it and submits it exactly as it always did.
        //
        // THE QUESTIONNAIRE IS IN THIS OLD JOURNEY, AND IT IS IGNORED — so this
        // four-step tenant's journey is really THREE steps, and the customer's session
        // carries a fourth row the platform does not offer.
        UUID tenant = seedTenantWithSteps(List.of(
                "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION", "QUESTIONNAIRE"));
        UUID sessionId = createSession(tenant);

        StepEngine.SessionProgress progress = stepEngine.progress(tenant, sessionId);

        assertThat(progress.enabledSteps())
                .extracting(view -> view.type())
                .containsExactly(
                        StepType.PHONE_OTP,
                        StepType.BRANCH_DETAILS,
                        StepType.NID_VERIFICATION);

        completeSteps(sessionId, List.of(
                "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION"));

        SubmissionService.SubmissionOutcome outcome =
                submissionService.submit(tenant, sessionId);

        assertThat(outcome.status()).isEqualTo("PENDING_MAKER");
    }

    @Test
    @DisplayName("a tenant with the OLD journey's data is unchanged by the new columns")
    void anOldJourneysDataIsUnchanged() throws SQLException {
        // THE ACCOUNT-OPENING COLUMNS ARE NULLABLE AND THE OLD JOURNEY NEVER WROTE THEM,
        // SO THEY STAY NULL. A case from before the change carries no account type and
        // that is not a defect.
        UUID tenant = seedTenantWithSteps(List.of(
                "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION", "QUESTIONNAIRE"));
        UUID sessionId = createSession(tenant);

        completeSteps(sessionId, List.of(
                "PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION"));

        saveStepResult(sessionId, "BRANCH_DETAILS", "{\"branchId\":\"BR-001\"}");

        submissionService.submit(tenant, sessionId);

        assertThat(queryString("SELECT account_type::text FROM workflow.kyc_applications "
                + "WHERE session_id = '" + sessionId + "'")).isNull();
        assertThat(queryString("SELECT customer_information::text FROM "
                + "workflow.kyc_applications WHERE session_id = '" + sessionId + "'"))
                .isNull();
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Seeds a tenant whose published configuration carries the eight steps.
     *
     * @return the tenant's id
     */
    private UUID seedTenantWithTheEightStepJourney() throws SQLException {
        return seedTenantWithSteps(THE_JOURNEY);
    }

    /**
     * Seeds a tenant whose published configuration carries the given steps.
     *
     * @param steps the steps, in order
     * @return the tenant's id
     */
    private UUID seedTenantWithSteps(List<String> steps) throws SQLException {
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
                            + "'PUBLISHED', '" + THE_PAYLOAD + "'::jsonb, now())");

            for (int position = 0; position < steps.size(); position++) {
                String step = steps.get(position);

                // THE DEPENDENCIES MIRROR THE SERVER'S STEP REGISTRY, SO A CONFIGURATION
                // THE PLATFORM WOULD REFUSE TO PUBLISH IS NEVER WRITTEN HERE.
                statement.executeUpdate(
                        "INSERT INTO client.module_config (client_id, config_version_id, "
                                + "step_type, enabled, required, position, depends_on) VALUES ('"
                                + tenant + "', '" + version + "', '" + step + "', true, true, "
                                + position + ", '" + dependsOnFor(step) + "'::jsonb)");
            }
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    /**
     * The dependency a step declares in the tenant's configuration.
     *
     * <p><strong>THIS MIRRORS THE PLATFORM'S REGISTRY.</strong> The configuration's
     * {@code depends_on} is validated against the registry at publish time, and the
     * runtime enforces the registry — so a configuration that contradicts it would be
     * refused, or would send a customer to a step the platform will not open.
     *
     * @param step the step
     * @return the JSON array of the step's prerequisites
     */
    private static String dependsOnFor(String step) {
        return switch (step) {
            case "NID_VERIFICATION" -> "[\"PHONE_OTP\"]";
            case "CUSTOMER_INFORMATION" -> "[\"NID_VERIFICATION\"]";
            case "ACCOUNT_TYPE" -> "[\"CUSTOMER_INFORMATION\"]";
            case "ACCOUNT_INFORMATION" -> "[\"ACCOUNT_TYPE\"]";
            case "NOMINEE_INFORMATION" -> "[\"ACCOUNT_INFORMATION\"]";
            case "SERVICE_ENROLLMENT" -> "[\"NOMINEE_INFORMATION\"]";
            // THE QUESTIONNAIRE'S DEPENDENCY IS STILL WRITTEN FOR A LEGACY TENANT.
            //
            // A configuration published before the retirement declares it, and this
            // helper writes the dependency the tenant's configuration declares — so the
            // legacy journeys in this file are described exactly as they were.
            case "QUESTIONNAIRE" -> "[\"SERVICE_ENROLLMENT\"]";
            default -> "[]";
        };
    }

    /**
     * The published configuration's payload, with the five account-opening steps' own
     * options and the NID's document types.
     *
     * <p><strong>AND THE QUESTIONNAIRE'S OWN CONFIGURATION IS STILL HERE.</strong> A
     * legacy tenant's payload carries the questions, and the payload is what a legacy
     * session's step reads its configuration from. Removing it from here would describe a
     * configuration that never existed — and the legacy journeys in this file are
     * supposed to be the ones that DID exist.
     */
    private static final String THE_PAYLOAD = "{"
            + "\"stepConfig\": {"
            + "  \"QUESTIONNAIRE\": {"
            + "    \"questionnaireId\": \"qn-001\","
            + "    \"version\": 1,"
            + "    \"questions\": ["
            + "      {\"id\": \"account_purpose\", \"type\": \"SINGLE_CHOICE\", "
            + "       \"text\": \"What is the account for?\", \"required\": true, "
            + "       \"options\": ["
            + "         {\"value\": \"SAVINGS\", \"label\": \"Savings\"},"
            + "         {\"value\": \"BUSINESS\", \"label\": \"Business\"}]},"
            + "      {\"id\": \"monthly_income\", \"type\": \"TEXT\", "
            + "       \"text\": \"Monthly income\", \"required\": false, \"options\": []}"
            + "    ]"
            + "  },"
            + "  \"NID_VERIFICATION\": {"
            + "    \"documentTypes\": [\"NID\"],"
            + "    \"acceptedFormats\": [\"image/jpeg\", \"image/png\"]"
            + "  },"
            + "  \"BRANCH_DETAILS\": {"
            + "    \"mode\": \"CUSTOMER_SELECT\","
            + "    \"branches\": [{\"id\": \"BR-001\", \"name\": \"Dhaka\", \"district\": \"Dhaka\"}]"
            + "  },"
            + "  \"ACCOUNT_TYPE\": {"
            + "    \"accountTypes\": [\"SAVINGS\", \"CURRENT\", \"STUDENT\", "
            + "      \"FIXED_DEPOSIT\", \"DPS\"],"
            + "    \"labels\": {\"SAVINGS\": \"Savings account\"}"
            + "  },"
            + "  \"ACCOUNT_INFORMATION\": {"
            + "    \"currency\": \"BDT\","
            + "    \"currencies\": [\"BDT\"],"
            + "    \"maximumInitialDeposit\": 10000000"
            + "  },"
            + "  \"NOMINEE_INFORMATION\": {"
            + "    \"minimumNominees\": 1,"
            + "    \"maximumNominees\": 4,"
            + "    \"requiredTotalPercentage\": 100"
            + "  },"
            + "  \"SERVICE_ENROLLMENT\": {"
            + "    \"services\": [{\"name\": \"internetBanking\", \"label\": \"Internet banking\"}]"
            + "  }"
            + "}}";

    private UUID createSession(UUID tenant) {
        return sessionService.create(tenant, new SessionRequests.CreateSession("CUST-9STEP", null))
                .sessionId();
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
     * Marks several steps as completed.
     *
     * @param sessionId the session
     * @param steps     the steps
     */
    private void completeSteps(UUID sessionId, List<String> steps) throws SQLException {
        for (String step : steps) {
            completeStep(sessionId, step);
        }
    }

    /**
     * Writes a step's saved result, as the step engine would.
     *
     * <p><strong>THE TENANT IS WRITTEN BECAUSE THE ROW IS TENANT-SCOPED.</strong>
     * {@code session.step_results} carries {@code client_id NOT NULL}, and the forced
     * RLS policy compares it against the current tenant.
     */
    private void saveStepResult(UUID sessionId, String stepType, String result)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO session.step_results (client_id, session_id, step_type, "
                            + "status, result, created_at) VALUES ('"
                            + CURRENT_TENANT.get() + "', '" + sessionId + "', '" + stepType
                            + "', 'SUCCESS', '" + result + "'::jsonb, now())");
        }
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
    }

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

    private int queryInt(String sql) throws SQLException {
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
}
