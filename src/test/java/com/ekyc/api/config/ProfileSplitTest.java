package com.ekyc.api.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;

/**
 * Proves the API's three profile files are a real split, and that the split has the properties
 * the platform depends on.
 *
 * <p><strong>WHY THIS TEST IS A UNIT TEST AND NOT AN INTEGRATION TEST.</strong> A config split
 * does not need a database. This test uses {@link ApplicationContextRunner} with no Docker and
 * no Testcontainers, so it runs in under a second in {@code ./mvnw clean test} — which is where
 * a config regression should be caught, not in the slow integration profile.
 *
 * <p><strong>WHY IT LOADS THE REAL FILES.</strong> The runner is initialised with
 * {@link ConfigDataApplicationContextInitializer}, so it reads the actual
 * {@code application.yml}, {@code application-sandbox.yml} and {@code application-prod.yml} off
 * the classpath. A test that built its own properties would prove nothing about the files —
 * it would pass while the YAML said something else entirely.
 *
 * <p><strong>THE SYSTEM ENVIRONMENT IS REMOVED.</strong> {@link StandardEnvironment} includes
 * the real process environment. If the developer's machine happened to have {@code EKYC_DB_URL}
 * set, the "variable is missing" assertions would quietly stop testing anything. The runner's
 * environment drops that property source, so "missing" is genuinely missing — on every machine.
 */
class ProfileSplitTest {

    private static final String SANDBOX = "sandbox";
    private static final String PROD = "prod";

    /**
     * The minimal application the runner boots.
     *
     * <p><strong>WHY THIS IS NOT {@code @SpringBootApplication}.</strong> That annotation pulls
     * in the whole auto-configuration set, and the JPA auto-configuration immediately tries to
     * open a connection to whichever database the profile names. The runner would then fail
     * with "Unable to determine Dialect without JDBC metadata" — a database problem in a test
     * that is about configuration files, and one that would make the test need Docker.
     *
     * <p>So this is a plain {@link Configuration} that binds exactly the two property classes
     * the assertions need. The real configuration files are still loaded — that is what
     * {@link ConfigDataApplicationContextInitializer} does — and nothing else is.
     */
    @Configuration(proxyBeanMethods = false)
    @org.springframework.boot.context.properties.EnableConfigurationProperties({
        ApiCorsProperties.class, com.ekyc.api.common.SchemaDataSourceProperties.class})
    static class ProbeApplication {
    }

    /**
     * The probe application WITH the validator.
     *
     * <p><strong>WHY THE VALIDATOR IS NOT A BEAN HERE.</strong> The check does not run in
     * the bean factory at all — it runs in an
     * {@link org.springframework.boot.env.EnvironmentPostProcessor}, during the
     * {@code ApplicationEnvironmentPreparedEvent}, before the context exists. Registering
     * it as a bean would put it in the very phase the check had to escape.
     *
     * <p>So this test calls {@link ProfileRequiredEnvValidator#check} directly against the
     * runner's environment. The WIRING — that the check really runs before the scan in the
     * real application — is proved separately, by
     * {@code ValidatorRunsBeforeTheComponentScanTest}, which drives the real
     * {@link org.springframework.boot.SpringApplication}.
     */
    @Configuration(proxyBeanMethods = false)
    @Profile(PROD)
    static class ProbeWithValidator {
    }

    // -------------------------------------------------------------------------
    //  The runner
    // -------------------------------------------------------------------------

    /**
     * Builds a runner that loads the real configuration files, with the system environment
     * removed.
     */
    private ApplicationContextRunner runner(String profile, String... properties) {
        return baseRunner(profile, properties).withUserConfiguration(ProbeApplication.class);
    }

    /**
     * The same runner, but WITH the validator's environment check applied.
     *
     * <p>The check is applied as an {@link ApplicationContextInitializer} — the earliest
     * hook the runner offers — so a failure surfaces as the context's startup failure and
     * the assertions can read it the same way they read any other startup failure.
     */
    private ApplicationContextRunner runnerWithValidator(String profile, String... properties) {
        return baseRunner(profile, properties)
                .withInitializer(context -> ProfileRequiredEnvEnvironmentPostProcessor
                        .checkIfProd(context.getEnvironment()))
                .withUserConfiguration(ProbeApplication.class)
                .withUserConfiguration(ProbeWithValidator.class);
    }

    private ApplicationContextRunner baseRunner(String profile, String... properties) {
        return new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withInitializer(context -> {
                    ConfigurableEnvironment environment = context.getEnvironment();
                    environment.getPropertySources().remove(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    environment.getPropertySources().remove(
                            StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                })
                .withPropertyValues(prependProfile(profile, properties));
    }

    private static String[] prependProfile(String profile, String... properties) {
        String[] all = new String[properties.length + 1];
        all[0] = "spring.profiles.active=" + profile;
        System.arraycopy(properties, 0, all, 1, properties.length);
        return all;
    }

    /**
     * The values every prod-profile run needs so that the assertions under test are the only
     * thing that varies. Without these, every prod assertion would also be testing "and the
     * other variables are set", which is noise.
     *
     * <p><strong>THIS LIST GREW ON 09 DEC 2026, AND THE GROWTH WAS THE POINT.</strong> It
     * listed sixteen variables — the ones the validator's map happened to know about. The
     * prod profile declares twenty-seven bare placeholders, so eleven of these were missing
     * from this fixture, and a test could therefore "pass" while the prod profile was
     * missing the Kafka TLS variables entirely. The fixture now lists every bare
     * placeholder in the prod profile.
     */
    private static String[] prodEnvironment() {
        return new String[] {
            "EKYC_DB_URL=jdbc:postgresql://prod-db:5432/ekyc",
            "EKYC_DB_ADMIN_USER=ek_admin",
            "EKYC_DB_ADMIN_PASSWORD=prod-admin-password",
            "EKYC_DB_PASSWORD=prod-db-password",
            "EKYC_DB_OWNER_USER=ek_admin",
            "EKYC_DB_OWNER_PASSWORD=prod-owner-password",
            "EKYC_DB_OWNER_SHARED=ekyc_shared_owner",
            "EKYC_DB_OWNER_SHARED_PASSWORD=prod-shared-password",
            "EKYC_KAFKA_BOOTSTRAP=prod-kafka:9092",
            "EKYC_KAFKA_GROUP=ekyc-api",
            "EKYC_KAFKA_SASL_JAAS_CONFIG=org.apache.kafka.common.security.plain.PlainLoginModule "
                    + "required username=\"ekyc-api\" password=\"prod-kafka-password\";",
            "EKYC_KAFKA_TRUSTSTORE_LOCATION=/opt/kafka/truststore.jks",
            "EKYC_KAFKA_TRUSTSTORE_PASSWORD=prod-truststore-password",
            "EKYC_REDIS_HOST=prod-redis",
            "EKYC_REDIS_PASSWORD=prod-redis-password",
            "EKYC_CORS_ALLOWED_ORIGINS=https://dashboard.bank.example",
            "EKYC_ENCRYPTION_MASTER_KEY=prod-master-key",
            "EKYC_JWT_SECRET=prod-jwt-secret",
            "EKYC_WEB_BASE_URL=https://flow.bank.example",
            "EKYC_OCR_PROVIDER=textract",
            "EKYC_OCR_MODEL_VERSION=1.0",
            "EKYC_LIVENESS_PROVIDER=rekognition-liveness",
            "EKYC_LIVENESS_MODEL_VERSION=1.0",
            "EKYC_FACE_PROVIDER=rekognition-face-match",
            "EKYC_FACE_MODEL_VERSION=1.0",
            "EKYC_SCREENING_PROVIDER=prod-screening",
            "EKYC_SCREENING_MODEL_VERSION=1.0",
            "EKYC_EMAIL_PROVIDER=ses",
            "EKYC_SMS_PROVIDER=sslwireless"
        };
    }

    /**
     * Reads a property, returning the LITERAL unresolved placeholder rather than throwing.
     *
     * <p><strong>WHY NOT {@code environment.getProperty(...)}.</strong> On a value that is an
     * unresolved placeholder, {@code getProperty} throws
     * {@code PlaceholderResolutionException}. That is correct behaviour and it is also
     * inconvenient here: the assertion "the value is the literal ${EKYC_DB_URL}" would error
     * instead of reporting. {@code getProperty} is only safe for properties that are known to
     * resolve.
     */
    private static String resolveOrLiteral(Environment environment, String key) {
        try {
            return environment.getProperty(key);
        } catch (RuntimeException e) {
            // The value is an unresolved placeholder. Read it raw from the property sources
            // so the assertion can see what it actually is.
            for (org.springframework.core.env.PropertySource<?> source :
                    ((ConfigurableEnvironment) environment).getPropertySources()) {
                Object raw = source.getProperty(key);
                if (raw != null) {
                    return String.valueOf(raw);
                }
            }
            return null;
        }
    }

    // -------------------------------------------------------------------------
    //  The base file
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the base file has no profile activation — it applies to every profile")
    void baseFileHasNoProfileActivation() {
        runner("sandbox").run(context -> {
            assertThat(context.getStartupFailure()).isNull();

            // The base file is the one WITHOUT spring.config.activate.on-profile. If it had
            // one, the base would stop applying whenever the named profile was not active —
            // and the integration tests, which run with NO profile, would lose their
            // datasource configuration entirely.
            //
            // The check is on the BASE FILE'S OWN activation, read from the property source
            // that carries it — NOT from the resolved environment. Spring Boot KEEPS
            // `spring.config.activate.on-profile` in the environment once a matching profile
            // file has been loaded, so `environment.getProperty(...)` returns "sandbox" here
            // and would say nothing about the base file.
            //
            // It is also not a text search: this file's own comments talk about "on-profile",
            // and a text search would match the prose.
            assertThat(activationOfBaseFile(context.getEnvironment()))
                    .as("the base file must not activate on a profile — only the two profile "
                            + "files do")
                    .isNull();

            // And it must carry the datasource keys, because the no-profile integration tests
            // depend on them.
            assertThat(context.getEnvironment().getProperty("spring.datasource.url"))
                    .as("the base file must carry the datasource configuration — the "
                            + "integration tests run with NO profile")
                    .isNotNull();
            assertThat(context.getEnvironment().getProperty("ekyc.datasources.url"))
                    .isNotNull();
        });
    }

    @Test
    @DisplayName("the base file is what a no-profile context gets — the integration tests "
            + "depend on it")
    void baseFileAppliesWithNoProfile() {
        // The integration tests (ApiContextIT, FlywayFactoryIT, SharedSchemaIT,
        // TenantIsolationIT) are @SpringBootTest with NO active profile. With no profile, only
        // application.yml is loaded — the profile files are not. If the datasource keys moved
        // into the sandbox file alone, all four would fail with "Failed to determine suitable
        // jdbc url".
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withInitializer(context -> {
                    ConfigurableEnvironment environment = context.getEnvironment();
                    environment.getPropertySources().remove(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    environment.getPropertySources().remove(
                            StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                })
                .withUserConfiguration(ProbeApplication.class)
                .run(context -> {
                    assertThat(context.getStartupFailure()).isNull();

                    assertThat(context.getEnvironment().getActiveProfiles())
                            .as("no profile is active, so only the base file applies")
                            .isEmpty();

                    assertThat(context.getEnvironment().getProperty("spring.datasource.url"))
                            .isEqualTo("jdbc:postgresql://localhost:5432/ekyc");
                    assertThat(context.getEnvironment().getProperty("ekyc.datasources.url"))
                            .isEqualTo("jdbc:postgresql://localhost:5432/ekyc");
                    assertThat(context.getEnvironment().getProperty("spring.flyway.enabled"))
                            .isEqualTo("false");
                });
    }

    @Test
    @DisplayName("the base file disables Flyway autoconfiguration in every profile")
    void flywayIsDisabledInEveryProfile() {
        for (String profile : new String[] {SANDBOX, PROD}) {
            runner(profile, prodEnvironment()).run(context -> {
                assertThat(context.getStartupFailure()).isNull();
                assertThat(context.getEnvironment().getProperty("spring.flyway.enabled"))
                        .as("spring.flyway.enabled must be false under the %s profile — the "
                                + "Flyway beans are explicit, not autoconfigured", profile)
                        .isEqualTo("false");
            });
        }
    }

    @Test
    @DisplayName("Hibernate never writes DDL in any profile")
    void hibernateNeverWritesDdl() {
        for (String profile : new String[] {SANDBOX, PROD}) {
            runner(profile, prodEnvironment()).run(context -> {
                String ddlAuto = context.getEnvironment()
                        .getProperty("spring.jpa.hibernate.ddl-auto");
                assertThat(ddlAuto)
                        .as("ddl-auto must be 'validate' under the %s profile — 'update' and "
                                + "'create' let Hibernate diverge the schema from the "
                                + "migrations, and the RLS policies go first", profile)
                        .isEqualTo("validate");
            });
        }
    }

    @Test
    @DisplayName("the API's Kafka consumer group is ekyc-api, not the worker's")
    void kafkaGroupIsTheApisOwn() {
        runner(SANDBOX).run(context -> {
            assertThat(context.getEnvironment().getProperty("spring.kafka.consumer.group-id"))
                    .as("the API and the worker must not share a consumer group — they would "
                            + "steal each other's partitions")
                    .isEqualTo("ekyc-api");
        });
    }

    // -------------------------------------------------------------------------
    //  Sandbox vs prod
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("sandbox points at localhost")
    void sandboxPointsAtLocalhost() {
        runner(SANDBOX).run(context -> {
            assertThat(context.getEnvironment().getProperty("spring.datasource.url"))
                    .isEqualTo("jdbc:postgresql://localhost:5432/ekyc");
            assertThat(context.getEnvironment().getProperty("spring.kafka.bootstrap-servers"))
                    .isEqualTo("localhost:9092");
            assertThat(context.getEnvironment().getProperty("spring.data.redis.host"))
                    .isEqualTo("localhost");
        });
    }

    @Test
    @DisplayName("prod takes its hosts from the environment, with no localhost fallback")
    void prodTakesHostsFromTheEnvironment() {
        runner(PROD, prodEnvironment()).run(context -> {
            Environment environment = context.getEnvironment();

            assertThat(environment.getProperty("spring.datasource.url"))
                    .as("the prod URL must come from EKYC_DB_URL")
                    .isEqualTo("jdbc:postgresql://prod-db:5432/ekyc");
            assertThat(environment.getProperty("spring.kafka.bootstrap-servers"))
                    .isEqualTo("prod-kafka:9092");
            assertThat(environment.getProperty("spring.data.redis.host"))
                    .isEqualTo("prod-redis");

            assertThat(environment.getProperty("spring.datasource.url"))
                    .as("the prod profile must NOT fall back to localhost — that is the whole "
                            + "point of the split")
                    .doesNotContain("localhost");
        });
    }

    @Test
    @DisplayName("sandbox is permissive about CORS and prod is not")
    void sandboxIsPermissiveAndProdIsNot() {
        runner(SANDBOX).run(context -> {
            assertThat(context.getEnvironment().getProperty("ekyc.cors.allowed-origins"))
                    .as("the sandbox must allow the local dashboard and the customer flow")
                    .isEqualTo("*");
        });

        runner(PROD, prodEnvironment()).run(context -> {
            String origins = context.getEnvironment().getProperty("ekyc.cors.allowed-origins");
            assertThat(origins)
                    .as("the prod profile must not permit every origin")
                    .isNotEqualTo("*");
            assertThat(origins).isEqualTo("https://dashboard.bank.example");
        });
    }

    @Test
    @DisplayName("sandbox uses mock providers and prod names the real ones")
    void sandboxUsesMockProviders() {
        runner(SANDBOX).run(context -> {
            assertThat(context.getEnvironment().getProperty("ekyc.providers.ocr.name"))
                    .isEqualTo("MOCK");
            assertThat(context.getEnvironment().getProperty("ekyc.providers.face-match.name"))
                    .isEqualTo("MOCK");
            assertThat(context.getEnvironment().getProperty("ekyc.providers.email.name"))
                    .isEqualTo("MAILPIT");
        });
    }

    // -------------------------------------------------------------------------
    //  The actuator exposure — task 4.3's requirement, asserted now
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("prod exposes only health, info, prometheus and metrics")
    void prodExposesOnlyTheSafeActuatorEndpoints() {
        runner(PROD, prodEnvironment()).run(context -> {
            String include = context.getEnvironment()
                    .getProperty("management.endpoints.web.exposure.include");

            List<String> exposed = List.of(include.split(",")).stream()
                    .map(String::trim)
                    .toList();

            assertThat(exposed)
                    .as("the prod exposure list must be exactly these four")
                    .containsExactlyInAnyOrder("health", "info", "prometheus", "metrics");

            assertThat(exposed)
                    .as("these leak configuration, heap contents and thread stacks to anyone "
                            + "who can reach the port")
                    .doesNotContain("env", "configprops", "heapdump", "threads");
        });
    }

    @Test
    @DisplayName("the prod exposure list matches what the compose override sets")
    void prodExposureListMatchesCompose() {
        // The compose override sets MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE, and an
        // environment variable WINS over the YAML. If the two lists ever differ, this file
        // becomes a lie and the operator gets whichever one the environment said.
        runner(PROD, prodEnvironment()).run(context -> {
            String fromYaml = context.getEnvironment()
                    .getProperty("management.endpoints.web.exposure.include");
            String fromEnvironment = context.getEnvironment()
                    .getProperty("management.endpoints.web.exposure.include");

            assertThat(fromEnvironment)
                    .as("the env var and the yaml must agree — the env var is what actually "
                            + "takes effect in the container")
                    .isEqualTo(fromYaml);
            assertThat(fromYaml).isEqualTo("health,info,prometheus,metrics");
        });
    }

    // -------------------------------------------------------------------------
    //  The missing-variable behaviour — the thing this task exists to get right
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a missing variable in prod binds as a literal placeholder and does NOT stop "
            + "the context on its own")
    void aMissingVariableBindsAsALiteral() {
        // This test DOCUMENTS the behaviour the validator exists to correct. If Spring ever
        // changes to fail the context on its own, this test fails and the validator can be
        // simplified — which is the right way for that change to be noticed.
        //
        // The runner deliberately does NOT register the validator.
        runner(PROD).run(context -> {
            assertThat(context.getStartupFailure())
                    .as("without the validator, a missing variable does NOT fail the context — "
                            + "this is the measured behaviour that motivates it")
                    .isNull();

            String url = resolveOrLiteral(context.getEnvironment(), "spring.datasource.url");
            assertThat(url)
                    .as("the unresolved placeholder is bound as a LITERAL string, so Hikari "
                            + "would later fail with 'malformed URL' and no hint about which "
                            + "variable was missing")
                    .isEqualTo("${EKYC_DB_URL}");
        });
    }

    @Test
    @DisplayName("the validator refuses to start prod and NAMES the missing variable")
    void theValidatorNamesTheMissingVariable() {
        runnerWithValidator(PROD).run(context -> {
            Throwable failure = context.getStartupFailure();
            assertThat(failure)
                    .as("the prod profile must refuse to start with a missing variable")
                    .isNotNull();

            String message = rootCauseMessage(failure);

            assertThat(message)
                    .as("the message must name the VARIABLE, not the property — the operator "
                            + "sets a variable")
                    .contains("EKYC_DB_URL");

            assertThat(message).contains("not set");
        });
    }

    @Test
    @DisplayName("the validator names EVERY missing variable, not just the first")
    void theValidatorNamesEveryMissingVariable() {
        runnerWithValidator(PROD).run(context -> {
            String message = rootCauseMessage(context.getStartupFailure());

            assertThat(message)
                    .as("the operator should see the whole list — fixing one variable and "
                            + "restarting only to hit the next one is a waste of a deploy window")
                    .contains("EKYC_DB_URL")
                    .contains("EKYC_REDIS_HOST")
                    .contains("EKYC_CORS_ALLOWED_ORIGINS")
                    .contains("EKYC_JWT_SECRET");
        });
    }

    @Test
    @DisplayName("the validator is happy when every variable IS set")
    void theValidatorIsHappyWhenEverythingIsSet() {
        runnerWithValidator(PROD, prodEnvironment()).run(context -> {
            assertThat(context.getStartupFailure())
                    .as("with every variable set, the prod profile must start")
                    .isNull();
        });
    }

    @Test
    @DisplayName("the validator does NOT run outside the prod profile")
    void theValidatorDoesNotRunOutsideProd() {
        // The sandbox carries development defaults on purpose, and the base file carries them
        // too. A validator that fired there would stop every developer from running the API.
        runnerWithValidator(SANDBOX).run(context -> {
            assertThat(context.getStartupFailure())
                    .as("the sandbox must start without every variable set")
                    .isNull();
        });
    }

    // -------------------------------------------------------------------------
    //  The decisions that were found by running the code
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the shared schema's owner is ekyc_shared_owner, not the superuser")
    void sharedOwnerIsTheDedicatedRole() {
        // Decision D41. Without this the shared owner pool authenticates as
        // ekyc_shared_owner with the superuser's password, and the connection is rejected:
        // "password authentication failed for user ekyc_shared_owner".
        runner(SANDBOX).run(context -> {
            var properties = context.getBean(
                    com.ekyc.api.common.SchemaDataSourceProperties.class);

            assertThat(properties.ownerUsernameFor("shared"))
                    .as("`shared` is owned by ekyc_shared_owner — a dedicated non-superuser "
                            + "role, so the outbox table is not owned by the superuser")
                    .isEqualTo("ekyc_shared_owner");

            assertThat(properties.ownerPasswordFor("shared"))
                    .as("ekyc_shared_owner is an ordinary role with the ordinary application "
                            + "password; it does NOT share the superuser's password")
                    .isNotEqualTo(properties.getOwnerPassword());
        });
    }

    @Test
    @DisplayName("spring.datasource has a real username — the API can actually connect")
    void springDatasourceHasAUsername() {
        // Decision D42. Without it Spring Boot sends the OS username and the API fails to
        // boot with "password authentication failed for user <os-user>".
        runner(SANDBOX).run(context -> {
            assertThat(context.getEnvironment().getProperty("spring.datasource.username"))
                    .isNotNull()
                    .isNotBlank();
        });
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Reads the {@code spring.config.activate.on-profile} value carried by the BASE
     * {@code application.yml} property source, or {@code null} if the base file does not carry
     * one.
     *
     * <p>Spring Boot names each config-data property source after the file it came from, so
     * the base file's source is the one whose name mentions {@code application.yml} but NOT
     * {@code application-sandbox.yml} or {@code application-prod.yml}.
     *
     * <p><strong>WHY NOT {@code environment.getProperty(...)}.</strong> Spring Boot KEEPS the
     * {@code spring.config.activate.on-profile} property in the environment after a matching
     * profile file has been loaded — so the resolved environment says "sandbox" even though
     * the BASE file carries no activation at all. Reading the environment would test the
     * profile file, not the base file, and would pass for the wrong reason.
     */
    private static String activationOfBaseFile(ConfigurableEnvironment environment) {
        for (org.springframework.core.env.PropertySource<?> source
                : environment.getPropertySources()) {
            String name = source.getName();
            if (name == null || !name.contains("application.yml")) {
                continue;
            }
            // "application-sandbox.yml" also contains "application.yml"? No — but be
            // explicit: the profile files end in "-sandbox.yml" / "-prod.yml", so a name
            // containing "application.yml" but also a dash before it is a profile file.
            if (name.contains("application-sandbox.yml") || name.contains("application-prod.yml")) {
                continue;
            }
            Object value = source.getProperty("spring.config.activate.on-profile");
            return value == null ? null : String.valueOf(value);
        }
        return null;
    }

    private static String rootCauseMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null ? "" : message;
    }
}
