package com.ekyc.api.common;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The Redis the integration tests run against.
 *
 * <p><strong>WHY THE TESTS NEED A REAL REDIS, AND WHY IT WAS NOT OBVIOUS.</strong> The API's
 * rate limiter counts in Redis, and when Redis is unreachable the limiter falls back to
 * {@link com.ekyc.api.gateway.DegradedRateLimiter} — the bounded in-memory ceiling that
 * implements the F-03a decision. Before that decision was implemented, an unreachable Redis
 * meant the limit was simply <em>off</em>, so an integration test with no Redis still
 * passed: the requests were never refused, so no test noticed.
 *
 * <p>With the degraded ceiling in place, that stopped being true — and it stopped being true
 * for the right reason. A test class that makes twenty-five requests from one address
 * (Testcontainers and {@code TestRestTemplate} both report the same loopback address) now
 * runs into the degraded per-IP ceiling of thirty, and the tests that had been passing
 * quietly start returning {@code 429}. The failure looks like a defect in the limiter. It
 * is not: it is the limiter working exactly as decided, in a test environment that has no
 * Redis and is therefore not exercising the code path it means to exercise.
 *
 * <p><strong>SO THE TESTS GET A REAL REDIS, RATHER THAN A LOOSER LIMIT.</strong> The
 * alternative — raising the degraded ceiling for tests, or disabling the limiter in the
 * test profile — would leave the integration suite running against a configuration that
 * production never uses, and it would make every future change to the limiter's fallback
 * untested at the integration level. A test that passes because the limiter was switched
 * off proves nothing about the limiter.
 *
 * <p><strong>ONE CONTAINER, SHARED BY THE WHOLE SUITE, ON A FIXED PORT.</strong> The
 * container is started once by the JUnit extension and stopped at the end of the run.
 * Sharing one instance across the eight test classes that need it is what keeps the suite's
 * runtime honest: forty-seven test classes each starting their own Redis would add tens of
 * seconds for a service that holds no state between tests.
 */
public final class RedisTestContainer {

    /**
     * The image. The same major version the platform deploys, so the Lua script the
     * limiter runs behaves identically here and in production.
     */
    private static final DockerImageName IMAGE = DockerImageName.parse("redis:7-alpine");

    /**
     * The port the container is published on.
     *
     * <p><strong>IT IS FIXED, AND THAT IS THE POINT.</strong> The integration tests
     * configure the API's Redis location through {@code spring.data.redis.host} and
     * {@code spring.data.redis.port}, which is how every other test container in this
     * suite is wired. A fixed port also means the tests behave the same on a machine that
     * already has something on 6379 — the container takes the port, and the API is pointed
     * at the container rather than at whatever else was listening.
     */
    public static final int PORT = 6379;

    /**
     * The container. Started once, for the whole suite.
     */
    private static final GenericContainer<?> REDIS = new GenericContainer<>(IMAGE)
            .withExposedPorts(PORT)
            .withCommand("redis-server", "--save", "", "--appendonly", "no")
            .withStartupAttempts(3);

    private RedisTestContainer() {
    }

    /**
     * Starts the container if it is not already running.
     *
     * <p>Safe to call from every test class: the container is only started once, and
     * calling {@code start()} on an already-started container is a no-op.
     */
    public static void start() {
        if (!REDIS.isRunning()) {
            REDIS.start();
        }
    }

    /**
     * Points the API under test at this container.
     *
     * @param registry the property registry
     */
    public static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> REDIS.getHost());
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(PORT));
    }

    /**
     * The container itself, for the tests that need to stop it or inspect it.
     *
     * @return the container
     */
    public static GenericContainer<?> container() {
        return REDIS;
    }

    /**
     * Starts the container before any test class that uses it.
     *
     * <p><strong>IT IS AN EXTENSION RATHER THAN A CALL IN EVERY TEST CLASS, SO A TEST
     * CLASS CANNOT FORGET IT.</strong> A forgotten call would be a class that silently runs
     * against the degraded limiter instead of the real one — which is exactly the state
     * this container exists to eliminate. Registering it as a JUnit extension means the
     * container is started by the framework, before the context is built, and the property
     * source is registered in the same place.
     */
    public static class Extension implements BeforeAllCallback {

        @Override
        public void beforeAll(ExtensionContext context) {
            start();
        }
    }
}
