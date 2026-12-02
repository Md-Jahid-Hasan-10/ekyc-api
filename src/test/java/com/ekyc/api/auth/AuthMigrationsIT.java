package com.ekyc.api.auth;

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
 * Proves task 4.11: five auth tables exist with RLS enabled and forced.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> The task's
 * "done when" is "five auth tables exist with RLS enabled". That is a statement about the
 * DATABASE, not about a Java class — and every part of it is a thing only Postgres can
 * answer. Whether {@code ENABLE ROW LEVEL SECURITY} took effect, whether {@code FORCE} was
 * applied, whether the policy's expression is what we think it is, whether the grants reach
 * the app role: all of these are questions about a running database. A unit test that
 * asserted the migration FILE contains a particular string would prove that the file was
 * written, not that the database is protected.
 *
 * <p><strong>WHY THE RLS IS TESTED WITH THE ROLE THAT MATTERS.</strong> The policies are
 * tested as {@code ekyc_auth_app} — the app role, which is NOSUPERUSER and NOBYPASSRLS. The
 * superuser would see every row regardless of the policy, so testing as the superuser would
 * prove nothing about the policy at all. This is the same point the Stage 3 RLS proof made,
 * applied to the auth schema.
 */
@Testcontainers
class AuthMigrationsIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            // The roles, the schemas and the extensions come from the fixture, which mirrors
            // init/01-schemas.sql. The citext extension in particular has to be created
            // THERE and not inside a migration — see D59.
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE = "ekyc_auth_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    private static final UUID TENANT_A = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000a");

    private static final UUID TENANT_B = UUID.fromString("bbbbbbbb-0000-0000-0000-00000000000b");

    /**
     * The five tables task 4.11 asks for.
     */
    private static final List<String> AUTH_TABLES = List.of(
            "users", "user_roles", "refresh_tokens", "password_reset_tokens", "user_invitations");

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        // The auth schema's owner is the SUPERUSER, not the app role.
        //
        // This is not a convenience — it is load-bearing. The SECURITY DEFINER lookups
        // (auth.resolve_staff_user) must be OWNED by a role with privileges the app role
        // does not have, and `ALTER FUNCTION ... OWNER TO ek_admin` needs SET ROLE
        // membership in ek_admin. Running the migration as ekyc_auth_app fails with:
        //
        //   ERROR: must be able to SET ROLE "ek_admin"
        //
        // The compose stack does the same thing: EKYC_DB_OWNER_USER is ek_admin.
        properties.setOwnerUsernames(java.util.Map.of("auth", POSTGRES.getUsername()));
        properties.setOwnerPasswords(java.util.Map.of("auth", POSTGRES.getPassword()));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        // The PRODUCTION migrations for the auth schema — this is what the task is about.
        //
        // The production path, not the fixture path: the auth schema's production DDL is
        // V1__create_users.sql through V6__create_user_invitations.sql, and the task's
        // "done when" is that THEY create the five tables with RLS.
        Flyway flyway = new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("auth");
        flyway.migrate();
    }

    // -------------------------------------------------------------------------
    //  The task's "done when"
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("all five auth tables exist")
    void allFiveTablesExist() throws SQLException {
        for (String table : AUTH_TABLES) {
            assertThat(tableExists("auth", table))
                    .as("auth.%s must exist", table)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("every auth table has RLS ENABLED and FORCED")
    void everyTableHasRlsEnabledAndForced() throws SQLException {
        for (String table : AUTH_TABLES) {
            assertThat(rlsEnabled("auth", table))
                    .as("auth.%s must have ROW LEVEL SECURITY enabled", table)
                    .isTrue();
            assertThat(rlsForced("auth", table))
                    .as("auth.%s must have ROW LEVEL SECURITY FORCED — without FORCE the table's "
                            + "OWNER bypasses its own policy, and the owner is the role the "
                            + "migrations run as", table)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("every auth table has the canonical tenant_isolation policy")
    void everyTableHasTheCanonicalPolicy() throws SQLException {
        for (String table : AUTH_TABLES) {
            List<String> policies = policyNames("auth", table);
            assertThat(policies)
                    .as("auth.%s must have a tenant_isolation policy", table)
                    .contains("tenant_isolation");
        }
    }

    @Test
    @DisplayName("every auth table has the canonical policy EXPRESSION")
    void everyTableHasTheCanonicalPolicyExpression() throws SQLException {
        for (String table : AUTH_TABLES) {
            String expression = policyExpression("auth", table);
            assertThat(expression)
                    .as("auth.%s's policy must use NULLIF(current_setting('app.client_id', true), "
                            + "'')::uuid — BOTH halves are load-bearing", table)
                    .contains("NULLIF")
                    .contains("current_setting")
                    .contains("app.client_id")
                    .contains("::uuid");
        }
    }

    @Test
    @DisplayName("every auth table is granted to ekyc_auth_app")
    void everyTableIsGrantedToTheAppRole() throws SQLException {
        for (String table : AUTH_TABLES) {
            assertThat(hasTablePrivilege(APP_ROLE, "auth." + table, "SELECT"))
                    .as("ekyc_auth_app must be able to SELECT auth.%s", table)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("the app role can READ a row in its own tenant")
    void theAppRoleCanReadItsOwnTenant() throws SQLException {
        seed();

        Integer count = queryAsAppRole(
                "SELECT count(*) FROM auth.users WHERE client_id = '" + TENANT_A + "'");
        assertThat(count).isEqualTo(1);
    }

    @Test
    @DisplayName("the app role canNOT read another tenant's row")
    void theAppRoleCannotReadAnotherTenant() throws SQLException {
        seed();

        Integer count = queryAsAppRole(
                "SELECT count(*) FROM auth.users WHERE client_id = '" + TENANT_B + "'");
        assertThat(count)
                .as("the RLS policy must hide tenant B's row from a session scoped to tenant A")
                .isZero();
    }

    @Test
    @DisplayName("a session with NO tenant sees ZERO rows — fail closed")
    void aSessionWithNoTenantSeesNothing() throws SQLException {
        seed();

        // No `set_config` at all: the fresh-connection form, where
        // current_setting(..., true) returns NULL.
        Integer count = queryAsAppRoleWithoutTenant("SELECT count(*) FROM auth.users");
        assertThat(count)
                .as("with no tenant set the policy must match NO rows — fail CLOSED, not fail open")
                .isZero();
    }

    @Test
    @DisplayName("a REUSED connection with the setting reset to '' also sees ZERO rows")
    void aReusedConnectionWithAnEmptySettingSeesNothing() throws SQLException {
        seed();

        // The second form of "no tenant", which D43 is about: a pooled connection whose
        // previous transaction committed and reset the setting to the EMPTY STRING.
        // Casting '' to uuid raises, so the NULLIF is what makes this zero rows rather
        // than an error.
        Integer count = queryAsAppRoleWithEmptySetting("SELECT count(*) FROM auth.users");
        assertThat(count)
                .as("the empty-string form must also be fail-closed")
                .isZero();
    }

    @Test
    @DisplayName("a WRITE with another tenant's client_id is refused")
    void aWriteWithAnotherTenantsClientIdIsRefused() throws SQLException {
        seed();

        // The WITH CHECK clause. Without it, a row can be INSERTed with somebody else's
        // client_id: the USING clause is not consulted for the NEW row.
        assertThatThrownBy(() -> queryAsAppRole(
                "INSERT INTO auth.user_roles (client_id, user_id, role) VALUES ('"
                        + TENANT_B + "', '" + TENANT_A + "', 'MAKER')"))
                .isInstanceOf(SQLException.class);
    }

    @Test
    @DisplayName("an invitation carries NO password column")
    void anInvitationCarriesNoPassword() throws SQLException {
        // The one rule in task 4.11 that is about what is ABSENT. An invitation is a
        // credential that travels by email, so it must never carry a password.
        List<String> columns = columnNames("auth", "user_invitations");

        assertThat(columns)
                .as("an invitation must NEVER carry a password — the invitee sets their own "
                        + "through the forced-password-change flow")
                .doesNotContain("password_hash")
                .doesNotContain("password")
                .contains("token_hash");
    }

    @Test
    @DisplayName("the role CHECK constraint rejects a role no code path knows")
    void theRoleCheckConstraintRejectsAnUnknownRole() throws SQLException {
        seed();

        assertThatThrownBy(() -> queryAsAppRole(
                "INSERT INTO auth.user_roles (client_id, user_id, role) VALUES ('"
                        + TENANT_A + "', '" + TENANT_A + "', 'SUPERUSER')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint, not a permissions error — "
                                + "the role has to be rejected by the schema")
                        .contains("role"));
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Seeds one user per tenant, as the OWNER with the tenant stated explicitly.
     *
     * <p>The owner cannot INSERT either — FORCE ROW LEVEL SECURITY applies to the owner as
     * well — so the seed has to state the tenant it is writing.
     */
    private static void seed() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            for (UUID tenant : List.of(TENANT_A, TENANT_B)) {
                statement.executeUpdate(
                        "INSERT INTO auth.users (id, client_id, email, password_hash) VALUES ('"
                                + tenant + "', '" + tenant + "', 'user-" + tenant
                                + "@example.test', 'not-a-real-hash') ON CONFLICT DO NOTHING");
            }
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /**
     * Runs a query as the app role, with the tenant set.
     */
    private static Integer queryAsAppRole(String sql) throws SQLException {
        return queryAsAppRole(sql, TENANT_A.toString());
    }

    private static Integer queryAsAppRole(String sql, String tenantId) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            if (tenantId != null) {
                statement.execute("SELECT set_config('app.client_id', '" + tenantId + "', false)");
            }

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    /**
     * Runs a query as the app role with NO tenant set at all.
     *
     * <p>This is the fresh-connection form of "no tenant": no {@code set_config} is issued, so
     * {@code current_setting('app.client_id', true)} returns NULL. It is a genuinely different
     * code path from {@link #queryAsAppRoleWithEmptySetting(String)}, which sets the setting to
     * the empty string — the reused-connection form. Both must fail closed, and neither can be
     * produced by the helper that sets tenant A.
     */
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

    /**
     * Runs a query as the app role with the tenant setting present but EMPTY.
     */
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

    private static List<String> columnNames(String schema, String table) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT column_name FROM information_schema.columns "
                                + "WHERE table_schema = '" + schema + "' AND table_name = '" + table
                                + "'")) {
            while (resultSet.next()) {
                names.add(resultSet.getString(1));
            }
        }
        return names;
    }
}
