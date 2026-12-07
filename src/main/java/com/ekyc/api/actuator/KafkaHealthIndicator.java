package com.ekyc.api.actuator;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ListTopicsOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.AbstractHealthIndicator;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.autoconfigure.health.ConditionalOnEnabledHealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Reports whether the API can reach Kafka.
 *
 * <p><strong>WHY THIS IS A CUSTOM INDICATOR AND NOT A CONFIGURED ONE.</strong> Spring Boot
 * autoconfigures a Redis health indicator and a database one, and it autoconfigures Kafka
 * <em>metrics</em> — but it has <strong>no Kafka health indicator at all</strong>. The
 * actuator-autoconfigure jar contains {@code KafkaMetricsAutoConfiguration} and nothing
 * corresponding for health; the Redis equivalent,
 * {@code RedisHealthContributorAutoConfiguration}, exists and has no Kafka peer.
 *
 * <p>So the readiness group cannot include {@code kafka} without this class. The task
 * requires the service to report NOT_READY when it cannot reach Kafka, and an indicator that
 * does not exist cannot report anything.
 *
 * <p><strong>WHY THE INDICATOR TALKS TO THE BROKER AND NOT TO THE PRODUCER.</strong> A
 * {@code KafkaTemplate} that has never sent a message has never connected. Checking the
 * producer would report UP for a service that has been unable to publish since it started —
 * which is precisely the failure the readiness probe exists to catch. The Admin client asks
 * the broker for its topic list, which requires a live connection to a live broker.
 *
 * <p><strong>WHY IT MATTERS FOR THE API SPECIFICALLY.</strong> The API writes to the
 * {@code shared.outbox} table and a publisher (task 5.5) ships it to Kafka. If Kafka is
 * unreachable, the outbox keeps growing and nothing is delivered. The API still serves
 * requests, so a liveness probe would say UP — correctly, since restarting would not help.
 * But it should not receive NEW traffic, because every request that needs to notify a
 * downstream system will fail. That is exactly the liveness/readiness distinction.
 *
 * <p><strong>WHY IT CARRIES A {@code management.health.kafka.enabled} SWITCH.</strong>
 * Boot has no Kafka health indicator of its own, so this class has to follow Boot's
 * convention for the contributors Boot DOES provide: every one of them is gated by
 * {@code management.health.<name>.enabled}. Without that convention, an environment with no
 * broker — the integration test's environment, and a developer's laptop — registers a
 * DOWN Kafka indicator that is reported by EVERY health endpoint, including the root one.
 *
 * <p><strong>AND THE ROOT ENDPOINT IS THE REASON THIS MATTERS MORE THAN IT LOOKS.</strong>
 * The root {@code /actuator/health} is served by the actuator's PRIMARY group, and the
 * primary group's membership is hard-coded to include every registered contributor — it is
 * NOT the {@code default} named group, and no property narrows it. So a contributor that
 * is registered but DOWN makes the ROOT endpoint answer 503, and the root endpoint is the
 * one a load balancer or an uptime monitor reads. The switch is therefore the only way to
 * have an environment without a broker report honestly rather than permanently 503.
 */
@Component
@ConditionalOnProperty(prefix = "spring.kafka", name = "bootstrap-servers")
@ConditionalOnEnabledHealthIndicator("kafka")
public class KafkaHealthIndicator extends AbstractHealthIndicator {

    /**
     * How long to wait for the broker before declaring it unreachable.
     *
     * <p><strong>WHY 5 SECONDS.</strong> The readiness probe's timeout and this value have
     * to be the same order of magnitude. A probe with a 10-second timeout that waits 30
     * seconds inside the health check has already lost the race — the orchestrator gives up
     * and marks the pod unready on a timeout, and the real answer never arrives. Five
     * seconds leaves room inside a typical 10-second probe timeout for the response to be
     * built and sent.
     */
    private static final Duration BROKER_TIMEOUT = Duration.ofSeconds(5);

    private final String bootstrapServers;

    public KafkaHealthIndicator(
            @Value("${spring.kafka.bootstrap-servers}") String bootstrapServers) {
        this.bootstrapServers = bootstrapServers;
    }

    @Override
    protected void doHealthCheck(Health.Builder builder) {
        if (bootstrapServers == null || bootstrapServers.isBlank()) {
            builder.down().withDetail("reason", "spring.kafka.bootstrap-servers is not configured");
            return;
        }

        Map<String, Object> adminConfig = Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, (int) BROKER_TIMEOUT.toMillis(),
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, (int) BROKER_TIMEOUT.toMillis());

        try (Admin admin = Admin.create(adminConfig)) {
            // The topic list requires a live broker AND a completed metadata fetch. It is
            // the cheapest call that proves both.
            int topicCount = admin.listTopics(new ListTopicsOptions().listInternal(true))
                    .names()
                    .get(BROKER_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                    .size();

            builder.up()
                    .withDetail("bootstrapServers", bootstrapServers)
                    .withDetail("topicCount", topicCount);
        } catch (InterruptedException e) {
            // Restore the interrupt flag. Swallowing it makes the thread look idle to the
            // container, and a shutdown that cannot interrupt is a shutdown that hangs.
            Thread.currentThread().interrupt();
            builder.down(e).withDetail("reason", "interrupted while contacting the Kafka broker");
        } catch (Exception e) {
            builder.down(e).withDetail("bootstrapServers", bootstrapServers);
        }
    }
}
