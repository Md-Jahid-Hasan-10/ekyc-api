package com.ekyc.api.config;

import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Runs the prod environment check BEFORE the application context exists.
 *
 * <p><strong>WHY THIS CLASS EXISTS — A FAILURE MEASURED BY RUNNING THE JAR.</strong>
 *
 * <p>The API's prod profile declares its hosts as bare placeholders:
 *
 * <pre>{@code
 * url: ${EKYC_DB_URL}
 * }</pre>
 *
 * <p>The validator exists to turn "that variable is not set" into a message the operator
 * can act on. It was not producing that message in the real application. It produced:
 *
 * <pre>{@code
 * Caused by: org.springframework.util.PlaceholderResolutionException:
 *   Could not resolve placeholder 'EKYC_KAFKA_BOOTSTRAP' in value "${EKYC_KAFKA_BOOTSTRAP}"
 * }</pre>
 *
 * <p>— the exact failure it exists to replace, thrown by the framework before the validator
 * ever ran.
 *
 * <p><strong>WHY THE ORDINARY REGISTRATION COULD NOT WIN.</strong> The validator was a
 * {@code @Component} implementing {@code BeanFactoryPostProcessor}. Two facts about the
 * container's lifecycle make that registration hopeless:
 *
 * <ol>
 *   <li>The component scan is performed by the {@code ConfigurationClassPostProcessor},
 *       which is itself a {@code BeanFactoryPostProcessor} — and it runs BEFORE every
 *       ordinary post-processor. So a component-scanned validator is registered during the
 *       scan and therefore runs after it.</li>
 *   <li>Worse, the API's {@code KafkaHealthIndicator} carries
 *       {@code @ConditionalOnProperty(prefix = "spring.kafka", name = "bootstrap-servers")}.
 *       That condition is evaluated DURING the scan, and under the prod profile the
 *       property is the bare placeholder {@code ${EKYC_KAFKA_BOOTSTRAP}}. Resolving it
 *       throws — inside the scan, before the validator's own post-processor phase begins.</li>
 * </ol>
 *
 * <p><strong>WHY AN {@code EnvironmentPostProcessor} WINS.</strong> Spring Boot runs the
 * {@code EnvironmentPostProcessor}s during the
 * {@code ApplicationEnvironmentPreparedEvent} — which fires BEFORE the application context
 * is created. There is no context yet, so there is no scan yet, so there is no condition to
 * evaluate yet. The check happens first, unconditionally.
 *
 * <p>Measured: at that point in the boot sequence the prod profile's YAML has already been
 * loaded — the raw value of {@code spring.kafka.bootstrap-servers} reads
 * {@code ${EKYC_KAFKA_BOOTSTRAP}} and the active profile is already {@code prod}. So the
 * check sees everything it needs.
 *
 * <p><strong>WHY {@code spring.factories} AND NOT A COMPONENT SCAN.</strong> The
 * {@code spring.factories} file is read before anything else in the boot sequence. A
 * post-processor registered there cannot be defeated by the scan, because the scan has not
 * happened yet. This is Boot's own supported extension point for exactly this kind of
 * early check.
 *
 * <p><strong>WHY IT ONLY ACTS UNDER {@code prod}.</strong> The sandbox profile carries
 * development defaults on purpose, and the base file carries them too — that is where local
 * work happens. A validator that fired in the sandbox would stop every developer from
 * running the API.
 */
public class ProfileRequiredEnvEnvironmentPostProcessor implements EnvironmentPostProcessor {

    /** The profile whose environment must be complete for the API to start. */
    private static final String PROD = "prod";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment,
                                       SpringApplication application) {
        checkIfProd(environment);
    }

    /**
     * Applies the check, but only under the prod profile.
     *
     * <p><strong>WHY THE PROFILE GUARD IS HERE AND NOT IN
     * {@link ProfileRequiredEnvValidator#check}.</strong> The check itself is the thing
     * under test — the drift guard in {@code ProfileRequiredEnvValidatorTest} drives it
     * against an environment where nothing is set, and it must be able to do that without
     * the profile guard swallowing the result. So the guard lives at the CALL SITE, and
     * every caller goes through this method.
     *
     * @param environment the environment to check
     * @throws IllegalStateException naming every missing variable, under the prod profile
     */
    public static void checkIfProd(ConfigurableEnvironment environment) {
        if (!isProdActive(environment)) {
            return;
        }

        ProfileRequiredEnvValidator.check(environment);
    }

    /**
     * Whether the prod profile is active.
     *
     * <p><strong>WHY NOT {@code environment.getProperty("spring.profiles.active")}.</strong>
     * That reads the RAW property, which is only one of the ways a profile can be
     * activated — {@code SPRING_PROFILES_ACTIVE} as an environment variable, a
     * {@code spring.profiles.active} system property, and a profile-specific config file
     * all set it in different ways. {@link ConfigurableEnvironment#getActiveProfiles()}
     * is the resolved answer, and it is what the container itself will act on.
     *
     * @param environment the environment to inspect
     * @return true when the prod profile is active
     */
    private static boolean isProdActive(ConfigurableEnvironment environment) {
        return Arrays.asList(environment.getActiveProfiles()).contains(PROD);
    }
}
