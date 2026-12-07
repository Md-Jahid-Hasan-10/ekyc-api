package com.ekyc.api.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves that a database whose {@code init/} script predates the two NOLOGIN BYPASSRLS
 * roles still migrates.
 *
 * <p><strong>THE TRAP THIS EXISTS FOR, MEASURED RATHER THAN ASSUMED.</strong> Two of the
 * session schema's migrations own a SECURITY DEFINER function to a NOLOGIN BYPASSRLS role —
 * V14 ({@code active_session_counts}) and V20 ({@code abandon_expired_sessions}) — and both
 * raise <em>"the role does not exist"</em> if the role is missing. The roles are created by
 * {@code ekyc-platform-infra/init/03-api-metrics-roles.sql}, and
 * <strong>Postgres runs that directory ONCE, on the first boot of an EMPTY data
 * directory</strong>.
 *
 * <p>So a deployment whose database was created before a role was added to {@code init/}
 * never runs that part of the script again. Measured, on a database built from the init
 * script as it stood before {@code ekyc_session_sweeper} was added:
 *
 * <pre>
 *   SELECT rolname FROM pg_roles
 *    WHERE rolname IN ('ekyc_session_metrics','ekyc_session_sweeper');
 *
 *   ekyc_session_metrics          &lt;- one row, not two
 * </pre>
 *
 * <p>and applying V20 to it verbatim:
 *
 * <pre>
 *   psql:&lt;stdin&gt;:226: ERROR:  role "ekyc_session_sweeper" does not exist
 * </pre>
 *
 * <p><strong>AND THE DEPLOYMENT CANNOT BE FIXED BY DROPPING THE DATABASE.</strong> The
 * platform-infra README documents {@code docker compose down -v} as the recovery for a
 * changed init script — and that recovery is unusable in production, because it drops the
 * database and a real deployment's database holds the bank's customers' sessions.
 *
 * <p><strong>WHY THE STALENESS IS SIMULATED BY DROPPING THE ROLES, NOT BY A SECOND
 * FIXTURE.</strong> A second fixture file would be a copy of {@code db/test-schema-init.sql}
 * that has to be kept in step with it, and a copy that drifts is a test that passes for the
 * wrong reason. Dropping the two roles from a container built by the REAL fixture produces
 * the same state — <em>"the role is not there"</em> — and it cannot drift, because it is
 * derived from the fixture itself.
 */
@Testcontainers
class StaleVolumeRolesIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /**
     * The two roles the session migrations depend on.
     *
     * <p>Both are dropped before the migrations run, so the migrations face a database that
     * looks exactly like one whose {@code init/} script predates them.
     */
    private static final String METRICS_ROLE = "ekyc_session_metrics";

    private static final String SWEEPER_ROLE = "ekyc_session_sweeper";

    /**
     * The properties the roles migration must leave behind, for BOTH roles.
     *
     * <p><strong>THE PROPERTIES ARE THE ASSERTION, NOT THE EXISTENCE.</strong> A role that
     * exists and can LOG IN is worse than a role that is missing: a BYPASSRLS role that can
     * connect can read or write every tenant's rows directly, and the narrowness of the
     * function that owns it becomes a promise rather than a fact.
     */
    private static final boolean EXPECTED_BYPASSRLS = true;

    private static final boolean EXPECTED_CAN_LOGIN = false;

    @BeforeAll
    static void makeTheDatabaseLookStale() {
        // REVOKE first: a role that still holds a grant cannot be dropped, and the grants
        // are exactly what a stale database would NOT have.
        execute("REVOKE ALL ON SCHEMA session FROM " + METRICS_ROLE);
        execute("REVOKE ALL ON ALL TABLES IN SCHEMA session FROM " + METRICS_ROLE);
        execute("REVOKE ALL ON SCHEMA session FROM " + SWEEPER_ROLE);
        execute("REVOKE ALL ON ALL TABLES IN SCHEMA session FROM " + SWEEPER_ROLE);

        execute("DROP ROLE IF EXISTS " + METRICS_ROLE);
        execute("DROP ROLE IF EXISTS " + SWEEPER_ROLE);
    }

    /**
     * The whole point: a stale database migrates.
     *
     * <p>Before the fix, applying V20 to this database failed with <em>role
     * "ekyc_session_sweeper" does not exist</em> — and because Flyway aborts on the first
     * failure, V21 could never have fixed it either: V21 runs AFTER V20.
     */
    @Test
    @DisplayName("a database without the two roles still migrates")
    void aDatabaseWithoutTheTwoRolesStillMigrates() {
        assertThat(roleExists(METRICS_ROLE))
                .as("the fixture must have built the role, or this test proves nothing — "
                        + "a role that was never there is not the same as one that was lost")
                .isTrue();

        // Run the migrations the way the application runs them: the roles location FIRST,
        // then every schema.
        FlywayFactory.ApiMigrationRunner runner = migrationRunner();

        runner.migrateAll();

        assertThat(roleExists(SWEEPER_ROLE))
                .as("the sweep's role must exist after the migrations — without it, V20's "
                        + "ALTER FUNCTION ... OWNER TO fails and the sweep can never run")
                .isTrue();

        assertThat(roleExists(METRICS_ROLE))
                .as("the count's role must exist after the migrations")
                .isTrue();
    }

    /**
     * The roles the migrations created have the SAFE properties.
     *
     * <p>NOLOGIN and BYPASSRLS are both load-bearing, and they are opposites in their
     * failure modes: NOLOGIN so the role's privilege is reachable only through the one
     * function it owns, and BYPASSRLS so that function can cross the tenant boundary the
     * table's FORCE ROW LEVEL SECURITY draws.
     */
    @Test
    @DisplayName("the roles the migrations created are NOLOGIN and BYPASSRLS")
    void theRolesTheMigrationsCreatedAreNologinAndBypassrls() {
        migrationRunner().migrateAll();

        for (String role : new String[] {METRICS_ROLE, SWEEPER_ROLE}) {
            Map<String, Boolean> properties = roleProperties(role);

            assertThat(properties.get("canLogin"))
                    .as("%s must be NOLOGIN — it exists only to own one function, and a "
                            + "role that can connect can aim its privilege at any tenant's rows",
                            role)
                    .isEqualTo(EXPECTED_CAN_LOGIN);

            assertThat(properties.get("bypassRls"))
                    .as("%s must have BYPASSRLS — the table carries FORCE ROW LEVEL "
                            + "SECURITY, so a role without it matches zero rows and the "
                            + "sweep would silently sweep nothing",
                            role)
                    .isEqualTo(EXPECTED_BYPASSRLS);
        }
    }

    /**
     * The sweep's function ends up OWNED BY the sweeper role.
     *
     * <p>This is the property the whole chain exists for: a SECURITY DEFINER function whose
     * owner is a NOLOGIN BYPASSRLS role, reachable only through a grant of EXECUTE.
     */
    @Test
    @DisplayName("the sweep's function is owned by the sweeper role")
    void theSweepsFunctionIsOwnedByTheSweeperRole() {
        migrationRunner().migrateAll();

        String owner = functionOwner("session.abandon_expired_sessions(timestamptz,integer)");

        assertThat(owner)
                .as("the function must be owned by the sweeper role — that ownership is what "
                        + "lets it reach every tenant's rows, and what makes the role's "
                        + "NOLOGIN property the thing that confines it")
                .isEqualTo(SWEEPER_ROLE);
    }

    /**
     * The migrations run a SECOND time without failing.
     *
     * <p><strong>THE IDEMPOTENCE HALF, AND IT IS THE ONE THAT MATTERS IN PRODUCTION.</strong>
     * The API restarts. A migration that only works on a fresh database is a migration
     * that breaks the second deploy. So the roles location is run again against a database
     * that already has the roles, and the migration must be a no-op.
     */
    @Test
    @DisplayName("the migrations run again without failing")
    void theMigrationsRunAgainWithoutFailing() {
        migrationRunner().migrateAll();

        // The second run must be a NO-OP. It must not throw.
        org.assertj.core.api.Assertions
                .assertThatCode(() -> migrationRunner().migrateAll())
                .as("a second run must be a no-op — the API restarts, and a migration that "
                        + "only works once breaks the second deploy")
                .doesNotThrowAnyException();

        assertThat(roleExists(SWEEPER_ROLE)).isTrue();
    }

    /**
     * Builds the migration runner the way the application builds it.
     *
     * <p><strong>ONLY THE {@code session} SERIES AND THE ROLES LOCATION ARE RUN, AND THE
     * REASON IS THE POINT OF THE TEST.</strong> The defect is in the session migrations'
     * dependency on the two roles, and the schema that has to migrate against a stale
     * database is {@code session}. The other schemas are migrated by their own instances
     * against their own schemas; running them here would prove nothing about this defect
     * and would fail for an unrelated reason — the test fixture creates every schema's
     * tables up front, so a schema with no history table and no baseline refuses to
     * migrate, which is Flyway refusing to migrate a database whose state it does not
     * know. That refusal is correct behaviour and is not this test's subject.
     */
    private FlywayFactory.ApiMigrationRunner migrationRunner() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setPassword(POSTGRES.getPassword());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());

        SchemaDataSourceConfig config = new SchemaDataSourceConfig();
        Map<String, DataSource> ownerDataSources = config.schemaOwnerDataSources(properties);

        Map<String, Flyway> all = new FlywayFactory().schemaFlyways(ownerDataSources, properties);

        // ONLY the roles location and the session series.
        Map<String, Flyway> flyways = new java.util.LinkedHashMap<>();
        flyways.put(FlywayFactory.ROLES_MIGRATION_LOCATION,
                all.get(FlywayFactory.ROLES_MIGRATION_LOCATION));
        flyways.put("session", all.get("session"));

        return new FlywayFactory.ApiMigrationRunner(flyways);
    }

    /**
     * Runs one statement as the container's superuser.
     */
    private static void execute(String sql) {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException exception) {
            throw new IllegalStateException("could not run: " + sql, exception);
        }
    }

    /**
     * Whether the role exists in this database.
     */
    private static boolean roleExists(String role) {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT count(*) FROM pg_roles WHERE rolname = '" + role + "'")) {
            return rows.next() && rows.getInt(1) > 0;
        } catch (SQLException exception) {
            throw new IllegalStateException("could not read the roles", exception);
        }
    }

    /**
     * Reads a role's two load-bearing properties.
     */
    private static Map<String, Boolean> roleProperties(String role) {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT rolcanlogin, rolbypassrls FROM pg_roles WHERE rolname = '"
                                + role + "'")) {
            if (!rows.next()) {
                throw new IllegalStateException("the role does not exist: " + role);
            }
            return Map.of(
                    "canLogin", rows.getBoolean("rolcanlogin"),
                    "bypassRls", rows.getBoolean("rolbypassrls"));
        } catch (SQLException exception) {
            throw new IllegalStateException("could not read the role", exception);
        }
    }

    /**
     * Reads the role that owns a function.
     */
    private static String functionOwner(String qualifiedSignature) {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT r.rolname "
                                + "  FROM pg_proc p JOIN pg_roles r ON r.oid = p.proowner "
                                + " WHERE p.oid = '" + qualifiedSignature + "'::regprocedure")) {
            return rows.next() ? rows.getString("rolname") : null;
        } catch (SQLException exception) {
            throw new IllegalStateException("could not read the function's owner", exception);
        }
    }
}
