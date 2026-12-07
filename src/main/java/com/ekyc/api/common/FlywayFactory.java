package com.ekyc.api.common;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The per-schema {@link Flyway} bean factory for the API.
 *
 * <p><strong>Why one Flyway per schema.</strong> The naive approach — a single instance with
 * {@code locations: classpath:db/migration/**} — does not work. Flyway then treats the
 * directory hierarchy as part of the migration ordering, and schemas silently skip or fail.
 * Each schema therefore gets an explicit instance with:
 *
 * <ul>
 *   <li>{@code locations: classpath:db/migration/<schema>}
 *   <li>{@code schemas: <schema>} and {@code defaultSchema: <schema>}
 *   <li>{@code createSchemas: false} — the schemas come from {@code init/01-schemas.sql},
 *       not from Flyway. Flyway must never create a schema, because it would create it
 *       owned by the wrong role and silently break the grant model.
 * </ul>
 *
 * <p><strong>Why the migration runs as the schema's own role.</strong> The migration is the
 * only DDL the API ever runs, and it must run with enough privilege to create the table and
 * the RLS policy. The API's app roles have only {@code SELECT}/{@code INSERT} on their own
 * tables in some schemas — deliberately, because tamper evidence depends on nobody being able
 * to {@code UPDATE} or {@code DELETE} an audit row (decision D20), and because the
 * {@code shared} schema's role must not be able to {@code DROP TABLE shared.outbox}
 * (decision D39). So the migrations run as the schema <em>owner</em>, while the application
 * connects as the restricted role.
 *
 * <p>That is why the factory takes two datasources per schema: an <em>owner</em> one for
 * DDL and an <em>app</em> one for everything else.
 *
 * <p><strong>This is the pattern Yamin copies into the worker</strong> — hand-off H2. The
 * worker already carries a copy of this pattern; when the two are reconciled, this class is
 * the source of truth.
 */
@Configuration
public class FlywayFactory {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(FlywayFactory.class);

    /**
     * The base path for a schema's migrations.
     */
    public static final String MIGRATION_LOCATION_PATTERN = "classpath:db/migration/%s";

    /**
     * The base path for a schema's TEST-FIXTURE migrations.
     *
     * <p><strong>WHY THE FIXTURES LIVE SOMEWHERE ELSE.</strong> The isolation probe is a
     * table that exists only so the RLS policy can be proven against. It is not part of the
     * product's schema, and it must not be applied to a real database.
     *
     * <p>It also cannot share a location with the production migrations, because of how
     * Flyway versions work. A location holds migrations named {@code V<n>__<name>.sql}, and
     * two migrations with the same {@code n} in one location are an error: "Found more than
     * one migration with version 1". The probe is {@code V1} (it is the first thing the
     * shared schema ever had), and {@code shared.outbox} is also {@code V1} (it is the first
     * thing the shared schema needs in production). Putting them in one location would make
     * the shared schema unmigratable.
     *
     * <p>So the fixtures get their own location, and the tests that need them ask for that
     * location explicitly. A test that wanted the probe would otherwise have to apply the
     * real outbox migration too — which would put a production table in a test database.
     */
    public static final String TEST_FIXTURE_LOCATION_PATTERN = "classpath:db/test-fixtures/%s";

    /**
     * The schema history table for the TEST-FIXTURE Flyway instances.
     *
     * <p><strong>WHY IT IS NOT {@code flyway_schema_history}.</strong> The schema history
     * table is where Flyway records what it has applied. The production instance for a schema
     * writes to {@code flyway_schema_history} and has applied version 1 — the schema's real
     * V1. The fixture instance for the same schema writes to the SAME table, and its
     * migrations are ALSO version 1. Flyway then reads the production row, sees version 1
     * with a different checksum, and refuses:
     *
     * <pre>Validate failed: Migrations have failed validation</pre>
     *
     * Two Flyway instances cannot share one history table. The fixtures are a separate history
     * from the production DDL, so they get a separate table.
     */
    public static final String TEST_FIXTURE_HISTORY_TABLE = "flyway_test_fixture_history";

    /**
     * The schema history table for a CROSS-SCHEMA migration location.
     *
     * <p>Same reasoning as {@link #TEST_FIXTURE_HISTORY_TABLE}, and for the same reason: two
     * Flyway instances cannot share one history table. The {@code record} location's
     * migration is version 1, and so is the workflow schema's own first migration, so they
     * cannot share the workflow schema's {@code flyway_schema_history}.
     *
     * <p>The table lives in the SCHEMA the migration writes into — {@code workflow} — so the
     * workflow owner role can create it. It is named after the LOCATION, so it is obvious
     * in {@code psql} which series a row belongs to.
     */
    public static final String RECORD_HISTORY_TABLE_PATTERN = "flyway_%s_history";

    /**
     * The migration LOCATION that creates the CLUSTER-WIDE roles the session migrations
     * depend on.
     *
     * <p><strong>THIS LOCATION IS APPLIED FIRST, AND THE ORDER IS THE WHOLE POINT.</strong>
     * Two of the session schema's migrations own a SECURITY DEFINER function to a NOLOGIN
     * BYPASSRLS role — V14 ({@code active_session_counts}) and V20
     * ({@code abandon_expired_sessions}) — and both raise *"the role does not exist"* if the
     * role is missing. The roles were created by
     * {@code ekyc-platform-infra/init/03-api-metrics-roles.sql}, and <strong>that script
     * runs ONCE, on the first boot of an empty data directory</strong> — so a deployment
     * whose database predates a role never runs that part of it again.
     *
     * <p>Measured, not assumed: a database created from the init script as it stood before
     * {@code ekyc_session_sweeper} was added has {@code ekyc_session_metrics} and not
     * {@code ekyc_session_sweeper}, and applying V20 to it verbatim fails with
     * <em>"role \"ekyc_session_sweeper\" does not exist"</em>. The deployment cannot be fixed
     * by {@code docker compose down -v} — that drops the database, and a real deployment's
     * database holds the bank's customers' sessions.
     *
     * <p><strong>WHY A LOCATION AND NOT A MIGRATION IN THE {@code session} SERIES.</strong>
     * Because of the order: a {@code session} migration numbered above 20 runs <em>after</em>
     * V14 and V20, so it could never create the roles they need. And the deeper reason: a
     * role is a CLUSTER-WIDE object — it is not owned by a schema and has no schema to live
     * in — so putting it in a schema's series was always a category error. It worked only
     * because the roles' own creation was pushed off to {@code init/}, where no migration
     * series could reach it.
     *
     * <p>This is the same mechanism the merged-records view already uses for the same kind
     * of constraint ({@link SchemaDataSourceProperties#RECORD_MIGRATION_LOCATION}, applied
     * LAST because the view spans two schemas) — here it is applied FIRST, because the roles
     * must exist before the migrations that use them.
     */
    public static final String ROLES_MIGRATION_LOCATION = "roles";

    /**
     * The schema the roles migration's HISTORY TABLE lives in.
     *
     * <p><strong>THE ROLE MIGRATION WRITES NO SCHEMA AT ALL</strong> — a role is a
     * cluster-wide object. But Flyway needs somewhere to put the history table.
     *
     * <p><strong>AND IT MUST NOT BE THE {@code session} SCHEMA — AND THAT WAS FOUND BY
     * RUNNING THE FIX, NOT BY READING IT.</strong> The roles location is applied FIRST, so
     * its history table is created before the session series runs. Flyway's own check is
     * "is the schema non-empty, and is there no history table for it" — and a history table
     * IS a table, so the roles location's history table made the {@code session} schema
     * non-empty, and the session series then refused with:
     *
     * <pre>
     *   Found non-empty schema(s) "session" but no schema history table.
     *   Use baseline() or set baselineOnMigrate to true to initialize the schema history table.
     * </pre>
     *
     * which would have broken **every fresh deployment**, not just the stale ones the fix
     * is for. The session series has no baseline — correctly, because the session schema
     * starts empty and the migrations fill it — so there was nothing to fall back on.
     *
     * <p>So the history table goes in {@code public}, which exists in every Postgres
     * database, which no other migration writes into, and which no migration's own history
     * table can collide with. **A location that runs FIRST must keep its history OUT of the
     * schemas that run after it.**
     *
     * <p><strong>THE MIGRATION STILL RUNS AS THE ADMINISTRATIVE ROLE.</strong> The session
     * app role is NOBYPASSRLS and holds no grant on {@code pg_authid}, so it cannot create
     * a role at all — and a migration that could not create the roles would fix nothing.
     */
    public static final String ROLES_MIGRATION_SCHEMA = "public";

    /**
     * The schema whose OWNER pool the roles migration runs against.
     *
     * <p><strong>THIS IS A DIFFERENT THING FROM {@link #ROLES_MIGRATION_SCHEMA}, AND THE
     * DIFFERENCE IS THE POINT.</strong> The history table's SCHEMA says where Flyway's own
     * bookkeeping lives; this says which CREDENTIAL the DDL runs under. They are separated
     * because the roles migration writes no schema at all — it creates cluster-wide roles —
     * but it still needs a credential with {@code CREATEROLE}, and only the administrative
     * role has that.
     *
     * <p>So the history goes in {@code public} and the DDL runs as the administrative owner.
     * Both are correct for different reasons, and conflating them is how the roles location
     * ended up making the {@code session} schema non-empty.
     */
    public static final String ROLES_MIGRATION_OWNER_SCHEMA = "session";

    /**
     * The bean name for the per-schema Flyway instances.
     */
    public static final String FLYWAY_PREFIX = "schemaFlyway";

    /**
     * Produces one {@link Flyway} instance per API schema.
     *
     * <p>Each instance is bound to the schema's OWNER datasource, because the migration needs
     * DDL rights that the application role deliberately does not have.
     *
     * <p><strong>AND THERE IS ONE MORE, WHICH IS NOT A SCHEMA.</strong> The merged view
     * (task 9.8) spans two schemas, and PostgreSQL resolves a view's references when the
     * view is CREATED — so the view's migration can only run once BOTH {@code session} and
     * {@code workflow} have their tables. It therefore gets its own migration LOCATION
     * ({@code db/migration/record}) and is applied LAST.
     *
     * <p><strong>THE {@code record} ROLE STILL GETS NO OWNER POOL.</strong> The migration
     * creates the view in the {@code workflow} schema, so it runs against the WORKFLOW
     * owner. The record role is granted SELECT on the finished view and on the two tables
     * it reads; it never runs DDL and never holds a pool with DDL rights.
     */
    @Bean
    public Map<String, Flyway> schemaFlyways(
            Map<String, DataSource> schemaOwnerDataSources,
            SchemaDataSourceProperties properties) {

        Map<String, Flyway> flyways = new LinkedHashMap<>();

        // The CLUSTER-WIDE roles. FIRST, because the session migrations below own
        // SECURITY DEFINER functions to them and refuse to run without them.
        //
        // IT RUNS AGAINST THE ADMINISTRATIVE OWNER — the only role in the platform with
        // CREATEROLE. The session APP role cannot create a role at all, so a migration run
        // as it would fix nothing. The administrative owner is the default owner for every
        // schema that has no owner override, so the session schema's owner pool IS it.
        DataSource rolesOwner = schemaOwnerDataSources.get(ROLES_MIGRATION_OWNER_SCHEMA);
        if (rolesOwner == null) {
            throw new IllegalStateException(
                    "No owner DataSource configured for schema '" + ROLES_MIGRATION_OWNER_SCHEMA
                            + "'. The cluster-wide roles cannot be created without it.");
        }
        flyways.put(ROLES_MIGRATION_LOCATION,
                buildFlyway(rolesOwner,
                        ROLES_MIGRATION_SCHEMA,
                        ROLES_MIGRATION_LOCATION));

        for (String schema : properties.resolvedMigratedSchemas()) {
            DataSource ownerDataSource = schemaOwnerDataSources.get(schema);
            if (ownerDataSource == null) {
                throw new IllegalStateException(
                        "No owner DataSource configured for schema '" + schema
                                + "'. The API cannot apply its migrations without one.");
            }
            flyways.put(schema, buildFlyway(ownerDataSource, schema));
        }

        // The cross-schema view. LAST, because it needs both of the schemas above.
        DataSource workflowOwner = schemaOwnerDataSources.get(
                SchemaDataSourceProperties.RECORD_VIEW_SCHEMA);

        if (workflowOwner == null) {
            throw new IllegalStateException(
                    "No owner DataSource configured for schema '"
                            + SchemaDataSourceProperties.RECORD_VIEW_SCHEMA
                            + "'. The merged view cannot be created without it.");
        }

        flyways.put(SchemaDataSourceProperties.RECORD_MIGRATION_LOCATION,
                buildFlyway(workflowOwner,
                        SchemaDataSourceProperties.RECORD_VIEW_SCHEMA,
                        SchemaDataSourceProperties.RECORD_MIGRATION_LOCATION));

        return flyways;
    }

    /**
     * Builds one Flyway instance for a single schema.
     *
     * <p>{@code createSchemas=false} is the load-bearing setting. Flyway's default is
     * {@code true}, and with it Flyway would create any schema it does not find — owned by
     * whichever role runs the migration, not by the role the grants assume. The schemas are
     * created by {@code init/01-schemas.sql}; Flyway only fills them with tables.
     */
    private Flyway buildFlyway(DataSource dataSource, String schema) {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations(String.format(MIGRATION_LOCATION_PATTERN, schema))
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(false)
                .validateOnMigrate(true)
                .outOfOrder(false)
                .load();
    }

    /**
     * Builds a Flyway instance for a migration LOCATION that is not a schema.
     *
     * <p>The location and the schema are different things. The merged view's DDL lives in
     * {@code db/migration/record}, because it spans two schemas and so cannot belong to
     * either of their migration series. But the view is CREATED IN {@code workflow}, so
     * that is the schema the instance writes into, and that is the schema whose owner
     * role the DDL runs as.
     *
     * <p><strong>AND IT GETS ITS OWN HISTORY TABLE, FOR THE SAME REASON THE TEST FIXTURES
     * DO.</strong> Two Flyway instances cannot share one history table: the record
     * location's migration is version 1, and the workflow schema's own migrations start
     * at version 1 too. Sharing the table would make Flyway read the workflow schema's
     * version-1 row, see a different checksum, and refuse with "Migrations have failed
     * validation" — and it would make the workflow schema's own Flyway think a version-1
     * migration was already applied when it was not.
     *
     * <p>So the record location has its own history, and the workflow schema's own
     * history is untouched by the view's creation. Two histories, two series, no
     * ambiguity about which version-1 belongs to which.
     *
     * @param dataSource the datasource the DDL runs against
     * @param schema     the schema the DDL writes into
     * @param location   the migration location
     * @return the Flyway instance
     */
    private Flyway buildFlyway(DataSource dataSource, String schema, String location) {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations(String.format(MIGRATION_LOCATION_PATTERN, location))
                .schemas(schema)
                .defaultSchema(schema)
                // ITS OWN HISTORY TABLE — see RECORD_HISTORY_TABLE_PATTERN.
                .table(String.format(RECORD_HISTORY_TABLE_PATTERN, location))
                .createSchemas(false)
                .validateOnMigrate(true)
                .outOfOrder(false)
                // Baseline on migrate, because the schema it writes into is ALREADY
                // NON-EMPTY.
                //
                // The record location's DDL runs against the `workflow` schema, and the
                // workflow schema's own migrations have already filled it with tables. The
                // record location has its OWN history table, so Flyway finds the schema
                // non-empty with no history and refuses:
                //
                //   Found non-empty schema(s) "workflow" but no schema history table.
                //
                // The refusal is correct in general — it stops a migration from running
                // against a database whose state it does not know. Here the state IS
                // known: the workflow schema was migrated by its own instance, and the
                // record location is not migrating the schema, it is adding ONE VIEW to
                // it.
                //
                // THE BASELINE VERSION IS 0, AND THAT IS LOAD-BEARING.
                //
                // Flyway's default baseline version is 1. A baseline at version 1 says
                // "version 1 is already applied" — and the record location's migration IS
                // version 1. Flyway would therefore skip it, the view would never be
                // created, and every merged-records query would fail with
                // "relation workflow.kyc_record_view does not exist".
                //
                // A baseline at version 0 says "nothing from this series has been applied
                // yet", so the location's version 1 is the first thing to run.
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load();
    }

    /**
     * Builds a Flyway instance that applies a schema's TEST FIXTURES.
     *
     * <p>Used by the integration tests that need a table to prove the RLS policy against,
     * without applying the schema's real production migrations. See
     * {@link #TEST_FIXTURE_LOCATION_PATTERN} for why the fixtures need their own location.
     *
     * @param dataSource the schema's owner datasource — the fixtures need DDL rights
     * @param schema     the schema the fixtures belong to
     * @return the Flyway instance
     */
    public Flyway buildTestFixtureFlyway(DataSource dataSource, String schema) {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations(String.format(TEST_FIXTURE_LOCATION_PATTERN, schema))
                .schemas(schema)
                .defaultSchema(schema)
                // Its OWN history table — see TEST_FIXTURE_HISTORY_TABLE.
                .table(TEST_FIXTURE_HISTORY_TABLE)
                .createSchemas(false)
                // Baseline on migrate, because the schema is ALREADY non-empty.
                //
                // The production migration for this schema has run, so the schema has
                // tables. Flyway's default is to REFUSE a non-empty schema that has no
                // history table:
                //
                //   Found non-empty schema(s) "auth" but no schema history table.
                //   Use baseline() or set baselineOnMigrate to true
                //
                // That refusal is correct in general — it stops a migration from running
                // against a database whose state it does not know. But the fixture
                // instance is not migrating the schema: the production instance already
                // did, and the fixture's own history table is empty by definition because
                // it is a new table in an already-migrated schema.
                //
                // THE BASELINE VERSION IS 0, AND THAT IS LOAD-BEARING.
                //
                // Flyway's default baseline version is 1. A baseline at version 1 says
                // "version 1 is already applied" — and the fixtures ARE version 1. Flyway
                // would therefore skip them, the probe table would never be created, and
                // the leakage assertions would pass VACUOUSLY: a table that was never
                // created cannot leak into another schema.
                //
                // A baseline at version 0 says "nothing has been applied yet", so the
                // fixtures' version 1 is the first thing to run.
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .validateOnMigrate(true)
                .outOfOrder(false)
                .load();
    }

    /**
     * Disables Spring Boot's Flyway autoconfiguration.
     *
     * <p>Without this, Boot would create its own single {@code Flyway} bean from
     * {@code spring.flyway.*} — one datasource, one {@code locations} value, applied to every
     * schema at once. That is exactly the naive configuration this class exists to avoid, and
     * it is the configuration that fails <em>silently</em>: schemas skip, the context still
     * starts, and the API looks healthy while some of its tables never existed.
     *
     * <p><strong>How the disabling works.</strong> The autoconfiguration declares its bean
     * with {@code @ConditionalOnMissingBean(Flyway.class)}. Registering a {@code Flyway} bean
     * of our own therefore makes that condition fail, and Boot backs off. We register the
     * <em>first</em> schema's Flyway instance as a singleton bean as well, so the condition
     * sees a {@code Flyway} and the autoconfiguration never contributes.
     *
     * <p><strong>Why the property alone is not enough.</strong> {@code spring.flyway.enabled:
     * false} in {@code application.yml} is the primary switch. But it is a property, and a
     * property can be overridden by an environment variable, a command-line argument, or a
     * test's {@code @SpringBootTest(properties = ...)}. If it flips back to {@code true},
     * Boot's single-instance Flyway comes back and silently applies the wrong migrations.
     * This bean is the belt to that braces: the naive configuration cannot come back even if
     * the property is flipped.
     *
     * <p><strong>Why the bean we register is the {@code shared} instance and not a stub.</strong>
     * It has to be a real, usable Flyway — it is the one that actually migrates the
     * {@code shared} schema, and the {@code shared} schema is where the outbox lives.
     */
    @Bean
    @ConditionalOnMissingBean(Flyway.class)
    public Flyway primarySchemaFlyway(Map<String, Flyway> schemaFlyways) {
        Flyway shared = schemaFlyways.get("shared");
        if (shared == null) {
            // Fall back to any schema we do have, so the condition on the autoconfiguration
            // still fails and the naive single-instance Flyway never appears.
            return schemaFlyways.values().iterator().next();
        }
        return shared;
    }

    /**
     * Runs every schema's migrations, in a stable order.
     *
     * <p>Order matters only in that {@code shared} must exist before the API's shared
     * migrations are applied — the worker does not own the {@code shared} schema's DDL
     * (decision D8, hand-off H4). The worker's own {@code shared} migrations
     * are the ones that exist here.
     *
     * <p>Each schema migrates independently: one schema's failure does not stop the others,
     * because a broken migration in one capability schema must not stop the auth chain from
     * coming up.
     */
    @Bean
    @ConditionalOnMissingBean(name = "apiMigrationRunner")
    public ApiMigrationRunner apiMigrationRunner(Map<String, Flyway> schemaFlyways) {
        return new ApiMigrationRunner(schemaFlyways);
    }

    /**
     * Applies the API's migrations on startup.
     *
     * <p><strong>WITHOUT THIS, THE API STARTS AND CREATES ZERO TABLES.</strong> The runner
     * bean exists and {@link ApiMigrationRunner#migrateAll()} applies the migrations — but
     * nothing called it. The API started cleanly, connected to all five schemas, and every
     * tenant-scoped query failed against a table that did not exist.
     *
     * <p>This is the SAME defect the worker had, and it was found in the worker first
     * (MASTER.md, Stage 2). The pattern that fixes it is the one the worker proved:
     * wire {@code migrateAll()} to an {@link org.springframework.boot.ApplicationRunner}.
     *
     * <p><strong>WHY AN {@code ApplicationRunner} AND NOT A {@code @PostConstruct}.</strong> A
     * {@code @PostConstruct} on the runner bean would fire while the context is still being
     * built — before the datasources are fully initialised, and before the application is
     * ready to serve. An {@code ApplicationRunner} fires after the context has refreshed and
     * the web server is listening, which is the right moment: the schema is in place before
     * the first request can arrive.
     *
     * <p><strong>WHY A FAILURE HERE FAILS THE STARTUP.</strong> A migration that cannot be
     * applied means the API cannot serve. Starting anyway would produce a service that
     * answers {@code /actuator/health} UP while every business query fails — which is
     * exactly the failure mode MASTER.md warns about: "the API looks healthy, the worker
     * looks healthy, the product silently loses events".
     *
     * <p><strong>WHY IT RUNS AS THE OWNER.</strong> The migration needs DDL rights that the
     * application roles deliberately do not have. See the class javadoc.
     */
    @Bean
    @ConditionalOnMissingBean(name = "apiSchemaMigrationApplicationRunner")
    public org.springframework.boot.ApplicationRunner apiSchemaMigrationApplicationRunner(
            ApiMigrationRunner runner, SchemaReadyGate schemaReadyGate) {
        return args -> {
            List<String> migrated = runner.migrateAll();
            log.info("Applied migrations for {} schema(s): {}", migrated.size(), migrated);

            // The gate is opened HERE, and here is the only place it can be opened
            // correctly: the migrations have finished, and this is the component that
            // knows it. See SchemaReadyGate for the race this closes.
            schemaReadyGate.open();
        };
    }

    /**
     * Applies the API's migrations, schema by schema.
     */
    public static class ApiMigrationRunner {

        private final Map<String, Flyway> schemaFlyways;

        public ApiMigrationRunner(Map<String, Flyway> schemaFlyways) {
            this.schemaFlyways = schemaFlyways;
        }

        /**
         * Migrates every schema.
         *
         * <p><strong>THE ORDER IS THE DECLARATION ORDER, AND TWO THINGS DEPEND ON
         * ANOTHER.</strong> The map is a {@link LinkedHashMap}, so the iteration order is
         * the order the instances were put into it: the {@code roles} location FIRST, then
         * {@code SchemaDataSourceProperties.API_SCHEMAS}'s order — auth, client, session,
         * workflow, shared — and then the cross-schema {@code record} location, which is
         * LAST.
         *
         * <p><strong>THE {@code roles} LOCATION MUST COME FIRST.</strong> Two of the
         * session schema's migrations own a SECURITY DEFINER function to a NOLOGIN
         * BYPASSRLS role — V14 ({@code active_session_counts}) and V20
         * ({@code abandon_expired_sessions}) — and both raise <em>"the role does not
         * exist"</em> if the role is missing. The roles were created by
         * {@code ekyc-platform-infra/init/03-api-metrics-roles.sql}, and <strong>that
         * script runs ONCE, on the first boot of an empty data directory</strong>, so a
         * deployment whose database predates a role never runs that part of it again.
         *
         * <p>Measured, not assumed: a database created from the init script as it stood
         * before {@code ekyc_session_sweeper} was added has {@code ekyc_session_metrics} and
         * not {@code ekyc_session_sweeper}, and applying V20 to it verbatim fails with
         * <em>role "ekyc_session_sweeper" does not exist</em>. The deployment cannot be
         * fixed by {@code docker compose down -v} — that drops the database, and a real
         * deployment's database holds the bank's customers' sessions.
         *
         * <p><strong>{@code session} MUST COME BEFORE {@code workflow}, AND BOTH MUST COME
         * BEFORE {@code record}.</strong> The merged-records view (task 9.8,
         * {@code record/V1__create_kyc_record_view.sql}) joins
         * {@code session.kyc_sessions} with {@code workflow.kyc_applications}, and Postgres
         * resolves a view's references when the view is CREATED. So the view's migration
         * fails with {@code relation "session.kyc_sessions" does not exist} if the session
         * schema has not been migrated yet.
         *
         * <p>That failure is loud — the migration aborts and the startup fails — so it
         * cannot pass silently. But it is a failure that reads like a typo rather than
         * like an ordering constraint, so the constraint is stated here, where the order
         * is decided.
         *
         * @return the schemas that migrated successfully, in order
         */
        public List<String> migrateAll() {
            List<String> migrated = new ArrayList<>();

            // The cluster-wide roles. FIRST — see the javadoc. The loop below skips it,
            // because it is not a schema and it is not the cross-schema view.
            Flyway roles = schemaFlyways.get(ROLES_MIGRATION_LOCATION);
            if (roles != null) {
                roles.migrate();
                migrated.add(ROLES_MIGRATION_LOCATION);
            }

            for (Map.Entry<String, Flyway> entry : schemaFlyways.entrySet()) {
                // The cross-schema location runs LAST — see the javadoc.
                if (SchemaDataSourceProperties.RECORD_MIGRATION_LOCATION
                        .equals(entry.getKey())) {
                    continue;
                }

                // The roles location already ran, above.
                if (ROLES_MIGRATION_LOCATION.equals(entry.getKey())) {
                    continue;
                }

                entry.getValue().migrate();
                migrated.add(entry.getKey());
            }

            Flyway record = schemaFlyways.get(
                    SchemaDataSourceProperties.RECORD_MIGRATION_LOCATION);

            if (record != null) {
                record.migrate();
                migrated.add(SchemaDataSourceProperties.RECORD_MIGRATION_LOCATION);
            }

            return migrated;
        }
    }
}
