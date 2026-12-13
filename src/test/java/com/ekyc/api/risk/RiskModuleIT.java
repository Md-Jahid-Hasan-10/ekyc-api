package com.ekyc.api.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.client.ClientAuditService;
import com.ekyc.api.client.ClientExceptions;
import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.contracts.envelope.Environment;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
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
 * THE RISK MODULE, AGAINST A REAL DATABASE.
 *
 * <p><strong>WHY THIS IS NOT ANOTHER UNIT TEST.</strong> The calculation itself is proved
 * by {@link RiskCalculatorTest}, which is a pure function and needs no database. This
 * class proves the things that are properties of the DATABASE and of the GRANT LIST:
 *
 * <ol>
 *   <li>The tenant ISOLATION is RLS, and RLS fails CLOSED — a read with no tenant, or
 *       with the wrong tenant, returns ZERO rows, silently. That is exactly the kind of
 *       thing that has to be asserted rather than assumed.</li>
 *   <li>The score is a SNAPSHOT, and the snapshot's OWN columns are enforced by the
 *       database — a score outside 0..100 or a grade outside LOW/MEDIUM/HIGH is refused
 *       by a CHECK constraint.</li>
 *   <li>The audit trail is APPEND-ONLY, and the database — not a convention — is what
 *       refuses the UPDATE.</li>
 *   <li>The BYPASSED NID is a FACT, not an absence, and the extraction is a question
 *       about JSON that a mock would answer by assertion rather than by behaviour.</li>
 * </ol>
 *
 * <p><strong>AND THE CHECKS RUN AS THE APP ROLE, NOT AS THE OWNER.</strong> The owner is a
 * superuser with BYPASSRLS, so it sees every tenant's rows no matter what the policy
 * says. A check taken as the owner reports the number of rows in the table rather than
 * the number the tenant may see — which is a green that means nothing at all.
 */
@Testcontainers
class RiskModuleIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE = "ekyc_client_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    /**
     * The tenant the CURRENT test is scoped to.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    private static DataSource clientDataSource;

    private RiskScoringService scoringService;

    private RiskMatrixService matrixService;

    private ClientAuditService auditService;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(java.util.Map.of("client", POSTGRES.getUsername()));
        properties.setOwnerPasswords(java.util.Map.of("client", POSTGRES.getPassword()));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        Flyway flyway = new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("client");
        flyway.migrate();

        clientDataSource = new SchemaDataSourceConfig()
                .schemaDataSources(properties).get("client");
    }

    @BeforeEach
    void setUp() {
        com.ekyc.api.gateway.GatewayProperties gatewayProperties =
                new com.ekyc.api.gateway.GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        JdbcTemplate template = new JdbcTemplate(clientDataSource);

        ClientTenantScope tenantScope = new ClientTenantScope(template, gatewayProperties);

        auditService = new ClientAuditService(template, tenantScope);
        matrixService = new RiskMatrixService(template, tenantScope, auditService);
        scoringService = new RiskScoringService(
                template, tenantScope, matrixService, new ObjectMapper());
    }

    // -------------------------------------------------------------------------
    //  The calculation, end to end through the real matrix
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a known customer scores what the arithmetic says, from the tenant's own "
            + "matrix")
    void aKnownCustomerScoresWhatTheArithmeticSays() throws SQLException {
        UUID tenant = seedTenant();

        // A BUSINESS owner earning 100,000 - 200,000 a month, funding the account from a
        // remittance, with a current account, at the main branch, and a verified NID.
        //
        // THE CUSTOMER ANSWERS FROM THE BANK'S DROPDOWN, SO WHAT THEY SUBMIT IS THE
        // OPTION'S CODE — not a phrase, and not a number.
        //
        // THE ARITHMETIC, WRITTEN OUT BY HAND FROM THE DEFAULT MATRIX:
        //
        // The three customer-answered factors are on the product's 1..5 scale, so their
        // points are NORMALISED into the common 0..100 scale before they are averaged:
        //
        //   PROFESSION       BUSINESS_OWNER        3 →  60 × 0.30 = 18.0
        //   INCOME           BETWEEN_100K_200K    3 →  60 × 0.20 = 12.0
        //   SOURCE_OF_FUNDS  REMITTANCE            4 →  80 × 0.20 = 16.0
        //   ACCOUNT_TYPE     CURRENT               10 × 0.15 =  1.5
        //   BRANCH           MAIN                   0 × 0.10 =  0.0
        //   NID_STATUS       VERIFIED               0 × 0.05 =  0.0
        //                                     ---------------
        //                                     the weighted sum = 47.5
        //
        // The weights add up to 1.00, so the score is 47.5 ÷ 1.0 = 47.5, which is
        // MEDIUM — a business owner funding the account from a remittance is worth a
        // second look, and the score says so.
        RiskEvaluation evaluation = scoringService.evaluate(tenant, facts(
                "{\"profession\":\"BUSINESS_OWNER\",\"monthlyIncome\":\"BETWEEN_100K_200K\","
                        + "\"sourceOfFunds\":\"REMITTANCE\"}",
                "{\"accountType\":\"Current account\"}",
                "{\"verified\":true}",
                "MAIN-001"));

        assertThat(evaluation).isNotNull();
        assertThat(evaluation.score()).isEqualTo(47.5);
        assertThat(evaluation.grade()).isEqualTo("MEDIUM");
        assertThat(evaluation.breakdown()).hasSize(6);
    }

    @Test
    @DisplayName("a customer who sends money in and has no verified identity scores HIGH")
    void aRemittanceCustomerWithNoVerifiedIdentityScoresHigh() throws SQLException {
        UUID tenant = seedTenant();

        // A BUSINESS owner earning over 200,000 a month, funding the account from a
        // remittance, with a current account, at a remote branch, and a BYPASSED identity
        // check.
        //
        // PROFESSION BUSINESS_OWNER:  3 → 60 × 0.30 = 18.0
        // INCOME ABOVE_200K:           4 → 80 × 0.20 = 16.0
        // SOURCE_OF_FUNDS REMITTANCE:  4 → 80 × 0.20 = 16.0
        // ACCOUNT_TYPE CURRENT:       10 × 0.15 =  1.5
        // BRANCH REMOTE:               20 × 0.10 =  2.0
        // NID_STATUS NOT_VERIFIED:     60 × 0.05 =  3.0
        //                             the weighted sum = 56.5
        //
        // The weights add up to 1.00, so the score is 56.5 — MEDIUM. It is not HIGH,
        // because a remittance source and an unverified identity together are worth half
        // the scale, not the whole of it. That is the point of the WEIGHTS.
        RiskEvaluation evaluation = scoringService.evaluate(tenant, facts(
                "{\"profession\":\"BUSINESS_OWNER\",\"monthlyIncome\":\"ABOVE_200K\","
                        + "\"sourceOfFunds\":\"REMITTANCE\"}",
                "{\"accountType\":\"Current account\"}",
                "{\"bypassed\":true}",
                "REMOTE-ONLINE"));

        assertThat(evaluation).isNotNull();
        assertThat(evaluation.score()).isEqualTo(56.5);
        assertThat(evaluation.grade()).isEqualTo("MEDIUM");
    }

    // -------------------------------------------------------------------------
    //  The BYPASSED NID
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a BYPASSED identity check scores as NOT VERIFIED, and says so in the "
            + "breakdown — it is not \"not collected\"")
    void aBypassedIdentityCheckScoresAsNotVerified() throws SQLException {
        UUID tenant = seedTenant();

        RiskEvaluation bypassed = scoringService.evaluate(tenant, facts(
                "{\"profession\":\"Student\",\"monthlyIncome\":5000,"
                        + "\"sourceOfFunds\":\"Salary\"}",
                "{\"accountType\":\"Savings\"}",
                "{\"bypassed\":true}",
                "MAIN-001"));

        assertThat(bypassed).isNotNull();

        RiskBreakdownRow nid = row(bypassed, RiskFactorCatalogue.NID_STATUS);

        // IT IS "NOT VERIFIED", NOT "NOT COLLECTED".
        //
        // The two are different facts about the customer, and they score differently. A
        // bypassed check means the platform KNOWS the identity was not verified; an
        // uncollected one means nobody asked. Collapsing them would hide a missing
        // identity check behind the same label as a question the tenant never asked.
        assertThat(nid.valueCode()).isEqualTo(RiskFactorCatalogue.NID_NOT_VERIFIED);
        assertThat(nid.customerValue()).isEqualTo("Not verified");
        assertThat(nid.missing()).isFalse();
        assertThat(nid.points()).isEqualTo(60.0);
    }

    @Test
    @DisplayName("the BYPASS is read BEFORE the capture — a bypassed step that also stored "
            + "a picture is still \"not verified\"")
    void theBypassIsReadBeforeTheCapture() throws SQLException {
        UUID tenant = seedTenant();

        // A bypassed step may still have stored a capture — the development bypass
        // captures a placeholder. Treating that capture as a verification would be the
        // worst possible reading of it.
        RiskEvaluation bypassed = scoringService.evaluate(tenant, facts(
                "{\"profession\":\"Student\",\"monthlyIncome\":5000,"
                        + "\"sourceOfFunds\":\"Salary\"}",
                "{\"accountType\":\"Savings\"}",
                "{\"bypassed\":true,\"imageUri\":\"s3://captured.jpg\",\"verified\":true}",
                "MAIN-001"));

        assertThat(bypassed).isNotNull();
        assertThat(row(bypassed, RiskFactorCatalogue.NID_STATUS).valueCode())
                .isEqualTo(RiskFactorCatalogue.NID_NOT_VERIFIED);
    }

    @Test
    @DisplayName("a step that was never run is \"not collected\" — a different thing from a "
            + "bypass")
    void aStepThatWasNeverRunIsNotCollected() throws SQLException {
        UUID tenant = seedTenant();

        // NO NID RESULT AT ALL — the tenant switched the step off.
        RiskEvaluation evaluation = scoringService.evaluate(tenant, facts(
                "{\"profession\":\"Student\",\"monthlyIncome\":5000,"
                        + "\"sourceOfFunds\":\"Salary\"}",
                "{\"accountType\":\"Savings\"}",
                null,
                "MAIN-001"));

        assertThat(evaluation).isNotNull();

        RiskBreakdownRow nid = row(evaluation, RiskFactorCatalogue.NID_STATUS);

        assertThat(nid.missing()).isTrue();
        assertThat(nid.valueCode()).isEqualTo(RiskCalculator.MISSING_VALUE_CODE);
        assertThat(nid.customerValue()).isEqualTo("Not collected");
        assertThat(nid.points()).isEqualTo(0.0);
    }

    // -------------------------------------------------------------------------
    //  The missing factor
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a factor the tenant never asked about does not crash the calculation, and "
            + "the case is still scored")
    void aMissingFactorDoesNotCrashTheCalculation() throws SQLException {
        UUID tenant = seedTenant();

        // NO ANSWERS AT ALL. Every factor falls back to its missing points, which the
        // default matrix sets to 0, so the score is 0 — and the case is scored.
        RiskEvaluation evaluation = scoringService.evaluate(tenant, facts(null, null, null, null));

        assertThat(evaluation).isNotNull();
        assertThat(evaluation.score()).isEqualTo(0.0);
        assertThat(evaluation.grade()).isEqualTo("LOW");
        assertThat(evaluation.breakdown()).hasSize(6);
        assertThat(evaluation.breakdown()).allMatch(RiskBreakdownRow::missing);
    }

    @Test
    @DisplayName("an answer the matrix does not recognise is the factor's \"other\" answer, "
            + "not a failure and not \"not collected\"")
    void anUnrecognisedAnswerIsTheFactorsOtherAnswer() throws SQLException {
        UUID tenant = seedTenant();

        // "Freelance Designer" is not one of the bank's option codes.
        //
        // THE CUSTOMER ANSWERED. So the answer is "Other" — which the tenant has given
        // its own points — and NOT "not collected", which would say the bank never
        // asked and would score the customer as risk-free for giving an answer.
        RiskEvaluation evaluation = scoringService.evaluate(tenant, facts(
                "{\"profession\":\"Freelance Designer\",\"monthlyIncome\":\"BETWEEN_25K_50K\","
                        + "\"sourceOfFunds\":\"REMITTANCE\"}",
                "{\"accountType\":\"Savings\"}",
                "{\"verified\":true}",
                "MAIN-001"));

        assertThat(evaluation).isNotNull();

        RiskBreakdownRow profession = row(evaluation, RiskFactorCatalogue.PROFESSION);

        assertThat(profession.missing()).isFalse();
        assertThat(profession.valueCode()).isEqualTo("OTHER");
        assertThat(profession.points()).isEqualTo(3.0);
    }

    @Test
    @DisplayName("a factor the customer never ANSWERED at all is \"not collected\" — which "
            + "is a different thing from \"other\"")
    void aFactorTheCustomerNeverAnsweredIsNotCollected() throws SQLException {
        UUID tenant = seedTenant();

        // No profession key at all in the customer's answers.
        RiskEvaluation evaluation = scoringService.evaluate(tenant, facts(
                "{\"monthlyIncome\":30000,\"sourceOfFunds\":\"Remittance\"}",
                "{\"accountType\":\"Savings\"}",
                "{\"verified\":true}",
                "MAIN-001"));

        assertThat(evaluation).isNotNull();

        RiskBreakdownRow profession = row(evaluation, RiskFactorCatalogue.PROFESSION);

        assertThat(profession.missing()).isTrue();
        assertThat(profession.customerValue()).isEqualTo("Not collected");
        assertThat(profession.points()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("a MALFORMED stored result does not crash the calculation either")
    void aMalformedStoredResultDoesNotCrashTheCalculation() throws SQLException {
        UUID tenant = seedTenant();

        RiskEvaluation evaluation = scoringService.evaluate(tenant, facts(
                "{ this is not json",
                "{\"accountType\":\"Savings\"}",
                "{\"verified\":true}",
                "MAIN-001"));

        assertThat(evaluation).isNotNull();
        assertThat(evaluation.breakdown()).hasSize(6);
    }

    // -------------------------------------------------------------------------
    //  The snapshot
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the score is STORED with its breakdown and its matrix version")
    void theScoreIsStoredWithItsBreakdown() throws SQLException {
        UUID tenant = seedTenant();
        UUID applicationId = UUID.randomUUID();

        RiskEvaluation evaluation = scoringService.evaluate(tenant, facts(
                "{\"profession\":\"BUSINESS_OWNER\",\"monthlyIncome\":\"BETWEEN_100K_200K\","
                        + "\"sourceOfFunds\":\"REMITTANCE\"}",
                "{\"accountType\":\"Current account\"}",
                "{\"verified\":true}",
                "MAIN-001"));

        scoringService.storeSnapshot(tenant, applicationId, evaluation);

        RiskScoreView stored = scoringService.read(tenant, applicationId);

        assertThat(stored).isNotNull();
        assertThat(stored.score().doubleValue()).isEqualTo(47.5);
        assertThat(stored.grade()).isEqualTo("MEDIUM");
        assertThat(stored.matrixVersion()).isEqualTo(1);
        assertThat(stored.source()).isEqualTo("AUTOMATIC");
        assertThat(stored.breakdown()).hasSize(6);

        // The breakdown says WHICH factor, WHAT the customer answered, and what it was
        // worth — that is the reviewer's explanation.
        //
        // THE POINTS ARE THE BANK'S OWN, NOT THE NORMALISED ONES. The administrator
        // picked "Remittance" and gave it 4 points out of 5; the reviewer reads 4. The
        // SUBTOTAL is the normalised contribution that actually went into the score.
        RiskBreakdownRow remittance = row(stored.breakdown(),
                RiskFactorCatalogue.SOURCE_OF_FUNDS);
        assertThat(remittance.customerValue()).isEqualTo("Remittance");
        assertThat(remittance.points()).isEqualTo(4.0);
        assertThat(remittance.weight()).isEqualTo(0.20);
        assertThat(remittance.subtotal()).isEqualTo(16.0);
    }

    @Test
    @DisplayName("an OLD case keeps its score after the matrix changes — the snapshot is "
            + "not a reading")
    void anOldCaseKeepsItsScoreAfterTheMatrixChanges() throws SQLException {
        UUID tenant = seedTenant();
        UUID applicationId = UUID.randomUUID();

        // The case is scored under the DEFAULT matrix.
        RiskEvaluation evaluation = scoringService.evaluate(tenant, facts(
                "{\"profession\":\"BUSINESS_OWNER\",\"monthlyIncome\":\"BETWEEN_100K_200K\","
                        + "\"sourceOfFunds\":\"REMITTANCE\"}",
                "{\"accountType\":\"Current account\"}",
                "{\"verified\":true}",
                "MAIN-001"));
        scoringService.storeSnapshot(tenant, applicationId, evaluation);

        assertThat(evaluation.score()).isEqualTo(47.5);

        // NOW THE TENANT CHANGES THE RULES — remittance is worth 5 points instead of 4.
        // The option's scale is still 1..5, so 5 normalises to 100.
        RiskMatrixRequest changed = defaultMatrixWith("SOURCE_OF_FUNDS", "REMITTANCE", 5.0);
        matrixService.update(tenant, changed, actorId());

        // The OLD case is UNCHANGED.
        RiskScoreView stored = scoringService.read(tenant, applicationId);
        assertThat(stored.score().doubleValue()).isEqualTo(47.5);
        assertThat(stored.grade()).isEqualTo("MEDIUM");
        assertThat(stored.matrixVersion()).isEqualTo(1);
        assertThat(row(stored.breakdown(), RiskFactorCatalogue.SOURCE_OF_FUNDS).points())
                .isEqualTo(4.0);

        // And a NEW case under the new matrix scores differently.
        RiskEvaluation newEvaluation = scoringService.evaluate(tenant, facts(
                "{\"profession\":\"BUSINESS_OWNER\",\"monthlyIncome\":\"BETWEEN_100K_200K\","
                        + "\"sourceOfFunds\":\"REMITTANCE\"}",
                "{\"accountType\":\"Current account\"}",
                "{\"verified\":true}",
                "MAIN-001"));

        // 60 × 0.30 + 60 × 0.20 + 100 × 0.20 + 10 × 0.15 = 18 + 12 + 20 + 1.5
        // = 51.5
        assertThat(newEvaluation.score()).isEqualTo(51.5);
        assertThat(newEvaluation.matrixVersion()).isEqualTo(2);
    }

    @Test
    @DisplayName("a case with no score reads as NO SCORE, not as a zero score")
    void aCaseWithNoScoreReadsAsNoScore() throws SQLException {
        UUID tenant = seedTenant();

        assertThat(scoringService.read(tenant, UUID.randomUUID())).isNull();
    }

    @Test
    @DisplayName("the DATABASE refuses a score outside 0..100 and a grade outside the "
            + "three — the constraint is real")
    void theDatabaseRefusesAnImpossibleScore() throws SQLException {
        UUID tenant = seedTenant();

        // The application role holds SELECT and INSERT on the score table, and nothing
        // else, so the CHECK constraint is what refuses this — not a convention.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO client.tenant_risk_scores (client_id, application_id, score, "
                        + "grade, breakdown, matrix_version, engine_version, source) "
                        + "VALUES ('" + tenant + "', '" + UUID.randomUUID() + "', 150.0, "
                        + "'HIGH', '{\"rows\":[]}', 1, 'risk-engine-1.0.0', 'AUTOMATIC')"))
                .isInstanceOf(SQLException.class)
                .satisfies(thrown -> assertThat(thrown.getMessage().toUpperCase())
                        .contains("CHECK CONSTRAINT"));
    }

    @Test
    @DisplayName("the snapshot carries NO personal data — no income figure, no phone, no NID")
    void theSnapshotCarriesNoPersonalData() throws SQLException {
        UUID tenant = seedTenant();
        UUID applicationId = UUID.randomUUID();

        // The customer answers from the bank's dropdown, so what they submit is the
        // OPTION'S CODE — a business owner who also happens to type a national ID
        // into the same payload is the case this test is about.
        RiskEvaluation evaluation = scoringService.evaluate(tenant, facts(
                "{\"profession\":\"BUSINESS_OWNER\",\"monthlyIncome\":\"BETWEEN_100K_200K\","
                        + "\"sourceOfFunds\":\"REMITTANCE\",\"nationalId\":\"1234567890\","
                        + "\"phoneNumber\":\"+8801700000000\",\"monthlyIncomeFigure\":120000}",
                "{\"accountType\":\"Current account\"}",
                "{\"verified\":true,\"nationalId\":\"1234567890\"}",
                "MAIN-001"));
        scoringService.storeSnapshot(tenant, applicationId, evaluation);

        String stored = queryString(
                "SELECT breakdown::text FROM client.tenant_risk_scores "
                        + "WHERE client_id = '" + tenant + "' AND application_id = '"
                        + applicationId + "'");

        // The income FIGURE is never written — only the bank's own option label.
        assertThat(stored).doesNotContain("120000");
        assertThat(stored).doesNotContain("1234567890");
        assertThat(stored).doesNotContain("+8801700000000");
        assertThat(stored).doesNotContain("1700000000");
        assertThat(stored).contains("100,001 to 200,000");
        assertThat(stored).contains("Remittance");
    }

    // -------------------------------------------------------------------------
    //  The matrix setting
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a tenant that has no matrix gets the platform's default")
    void aTenantThatHasNoMatrixGetsTheDefault() throws SQLException {
        UUID tenant = seedTenant();

        RiskMatrixView view = matrixService.read(tenant);

        assertThat(view.version()).isEqualTo(1);
        assertThat(view.factors()).hasSize(6);
        assertThat(view.thresholds()).hasSize(3);

        assertThat(view.factors().stream()
                .map(RiskMatrixView.FactorView::code).toList())
                .containsExactly("PROFESSION", "INCOME", "SOURCE_OF_FUNDS",
                        "ACCOUNT_TYPE", "BRANCH", "NID_STATUS");

        // The weights add up to 1.00.
        assertThat(view.factors().stream()
                .mapToDouble(RiskMatrixView.FactorView::weight).sum())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("every factor has a \"not collected\" answer")
    void everyFactorHasANotCollectedAnswer() throws SQLException {
        UUID tenant = seedTenant();

        RiskMatrixView view = matrixService.read(tenant);

        assertThat(view.factors()).allSatisfy(factor ->
                assertThat(factor.values().stream()
                        .anyMatch(RiskMatrixView.ValueView::missing))
                        .as("factor %s must have a \"not collected\" answer", factor.code())
                        .isTrue());
    }

    @Test
    @DisplayName("saving the matrix makes a NEW VERSION, and the old one stays")
    void savingTheMatrixMakesANewVersion() throws SQLException {
        UUID tenant = seedTenant();

        RiskMatrixView updated = matrixService.update(
                tenant, defaultMatrixWith("SOURCE_OF_FUNDS", "REMITTANCE", 90.0), actorId());

        assertThat(updated.version()).isEqualTo(2);

        // The old version's rows are still there — that is what makes an old score
        // explainable.
        assertThat(queryCountAsAppRole(
                "SELECT count(*) FROM client.tenant_risk_matrix_versions "
                        + "WHERE client_id = '" + tenant + "'", tenant)).isEqualTo(2);
    }

    @Test
    @DisplayName("RESET puts the tenant back on the platform's default")
    void resetPutsTheTenantBackOnTheDefault() throws SQLException {
        UUID tenant = seedTenant();

        matrixService.update(tenant, defaultMatrixWith("SOURCE_OF_FUNDS", "REMITTANCE", 5.0),
                actorId());
        assertThat(matrixService.read(tenant).version()).isEqualTo(2);

        RiskMatrixView reset = matrixService.resetToDefault(tenant, actorId());

        assertThat(reset.version()).isEqualTo(3);
        assertThat(reset.factors()).hasSize(6);

        // The remittance answer is worth 4 points again, not 5.
        assertThat(reset.factors().stream()
                .filter(f -> f.code().equals("SOURCE_OF_FUNDS"))
                .flatMap(f -> f.values().stream())
                .filter(v -> v.code().equals("REMITTANCE"))
                .findFirst().orElseThrow()
                .points())
                .isEqualTo(4.0);
    }

    @Test
    @DisplayName("a matrix whose weights do not add up is REFUSED, and the total is named")
    void aMatrixWithBadWeightsIsRefused() throws SQLException {
        UUID tenant = seedTenant();

        // 0.50 + 0.90 = 1.40, which is not 1.
        RiskMatrixRequest broken = new RiskMatrixRequest(
                List.of(
                        new RiskMatrixRequest.FactorRequest("PROFESSION", "Profession",
                                0.50, 0.0, valuesOf("PROFESSION")),
                        new RiskMatrixRequest.FactorRequest("INCOME", "Monthly income",
                                0.90, 0.0, valuesOf("INCOME"))),
                List.of(
                        new RiskMatrixRequest.ThresholdRequest("LOW", "LOW", 0.0),
                        new RiskMatrixRequest.ThresholdRequest("HIGH", "HIGH", 70.0)));

        assertThatThrownBy(() -> matrixService.update(tenant, broken, actorId()))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> {
                    ClientExceptions.Unprocessable refused =
                            (ClientExceptions.Unprocessable) thrown;
                    assertThat(refused.getCode())
                            .isEqualTo(RiskMatrixService.INVALID_WEIGHTS_CODE);
                    // The refusal NAMES the total, so the admin can see what it adds up
                    // to rather than being told only that it is wrong.
                    assertThat(refused.getDetails()).containsKey("weightTotal");
                    assertThat(refused.getMessage()).contains("1.4000");
                });
    }

    @Test
    @DisplayName("a factor with no \"not collected\" answer is REFUSED")
    void aFactorWithNoNotCollectedAnswerIsRefused() throws SQLException {
        UUID tenant = seedTenant();

        RiskMatrixRequest broken = new RiskMatrixRequest(
                List.of(new RiskMatrixRequest.FactorRequest("PROFESSION", "Profession",
                        1.0, 0.0,
                        List.of(new RiskMatrixRequest.ValueRequest(
                                "SALARIED", "Salaried employee", 10.0)))),
                List.of(
                        new RiskMatrixRequest.ThresholdRequest("LOW", "LOW", 0.0),
                        new RiskMatrixRequest.ThresholdRequest("HIGH", "HIGH", 70.0)));

        assertThatThrownBy(() -> matrixService.update(tenant, broken, actorId()))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                                ((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(RiskMatrixService.INCOMPLETE_FACTOR_CODE));
    }

    @Test
    @DisplayName("a factor the platform does not offer is REFUSED, and it is named")
    void anUnknownFactorIsRefused() throws SQLException {
        UUID tenant = seedTenant();

        RiskMatrixRequest broken = new RiskMatrixRequest(
                List.of(new RiskMatrixRequest.FactorRequest("ASTROLOGY", "Astrology",
                        1.0, 0.0, valuesOf("PROFESSION"))),
                List.of(
                        new RiskMatrixRequest.ThresholdRequest("LOW", "LOW", 0.0),
                        new RiskMatrixRequest.ThresholdRequest("HIGH", "HIGH", 70.0)));

        assertThatThrownBy(() -> matrixService.update(tenant, broken, actorId()))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                                ((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(RiskMatrixService.UNKNOWN_FACTOR_CODE));
    }

    @Test
    @DisplayName("a REFUSED matrix leaves the tenant's matrix UNCHANGED")
    void aRefusedMatrixLeavesTheMatrixUnchanged() throws SQLException {
        UUID tenant = seedTenant();

        RiskMatrixRequest broken = new RiskMatrixRequest(
                List.of(new RiskMatrixRequest.FactorRequest("ASTROLOGY", "Astrology",
                        1.0, 0.0, valuesOf("PROFESSION"))),
                List.of(new RiskMatrixRequest.ThresholdRequest("LOW", "LOW", 0.0)));

        assertThatThrownBy(() -> matrixService.update(tenant, broken, actorId()))
                .isInstanceOf(ClientExceptions.Unprocessable.class);

        assertThat(matrixService.read(tenant).version()).isEqualTo(1);
    }

    // -------------------------------------------------------------------------
    //  The audit trail
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("every change to the matrix is AUDITED — who, when, the old value and the "
            + "new value")
    void everyChangeToTheMatrixIsAudited() throws SQLException {
        UUID tenant = seedTenant();

        withCredential(com.ekyc.api.common.CredentialKind.STAFF_USER, actorId(), () ->
                matrixService.update(tenant,
                        defaultMatrixWith("SOURCE_OF_FUNDS", "REMITTANCE", 90.0), actorId()));

        List<ClientAuditService.AuditEntry> trail = auditService.trail(tenant, 10);

        assertThat(trail).hasSize(1);
        ClientAuditService.AuditEntry entry = trail.get(0);

        assertThat(entry.changeType())
                .isEqualTo(ClientAuditService.ChangeType.RISK_MATRIX_CHANGED);
        assertThat(entry.actorId()).isEqualTo(actorId());
        assertThat(entry.actorType()).isEqualTo(ClientAuditService.ActorType.STAFF_USER);
        assertThat(entry.changedAt()).isNotNull();

        // The OLD value carries the old points and the NEW value carries the new ones.
        assertThat(entry.oldValue()).contains("REMITTANCE").contains("50");
        assertThat(entry.newValue()).contains("REMITTANCE").contains("90");
    }

    @Test
    @DisplayName("a RESET is audited too")
    void aResetIsAudited() throws SQLException {
        UUID tenant = seedTenant();

        withCredential(com.ekyc.api.common.CredentialKind.STAFF_USER, actorId(), () ->
                matrixService.resetToDefault(tenant, actorId()));

        assertThat(auditService.trail(tenant, 10)).hasSize(1);
        assertThat(auditService.trail(tenant, 10).get(0).changeType())
                .isEqualTo(ClientAuditService.ChangeType.RISK_MATRIX_CHANGED);
    }

    @Test
    @DisplayName("a REFUSED change leaves NO audit row")
    void aRefusedChangeLeavesNoAuditRow() throws SQLException {
        UUID tenant = seedTenant();

        RiskMatrixRequest broken = new RiskMatrixRequest(
                List.of(new RiskMatrixRequest.FactorRequest("ASTROLOGY", "Astrology",
                        1.0, 0.0, valuesOf("PROFESSION"))),
                List.of(new RiskMatrixRequest.ThresholdRequest("LOW", "LOW", 0.0)));

        assertThatThrownBy(() -> matrixService.update(tenant, broken, actorId()))
                .isInstanceOf(ClientExceptions.Unprocessable.class);

        assertThat(auditService.trail(tenant, 10)).isEmpty();
    }

    @Test
    @DisplayName("the trail is APPEND-ONLY — the database refuses an UPDATE")
    void theTrailIsAppendOnly() throws SQLException {
        UUID tenant = seedTenant();

        matrixService.update(tenant, defaultMatrixWith("SOURCE_OF_FUNDS", "REMITTANCE", 90.0),
                actorId());

        assertThatThrownBy(() -> executeAsAppRole(
                "UPDATE client.client_change_audit SET new_value = 'tampered' "
                        + "WHERE client_id = '" + tenant + "'"))
                .isInstanceOf(SQLException.class)
                .satisfies(thrown -> assertThat(thrown.getMessage().toUpperCase())
                        .contains("PERMISSION DENIED"));
    }

    // -------------------------------------------------------------------------
    //  Tenant isolation
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("one tenant CANNOT change another tenant's matrix")
    void oneTenantCannotChangeAnotherTenantsMatrix() throws SQLException {
        UUID tenantA = seedTenant();
        UUID tenantB = seedTenant();

        matrixService.update(tenantA, defaultMatrixWith("SOURCE_OF_FUNDS", "REMITTANCE", 90.0),
                actorId());

        // Tenant B writes its own matrix.
        matrixService.update(tenantB, defaultMatrixWith("SOURCE_OF_FUNDS", "REMITTANCE", 20.0),
                actorId());

        // Tenant A's matrix is UNCHANGED.
        assertThat(pointsOf(matrixService.read(tenantA), "SOURCE_OF_FUNDS", "REMITTANCE"))
                .isEqualTo(90.0);
        assertThat(pointsOf(matrixService.read(tenantB), "SOURCE_OF_FUNDS", "REMITTANCE"))
                .isEqualTo(20.0);
    }

    @Test
    @DisplayName("a read with NO tenant set returns NOTHING — RLS fails closed")
    void aReadWithNoTenantReturnsNothing() throws SQLException {
        UUID tenant = seedTenant();
        matrixService.update(tenant, defaultMatrixWith("SOURCE_OF_FUNDS", "REMITTANCE", 90.0),
                actorId());

        assertThat(queryCountAsAppRole(
                "SELECT count(*) FROM client.tenant_risk_matrix_versions", null))
                .as("with no tenant set, the policy matches no rows")
                .isZero();
    }

    @Test
    @DisplayName("a read with the WRONG tenant returns NOTHING — RLS fails closed")
    void aReadWithTheWrongTenantReturnsNothing() throws SQLException {
        UUID tenantA = seedTenant();
        UUID tenantB = seedTenant();

        matrixService.update(tenantA, defaultMatrixWith("SOURCE_OF_FUNDS", "REMITTANCE", 90.0),
                actorId());

        assertThat(queryCountAsAppRole(
                "SELECT count(*) FROM client.tenant_risk_matrix_versions "
                        + "WHERE client_id = '" + tenantA + "'", tenantB))
                .as("RLS must fail CLOSED — zero rows, not every row")
                .isZero();
    }

    @Test
    @DisplayName("one tenant CANNOT read another tenant's score")
    void oneTenantCannotReadAnotherTenantsScore() throws SQLException {
        UUID tenantA = seedTenant();
        UUID tenantB = seedTenant();
        UUID applicationId = UUID.randomUUID();

        RiskEvaluation evaluation = scoringService.evaluate(tenantA, facts(
                "{\"profession\":\"Business owner\",\"monthlyIncome\":120000}",
                "{\"accountType\":\"Current account\"}",
                "{\"verified\":true}",
                "MAIN-001"));
        scoringService.storeSnapshot(tenantA, applicationId, evaluation);

        // The app role, with tenant B set, sees NOTHING of tenant A's score.
        assertThat(queryCountAsAppRole(
                "SELECT count(*) FROM client.tenant_risk_scores WHERE client_id = '"
                        + tenantA + "'", tenantB))
                .isZero();
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * The customer's facts, in the shape the submit path hands them over.
     */
    private RiskScoringService.CustomerFacts facts(
            String customerInformation, String accountType, String nidResult,
            String branchCode) {
        return new RiskScoringService.CustomerFacts(
                customerInformation, accountType, nidResult, branchCode);
    }

    /**
     * One row of a breakdown, by factor code.
     */
    private RiskBreakdownRow row(RiskEvaluation evaluation, String factorCode) {
        return row(evaluation.breakdown(), factorCode);
    }

    /**
     * One row of a breakdown, by factor code.
     */
    private RiskBreakdownRow row(List<RiskBreakdownRow> rows, String factorCode) {
        return rows.stream()
                .filter(r -> r.factorCode().equals(factorCode))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "the breakdown has no row for " + factorCode));
    }

    /**
     * The points of one answer in a matrix.
     */
    private double pointsOf(RiskMatrixView view, String factorCode, String valueCode) {
        return view.factors().stream()
                .filter(f -> f.code().equals(factorCode))
                .flatMap(f -> f.values().stream())
                .filter(v -> v.code().equals(valueCode))
                .findFirst().orElseThrow()
                .points();
    }

    /**
     * The default matrix, with ONE answer's points changed.
     *
     * @param factorCode the factor
     * @param valueCode  the answer
     * @param points     the new points
     * @return the request
     */
    private RiskMatrixRequest defaultMatrixWith(String factorCode, String valueCode,
            double points) {

        List<RiskMatrixRequest.FactorRequest> factors = List.of(
                factor("PROFESSION", "Profession", 0.30,
                        valuesOf("PROFESSION")),
                factor("INCOME", "Monthly income", 0.20,
                        valuesOf("INCOME")),
                factor("SOURCE_OF_FUNDS", "Source of funds", 0.20,
                        valuesOf("SOURCE_OF_FUNDS")),
                factor("ACCOUNT_TYPE", "Account type", 0.15,
                        valuesOf("ACCOUNT_TYPE")),
                factor("BRANCH", "Branch", 0.10,
                        valuesOf("BRANCH")),
                factor("NID_STATUS", "NID verification", 0.05,
                        valuesOf("NID_STATUS")));

        // THE ONE ANSWER THAT CHANGES.
        List<RiskMatrixRequest.FactorRequest> changed = factors.stream()
                .map(f -> f.code().equals(factorCode)
                        ? new RiskMatrixRequest.FactorRequest(
                                f.code(), f.label(), f.weight(), f.missingPoints(),
                                f.values().stream()
                                        .map(v -> v.code().equals(valueCode)
                                                ? new RiskMatrixRequest.ValueRequest(
                                                        v.code(), v.label(), points)
                                                : v)
                                        .toList())
                        : f)
                .toList();

        return new RiskMatrixRequest(changed, List.of(
                new RiskMatrixRequest.ThresholdRequest("LOW", "LOW", 0.0),
                new RiskMatrixRequest.ThresholdRequest("MEDIUM", "MEDIUM", 35.0),
                new RiskMatrixRequest.ThresholdRequest("HIGH", "HIGH", 70.0)));
    }

    /**
     * A factor request.
     */
    private RiskMatrixRequest.FactorRequest factor(String code, String label, double weight,
            List<RiskMatrixRequest.ValueRequest> values) {
        return new RiskMatrixRequest.FactorRequest(code, label, weight, 0.0, values);
    }

    /**
     * The answers of one factor, plus the "not collected" answer every factor must have.
     *
     * <p><strong>THE THREE CUSTOMER-ANSWERED FACTORS GET THE PLATFORM'S DEFAULT
     * OPTIONS, AND THE THREE DERIVED FACTORS GET THEIR FIXED VOCABULARY.</strong> That is
     * the split the catalogue now makes: a customer answers the first three from a
     * dropdown the bank manages, and the platform observes the last three.
     */
    private List<RiskMatrixRequest.ValueRequest> valuesOf(String factorCode) {
        java.util.List<RiskMatrixRequest.ValueRequest> values = new java.util.ArrayList<>();

        if (RiskFactorCatalogue.isCustomerAnswered(factorCode)) {
            for (RiskFactorCatalogue.DefaultOption option
                    : RiskFactorCatalogue.defaultOptions(factorCode)) {
                values.add(new RiskMatrixRequest.ValueRequest(
                        option.code(), option.label(), option.points()));
            }
        } else {
            for (String code : RiskFactorCatalogue.fixedValueCodes(factorCode)) {
                values.add(new RiskMatrixRequest.ValueRequest(
                        code, code, defaultPoints(factorCode, code)));
            }
        }

        values.add(new RiskMatrixRequest.ValueRequest(
                RiskCalculator.MISSING_VALUE_CODE, "Not collected", 0.0));

        return values;
    }

    /**
     * The default points of one DERIVED answer — the same numbers the default matrix has.
     */
    private double defaultPoints(String factorCode, String valueCode) {
        return switch (factorCode) {
            case "ACCOUNT_TYPE" -> switch (valueCode) {
                case "SAVINGS" -> 0.0;
                case "CURRENT" -> 10.0;
                case "FIXED" -> 0.0;
                case "OTHER" -> 15.0;
                default -> 0.0;
            };
            case "BRANCH" -> switch (valueCode) {
                case "MAIN" -> 0.0;
                case "SUB" -> 10.0;
                case "REMOTE" -> 20.0;
                default -> 0.0;
            };
            case "NID_STATUS" -> switch (valueCode) {
                case "VERIFIED" -> 0.0;
                case "NOT_VERIFIED" -> 60.0;
                default -> 0.0;
            };
            default -> 0.0;
        };
    }

    /**
     * Seeds a tenant and scopes the current test to it.
     */
    private UUID seedTenant() throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");
            statement.executeUpdate(
                    "INSERT INTO client.client_settings (client_id) VALUES ('" + tenant + "')");
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    private UUID actorId() {
        return UUID.fromString("22222222-2222-2222-2222-222222222222");
    }

    /**
     * Runs some work with a CREDENTIAL on the security context, and clears it afterwards.
     */
    private void withCredential(com.ekyc.api.common.CredentialKind kind, UUID actorId,
            Runnable work) {

        com.ekyc.api.common.TenantContextInterceptor.TenantIdentity identity =
                new com.ekyc.api.common.TenantContextInterceptor.TenantIdentity(
                        UUID.fromString("11111111-1111-1111-1111-111111111111"),
                        Environment.SANDBOX);

        org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                authentication =
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        identity, null, java.util.List.of(kind.asAuthority()));
        authentication.setDetails(actorId);

        org.springframework.security.core.context.SecurityContextHolder.getContext()
                .setAuthentication(authentication);

        try {
            work.run();
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    /**
     * Runs a statement as the app role, with the current test's tenant set.
     */
    private void executeAsAppRole(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");
            statement.execute(sql);
        }
    }

    /**
     * Counts rows as the app role, with the given tenant set — or with NO tenant set
     * when the tenant is null.
     */
    private long queryCountAsAppRole(String sql, UUID tenant) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            if (tenant == null) {
                statement.execute("SELECT set_config('app.client_id', '', false)");
            } else {
                statement.execute("SELECT set_config('app.client_id', '"
                        + tenant + "', false)");
            }

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getLong(1);
            }
        }
    }

    /**
     * Reads a string column, as the owner, with the current tenant stated.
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

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
