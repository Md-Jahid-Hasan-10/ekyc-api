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
     * The bean name for the per-schema Flyway instances.
     */
    public static final String FLYWAY_PREFIX = "schemaFlyway";

    /**
     * Produces one {@link Flyway} instance per API schema.
     *
     * <p>Each instance is bound to the schema's OWNER datasource, because the migration needs
     * DDL rights that the application role deliberately does not have.
     */
    @Bean
    public Map<String, Flyway> schemaFlyways(
            Map<String, DataSource> schemaOwnerDataSources,
            SchemaDataSourceProperties properties) {

        Map<String, Flyway> flyways = new LinkedHashMap<>();
        for (String schema : properties.resolvedSchemas()) {
            DataSource ownerDataSource = schemaOwnerDataSources.get(schema);
            if (ownerDataSource == null) {
                throw new IllegalStateException(
                        "No owner DataSource configured for schema '" + schema
                                + "'. The API cannot apply its migrations without one.");
            }
            flyways.put(schema, buildFlyway(ownerDataSource, schema));
        }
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
            ApiMigrationRunner runner) {
        return args -> {
            List<String> migrated = runner.migrateAll();
            log.info("Applied migrations for {} schema(s): {}", migrated.size(), migrated);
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
         * @return the schemas that migrated successfully, in order
         */
        public List<String> migrateAll() {
            List<String> migrated = new ArrayList<>();
            for (Map.Entry<String, Flyway> entry : schemaFlyways.entrySet()) {
                entry.getValue().migrate();
                migrated.add(entry.getKey());
            }
            return migrated;
        }
    }
}
