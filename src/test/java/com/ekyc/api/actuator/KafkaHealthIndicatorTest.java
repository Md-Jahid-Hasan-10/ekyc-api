package com.ekyc.api.actuator;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;

/**
 * Proves the custom Kafka health indicator tells the truth.
 *
 * <p><strong>WHY THIS IS A UNIT TEST.</strong> The indicator takes a bootstrap address and
 * asks a broker. There is exactly one interesting behaviour to prove — <em>it reports DOWN
 * when the broker is unreachable</em> — and proving it needs nothing but an address nothing
 * is listening on. A broker would be a Testcontainers Kafka, and the test would be slower
 * and prove less.
 *
 * <p><strong>THE ASSERTION THAT MATTERS.</strong> The indicator must NOT report UP when the
 * broker cannot be reached. This is the whole reason the class exists: Spring Boot has no
 * Kafka health indicator at all, so if this one silently reported UP, the readiness group
 * would include a Kafka indicator that never fails and the probe would be decorative.
 *
 * <p>The other half — that it reports UP against a real broker — is proven by the live
 * container run, not here. A unit test cannot prove the positive case without a broker.
 */
class KafkaHealthIndicatorTest {

    @Test
    @DisplayName("reports DOWN when the broker is unreachable")
    void reportsDownWhenTheBrokerIsUnreachable() {
        KafkaHealthIndicator indicator = new KafkaHealthIndicator(unreachableAddress());

        Health health = indicator.health();

        assertThat(health.getStatus())
                .as("an unreachable broker must report DOWN — a Kafka indicator that cannot "
                        + "fail makes the readiness probe decorative")
                .isEqualTo(Status.DOWN);
    }

    @Test
    @DisplayName("reports DOWN when no bootstrap address is configured")
    void reportsDownWhenNoBootstrapAddressIsConfigured() {
        KafkaHealthIndicator indicator = new KafkaHealthIndicator("   ");

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("reason",
                "spring.kafka.bootstrap-servers is not configured");
    }

    /**
     * An address nothing is listening on.
     *
     * <p>The port is taken by binding and releasing a socket, so it is a port that was
     * free a moment ago — the most likely to still be free when the indicator dials it.
     */
    private static String unreachableAddress() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return "localhost:" + socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("could not find an unreachable port", e);
        }
    }
}
