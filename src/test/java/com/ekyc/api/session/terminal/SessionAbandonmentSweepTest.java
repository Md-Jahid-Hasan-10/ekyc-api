package com.ekyc.api.session.terminal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.ekyc.api.common.SchemaReadyGate;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves that the sweep does not touch the database before the migrations have run.
 *
 * <p><strong>WHY THIS TEST IS SEPARATE FROM {@code SchemaReadyRaceIT}.strong> The race
 * test observes the sweep's real effect against a fresh database — but a second pass
 * succeeds regardless of the gate, so removing the gate's wait leaves it GREEN. That is
 * the D140 failure: the test could not tell the gate from the interval.
 *
 * <p>So this test observes the thing that only the gate can produce: <strong>the sweep
 * does not call the service at all while the gate is closed</strong>. With the gate's
 * wait removed, the sweep calls the service immediately — and this test goes RED. The
 * two tests together cover both: the effect (integration) and the ordering (unit).
 *
 * <p><strong>AND IT ASSERTS ON {@code abandonExpiredSessionsAndPublish}, NOT ON
 * {@code abandonExpiredSessions}.</strong> The sweep now calls the publishing variant,
 * because the count-returning one cannot say WHICH session was abandoned and the
 * {@code session.abandoned} event needs to say exactly that. Asserting on the old
 * method would let the sweep call something else entirely and still pass.
 */
class SessionAbandonmentSweepTest {

    /**
     * With the gate CLOSED, the sweep WAITS, and calls the service only once the gate
     * opens.
     *
     * <p><strong>THIS IS THE D110 CONTROL.</strong> The gate is closed, so the sweep must
     * block on it. The service mock records whether it was called — and with the gate's
     * wait removed, the call happens IMMEDIATELY, before the gate opens. The assertion
     * below therefore fails on a broken system and passes on a fixed one, and it is the
     * only assertion in the file that can distinguish them.
     *
     * <p>And the shape is chosen so that only ONE mechanism can produce it: the service
     * call must happen AFTER the gate opens, not merely eventually. A test that only
     * asserted "the service was called" would pass on a broken system too, because the
     * bounded wait eventually lets it through.
     */
    @Test
    @DisplayName("a closed gate holds the sweep back until the migrations finish")
    void aClosedGateHoldsTheSweepBackUntilTheMigrationsFinish() throws Exception {
        SessionTerminalStatusService service = mock(SessionTerminalStatusService.class);
        SchemaReadyGate gate = new SchemaReadyGate();

        SessionAbandonmentSweep sweep = new SessionAbandonmentSweep(service, gate);

        CountDownLatch sweeping = new CountDownLatch(1);
        Thread pass = new Thread(() -> {
            sweep.sweep();
            sweeping.countDown();
        }, "sweep-under-test");

        pass.start();

        // The sweep must be blocked on the closed gate.
        Thread.sleep(500);

        verify(service, never())
                .abandonExpiredSessionsAndPublish(any(Instant.class), anyInt());

        assertThat(sweeping.getCount())
                .as("the sweep must still be waiting for the gate — a gate that is closed "
                        + "means the migrations have not finished")
                .isEqualTo(1L);

        // Now the migrations finish.
        gate.open();

        assertThat(sweeping.await(10, TimeUnit.SECONDS))
                .as("opening the gate must release the sweep")
                .isTrue();

        verify(service)
                .abandonExpiredSessionsAndPublish(any(Instant.class), anyInt());
    }

    /**
     * With the gate OPEN, the sweep does call the service.
     *
     * <p><strong>THE CONTROL CASE, AND IT IS THE OTHER HALF OF THE PAIR.</strong> The
     * previous test passes vacuously if the sweep NEVER calls the service — for example
     * if it were broken. So this test asserts the sweep DOES call it once the gate is
     * open. Together the two tests say: closed means no call, open means a call.
     */
    @Test
    @DisplayName("an open gate lets the sweep through")
    void anOpenGateLetsTheSweepThrough() {
        SessionTerminalStatusService service = mock(SessionTerminalStatusService.class);
        SchemaReadyGate gate = new SchemaReadyGate();
        gate.open();

        SessionAbandonmentSweep sweep = new SessionAbandonmentSweep(service, gate);

        sweep.sweep();

        verify(service)
                .abandonExpiredSessionsAndPublish(any(Instant.class), anyInt());
    }

    /**
     * The sweep does not HANG when the gate never opens.
     *
     * <p>A hung scheduled task is worse than a failed one: Spring's scheduler does not
     * interrupt a running task, so a blocked task ties up its thread and the sweep never
     * runs again — silently, forever.
     *
     * <p>So the wait is bounded, and after the bound the sweep proceeds degraded. The
     * bound is asserted to be SHORT as well as finite, because a long finite wait still
     * holds the scheduler's thread — a 30-second wait on a 60-second interval is a
     * scheduler that is busy half the time.
     */
    @Test
    @DisplayName("a gate that never opens does not hang the sweep")
    void aGateThatNeverOpensDoesNotHangTheSweep() throws Exception {
        SessionTerminalStatusService service = mock(SessionTerminalStatusService.class);
        SchemaReadyGate gate = new SchemaReadyGate();

        SessionAbandonmentSweep sweep = new SessionAbandonmentSweep(service, gate);

        long started = System.nanoTime();
        sweep.sweep();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(elapsed)
                .as("the wait must be bounded — a hung scheduled task stops the sweep "
                        + "forever, and the scheduler never interrupts a running task")
                .isLessThan(Duration.ofSeconds(20));

        verify(service)
                .abandonExpiredSessionsAndPublish(any(Instant.class), anyInt());
    }
}
