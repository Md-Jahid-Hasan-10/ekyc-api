package com.ekyc.api.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves that the per-schema {@link Flyway} pattern works.
 *
 * <p><strong>Trap #2 — the naive multi-schema Flyway config fails silently.</strong> One
 * Flyway instance with {@code locations: classpath:db/migration/**} treats the directory
 * hierarchy as part of the migration ordering, and the result is that schemas skip or fail
 * <em>quietly</em>. The context still starts, the API still answers health checks, and some
 * tables simply never existed. That is why this test exists: the pattern must be
 * <strong>proven</strong>, not assumed.
 *
 * <p><strong>What it proves.</strong> Each schema migrates independently:
 *
 * <ol>
 *   <li>Both schemas' tables exist after the migrations run.
 *   <li>{@code flyway_schema_history} exists in <em>both</em> schemas — each instance wrote it
 *       into the schema it migrated, not into {@code public}.
 *   <li>A table in schema A does <em>not</em> appear in schema B.
 * </ol>
 *
 * <p>Assertion ③ has a negative form that could pass for the wrong reason, so the test also
 * asserts the table DOES exist in its own schema first. A leak test that never sets up the
 * thing that could leak proves nothing.
 */
@Testcontainers
class FlywayFactoryIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            // The roles and schemas come from the fixture, exactly as init/01-schemas.sql
            // creates them in the real stack. The test fixture stands in for it.
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    /** The schemas this test migrates. Two is the task's minimum; two is enough to prove it. */
    private static final String SCHEMA_A = "auth";
    private static final String SCHEMA_B = "client";

    private static Map<String, Flyway> flyways;

    @BeforeAll
    static void applyMigrations() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        flyways = new FlywayFactory().schemaFlyways(ownerDataSources, properties);

        FlywayFactory factory = new FlywayFactory();

        for (String schema : new String[] {SCHEMA_A, SCHEMA_B}) {
            Flyway flyway = flyways.get(schema);
            assertThat(flyway)
                    .as("there must be a Flyway instance for the '%s' schema", schema)
                    .isNotNull();
            flyway.migrate();

            // The PROBE tables come from the test-fixtures location, not from the production
            // migration location.
            //
            // WHY THEY CANNOT SHARE THE PRODUCTION LOCATION. A Flyway location holds
            // migrations named V<n>__<name>.sql, and two migrations with the same <n> in one
            // location is an error: "Found more than one migration with version 1". The probe
            // tables were V1 in db/migration/<schema>, which was fine when the schemas had no
            // real DDL of their own — but the moment `auth` acquired its real
            // V1__create_users.sql, the two collided and the whole schema failed to migrate:
            //
            //   Found more than one migration with version 1
            //   Offenders:
            //   -> db/migration/auth/V1__create_auth_probe.sql
            //   -> db/migration/auth/V1__create_users.sql
            //
            // The fix is the separation the factory already documented: production DDL lives
            // in db/migration/<schema>, test fixtures live in db/test-fixtures/<schema>, and
            // the two never meet in one location.
            //
            // The probe still proves what it always proved — that a table in one schema does
            // not appear in another — and it now proves it in a schema that ALSO holds real
            // production tables, which is the stronger statement.
            Flyway fixture = factory.buildTestFixtureFlyway(
                    ownerDataSources.get(schema), schema);
            fixture.migrate();
        }
    }

    // -------------------------------------------------------------------------
    //  The three assertions the task requires
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("both schemas' tables exist after the migrations run")
    void bothSchemasTablesExist() throws SQLException {
        assertThat(tableExists(SCHEMA_A, SCHEMA_A + "_probe"))
                .as("%s.%s_probe must exist", SCHEMA_A, SCHEMA_A)
                .isTrue();
        assertThat(tableExists(SCHEMA_B, SCHEMA_B + "_probe"))
                .as("%s.%s_probe must exist", SCHEMA_B, SCHEMA_B)
                .isTrue();
    }

    @Test
    @DisplayName("flyway_schema_history exists in BOTH schemas")
    void flywayHistoryExistsInBothSchemas() throws SQLException {
        assertThat(tableExists(SCHEMA_A, "flyway_schema_history"))
                .as("flyway_schema_history must exist in the '%s' schema — the per-schema Flyway "
                        + "instance must have written it there, not in `public`", SCHEMA_A)
                .isTrue();
        assertThat(tableExists(SCHEMA_B, "flyway_schema_history"))
                .as("flyway_schema_history must exist in the '%s' schema — the per-schema Flyway "
                        + "instance must have written it there, not in `public`", SCHEMA_B)
                .isTrue();
    }

    @Test
    @DisplayName("a table in schema A does not appear in schema B")
    void tableInSchemaADoesNotLeakIntoSchemaB() throws SQLException {
        // First: the table DOES exist in its own schema. Without this, the negative assertion
        // below would pass vacuously — a table that was never created cannot leak.
        assertThat(tableExists(SCHEMA_A, SCHEMA_A + "_probe"))
                .as("the %s probe table must exist in the %s schema — otherwise the leakage "
                        + "assertion below would pass vacuously", SCHEMA_A + "_probe", SCHEMA_A)
                .isTrue();

        assertThat(tableExists(SCHEMA_B, SCHEMA_A + "_probe"))
                .as("the %s probe table must NOT appear in the %s schema — one Flyway instance "
                        + "per schema is what keeps them apart", SCHEMA_A + "_probe", SCHEMA_B)
                .isFalse();

        // And the same the other way round, because a one-directional leak is still a leak.
        assertThat(tableExists(SCHEMA_A, SCHEMA_B + "_probe"))
                .as("the %s probe table must NOT appear in the %s schema", SCHEMA_B + "_probe", SCHEMA_A)
                .isFalse();
    }

    // -------------------------------------------------------------------------
    //  The trap — proving the pattern is what makes this work
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the naive single-instance Flyway silently migrates NOTHING — trap #2")
    void naiveSingleInstanceFlywaySilentlyMigratesNothing() {
        // This is trap #2, asserted directly against a real database rather than described
        // in a comment.
        //
        // WHAT WAS MEASURED, on this exact fixture, with this exact Postgres:
        //
        //   A single Flyway instance with locations "classpath:db/migration/**" and
        //   schemas {auth, client}:
        //
        //     - executed ZERO migrations
        //     - created NO auth.users and NO client.clients table
        //     - wrote an EMPTY flyway_schema_history into `auth` only
        //     - and threw NOTHING. It reported success.
        //
        // THAT IS THE WHOLE POINT OF TRAP #2. It does not fail — it fails SILENTLY. The
        // context starts, the health check answers UP, and some of the tables simply never
        // existed. Anyone who trusted "migrate() did not throw" would ship a broken schema.
        //
        // It needs its OWN database, because the naive instance only finds nothing on a
        // database where the migrations have not already been applied. Running it against
        // the migrated database above would instead find them "already applied" and prove
        // nothing. The second container is fresh, has the roles, and has had no migrations
        // applied to it.

        try (PostgreSQLContainer<?> fresh = new PostgreSQLContainer<>("postgres:16-alpine")
                .withDatabaseName("ekyc")
                .withUsername("ek_admin")
                .withPassword("ek_admin")
                .withCopyFileToContainer(
                        MountableFile.forClasspathResource("db/test-schema-init.sql"),
                        "/docker-entrypoint-initdb.d/10-test-schemas.sql")) {

            fresh.start();

            DriverManagerDataSource dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(fresh.getJdbcUrl());
            dataSource.setUsername(fresh.getUsername());
            dataSource.setPassword(fresh.getPassword());

            Flyway naive = Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration/**")
                    .schemas(SCHEMA_A, SCHEMA_B)
                    .defaultSchema(SCHEMA_A)
                    .createSchemas(false)
                    .load();

            MigrateResult result = naive.migrate();

            assertThat(result.migrationsExecuted)
                    .as("the naive single-instance Flyway must be shown to migrate NOTHING — this "
                            + "is the silent failure trap #2 warns about, and the reason the "
                            + "per-schema instances are mandatory rather than merely tidy")
                    .isZero();

            assertThat(result.success)
                    .as("and it must report SUCCESS while doing nothing — a naive configuration "
                            + "that threw would be safe; one that succeeds silently is the danger")
                    .isTrue();

            // The PRODUCTION tables are the evidence now, not the probe tables. The probes
            // moved to db/test-fixtures/<schema> (they could not stay in the production
            // location — two migrations with version 1 in one location is a hard error), and
            // the production tables are the ones whose absence would actually break the
            // platform. Asserting on them makes the trap stronger, not weaker: a naive
            // migration that skipped auth.users would take the whole API down.
            assertThat(tableExistsIn(fresh, SCHEMA_A, "users"))
                    .as("the naive instance must have created NO %s.users table — the migrations on "
                            + "the classpath were never found, because the directory hierarchy was "
                            + "treated as part of the migration ordering", SCHEMA_A)
                    .isFalse();

            assertThat(tableExistsIn(fresh, SCHEMA_B, "clients"))
                    .as("the naive instance must have created NO %s.clients table either", SCHEMA_B)
                    .isFalse();

            assertThat(tableExistsIn(fresh, SCHEMA_B, "api_keys"))
                    .as("and no %s.api_keys table — the schema would have been half-migrated, "
                            + "which is worse than not migrated at all", SCHEMA_B)
                    .isFalse();
        }
    }

    @Test
    @DisplayName("there is one Flyway instance per schema, not one for all of them")
    void oneInstancePerSchema() {
        assertThat(flyways.keySet())
                .as("one Flyway instance per API schema — plus the cluster-wide `roles` "
                        + "location, which creates the two NOLOGIN BYPASSRLS roles the session "
                        + "migrations depend on, and the cross-schema `record` location, "
                        + "which creates the merged view")
                .containsExactlyInAnyOrder("roles", "auth", "client", "session", "workflow",
                        "shared", "record");
    }

    @Test
    @DisplayName("each Flyway instance is bound to its own schema's location")
    void eachInstanceIsBoundToItsOwnSchema() {
        for (Map.Entry<String, Flyway> entry : flyways.entrySet()) {
            String schema = entry.getKey();
            String locations = String.join(",", Arrays.stream(entry.getValue().getConfiguration().getLocations())
                    .map(location -> location.getDescriptor())
                    .toList());

            assertThat(locations)
                    .as("the Flyway instance for '%s' must point at its OWN migration directory "
                            + "and nothing else", schema)
                    .isEqualTo("classpath:db/migration/" + schema);
        }
    }

    @Test
    @DisplayName("the cross-schema `record` location targets the WORKFLOW schema")
    void theRecordLocationTargetsTheWorkflowSchema() {
        Flyway record = flyways.get("record");

        assertThat(record.getConfiguration().getDefaultSchema())
                .as("the merged view LIVES in the workflow schema — the record location is a "
                        + "migration LOCATION, not a schema of its own, so it writes into "
                        + "workflow")
                .isEqualTo("workflow");
        assertThat(record.getConfiguration().getTable())
                .as("the record location has its OWN history table — two Flyway instances "
                        + "cannot share one, and both series start at version 1")
                .isEqualTo("flyway_record_history");
    }

    @Test
    @DisplayName("createSchemas is false — Flyway must never create a schema")
    void createSchemasIsDisabled() {
        for (Map.Entry<String, Flyway> entry : flyways.entrySet()) {
            assertThat(entry.getValue().getConfiguration().isCreateSchemas())
                    .as("the Flyway instance for '%s' must have createSchemas=false — the schemas "
                            + "come from init/01-schemas.sql, and a Flyway-created schema would be "
                            + "owned by the wrong role and break the grant model", entry.getKey())
                    .isFalse();
        }
    }

    /**
     * The roles location is applied FIRST, and the record location LAST.
     *
     * <p><strong>THE ORDER IS THE MECHANISM, SO IT IS ASSERTED AS AN ORDER — NOT AS A
     * SET.</strong> A test that asserted "these locations exist" would pass on a system that
     * ran the roles location LAST, which is a system where the session migrations V14 and
     * V20 fail with <em>"role does not exist"</em> before the roles location ever runs.
     *
     * <p>So this asserts the actual order the runner uses: roles, then the schemas, then
     * record.
     */
    @Test
    @DisplayName("the roles location runs FIRST and the record location LAST")
    void theRolesLocationRunsFirstAndTheRecordLocationLast() {
        FlywayFactory.ApiMigrationRunner runner = new FlywayFactory.ApiMigrationRunner(flyways);

        List<String> order = runner.migrateAll();

        assertThat(order)
                .as("the cluster-wide `roles` location must be applied FIRST — the session "
                        + "migrations V14 and V20 own SECURITY DEFINER functions to the roles it "
                        + "creates and refuse to run without them; and the cross-schema `record` "
                        + "location must be applied LAST — the merged view resolves "
                        + "`session.kyc_sessions` when it is CREATED")
                .containsExactly("roles", "auth", "client", "session", "workflow", "shared",
                        "record");
    }

    @Test
    @DisplayName("each Flyway instance targets its own schema as default")
    void eachInstanceTargetsItsOwnSchema() {
        for (Map.Entry<String, Flyway> entry : flyways.entrySet()) {
            String schema = entry.getKey();

            // The `record` LOCATION is the one exception: it is a location, not a
            // schema, and it writes into `workflow` — where the merged view lives. It
            // has its own assertion above.
            if ("record".equals(schema)) {
                continue;
            }

            // The `roles` LOCATION is the other exception, and it is a DIFFERENT KIND of
            // exception from `record`.
            //
            // A role is a CLUSTER-WIDE object: it is not owned by a schema, it is not a
            // table in one, and it has no schema to live in. So the roles migration
            // writes no schema at all — and Flyway still needs somewhere to put its
            // history table.
            //
            // It goes in `public`, and it MUST NOT go in `session`.
            //
            // THE REASON IT MUST NOT GO IN `session` WAS FOUND BY RUNNING THE FIX, NOT BY
            // READING IT. The roles location is applied FIRST, so its history table is
            // created before the session series runs — and a history table IS a table, so
            // it made the session schema non-empty, and the session series then refused:
            //
            //   Found non-empty schema(s) "session" but no schema history table.
            //
            // which would have broken EVERY fresh deployment, not just the stale ones the
            // fix is for. `public` exists in every Postgres database, no other migration
            // writes into it, and no other migration's history table can collide with it.
            //
            // So the roles location's default schema is `public` and its KEY is `roles`,
            // and the two are deliberately different. It has its own assertion below.
            if (FlywayFactory.ROLES_MIGRATION_LOCATION.equals(schema)) {
                continue;
            }

            assertThat(entry.getValue().getConfiguration().getDefaultSchema())
                    .as("the Flyway instance for '%s' must default to that schema", schema)
                    .isEqualTo(schema);
            assertThat(entry.getValue().getConfiguration().getSchemas())
                    .as("the Flyway instance for '%s' must manage only that schema", schema)
                    .containsExactly(schema);
        }
    }

    /**
     * The roles location's history table lives in {@code public}, and NOT in {@code session}.
     *
     * <p><strong>THIS IS THE ASSERTION THAT KEEPS THE FIX FROM BREAKING FRESH
     * DEPLOYMENTS.</strong> The roles location is applied FIRST, so its history table exists
     * before the session series runs. Flyway refuses to migrate a non-empty schema that has
     * no history table, and a history table IS a table — so a roles history table inside
     * {@code session} would make that schema non-empty and the session series would refuse:
     *
     * <pre>
     *   Found non-empty schema(s) "session" but no schema history table.
     * </pre>
     *
     * <p>That failure was found by running the fix, not by reading it, and it would have
     * broken every fresh deployment — the normal case — rather than only the stale ones the
     * fix is for.
     */
    @Test
    @DisplayName("the roles location keeps its history in `public`, not in a schema's")
    void theRolesLocationKeepsItsHistoryInPublic() {
        Flyway roles = flyways.get(FlywayFactory.ROLES_MIGRATION_LOCATION);

        assertThat(roles)
                .as("there must be a Flyway instance for the cluster-wide roles location")
                .isNotNull();

        assertThat(roles.getConfiguration().getDefaultSchema())
                .as("the roles location's history table must live in `public` — it is applied "
                        + "FIRST, and a history table inside `session` would make that schema "
                        + "non-empty and break the session series on EVERY fresh deployment")
                .isEqualTo("public");

        assertThat(roles.getConfiguration().getSchemas())
                .as("the roles location must manage only `public`")
                .containsExactly("public");

        assertThat(roles.getConfiguration().getTable())
                .as("the roles location must have its OWN history table — two Flyway instances "
                        + "cannot share one, and its migration is version 1 like every other "
                        + "series' first migration")
                .isEqualTo("flyway_roles_history");
    }

    // -------------------------------------------------------------------------
    //  The boundary — the same role cannot reach another schema
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the client role CANNOT query the auth schema")
    void clientRoleCannotQueryAuthSchema() {
        assertThatThrownBy(() -> queryAsAppRole("ekyc_client_app", "SELECT count(*) FROM auth.auth_probe"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be a PERMISSION error, not 'relation does not exist' — "
                                + "the second would mean the schema is missing, not protected")
                        .contains("permission denied for schema"));
    }

    @Test
    @DisplayName("the auth role CANNOT query the client schema")
    void authRoleCannotQueryClientSchema() {
        assertThatThrownBy(() -> queryAsAppRole("ekyc_auth_app", "SELECT count(*) FROM client.client_probe"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for schema"));
    }

    @Test
    @DisplayName("the API's roles have NO bypassrls — the RLS policies apply to them")
    void apiRolesDoNotBypassRls() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT rolname, rolbypassrls FROM pg_roles "
                            + "WHERE rolname IN ('ekyc_auth_app', 'ekyc_client_app', "
                            + "'ekyc_session_app', 'ekyc_workflow_app')");

            int checked = 0;
            while (rs.next()) {
                checked++;
                assertThat(rs.getBoolean("rolbypassrls"))
                        .as("%s must NOT bypass RLS", rs.getString("rolname"))
                        .isFalse();
            }
            assertThat(checked)
                    .as("all four API app roles must have been checked")
                    .isEqualTo(4);
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    private boolean tableExists(String schema, String table) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = '" + schema + "' AND table_name = '" + table + "'");
            return rs.next();
        }
    }

    /**
     * The same check against a specific container — used for the fresh database the naive
     * Flyway instance runs against.
     */
    private boolean tableExistsIn(PostgreSQLContainer<?> container, String schema, String table) {
        try (Connection connection = DriverManager.getConnection(
                container.getJdbcUrl(), container.getUsername(), container.getPassword());
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = '" + schema + "' AND table_name = '" + table + "'");
            return rs.next();
        } catch (SQLException e) {
            throw new IllegalStateException("could not inspect the fresh database", e);
        }
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private DataSource ownerDataSource() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    private void queryAsAppRole(String role, String sql) throws SQLException {
        String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432)
                + "/" + POSTGRES.getDatabaseName();
        try (Connection connection = DriverManager.getConnection(url, role, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {
            statement.executeQuery(sql);
        }
    }
}
