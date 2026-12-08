package com.ekyc.api.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Proves the prod environment check runs BEFORE the component scan, so the operator sees a
 * message naming the VARIABLE rather than a {@code PlaceholderResolutionException} naming a
 * PROPERTY.
 *
 * <p><strong>WHY THIS TEST EXISTS — A FAILURE MEASURED BY RUNNING THE PACKAGED JAR.</strong>
 *
 * <p>Under the prod profile, {@code spring.kafka.bootstrap-servers} is the bare placeholder
 * {@code ${EKYC_KAFKA_BOOTSTRAP}}. The API's {@code KafkaHealthIndicator} carries
 * {@code @ConditionalOnProperty(prefix = "spring.kafka", name = "bootstrap-servers")}, and
 * that condition is evaluated during the COMPONENT SCAN.
 *
 * <p>The component scan is performed by the {@code ConfigurationClassPostProcessor}, which
 * is itself a {@code BeanFactoryPostProcessor} — so it runs BEFORE every ordinary
 * post-processor. An ordinary post-processor therefore cannot beat it: the scan evaluated
 * the condition, the condition tried to resolve the placeholder, and it threw.
 *
 * <p>Measured by running the packaged jar under the prod profile with nothing set, the
 * actual failure was:
 *
 * <pre>{@code
 * Caused by: org.springframework.util.PlaceholderResolutionException:
 *   Could not resolve placeholder 'EKYC_KAFKA_BOOTSTRAP' in value "${EKYC_KAFKA_BOOTSTRAP}"
 * }</pre>
 *
 * <p>That is the EXACT failure the validator exists to replace — and it was winning.
 *
 * <p><strong>WHY THIS TEST DRIVES {@link SpringApplication} AND NOT
 * {@code ApplicationContextRunner}.</strong> The check runs in an
 * {@link org.springframework.boot.env.EnvironmentPostProcessor}, during the
 * {@code ApplicationEnvironmentPreparedEvent} — which fires BEFORE the application context
 * is created. The {@code ApplicationContextRunner} creates a context directly and never
 * fires that event, so it CANNOT exercise this path. A test that used it would pass while
 * the real application was broken, which is the exact failure this test exists to catch.
 *
 * <p>So this test runs the real {@link SpringApplication}, with the real
 * {@code META-INF/spring.factories} registration, against the real prod profile.
 */
class ValidatorRunsBeforeTheComponentScanTest {

    @Test
    @DisplayName("the prod profile fails with the validator's message, not a placeholder "
            + "resolution failure")
    void theValidatorsMessageWinsOverTheComponentScan() {
        List<String> messages = new ArrayList<>();

        SpringApplication application = new SpringApplication(com.ekyc.api.EkycApiApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setDefaultProperties(java.util.Map.of(
                "spring.profiles.active", "prod",
                // The API's own auto-configuration would try to open a database connection.
                // The check must fail long before that, and it does — but the run is kept
                // cheap so the test cannot be slow for an unrelated reason.
                "spring.autoconfigure.exclude",
                "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration,"
                        + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration"));

        try (ConfigurableApplicationContext ignored = application.run()) {
            // If the context starts, the check did not fire. The assertion below reports
            // that clearly.
            messages.add("the application started under the prod profile with no variables set");
        } catch (Throwable failure) {
            messages.add(rootCauseMessage(failure));
        }

        String message = String.join("\n", messages);

        assertThat(message)
                .as("the operator must be told WHICH VARIABLE to set — the whole point of the "
                        + "check is that it names the variable rather than the property")
                .contains("Cannot start under the prod profile")
                .contains("EKYC_KAFKA_BOOTSTRAP");

        assertThat(message)
                .as("a PlaceholderResolutionException names a PROPERTY and tells the operator "
                        + "nothing they can act on — the validator's message must replace it, "
                        + "not accompany it")
                .doesNotContain("PlaceholderResolutionException")
                .doesNotContain("Could not resolve placeholder");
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
