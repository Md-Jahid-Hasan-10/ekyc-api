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

/**
 * Proves task 5.13's read half: {@code workflow.case_audit_view} serves a case's decision
 * trail, and serves ONLY the caller's tenant's trail.
 *
 * <p><strong>WHY THIS SUITE EXISTS ALONGSIDE THE CATALOGUE CHECKS.</strong> Everything
 * about {@code workflow.case_audit_view} can look correct in the catalogue while being
 * catastrophically wrong at runtime. A view does not inherit its base table's row-level
 * security: PostgreSQL runs a view as its OWNER, and the owner of the table is the
 * migration role. So a view created without {@code security_invoker = true} returns EVERY
 * TENANT'S ROWS to every caller — while {@code pg_policies} shows a perfectly ordinary
 * policy on the table underneath, and {@code pg_views} shows a perfectly ordinary view.
 *
 * <p>So every assertion below is BEHAVIOURAL: the suite READS as the app role and counts
 * rows. A catalogue check alone could never catch the failure this task is most likely to
 * ship.
 *
 * <p><strong>WHY THE APP ROLE.</strong> {@code ekyc_workflow_app} is NOSUPERUSER and
 * NOBYPASSRLS. The superuser would see every row regardless of the policy, so testing as
 * the superuser would prove nothing at all.
 *
 * <p><strong>WHY THE AUDIT TABLE IS CREATED HERE BY HAND.</strong> The {@code audit}
 * schema belongs to {@code ekyc-worker}, and the worker's migrations are not applied in
 * this container. The suite creates a minimal {@code audit.audit_events} table as the
 * owner so it can prove the negative: that {@code ekyc_workflow_app} cannot read the audit
 * table directly, and must go through the projection's view.
 */
@Testcontainers
class AuditProjectionViewIT {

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
     * The columns MASTER.md names for {@code case_audit_view}.
     *
     * <p>The view's shape is a contract with the API's response body, so it is asserted
     * explicitly rather than by counting. A column silently added to the table would
     * otherwise change the shape of the API's decision trail without anything noticing.
     */
    private static final List<String> VIEW_COLUMNS = List.of(
            "id",
            "event_id",
            "client_id",
            "session_id",
            "application_id",
            "sequence_number",
            "event_type",
            "action",
            "resource_type",
            "resource_id",
            "actor_type",
            "actor_id",
            "payload",
            "payload_hash",
            "occurred_at",
            "recorded_at",
            "correlation_id",
            "event_hash",
            "previous_hash");

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        // The workflow schema's owner is the SUPERUSER, not the app role — the same reason
        // as in WorkflowMigrationsIT.
        properties.setOwnerUsernames(Map.of("workflow", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of("workflow", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        // The PRODUCTION migrations — this is what the task is about.
        Flyway flyway = new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("workflow");
        flyway.migrate();

        createAuditEventsTable();
    }

    /**
     * Creates a minimal {@code audit.audit_events}, as the owner.
     *
     * <p>The table belongs to {@code ekyc-worker} and its real migration is not applied
     * here. This stand-in exists for ONE reason: so the suite can prove that the API role
     * cannot read the audit table directly, and that the projection is therefore the API's
     * only path to the decision trail.
     */
    private static void createAuditEventsTable() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS audit.audit_events (
                        id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
                        event_id uuid NOT NULL UNIQUE,
                        client_id uuid NOT NULL,
                        sequence_number bigint NOT NULL,
                        event_type text NOT NULL,
                        action text NOT NULL,
                        payload jsonb NOT NULL,
                        payload_hash text NOT NULL,
                        occurred_at timestamptz NOT NULL,
                        recorded_at timestamptz NOT NULL DEFAULT now(),
                        correlation_id text,
                        event_hash text NOT NULL,
                        previous_hash text
                    )
                    """);
        } catch (SQLException e) {
            throw new IllegalStateException("could not create the stand-in audit table", e);
        }
    }

    // -------------------------------------------------------------------------
    //  The view exists, and it is the shape MASTER.md specifies
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the case_audit_view exists")
    void theViewExists() throws SQLException {
        assertThat(viewExists("workflow", "case_audit_view"))
                .as("workflow.case_audit_view must exist — it is the API's only read path "
                        + "to the decision trail")
                .isTrue();
    }

    @Test
    @DisplayName("the view has EXACTLY the 19 columns MASTER.md names")
    void theViewHasTheSpecifiedColumns() throws SQLException {
        assertThat(viewColumns("workflow", "case_audit_view"))
                .as("the view's column list is a contract with the API's response body")
                .containsExactlyInAnyOrderElementsOf(VIEW_COLUMNS);
    }

    @Test
    @DisplayName("the view runs as the INVOKER, not as its owner")
    void theViewRunsAsTheInvoker() throws SQLException {
        // The catalogue check. The BEHAVIOURAL proof of the same fact is
        // theViewCannotBeUsedToBypassThePolicy — and that is the one that matters,
        // because a view that does not run as the invoker still LOOKS ordinary here.
        assertThat(viewRunsAsInvoker("workflow", "case_audit_view"))
                .as("workflow.case_audit_view MUST be created WITH (security_invoker = true) — "
                        + "without it a view runs as its owner, the owner bypasses the table's "
                        + "policy, and EVERY TENANT'S ROWS are returned to every caller")
                .isTrue();
    }

    @Test
    @DisplayName("the API role is granted SELECT on the view")
    void theApiRoleIsGrantedSelectOnTheView() throws SQLException {
        assertThat(hasTablePrivilege(APP_ROLE, "workflow.case_audit_view", "SELECT"))
                .as("ekyc_workflow_app must be able to read the decision trail")
                .isTrue();
    }

    // -------------------------------------------------------------------------
    //  The boundary, proved by BEHAVIOUR rather than by inspection
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the view returns the calling tenant's rows")
    void theViewReturnsTheCallingTenantsRows() throws SQLException {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        seedProjection(tenantA);
        seedProjection(tenantB);

        CURRENT_TENANT.set(tenantA);
        Integer count = queryAsAppRole("SELECT count(*) FROM workflow.case_audit_view");

        assertThat(count)
                .as("tenant A's session must see its OWN projection row")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the view returns ZERO rows with NO tenant context — fail closed")
    void theViewReturnsNothingWithoutATenant() throws SQLException {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        seedProjection(tenantA);
        seedProjection(tenantB);

        Integer count = queryAsAppRoleWithoutTenant("SELECT count(*) FROM workflow.case_audit_view");

        assertThat(count)
                .as("with no tenant set the view must match NO rows — fail CLOSED, not fail "
                        + "open, and not an error")
                .isZero();
    }

    @Test
    @DisplayName("the view returns ZERO rows when the setting is reset to '' on a reused connection")
    void theViewReturnsNothingWithAnEmptySetting() throws SQLException {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        seedProjection(tenantA);
        seedProjection(tenantB);

        Integer count = queryAsAppRoleWithEmptySetting("SELECT count(*) FROM workflow.case_audit_view");

        assertThat(count)
                .as("the empty-string form must also be fail-closed — this is the form a "
                        + "pooled connection carries when the previous request's tenant was cleared")
                .isZero();
    }

    @Test
    @DisplayName("the view CANNOT be used to bypass the table's policy")
    void theViewCannotBeUsedToBypassThePolicy() throws SQLException {
        // THE test. If security_invoker were dropped from the view, this view would return
        // EVERY tenant's rows — and every other catalogue check in this suite would still
        // pass. This one would not.
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        seedProjection(tenantA);
        seedProjection(tenantB);

        CURRENT_TENANT.set(tenantA);
        Integer visible = queryAsAppRole(
                "SELECT count(*) FROM workflow.case_audit_view WHERE client_id = '" + tenantB + "'");

        assertThat(visible)
                .as("tenant A must not see tenant B's row through the view — the base table's "
                        + "tenant_isolation policy must apply to a reader of the view")
                .isZero();
    }

    @Test
    @DisplayName("the API role CANNOT read audit.audit_events directly")
    void theApiRoleCannotReadTheAuditTableDirectly() throws SQLException {
        // The catalogue fact.
        assertThat(hasTablePrivilege(APP_ROLE, "audit.audit_events", "SELECT"))
                .as("ekyc_workflow_app must NOT hold SELECT on the audit table — the projection "
                        + "is the API's only path to the decision trail")
                .isFalse();

        assertThat(hasSchemaPrivilege(APP_ROLE, "audit", "USAGE"))
                .as("ekyc_workflow_app must NOT hold USAGE on the audit schema either")
                .isFalse();

        // And the BEHAVIOURAL fact — a grant that does not exist cannot be seen by reading
        // the catalogue alone, because a privilege can also arrive from a role INHERITANCE
        // or a PUBLIC grant.
        assertThatThrownBy(() -> queryAsAppRole("SELECT count(*) FROM audit.audit_events"))
                .as("reading the audit table as the app role must be REFUSED")
                .isInstanceOf(SQLException.class);
    }

    @Test
    @DisplayName("the projection table is granted to the app role for the VIEW to work")
    void theProjectionTableIsGrantedToTheAppRole() throws SQLException {
        // With security_invoker = true the caller runs the view's query as ITSELF, so it
        // needs SELECT on the underlying table for the view to work at all. If this grant
        // were missing, the view would fail with a permission error rather than return rows
        // — which the behavioural tests above would catch, but this names the cause.
        assertThat(hasTablePrivilege(APP_ROLE, "workflow.audit_projection", "SELECT"))
                .as("ekyc_workflow_app must hold SELECT on the projection table — the view "
                        + "runs as its invoker, so the invoker needs the privilege")
                .isTrue();
    }

    @Test
    @DisplayName("the API role CANNOT write to the projection — it only reads")
    void theApiRoleCannotWriteToTheProjection() throws SQLException {
        // The projection is written by the WORKER, in the same transaction as the audit
        // insert. The API role holds SELECT and nothing more, so a bug in the API cannot
        // forge a decision trail.
        assertThat(hasTablePrivilege(APP_ROLE, "workflow.audit_projection", "INSERT"))
                .as("ekyc_workflow_app must NOT hold INSERT on the projection — the worker "
                        + "writes it, and only the worker")
                .isFalse();
        assertThat(hasTablePrivilege(APP_ROLE, "workflow.audit_projection", "UPDATE"))
                .as("ekyc_workflow_app must NOT hold UPDATE on the projection — a decision "
                        + "trail that can be edited is not a decision trail")
                .isFalse();
        assertThat(hasTablePrivilege(APP_ROLE, "workflow.audit_projection", "DELETE"))
                .as("ekyc_workflow_app must NOT hold DELETE on the projection")
                .isFalse();
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Seeds one projection row for a tenant, as the OWNER with the tenant stated
     * explicitly.
     *
     * <p>The owner cannot INSERT either — FORCE ROW LEVEL SECURITY applies to the owner as
     * well — so the seed has to state the tenant it is writing.
     */
    private static void seedProjection(UUID tenant) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO workflow.audit_projection (event_id, client_id, "
                            + "sequence_number, event_type, action, actor_type, payload, "
                            + "payload_hash, occurred_at, event_hash) VALUES ('"
                            + UUID.randomUUID() + "', '" + tenant + "', 1, "
                            + "'document.uploaded', 'document.uploaded', 'SYSTEM', '{}'::jsonb, "
                            + "'hash', now(), 'eventhash') ON CONFLICT DO NOTHING");
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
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

    private static boolean viewExists(String schema, String view) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT EXISTS (SELECT FROM pg_views WHERE schemaname = '" + schema
                                + "' AND viewname = '" + view + "')")) {
            resultSet.next();
            return resultSet.getBoolean(1);
        }
    }

    private static List<String> viewColumns(String schema, String view) throws SQLException {
        List<String> columns = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT column_name FROM information_schema.columns "
                                + "WHERE table_schema = '" + schema + "' "
                                + "AND table_name = '" + view + "' "
                                + "ORDER BY ordinal_position")) {
            while (resultSet.next()) {
                columns.add(resultSet.getString(1));
            }
        }
        return columns;
    }

    private static boolean viewRunsAsInvoker(String schema, String view) throws SQLException {
        // `pg_class.reloptions` is where the flag lives: `{security_invoker=true}` when the
        // view was created WITH (security_invoker = true), and NULL when it was not. The
        // option is not in `pg_views` and not in `pg_get_viewdef` — both of which show a
        // view created WITH the flag and one created WITHOUT it identically, which is
        // precisely why the catalogue alone cannot catch this.
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT coalesce(reloptions::text, '') FROM pg_class c "
                                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                                + "WHERE n.nspname = '" + schema + "' AND c.relname = '" + view + "'")) {
            resultSet.next();
            return resultSet.getString(1).contains("security_invoker=true");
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

    private static boolean hasSchemaPrivilege(String role, String schema, String privilege)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT has_schema_privilege('" + role + "', '" + schema + "', '"
                                + privilege + "')")) {
            resultSet.next();
            return resultSet.getBoolean(1);
        }
    }
}
