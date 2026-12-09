package com.ekyc.api.session.terminal;

import java.time.Duration;
import java.time.Instant;
import com.ekyc.api.common.SchemaReadyGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The abandonment sweep, on a timer.
 *
 * <p><strong>THIS IS A THIN CALLER, AND THE LOGIC IS IN THE SERVICE.</strong> The
 * sweep's decision — which sessions are expired, what happens to them — is
 * {@link SessionTerminalStatusService}'s, so it can be tested by calling the
 * service directly with a fixed clock. A test that waits for a scheduler is a test
 * that either takes a minute or is flaky, and both are worse than a test that
 * calls the thing and says what it did.
 *
 * <p><strong>A FAILED SWEEP IS LOGGED AND SWALLOWED.</strong> The scheduler runs the
 * method on a fixed delay; an exception escaping it would cancel the task for the
 * rest of the application's life, so one bad pass would silently stop every future
 * pass. The sweep is a housekeeping job — it must not be able to break the API.
 *
 * <p><strong>WHY THE SWEEP RUNS ON A TIMER AT ALL.</strong> The alternative is to
 * abandon a session at the moment it is read, which would make the READ decide a
 * WRITE — and the read path runs on a different pool under a different role with no
 * tenant scope, so it could not write at all. A bank querying the record view must
 * see a session that says ABANDONED, not one that the view decides to call
 * ABANDONED.
 */
@Component
public class SessionAbandonmentSweep {

    private static final Logger log = LoggerFactory.getLogger(SessionAbandonmentSweep.class);

    /**
     * How long the first pass waits for the migrations before giving up and running anyway.
     *
     * <p><strong>SHORT, AND THE REASONING IS ABOUT WHAT HAPPENS IF IT IS TOO LONG.</strong>
     * A wait that is too short does not hurt: the pass fails, is logged, and the next pass
     * — 60 seconds later — succeeds, by which time the migrations are certainly done. A
     * wait that is too long is different: the pass is a scheduled task, and a scheduled
     * task that blocks for 30 seconds ties up the scheduler's thread for 30 seconds.
     *
     * <p>So the bound is a few seconds — long enough for the migrations to finish on a
     * slow disk, short enough that the scheduler is not held up if they never do.
     */
    private static final Duration SCHEMA_READY_TIMEOUT = Duration.ofSeconds(10);

    private final SessionTerminalStatusService terminalStatusService;

    private final SchemaReadyGate schemaReadyGate;

    public SessionAbandonmentSweep(SessionTerminalStatusService terminalStatusService,
            SchemaReadyGate schemaReadyGate) {
        this.terminalStatusService = terminalStatusService;
        this.schemaReadyGate = schemaReadyGate;
    }

    /**
     * Sweeps the expired sessions into ABANDONED, and publishes the events.
     *
     * <p><strong>THE PASS CALLS THE PUBLISHING VARIANT, NOT THE COUNTING ONE.</strong> A
     * count cannot be published from — the event has to say WHICH session was abandoned —
     * so the sweep calls
     * {@link SessionTerminalStatusService#abandonExpiredSessionsAndPublish}, which
     * returns the sessions it abandoned and writes an event for each. The count-only
     * method is kept for the callers that want a number.
     *
     * <p><strong>THE FIRST PASS WAITS FOR THE MIGRATIONS (D148).</strong> The sweep
     * calls {@code session.abandon_expired_sessions_with_ids}, and that function is
     * created by migration V21 — which runs in an {@code ApplicationRunner}, <em>after</em>
     * the context refresh that activates this scheduled task. So the first pass used to
     * fire before the function existed:
     *
     * <pre>
     *   14:16:47.232  Tomcat started
     *   14:16:47.331  The abandonment sweep failed   &lt;- 99 ms in
     *   14:16:48.430  Migrating schema "session" to version "20 - create abandonment sweep function"
     * </pre>
     *
     * <p>The measured error was *"function session.abandon_expired_sessions(timestamp
     * with time zone, integer) does not exist"*. It is invisible in a deployed
     * environment whose database was migrated by an earlier start, and it is a real
     * failure on every FRESH database — a new environment, a CI run, a restored backup.
     *
     * <p>So the pass waits for the {@link SchemaReadyGate}, which the migration runner
     * opens. A bounded wait: a housekeeping job must not be able to hang the scheduler.
     */
    @Scheduled(fixedDelayString = "${ekyc.session.abandonment-sweep-interval-ms:60000}")
    public void sweep() {
        schemaReadyGate.awaitSchemaReady(SCHEMA_READY_TIMEOUT);

        try {
            terminalStatusService.abandonExpiredSessionsAndPublish(Instant.now(),
                    SessionTerminalStatusService.SWEEP_LIMIT);
        } catch (RuntimeException e) {
            // The scheduler CANCELS a repeating task whose method throws, and then
            // never runs it again. A housekeeping job must not be able to stop
            // itself by having one bad pass.
            log.warn("The abandonment sweep failed and will run again at the next interval.",
                    e);
        }
    }
}
