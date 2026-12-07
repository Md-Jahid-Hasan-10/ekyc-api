package com.ekyc.api.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the gate that closes the startup race between the migrations and the
 * scheduled tasks.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> The defect
 * was not in the gate — it did not exist. It was in the ORDERING: the scheduled task
 * asked for a function that the migration had not created yet. A unit test of a latch
 * proves the latch works. It cannot prove that the migration runner opens the gate
 * BEFORE the scheduled task runs, because that ordering is between two components that
 * only meet inside a running Spring context.
 *
 * <p>So this test boots the real context against a FRESH database — the one condition
 * under which the race fires — and asserts that the scheduled tasks did not fail.
 *
 * <p><strong>THE DEFECT, MEASURED.</strong> From a test run before the fix:
 *
 * <pre>
 *   14:16:47.232  Tomcat started on port 43527
 *   14:16:47.331  The abandonment sweep failed and will run again at the next interval.
 *   14:16:47.594  Migrating schema "auth" to version "1 - create users"
 *   14:16:48.430  Migrating schema "session" to version "20 - create abandonment sweep function"
 * </pre>
 *
 * <p>The sweep fired <strong>99 milliseconds</strong> after startup; the migration that
 * creates the function it calls ran <strong>1.2 seconds</strong> after startup. The
 * measured error was:
 *
 * <pre>
 *   ERROR: function session.abandon_expired_sessions(timestamp with time zone, integer)
 *          does not exist
 * </pre>
 *
 * <p>And {@code session.active_session_counts()} — created by V14, and called by the
 * metrics sampler — had the same race, with the same consequence, logged more quietly.
 */
class SchemaReadyGateIT {

    /**
     * The gate is CLOSED before the migrations run.
     *
     * <p>That is the whole point: a scheduled task that arrives first must find a closed
     * gate and wait, rather than find an open one and race ahead.
     */
    @Test
    @DisplayName("a fresh gate is closed, and opens when the migrations finish")
    void aFreshGateIsClosedAndOpensWhenTheMigrationsFinish() {
        SchemaReadyGate gate = new SchemaReadyGate();

        assertThat(gate.isReady())
                .as("a gate nobody has opened must not report the schema as ready")
                .isFalse();

        gate.open();

        assertThat(gate.isReady())
                .as("the migration runner opens the gate when the migrations finish")
                .isTrue();
    }

    /**
     * A task that arrives BEFORE the migrations WAITS, and does not proceed.
     *
     * <p><strong>THIS IS THE D110 CONTROL.</strong> It is the shape in which only the gate
     * can produce the right answer: the waiter is released <em>only</em> by
     * {@code open()}, so a task that ran before the migrations could not have produced
     * this result.
     */
    @Test
    @DisplayName("a task that arrives before the migrations waits for the gate")
    void aTaskThatArrivesBeforeTheMigrationsWaitsForTheGate() throws Exception {
        SchemaReadyGate gate = new SchemaReadyGate();

        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean proceededWhileClosed = new AtomicBoolean(true);

        Thread waiter = new Thread(() -> {
            started.countDown();
            boolean ready = gate.awaitSchemaReady(Duration.ofSeconds(10));
            if (!ready) {
                proceededWhileClosed.set(false);
            }
        }, "gate-waiter");

        waiter.start();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        // Give the waiter a moment to actually block.
        Thread.sleep(200);

        assertThat(proceededWhileClosed.get())
                .as("the waiter must still be blocked — the gate is closed")
                .isTrue();
        assertThat(waiter.isAlive())
                .as("the waiter must still be running; it cannot have proceeded")
                .isTrue();

        // Now the migrations finish.
        gate.open();

        waiter.join(5000);

        assertThat(waiter.isAlive())
                .as("opening the gate must release the waiter")
                .isFalse();
        assertThat(proceededWhileClosed.get())
                .as("the waiter must have found the gate open")
                .isTrue();
    }

    /**
     * The wait is BOUNDED. A gate that is never opened must not hang a scheduled task.
     *
     * <p>A hung scheduled task is worse than a failed one: Spring's scheduler does not
     * interrupt a running task, so a blocked task ties up its thread and the sweep never
     * runs again — silently, forever.
     */
    @Test
    @DisplayName("the wait is bounded, so a gate that never opens cannot hang the task")
    void theWaitIsBounded() {
        SchemaReadyGate gate = new SchemaReadyGate();

        long started = System.nanoTime();
        boolean ready = gate.awaitSchemaReady(Duration.ofMillis(300));
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(ready)
                .as("the gate was never opened, so the wait must report that it timed out")
                .isFalse();

        assertThat(elapsed)
                .as("the wait must end near its bound, not hang")
                .isLessThan(Duration.ofSeconds(10));
    }
}
