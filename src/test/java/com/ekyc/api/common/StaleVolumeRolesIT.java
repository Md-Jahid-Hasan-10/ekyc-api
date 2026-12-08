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
     * The WORKER's webhook runner — and the THIRD link in the same chain.
     *
     * <p><strong>THE SAME TRAP, ONE LINK FURTHER ALONG.</strong> The API owns the {@code shared}
     * schema's DDL (decision D8), so the dead letter's table grant lives in the API's own
     * {@code shared/V1__create_outbox.sql} — and that grant names a role the WORKER's
     * {@code init/02-worker-roles.sql} creates. So the API's shared series depends on a role
     * the API does not otherwise create, and the same one-shot {@code init/} means a stale
     * deployment never gets it.
     *
     * <p>Measured, against the deployed database:
     *
     * <pre>
     *   SELECT rolname FROM pg_roles WHERE rolname LIKE 'ekyc_webhook%';
     *
     *   ekyc_webhook_app
     * </pre>
     *
     * — {@code ekyc_webhook_service} is NOT there, and {@code GRANT USAGE ON SCHEMA shared TO
     * ekyc_webhook_service} fails with <em>"role does not exist"</em>.
     *
     * <p><strong>AND THE TEST FIXTURE HAD THE SAME GAP</strong>, which is how it was found: the
     * API's {@code db/test-schema-init.sql} mirrors the infra {@code init/} script, and it did
     * not create this role either — so 75 integration tests failed with the identical error.
     */
    private static final String WEBHOOK_SERVICE_ROLE = "ekyc_webhook_service";

    /**
     * The WORKER's risk-grade writer — and the FOURTH link in the same chain.
     *
     * <p><strong>THIS ROLE IS DIFFERENT FROM THE OTHER THREE, AND THE DIFFERENCE IS THE
     * POINT.</strong> The three above are each created by TWO migrations — the roles
     * location AND the series that owns the table it is granted on — so no test can tell
     * which one did it. {@code ekyc_risk_projection} is created by {@code roles/V3} and
     * <strong>NOTHING ELSE</strong>: {@code workflow/V12__grant_risk_projection.sql} only
     * GRANTS to it and asserts that it exists, and it deliberately does not create it.
     *
     * <p><strong>SO IT IS THE ROLE THAT PROVES THE ROLES LOCATION.</strong> If the roles
     * location did not create this role, {@code workflow/V12} would fail with
     * <em>"role ekyc_risk_projection does not exist"</em> — and the only way that could
     * ever be reached is by the roles location running first.
     *
     * <p><strong>AND IT IS DROPPED HERE FOR THE SAME REASON THE OTHER THREE ARE.</strong>
     * The test fixture builds this role too, so a test that did not drop it would pass
     * whether or not the migration created it — the shape D140 is about: a test that
     * cannot tell its own mechanism from a side effect.
     */
    private static final String RISK_PROJECTION_ROLE = "ekyc_risk_projection";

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

    /**
     * Whether the FIXTURE built each role, captured BEFORE the roles are dropped.
     *
     * <p><strong>THE PRE-CONDITION IS CAPTURED HERE, NOT ASSERTED IN A TEST, AND THE
     * REASON IS AN ORDERING BUG THIS FILE HAD.</strong>
     *
     * <p>The pre-condition — "the fixture built the role, so dropping it simulates a STALE
     * database rather than a database that never had one" — was originally asserted inside a
     * test method. But the {@code @BeforeAll} DROPS the role, so by the time any test body
     * runs, the role is gone. The assertion could therefore only pass if ANOTHER test in the
     * class had already run the migrations and recreated the role.
     *
     * <p>So the assertion passed by ORDERING, not by truth — and it went red under the D110
     * break for the wrong reason (the migrations had failed, so the role was never
     * recreated), which is exactly the shape D140 warns about: a test that cannot tell its
     * own mechanism from a side effect.
     *
     * <p>Capturing the facts in {@code @BeforeAll}, BEFORE the drop, makes the pre-condition a
     * fact about the FIXTURE and not about the order the tests happen to run in.
     */
    private static final java.util.Map<String, Boolean> FIXTURE_BUILT_THE_ROLE =
            new java.util.LinkedHashMap<>();

    @BeforeAll
    static void makeTheDatabaseLookStale() {
        // The fixture must have built these roles, or this file proves nothing: a role that
        // was NEVER there is not the same as one that was LOST. Captured BEFORE the drop.
        for (String role : new String[] {METRICS_ROLE, SWEEPER_ROLE, WEBHOOK_SERVICE_ROLE,
                RISK_PROJECTION_ROLE}) {
            FIXTURE_BUILT_THE_ROLE.put(role, roleExists(role));
        }

        // REVOKE first: a role that still holds a grant cannot be dropped, and the grants
        // are exactly what a stale database would NOT have.
        execute("REVOKE ALL ON SCHEMA session FROM " + METRICS_ROLE);
        execute("REVOKE ALL ON ALL TABLES IN SCHEMA session FROM " + METRICS_ROLE);
        execute("REVOKE ALL ON SCHEMA session FROM " + SWEEPER_ROLE);
        execute("REVOKE ALL ON ALL TABLES IN SCHEMA session FROM " + SWEEPER_ROLE);

        // The webhook service holds USAGE on `shared` and `webhook`, and INSERT/SELECT on
        // shared.outbox. A role that still holds a grant cannot be dropped.
        execute("REVOKE ALL ON SCHEMA shared FROM " + WEBHOOK_SERVICE_ROLE);
        execute("REVOKE ALL ON ALL TABLES IN SCHEMA shared FROM " + WEBHOOK_SERVICE_ROLE);
        execute("REVOKE ALL ON SCHEMA webhook FROM " + WEBHOOK_SERVICE_ROLE);

        // The risk projection holds USAGE on `workflow` and a column-scoped UPDATE on
        // `workflow.kyc_applications`. A role that still holds a grant cannot be dropped.
        execute("REVOKE ALL ON SCHEMA workflow FROM " + RISK_PROJECTION_ROLE);
        execute("REVOKE ALL ON ALL TABLES IN SCHEMA workflow FROM " + RISK_PROJECTION_ROLE);

        execute("DROP ROLE IF EXISTS " + METRICS_ROLE);
        execute("DROP ROLE IF EXISTS " + SWEEPER_ROLE);
        execute("DROP ROLE IF EXISTS " + WEBHOOK_SERVICE_ROLE);
        execute("DROP ROLE IF EXISTS " + RISK_PROJECTION_ROLE);
    }

    /**
     * Asserts that the FIXTURE built the role — so that dropping it simulates a stale
     * database rather than a database that never had the role at all.
     */
    private static void assertTheFixtureBuiltTheRole(String role) {
        assertThat(FIXTURE_BUILT_THE_ROLE.get(role))
                .as("the fixture must have built %s, or this test proves nothing — a role that "
                        + "was never there is not the same as one that was lost", role)
                .isTrue();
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
        assertTheFixtureBuiltTheRole(METRICS_ROLE);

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
     * The shared schema migrates against a stale database.
     *
     * <p><strong>THIS IS THE THIRD LINK IN THE SAME CHAIN, AND IT IS THE ONE THAT WAS
     * FOUND BY RUNNING THE SUITE.</strong> The API owns the {@code shared} schema's DDL
     * (decision D8), so the dead letter's table grant lives in the API's own
     * {@code shared/V1__create_outbox.sql} — and that grant names
     * {@code ekyc_webhook_service}, a role the WORKER's {@code init/02-worker-roles.sql}
     * creates.
     *
     * <p>So the API's shared series depends on a role the API does not otherwise create, and
     * the one-shot {@code init/} means a stale deployment never gets it. Measured against the
     * deployed database:
     *
     * <pre>
     *   GRANT USAGE ON SCHEMA shared TO ekyc_webhook_service;
     *   ERROR:  role "ekyc_webhook_service" does not exist
     * </pre>
     *
     * <p>And the same gap was in the API's own test fixture, so <strong>75 integration tests
     * failed</strong> with the identical error — which is how the defect surfaced at all.
     */
    @Test
    @DisplayName("a stale database still migrates the shared schema")
    void aStaleDatabaseStillMigratesTheSharedSchema() {
        assertTheFixtureBuiltTheRole(WEBHOOK_SERVICE_ROLE);

        // Before the fix this threw:
        //   Script V1__create_outbox.sql failed
        //   ERROR:  role "ekyc_webhook_service" does not exist
        migrationRunner().migrateAll();

        assertThat(roleExists(WEBHOOK_SERVICE_ROLE))
                .as("the webhook runner's role must exist after the migrations — without it, "
                        + "shared/V1's grant fails and the whole shared schema cannot migrate")
                .isTrue();
    }

    /**
     * The webhook runner has the OPPOSITE shape to the two function owners — and that is
     * the point.
     *
     * <p><strong>A ROLE THAT CAN LOG IN MUST NOT BYPASS RLS, AND A ROLE THAT BYPASSES RLS
     * MUST NOT BE ABLE TO LOG IN.</strong> The platform holds exactly one of each shape:
     *
     * <ul>
     *   <li>{@code ekyc_session_metrics} and {@code ekyc_session_sweeper} — NOLOGIN and
     *       BYPASSRLS. They exist only to OWN a function, and the function is the only door
     *       to their privilege.
     *   <li>{@code ekyc_webhook_service} — LOGIN and NOBYPASSRLS. It is an ordinary
     *       application role the worker connects as, and every webhook table carries
     *       default-deny RLS with FORCE.
     * </ul>
     *
     * <p>A BYPASSRLS version of the webhook runner could read and write EVERY tenant's
     * deliveries directly, with no tenant context at all — and because it is LOGIN-capable,
     * that privilege would be reachable by anyone holding the credential.
     */
    @Test
    @DisplayName("the webhook runner can log in and does NOT bypass RLS")
    void theWebhookRunnerCanLogInAndDoesNotBypassRls() {
        migrationRunner().migrateAll();

        Map<String, Boolean> properties = roleProperties(WEBHOOK_SERVICE_ROLE);

        assertThat(properties.get("canLogin"))
                .as("%s must be able to LOG IN — it is an ordinary application role that the "
                        + "worker connects as to write a delivery and park a dead letter",
                        WEBHOOK_SERVICE_ROLE)
                .isTrue();

        assertThat(properties.get("bypassRls"))
                .as("%s must NOT have BYPASSRLS — every webhook table carries default-deny "
                        + "RLS with FORCE, and a LOGIN-capable role that bypasses it could "
                        + "read and write every tenant's deliveries directly",
                        WEBHOOK_SERVICE_ROLE)
                .isFalse();
    }

    /**
     * The risk-grade writer is created by the ROLES LOCATION — and by nothing else.
     *
     * <p><strong>THIS IS THE TEST THAT PROVES THE ROLES LOCATION DOES ANYTHING AT
     * ALL.</strong> The other three roles are each created by two migrations, so a test
     * cannot tell which one created them. This role is created by {@code roles/V3} alone:
     * {@code workflow/V12__grant_risk_projection.sql} grants to it and asserts that it
     * exists, and deliberately does not create it.
     *
     * <p><strong>AND THE ROLE IS DROPPED BEFORE THE MIGRATIONS RUN</strong>, so the
     * fixture's copy cannot stand in for the migration's. Without the drop, this test
     * would pass with the creation removed — which is exactly the shape D140 is about,
     * and exactly what was measured: removing {@code roles/V3}'s creation left this file
     * entirely green.
     *
     * <p>The properties are the assertion, not the existence. A role that exists and can
     * LOG IN is worse than one that is missing: a BYPASSRLS role that can connect could
     * write any tenant's risk grade with no tenant context at all, and because it is
     * LOGIN-capable that privilege would be reachable by anyone holding the credential.
     */
    @Test
    @DisplayName("the roles location creates the risk-grade writer, and it is the only one that does")
    void theRolesLocationCreatesTheRiskGradeWriter() {
        assertTheFixtureBuiltTheRole(RISK_PROJECTION_ROLE);

        migrationRunner().migrateAll();

        Map<String, Boolean> properties = roleProperties(RISK_PROJECTION_ROLE);

        assertThat(properties.get("canLogin"))
                .as("%s must be able to LOG IN — it is an ordinary application role that the "
                        + "worker connects as to write the risk grade onto the case",
                        RISK_PROJECTION_ROLE)
                .isTrue();

        assertThat(properties.get("bypassRls"))
                .as("%s must NOT have BYPASSRLS — the risk grade is a tenant's grade, and a "
                        + "LOGIN-capable role that bypasses RLS could write any tenant's grade "
                        + "directly", RISK_PROJECTION_ROLE)
                .isFalse();
    }

    /**
     * The guard FIRES on a wrongly-shaped role — this is the D140 control case.
     *
     * <p><strong>WHY THIS TEST EXISTS, AND IT IS A GAP THAT WAS MEASURED.</strong>
     * {@code roles/V3} asserts that the risk-grade writer can LOG IN and does NOT bypass
     * RLS. Every other test in this file asserts the role's properties AFTER the
     * migrations ran — and the fixture creates the role with the CORRECT properties, so
     * the guard never fires and the assertions it makes are never exercised.
     *
     * <p>Measured: removing the {@code BYPASSRLS} assertion from {@code roles/V3} left this
     * entire file GREEN. A guard that is never fired is not a guard.
     *
     * <p><strong>AND THE SHAPE IS THE OTHER WAY ROUND FROM THE OTHER TESTS, DELIBERATELY.</strong>
     * Every other test here drops the role and lets the migration CREATE it — so the
     * migration's own creation path is what makes the assertions pass. This test does the
     * opposite: it hands the migration a role that ALREADY EXISTS WITH THE WRONG SHAPE, so
     * the creation block is a no-op (it is idempotent) and the GUARD is the only thing that
     * can fail. Only the guard can make this test red.
     *
     * <p>Two shapes are checked, one per assertion:
     *
     * <ul>
     *   <li>{@code LOGIN BYPASSRLS} — the dangerous one. A role that can connect and can
     *       bypass RLS could write any tenant's risk grade with no tenant context at all.
     *   <li>{@code NOLOGIN NOBYPASSRLS} — the useless one. It exists, so the migration
     *       would otherwise accept it, and then the worker could not connect as it.
     * </ul>
     */
    @Test
    @DisplayName("the roles migration REFUSES a risk-grade writer with the wrong shape")
    void theRolesMigrationRefusesARiskGradeWriterWithTheWrongShape() {
        // Shape 1: LOGIN BYPASSRLS — the dangerous combination.
        dropTheRiskProjectionRole();
        execute("CREATE ROLE " + RISK_PROJECTION_ROLE + " LOGIN BYPASSRLS NOSUPERUSER "
                + "NOCREATEDB NOCREATEROLE");

        org.assertj.core.api.Assertions
                .assertThatThrownBy(() -> migrationRunner().migrateAll())
                .as("the migration must REFUSE a LOGIN BYPASSRLS risk-grade writer — the "
                        + "creation block is idempotent, so a wrongly-shaped role that "
                        + "already exists is silently accepted unless the guard catches it")
                .hasMessageContaining("ekyc_risk_projection must NOT have BYPASSRLS");

        // Shape 2: NOLOGIN NOBYPASSRLS — the role exists but nobody can connect as it.
        dropTheRiskProjectionRole();
        execute("CREATE ROLE " + RISK_PROJECTION_ROLE + " NOLOGIN NOSUPERUSER "
                + "NOCREATEDB NOCREATEROLE NOBYPASSRLS");

        org.assertj.core.api.Assertions
                .assertThatThrownBy(() -> migrationRunner().migrateAll())
                .as("the migration must REFUSE a NOLOGIN risk-grade writer — it is an "
                        + "ordinary application role the worker connects as, and a NOLOGIN "
                        + "version of it would be a role nobody could use")
                .hasMessageContaining("ekyc_risk_projection must be able to LOG IN");

        // Leave the database clean: the role gone, so the migration can create it properly
        // for the other tests, and so no BYPASSRLS role is left behind for them to trip on.
        dropTheRiskProjectionRole();
    }

    /**
     * Removes the risk-grade writer, and forgets that the roles location was applied.
     *
     * <p><strong>WHY THE HISTORY TABLE IS DROPPED TOO, AND IT IS THE WHO POINT OF THIS
     * TEST.</strong> A migration's guard runs when the migration RUNS. If the roles series
     * has already been applied, {@code migrateAll()} is a no-op for it and the guard never
     * executes — so the test would assert nothing.
     *
     * <p>So the roles location's history is reset, and the migration runs again against a
     * role that already exists with the WRONG shape. The creation block is idempotent and
     * changes nothing; the guard is the only thing that can fail.
     *
     * <p>The history table is {@code public.flyway_roles_history} — the roles location is
     * not a schema, so it gets its own table by the
     * {@code flyway_%s_history} pattern, and it lives in {@code public} because the roles
     * location is applied FIRST and must not make a later schema non-empty.
     */
    private static void dropTheRiskProjectionRole() {
        execute("REVOKE ALL ON SCHEMA workflow FROM " + RISK_PROJECTION_ROLE);
        execute("REVOKE ALL ON ALL TABLES IN SCHEMA workflow FROM " + RISK_PROJECTION_ROLE);
        execute("DROP ROLE IF EXISTS " + RISK_PROJECTION_ROLE);
        execute("DROP TABLE IF EXISTS public.flyway_roles_history");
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
     * <p><strong>ONLY THE {@code session} AND {@code shared} SERIES AND THE ROLES LOCATION
     * ARE RUN, AND THE REASON IS THE POINT OF THE TEST.</strong> The defect is in the
     * migrations' dependency on the cluster-wide roles, and the two schemas that have to
     * migrate against a stale database are {@code session} (V14 and V20 own functions to the
     * two NOLOGIN roles) and {@code shared} (V1 grants to the worker's webhook runner). The
     * other schemas are migrated by their own instances against their own schemas; running
     * them here would prove nothing about this defect and would fail for an unrelated reason
     * — the test fixture creates every schema's tables up front, so a schema with no history
     * table and no baseline refuses to migrate, which is Flyway refusing to migrate a
     * database whose state it does not know. That refusal is correct behaviour and is not
     * this test's subject.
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

        // ONLY the roles location, the session series and the shared series.
        Map<String, Flyway> flyways = new java.util.LinkedHashMap<>();
        flyways.put(FlywayFactory.ROLES_MIGRATION_LOCATION,
                all.get(FlywayFactory.ROLES_MIGRATION_LOCATION));
        flyways.put("session", all.get("session"));
        flyways.put("shared", all.get("shared"));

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
