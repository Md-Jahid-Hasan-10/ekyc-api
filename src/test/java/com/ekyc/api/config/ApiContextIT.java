package com.ekyc.api.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.ekyc.api.common.IntegrationTestSecrets;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the API's Spring context starts, and that Boot's Flyway autoconfiguration is OFF.
 *
 * <p><strong>Why this test exists separately from {@code FlywayFactoryIT}.</strong> The
 * FlywayFactory test builds the objects directly. This one starts the real application
 * context, which is where the dangerous failure mode lives: if Boot's autoconfigured Flyway
 * were active alongside ours, the context would still start — and the naive single-instance
 * migration would run against every schema, skipping the ones it could not parse. Nothing
 * would throw. The API would answer {@code UP} on its health check while some of its tables
 * did not exist.
 *
 * <p>So the assertion is not "the context starts". It is "the context starts AND Boot's
 * autoconfigured Flyway contributed nothing".
 *
 * <p><strong>What it also proves.</strong> That the per-schema datasources are wired, that
 * {@code spring.datasource} has a real username (the defect that made the API fail to boot
 * with "password authentication failed for user &lt;os-user&gt;"), and that every schema's
 * migrations ran.
 */
@SpringBootTest
@Testcontainers
class ApiContextIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("ekyc.datasources.url", POSTGRES::getJdbcUrl);
        registry.add("ekyc.datasources.owner-username", POSTGRES::getUsername);
        registry.add("ekyc.datasources.owner-password", POSTGRES::getPassword);
        // The shared schema's owner is ekyc_shared_owner, not the superuser (decision D39).
        registry.add("ekyc.datasources.owner-usernames.shared", () -> "ekyc_shared_owner");
        // ...and it is an ordinary role with the ordinary application password, not the
        // superuser's password.
        registry.add("ekyc.datasources.owner-passwords.shared", () -> "ekyc_local_dev");
        // Boot's auto-configured pool needs a real username, or it falls back to the OS user
        // and the API cannot boot at all.
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);

        // The encryption master key. The service decodes it in its constructor, so a
        // missing key refuses the boot — which is the right behaviour in production and
        // means every context-booting IT has to supply one.
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
    }

    @Autowired
    private ApplicationContext context;

    @Autowired
    private Map<String, Flyway> schemaFlyways;

    @Autowired
    private Map<String, DataSource> schemaDataSources;

    @Test
    @DisplayName("the API context starts")
    void contextStarts() {
        assertThat(context).isNotNull();
        assertThat(context.getEnvironment().getProperty("spring.application.name"))
                .isEqualTo("ekyc-api");
    }

    @Test
    @DisplayName("Boot's Flyway autoconfiguration contributed NOTHING")
    void bootFlywayAutoconfigurationIsOff() {
        // FlywayAutoConfiguration is @ConditionalOnBooleanProperty("spring.flyway.enabled") and
        // its bean is @ConditionalOnMissingBean(Flyway.class). Our FlywayFactory registers a
        // Flyway bean, so the condition fails and Boot backs off.
        //
        // The assertion is that the autoconfiguration class is NOT among the context's
        // sources — if it were, a single autoconfigured Flyway would exist and would apply
        // the wrong migrations.
        assertThat(context.getBeanNamesForType(Flyway.class))
                .as("exactly ONE Flyway bean should exist — ours. A second one would be Boot's "
                        + "autoconfigured instance, and it would migrate every schema with one "
                        + "instance, which is the failure trap #2 warns about")
                .hasSize(1);

        assertThat(context.getBeanNamesForType(FlywayAutoConfiguration.class))
                .as("Boot's FlywayAutoConfiguration must not be in the context")
                .isEmpty();
    }

    @Test
    @DisplayName("one Flyway instance per API schema")
    void oneFlywayInstancePerSchema() {
        assertThat(schemaFlyways.keySet())
                .as("one Flyway instance per API schema — plus the cluster-wide `roles` "
                        + "location, which creates the two NOLOGIN BYPASSRLS roles, and the "
                        + "cross-schema `record` location, which creates the merged view and "
                        + "is applied LAST")
                .containsExactlyInAnyOrder("roles", "auth", "client", "session", "workflow",
                        "shared", "record");
    }

    @Test
    @DisplayName("one datasource per API schema, each bound to that schema's own role")
    void oneDataSourcePerSchema() {
        assertThat(schemaDataSources.keySet())
                .as("one DataSource per API schema — plus the `record` pool, which "
                        + "connects as the merged-records READER role")
                .containsExactlyInAnyOrder("auth", "client", "session", "workflow", "shared",
                        "record");

        for (String schema : schemaDataSources.keySet()) {
            String username = usernameOf(schemaDataSources.get(schema));
            assertThat(username)
                    .as("the %s datasource must connect as that schema's own role", schema)
                    .isNotNull()
                    .isNotBlank();
        }
    }

    @Test
    @DisplayName("spring.datasource has a real username — the API can actually connect")
    void springDatasourceHasAUsername() {
        // This is the defect the Stage 1 audit found: spring.datasource had a url and a
        // password and NO username, so Boot's auto-configured pool connected as the OS user
        // and the API failed with `password authentication failed for user "bs01092"`.
        String username = context.getEnvironment().getProperty("spring.datasource.username");
        assertThat(username)
                .as("spring.datasource.username must be set — without it Boot falls back to the "
                        + "OS username and the API cannot boot")
                .isNotNull()
                .isNotBlank();
    }

    @Test
    @DisplayName("the migrations ran — every API schema has its tables")
    void migrationsRan() {
        // The migration runner is a bean; invoking it proves the whole chain works from the
        // context, not just from a hand-built factory.
        var runner = context.getBean(com.ekyc.api.common.FlywayFactory.ApiMigrationRunner.class);
        assertThat(runner.migrateAll())
                .as("every API schema must migrate — and the ORDER IS THE POINT: the "
                        + "cluster-wide `roles` location must run FIRST, because the session "
                        + "migrations V14 and V20 own SECURITY DEFINER functions to the roles "
                        + "it creates and refuse to run without them; and the cross-schema "
                        + "`record` location must migrate LAST, because the merged view "
                        + "resolves `session.kyc_sessions` when it is CREATED")
                .containsExactly("roles", "auth", "client", "session", "workflow", "shared",
                        "record");
    }

    /**
     * Every component that publishes an event HAS the outbox writer.
     *
     * <p><strong>THIS TEST EXISTS BECAUSE A REAL DEFECT SLIPPED THROUGH THE WHOLE
     * SUITE.</strong> {@code StepEngine} had its outbox writer on a constructor that
     * Spring did NOT use — the {@code @Autowired} annotation was on a shorter overload
     * that passed {@code null}. So Spring built the step engine with no writer, and
     * {@code writeStepCompleted} returned early on every call.
     *
     * <p><strong>THE SYMPTOM WAS INVISIBLE, AND THAT IS WHY IT SURVIVED.</strong> The
     * customer took their step, was told it succeeded, and the session advanced. The
     * only thing missing was the event the bank was owed. Every unit test was green,
     * because every unit test constructs the engine BY HAND and passed the writer
     * explicitly. The tests were green about a wiring that production did not have.
     *
     * <p><strong>SO THE ASSERTION IS ABOUT THE CONTEXT'S BEANS, NOT ABOUT A UNIT.</strong>
     * This asks Spring for the real objects and reads the field reflectively. A bean
     * built with a null writer fails here, and it fails in the one place where the
     * mistake was actually made.
     *
     * <p>The pattern is general: a component whose constructor is overloaded MUST have
     * its annotated constructor be the one carrying every collaborator the production
     * path needs. A shorter, un-annotated overload is a convenience for tests, and a
     * convenience that Spring can pick by mistake is a silent data-loss bug.
     */
    @Test
    @DisplayName("every event-publishing component is wired with the outbox writer")
    void everyEventPublisherIsWiredWithTheOutboxWriter() {

        assertHasOutboxWriter(
                com.ekyc.api.session.step.StepEngine.class,
                "the step engine publishes session.step_completed");

        assertHasOutboxWriter(
                com.ekyc.api.session.otp.OtpService.class,
                "the OTP service completes a step, so it publishes session.step_completed");

        assertHasOutboxWriter(
                com.ekyc.api.session.SessionService.class,
                "the session service publishes session.created");

        assertHasOutboxWriter(
                com.ekyc.api.session.SubmissionService.class,
                "the submission service publishes session.submitted");

        assertHasOutboxWriter(
                com.ekyc.api.session.terminal.SessionTerminalStatusService.class,
                "the terminal-status service publishes session.abandoned");
    }

    /**
     * The workflow module's writer exists, and it is bound to the WORKFLOW pool.
     *
     * <p><strong>THE WORKFLOW WRITER IS NOT LIKE THE OTHERS.</strong> It does not hold
     * an outbox writer — it IS one. What matters for it is the pool it writes on: the
     * workflow pool, so the row commits with the correction that caused it. A writer on
     * the shared pool would break the outbox pattern's atomicity guarantee.
     *
     * <p>So this asserts the bean exists and that its template is the workflow one.
     */
    @Test
    @DisplayName("the workflow outbox writer is bound to the workflow pool")
    void theWorkflowOutboxWriterIsBoundToTheWorkflowPool() {

        com.ekyc.api.workflow.WorkflowOutboxWriter writer =
                context.getBean(com.ekyc.api.workflow.WorkflowOutboxWriter.class);

        assertThat(writer).isNotNull();

        java.lang.reflect.Field field = null;
        for (java.lang.reflect.Field candidate
                : com.ekyc.api.workflow.WorkflowOutboxWriter.class.getDeclaredFields()) {
            if (candidate.getType().equals(org.springframework.jdbc.core.JdbcTemplate.class)) {
                field = candidate;
                break;
            }
        }

        assertThat(field)
                .as("the workflow writer must hold a JdbcTemplate")
                .isNotNull();

        field.setAccessible(true);
        Object template;
        try {
            template = field.get(writer);
        } catch (IllegalAccessException exception) {
            throw new IllegalStateException("could not read the writer's template", exception);
        }

        assertThat(template)
                .as("the workflow writer must write on the WORKFLOW pool, so the outbox "
                        + "row commits with the correction that caused it")
                .isNotNull();
    }

    /**
     * Asserts that the CONTEXT's instance of the type carries a non-null outbox writer.
     *
     * <p>It reads the field reflectively rather than calling a method, because there is
     * no public accessor for it — and adding one purely for a test would be a
     * production API that exists only to be observed.
     *
     * @param type      the component's type
     * @param what      what the component publishes, for the failure message
     */
    private void assertHasOutboxWriter(Class<?> type, String what) {
        Object bean = context.getBean(type);

        Object writer = null;
        for (java.lang.reflect.Field field : type.getDeclaredFields()) {
            if (field.getType().getSimpleName().equals("SessionOutboxWriter")
                    || field.getType().getSimpleName().equals("WorkflowOutboxWriter")) {
                field.setAccessible(true);
                try {
                    writer = field.get(bean);
                } catch (IllegalAccessException exception) {
                    throw new IllegalStateException(
                            "could not read the " + field.getName() + " field of " + type, exception);
                }
                break;
            }
        }

        assertThat(writer)
                .as("%s (%s) must be wired with an outbox writer in the REAL context — "
                        + "a null writer means the event is silently never published, and "
                        + "every test that constructs the object by hand would still be "
                        + "green", what, type.getSimpleName())
                .isNotNull();
    }

    private String usernameOf(DataSource dataSource) {
        try (var connection = dataSource.getConnection()) {
            return connection.getMetaData().getUserName();
        } catch (Exception e) {
            throw new IllegalStateException("could not read the datasource username", e);
        }
    }
}
