package com.ekyc.api.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.contracts.domain.ReviewModel;

/**
 * Proves that {@code workflow.kyc_applications.review_model} speaks the CONTRACTS'
 * vocabulary, and not a second one.
 *
 * <p><strong>WHY THIS SUITE EXISTS.</strong> Two vocabularies were written independently
 * and did not overlap at all:
 *
 * <ul>
 *   <li>the contracts' {@code ReviewModel} — {@code SINGLE_LEVEL}, {@code MAKER_CHECKER_BANK},
 *       {@code MAKER_CHECKER_BRANCH} — which is what MASTER.md task 2.7 specifies, what
 *       task 9.1's prompt describes, what task 10.2 maps onto role assignment, and what
 *       eKYC_PRD.md tabulates;</li>
 *   <li>the column's original CHECK constraint — {@code SINGLE}, {@code FOUR_EYES},
 *       {@code RISK_BASED} — which is actually the {@code final_verdicts.decision_source}
 *       vocabulary, answering a different question ("who produced the decision", not
 *       "which review model does this tenant admit cases under").</li>
 * </ul>
 *
 * <p>Every value the contracts produce was REFUSED by the column, so task 9.1's first
 * write — copying the tenant's review model onto the application — failed on every case
 * with a CHECK-constraint violation that named the constraint and not the cause.
 *
 * <p><strong>WHY IT IS BEHAVIOURAL RATHER THAN A CATALOGUE CHECK.</strong> A test that
 * reads {@code pg_constraint} proves the constraint says what it says; it does not prove
 * the column ACCEPTS the contracts' values and REFUSES everything else. Only an INSERT
 * proves that. The suite therefore inserts, and reads the database's answer.
 *
 * <p><strong>WHY THE CONTRACT'S OWN ENUM IS THE SOURCE OF THE EXPECTED VALUES.</strong>
 * The expected set is not written out by hand in this test. It is read from
 * {@link ReviewModel#values()} — so if the contracts' enum ever changes, this test fails
 * rather than silently agreeing with a stale copy of itself.
 */
@Testcontainers
class ReviewModelVocabularyIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE = "ekyc_workflow_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    /**
     * The vocabulary the column carried BEFORE {@code V8} — the {@code decision_source}
     * vocabulary, pasted into the wrong column.
     *
     * <p>These must all be REFUSED. A column that still accepts them is a column with two
     * vocabularies, and a caller that writes the wrong one is not caught.
     */
    private static final String[] LEGACY_VALUES = {"SINGLE", "FOUR_EYES", "RISK_BASED"};

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of("workflow", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of("workflow", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        Flyway flyway = new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("workflow");
        flyway.migrate();
    }

    // -------------------------------------------------------------------------
    //  The column speaks the contracts' vocabulary
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the column ACCEPTS every value of the contracts' ReviewModel")
    void theColumnAcceptsEveryValueOfTheContractsReviewModel() throws SQLException {
        for (ReviewModel model : ReviewModel.values()) {
            assertThatCode(() -> insertApplication(model.name()))
                    .as("the contracts' review model %s must be storable — task 9.1 "
                            + "writes it on EVERY application", model.name())
                    .doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("the column REFUSES the legacy vocabulary — it has ONE vocabulary, not two")
    void theColumnRefusesTheLegacyVocabulary() {
        for (String legacy : LEGACY_VALUES) {
            assertThatThrownBy(() -> insertApplication(legacy))
                    .as("%s is the final_verdicts.decision_source vocabulary, not a review "
                            + "model. The column must not accept it, or the two vocabularies "
                            + "coexist and the wrong one is not caught.", legacy)
                    .isInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(e.getMessage())
                            .as("the failure must be the review_model CHECK constraint")
                            .contains("kyc_applications_review_model_check"));
        }
    }

    @Test
    @DisplayName("the column REFUSES a value that is in NEITHER vocabulary")
    void theColumnRefusesAValueThatIsInNeitherVocabulary() {
        assertThatThrownBy(() -> insertApplication("NOT_A_REVIEW_MODEL"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("kyc_applications_review_model_check"));
    }

    @Test
    @DisplayName("the column's accepted set is EXACTLY the contracts' set — no more, no fewer")
    void theColumnsAcceptedSetIsExactlyTheContractsSet() throws SQLException {
        // The set the DATABASE will accept, discovered by inserting.
        var accepted = new java.util.TreeSet<String>();
        for (String candidate : candidates()) {
            try {
                insertApplication(candidate);
                accepted.add(candidate);
            } catch (SQLException e) {
                // refused — which is the expected outcome for everything outside the set
            }
        }

        var expected = new java.util.TreeSet<String>();
        for (ReviewModel model : ReviewModel.values()) {
            expected.add(model.name());
        }

        assertThat(accepted)
                .as("the column must accept the contracts' vocabulary and NOTHING else — a "
                        + "column with two vocabularies is a column that stores a value "
                        + "whose meaning depends on who wrote it")
                .isEqualTo(expected);
    }

    /**
     * Every value worth trying: the contracts' set, the legacy set, and some noise.
     *
     * <p>The noise matters — without it, a column that accepted EVERYTHING would pass the
     * "accepts the contracts' values" test and only fail on the legacy set.
     */
    private static java.util.List<String> candidates() {
        var all = new java.util.ArrayList<String>();
        for (ReviewModel model : ReviewModel.values()) {
            all.add(model.name());
        }
        all.addAll(Arrays.asList(LEGACY_VALUES));
        all.addAll(Arrays.asList("NOT_A_REVIEW_MODEL", "", "singleton", "SINGLE_LEVEL "));
        return all;
    }

    private static void insertApplication(String reviewModel) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO workflow.kyc_applications (
                        client_id, session_id, status, review_model, submitted_at)
                    VALUES (gen_random_uuid(), gen_random_uuid(), 'PENDING_MAKER', '%s', now())
                    """.formatted(reviewModel));
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
