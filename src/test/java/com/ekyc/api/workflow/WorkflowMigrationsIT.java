package com.ekyc.api.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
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

/**
 * Proves task 8.15: the six workflow tables exist with RLS enabled and forced.
 *
 * <p><strong>WHY THE BEHAVIOURAL ASSERTIONS ARE THE POINT.</strong> The catalog checks would
 * ALL pass on a table whose policy was written as two {@code CREATE POLICY} statements with
 * the same name, because PostgreSQL accepts the second and REPLACES the first. The result is
 * a policy carrying only {@code WITH CHECK}, which does not filter reads at all — and
 * {@code pg_policies} shows a perfectly ordinary-looking policy either way. That is exactly
 * the failure this suite exists to catch, and it is why the tests below READ as the app
 * role rather than merely INSPECTING the catalog.
 *
 * <p><strong>WHY THE APP ROLE.</strong> {@code ekyc_workflow_app} is NOSUPERUSER and
 * NOBYPASSRLS. The superuser would see every row regardless of the policy, so testing as the
 * superuser would prove nothing at all.
 */
@Testcontainers
class WorkflowMigrationsIT {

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
     * The tenant the CURRENT test is scoped to.
     *
     * <p>A thread-local rather than a static field because JUnit may run test methods on
     * different threads, and a static field would let one test's tenant leak into another's.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    /**
     * Fresh tenant ids for one test.
     */
    private record Tenants(UUID a, UUID b) { }

    private static Tenants tenants() {
        return new Tenants(UUID.randomUUID(), UUID.randomUUID());
    }

    /**
     * The tables in the workflow schema.
     *
     * <p>The first six are task 8.15's. The seventh, {@code audit_projection}, is task
     * 5.13's — the projection the worker writes in the same transaction as the audit
     * insert, so that the API can serve a case's decision trail from its OWN schema
     * without querying the {@code audit} schema across a boundary it may not cross.
     *
     * <p>It is in this list so it inherits the six catalogue checks below: it exists, its
     * RLS is enabled and forced, it carries the canonical policy with the canonical
     * EXPRESSION, and it is granted to the app role. The checks that matter most for a
     * projection are the same ones that matter most for the tables around it — because a
     * projection with a broken policy is a tenant-isolation defect with a quieter failure
     * mode than any of the others.
     */
    private static final List<String> WORKFLOW_TABLES = List.of(
            "kyc_applications",
            "case_reviews",
            "case_comments",
            "case_status_history",
            "case_locks",
            "final_verdicts",
            "audit_projection");

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        // The workflow schema's owner is the SUPERUSER, not the app role — the same reason
        // as in ClientMigrationsIT.
        properties.setOwnerUsernames(java.util.Map.of("workflow", POSTGRES.getUsername()));
        properties.setOwnerPasswords(java.util.Map.of("workflow", POSTGRES.getPassword()));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        // The PRODUCTION migrations — this is what the task is about.
        Flyway flyway = new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("workflow");
        flyway.migrate();
    }

    // -------------------------------------------------------------------------
    //  The task's "done when"
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("all the workflow tables exist")
    void allWorkflowTablesExist() throws SQLException {
        for (String table : WORKFLOW_TABLES) {
            assertThat(tableExists("workflow", table))
                    .as("workflow.%s must exist", table)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("every workflow table has RLS ENABLED and FORCED")
    void everyTableHasRlsEnabledAndForced() throws SQLException {
        for (String table : WORKFLOW_TABLES) {
            assertThat(rlsEnabled("workflow", table))
                    .as("workflow.%s must have ROW LEVEL SECURITY enabled", table)
                    .isTrue();
            assertThat(rlsForced("workflow", table))
                    .as("workflow.%s must have ROW LEVEL SECURITY FORCED — without FORCE the "
                            + "table's OWNER bypasses its own policy", table)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("every workflow table has EXACTLY ONE policy — the canonical tenant_isolation")
    void everyTableHasTheCanonicalPolicy() throws SQLException {
        for (String table : WORKFLOW_TABLES) {
            // EXACTLY ONE, not "at least one".
            //
            // Postgres combines multiple PERMISSIVE policies with OR. So a second policy
            // that matches every row — `USING (true)`, say — makes the table's reads
            // unrestricted, and it does so SILENTLY: `pg_policies` still shows the
            // canonical tenant_isolation policy, and a check that only asked for the
            // policy's presence would pass.
            //
            // This is not a hypothetical. The behavioural tests below (the fail-closed
            // and cross-tenant checks) DO catch it, but only for the tables they seed
            // rows for — and the catalogue check is what covers every table, including
            // the ones no behavioural test has reached yet.
            assertThat(policyNames("workflow", table))
                    .as("workflow.%s must have EXACTLY ONE policy, and it must be "
                            + "tenant_isolation. A second policy is combined with OR, so a "
                            + "permissive one would open the table's reads to every tenant "
                            + "while the catalogue still looked correct", table)
                    .containsExactly("tenant_isolation");
        }
    }

    @Test
    @DisplayName("every workflow table has the canonical policy EXPRESSION")
    void everyTableHasTheCanonicalPolicyExpression() throws SQLException {
        for (String table : WORKFLOW_TABLES) {
            String expression = policyExpression("workflow", table);
            assertThat(expression)
                    .as("workflow.%s's policy must use NULLIF(current_setting('app.client_id', "
                            + "true), '')::uuid — BOTH halves are load-bearing", table)
                    .contains("NULLIF")
                    .contains("current_setting")
                    .contains("app.client_id")
                    .contains("::uuid");
        }
    }

    @Test
    @DisplayName("every workflow table is granted to ekyc_workflow_app")
    void everyTableIsGrantedToTheAppRole() throws SQLException {
        for (String table : WORKFLOW_TABLES) {
            assertThat(hasTablePrivilege(APP_ROLE, "workflow." + table, "SELECT"))
                    .as("ekyc_workflow_app must be able to SELECT workflow.%s", table)
                    .isTrue();
        }
    }

    // -------------------------------------------------------------------------
    //  The boundary, proved by BEHAVIOUR rather than by inspection
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the app role reads its OWN tenant's row")
    void theAppRoleReadsItsOwnTenant() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        Integer count = queryAsAppRole(
                "SELECT count(*) FROM workflow.case_reviews WHERE client_id = '" + tenants.a() + "'");
        assertThat(count).isEqualTo(1);
    }

    @Test
    @DisplayName("the app role canNOT read another tenant's row")
    void theAppRoleCannotReadAnotherTenant() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        Integer count = queryAsAppRole(
                "SELECT count(*) FROM workflow.case_reviews WHERE client_id = '" + tenants.b() + "'");
        assertThat(count)
                .as("the RLS policy must hide tenant B's row from a session scoped to tenant A")
                .isZero();
    }

    @Test
    @DisplayName("a session with NO tenant sees ZERO rows — fail closed")
    void aSessionWithNoTenantSeesNothing() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        Integer count = queryAsAppRoleWithoutTenant("SELECT count(*) FROM workflow.case_reviews");
        assertThat(count)
                .as("with no tenant set the policy must match NO rows — fail CLOSED, not fail open")
                .isZero();
    }

    @Test
    @DisplayName("a REUSED connection with the setting reset to '' also sees ZERO rows")
    void aReusedConnectionWithAnEmptySettingSeesNothing() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        Integer count = queryAsAppRoleWithEmptySetting("SELECT count(*) FROM workflow.case_reviews");
        assertThat(count)
                .as("the empty-string form must also be fail-closed")
                .isZero();
    }

    @Test
    @DisplayName("a WRITE with another tenant's client_id is refused")
    void aWriteWithAnotherTenantsClientIdIsRefused() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO workflow.case_comments (client_id, application_id, body, "
                        + "comment_type, internal) VALUES ('" + tenants.b() + "', '" + tenants.b()
                        + "', 'a note', 'NOTE', true)"))
                .isInstanceOf(SQLException.class);
    }

    // -------------------------------------------------------------------------
    //  The rules the schema states in its own comments
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("one session produces at most ONE application")
    void oneSessionProducesAtMostOneApplication() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        UUID sessionId = UUID.randomUUID();
        executeAsAppRole(
                "INSERT INTO workflow.kyc_applications (client_id, session_id, status, "
                        + "review_model, submitted_at) VALUES ('" + tenants.a() + "', '" + sessionId
                        + "', 'PENDING_MAKER', 'SINGLE_LEVEL', now())");

        // Two applications for one session would put the same customer in the bank's queue
        // twice, and a reviewer could approve one and reject the other.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO workflow.kyc_applications (client_id, session_id, status, "
                        + "review_model, submitted_at) VALUES ('" + tenants.a() + "', '" + sessionId
                        + "', 'PENDING_MAKER', 'SINGLE_LEVEL', now())"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the UNIQUE constraint, not a permissions error")
                        .contains("duplicate key"));
    }

    @Test
    @DisplayName("a case can hold only ONE live lock")
    void aCaseCanHoldOnlyOneLiveLock() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        UUID applicationId = UUID.randomUUID();
        executeAsAppRole(
                "INSERT INTO workflow.case_locks (client_id, application_id, locked_by, "
                        + "expires_at) VALUES ('" + tenants.a() + "', '" + applicationId
                        + "', '" + UUID.randomUUID() + "', now() + interval '15 minutes')");

        // THIS IS THE WHOLE POINT OF THE LOCK TABLE. With a column on the applications
        // table, the second reviewer would read "unlocked", write their own id, and both
        // would believe they held the lock. Here the second INSERT is refused by the
        // database, so the lock is won by the database's concurrency and not by whichever
        // writer happened to be last.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO workflow.case_locks (client_id, application_id, locked_by, "
                        + "expires_at) VALUES ('" + tenants.a() + "', '" + applicationId
                        + "', '" + UUID.randomUUID() + "', now() + interval '15 minutes')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the UNIQUE constraint")
                        .contains("duplicate key"));
    }

    @Test
    @DisplayName("a lock's expiry must be AFTER its acquisition")
    void aLocksExpiryMustBeAfterItsAcquisition() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // A lock born dead happens when a caller computes the expiry wrongly or the clocks
        // disagree. Catching it at write time beats catching it when somebody tries to use
        // a broken lock.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO workflow.case_locks (client_id, application_id, locked_by, "
                        + "locked_at, expires_at) VALUES ('" + tenants.a() + "', '"
                        + UUID.randomUUID() + "', '" + UUID.randomUUID() + "', now(), "
                        + "now() - interval '1 hour')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint")
                        .contains("case_locks"));
    }

    @Test
    @DisplayName("a comment is INTERNAL by default")
    void aCommentIsInternalByDefault() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // R11: an internal comment NEVER appears in a customer notification. The default
        // has to be the RESTRICTIVE direction — a comment is private unless its author
        // deliberately makes it public — because the mistake is invisible until the
        // customer reads it.
        executeAsAppRole(
                "INSERT INTO workflow.case_comments (client_id, application_id, body, "
                        + "comment_type) VALUES ('" + tenants.a() + "', '" + tenants.a()
                        + "', 'a private note', 'NOTE')");

        assertThat(queryAsAppRoleBoolean(
                "SELECT internal FROM workflow.case_comments WHERE client_id = '" + tenants.a()
                        + "' AND body = 'a private note'"))
                .as("a comment must be private unless its author deliberately makes it public")
                .isTrue();
    }

    @Test
    @DisplayName("a comment may be made EXTERNAL deliberately")
    void aCommentMayBeMadeExternal() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        executeAsAppRole(
                "INSERT INTO workflow.case_comments (client_id, application_id, body, "
                        + "comment_type, internal) VALUES ('" + tenants.a() + "', '" + tenants.a()
                        + "', 'a customer-facing note', 'NOTE', false)");

        assertThat(queryAsAppRoleBoolean(
                "SELECT internal FROM workflow.case_comments WHERE client_id = '" + tenants.a()
                        + "' AND body = 'a customer-facing note'"))
                .isFalse();
    }

    @Test
    @DisplayName("a comment cannot be EMPTY")
    void aCommentCannotBeEmpty() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO workflow.case_comments (client_id, application_id, body, "
                        + "comment_type) VALUES ('" + tenants.a() + "', '" + tenants.a()
                        + "', '   ', 'NOTE')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint")
                        .contains("case_comments"));
    }

    @Test
    @DisplayName("the maker may NOT be the checker")
    void theMakerMayNotBeTheChecker() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        UUID samePerson = UUID.randomUUID();

        // A case where the same person both made and checked a decision has no second pair
        // of eyes. This constraint sees ONE row, so it cannot stop the same person making
        // two review rows — that is a check on a SEQUENCE and lives in code (9.1/9.2). But it
        // DOES refuse to store a verdict that CLAIMS a checker when the maker is the same
        // person, which catches the case where the code is wrong.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO workflow.final_verdicts (client_id, application_id, verdict, "
                        + "decision_source, maker_id, checker_id) VALUES ('" + tenants.a() + "', '"
                        + UUID.randomUUID() + "', 'APPROVE', 'FOUR_EYES', '" + samePerson + "', '"
                        + samePerson + "')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint")
                        .contains("final_verdicts"));
    }

    @Test
    @DisplayName("a FOUR_EYES verdict must name BOTH the maker and the checker")
    void aFourEyesVerdictMustNameBothParties() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // A four-eyes verdict missing one of them is a verdict that claims a second pair of
        // eyes it did not have — precisely the claim the four-eyes rule exists to make
        // true.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO workflow.final_verdicts (client_id, application_id, verdict, "
                        + "decision_source, maker_id) VALUES ('" + tenants.a() + "', '"
                        + UUID.randomUUID() + "', 'APPROVE', 'FOUR_EYES', '" + UUID.randomUUID()
                        + "')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint")
                        .contains("final_verdicts"));
    }

    @Test
    @DisplayName("an AUTOMATED verdict needs NO human actor")
    void anAutomatedVerdictNeedsNoHumanActor() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // A rule decided it, below the risk threshold. There is no human to name, and
        // forcing one would be a fabrication.
        executeAsAppRole(
                "INSERT INTO workflow.final_verdicts (client_id, application_id, verdict, "
                        + "decision_source) VALUES ('" + tenants.a() + "', '" + UUID.randomUUID()
                        + "', 'APPROVE', 'AUTOMATED')");

        assertThat(queryAsAppRole(
                "SELECT count(*) FROM workflow.final_verdicts WHERE client_id = '" + tenants.a()
                        + "' AND decision_source = 'AUTOMATED'"))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a case can hold only ONE verdict")
    void aCaseCanHoldOnlyOneVerdict() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        UUID applicationId = UUID.randomUUID();
        executeAsAppRole(
                "INSERT INTO workflow.final_verdicts (client_id, application_id, verdict, "
                        + "decision_source, maker_id) VALUES ('" + tenants.a() + "', '"
                        + applicationId + "', 'APPROVE', 'MAKER', '" + UUID.randomUUID() + "')");

        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO workflow.final_verdicts (client_id, application_id, verdict, "
                        + "decision_source, maker_id) VALUES ('" + tenants.a() + "', '"
                        + applicationId + "', 'REJECT', 'MAKER', '" + UUID.randomUUID() + "')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the UNIQUE constraint")
                        .contains("duplicate key"));
    }

    @Test
    @DisplayName("a submitted application must say WHEN it was submitted")
    void aSubmittedApplicationMustSayWhen() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // The timestamp is what distinguishes "in the customer's hands" from "in the
        // reviewer's queue". A PENDING_MAKER application with no submitted_at is a case
        // in the queue whose arrival cannot be established.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO workflow.kyc_applications (client_id, session_id, status, "
                        + "review_model) VALUES ('" + tenants.a() + "', '" + UUID.randomUUID()
                        + "', 'PENDING_MAKER', 'SINGLE_LEVEL')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint")
                        .contains("kyc_applications"));
    }

    @Test
    @DisplayName("an application under review cannot also claim the journey FAILED")
    void anApplicationUnderReviewCannotClaimFailure() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // A case in the review queue that also claims the journey failed is two statements
        // that contradict each other.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO workflow.kyc_applications (client_id, session_id, status, "
                        + "review_model, submitted_at, failed_at_step) VALUES ('" + tenants.a()
                        + "', '" + UUID.randomUUID() + "', 'PENDING_MAKER', 'SINGLE_LEVEL', now(), "
                        + "'OCR')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint")
                        .contains("kyc_applications"));
    }

    @Test
    @DisplayName("a status transition with an ACTOR must say in what ROLE")
    void aStatusTransitionWithAnActorMustSayInWhatRole() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // A transition with an actor but no role cannot be placed in the four-eyes
        // sequence, because the role is what makes the sequence meaningful.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO workflow.case_status_history (client_id, application_id, "
                        + "to_status, actor_id) VALUES ('" + tenants.a() + "', '"
                        + UUID.randomUUID() + "', 'PENDING_MAKER', '" + UUID.randomUUID() + "')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint")
                        .contains("case_status_history"));
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Seeds one application with a review for a given pair of tenants, as the OWNER with the
     * tenant stated explicitly.
     *
     * <p>The owner cannot INSERT either — FORCE ROW LEVEL SECURITY applies to the owner as
     * well — so the seed has to state the tenant it is writing.
     */
    private static void seed(UUID tenantA, UUID tenantB) throws SQLException {
        CURRENT_TENANT.set(tenantA);
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            for (UUID tenant : List.of(tenantA, tenantB)) {
                statement.executeUpdate(
                        "INSERT INTO workflow.kyc_applications (id, client_id, session_id, status, "
                                + "review_model, submitted_at) VALUES ('" + tenant + "', '" + tenant
                                + "', '" + UUID.randomUUID() + "', 'PENDING_MAKER', 'SINGLE_LEVEL', "
                                + "now()) ON CONFLICT DO NOTHING");
                statement.executeUpdate(
                        "INSERT INTO workflow.case_reviews (client_id, application_id, "
                                + "reviewer_id, role, action) VALUES ('" + tenant + "', '" + tenant
                                + "', '" + UUID.randomUUID() + "', 'MAKER', 'APPROVE') "
                                + "ON CONFLICT DO NOTHING");
            }
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void executeAsAppRole(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");
            statement.execute(sql);
        }
    }

    private static Integer queryAsAppRole(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    private static boolean queryAsAppRoleBoolean(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getBoolean(1);
            }
        }
    }

    private static Integer queryAsAppRoleWithoutTenant(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    private static Integer queryAsAppRoleWithEmptySetting(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    private static boolean tableExists(String schema, String table) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT EXISTS (SELECT FROM pg_tables WHERE schemaname = '" + schema
                                + "' AND tablename = '" + table + "')")) {
            resultSet.next();
            return resultSet.getBoolean(1);
        }
    }

    private static boolean rlsEnabled(String schema, String table) throws SQLException {
        return booleanFromPgClass(schema, table, "relrowsecurity");
    }

    private static boolean rlsForced(String schema, String table) throws SQLException {
        return booleanFromPgClass(schema, table, "relforcerowsecurity");
    }

    private static boolean booleanFromPgClass(String schema, String table, String column)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT c." + column + " FROM pg_class c "
                                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                                + "WHERE n.nspname = '" + schema + "' AND c.relname = '" + table + "'")) {
            resultSet.next();
            return resultSet.getBoolean(1);
        }
    }

    private static List<String> policyNames(String schema, String table) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT policyname FROM pg_policies WHERE schemaname = '" + schema
                                + "' AND tablename = '" + table + "'")) {
            while (resultSet.next()) {
                names.add(resultSet.getString(1));
            }
        }
        return names;
    }

    private static String policyExpression(String schema, String table) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT coalesce(qual, '') FROM pg_policies WHERE schemaname = '" + schema
                                + "' AND tablename = '" + table + "'")) {
            resultSet.next();
            return resultSet.getString(1);
        }
    }

    private static boolean hasTablePrivilege(String role, String table, String privilege)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT has_table_privilege('" + role + "', '" + table + "', '" + privilege
                                + "')")) {
            resultSet.next();
            return resultSet.getBoolean(1);
        }
    }
}
