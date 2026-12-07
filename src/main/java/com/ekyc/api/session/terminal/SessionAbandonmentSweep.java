package com.ekyc.api.session.terminal;

import java.time.Instant;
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

    private final SessionTerminalStatusService terminalStatusService;

    public SessionAbandonmentSweep(SessionTerminalStatusService terminalStatusService) {
        this.terminalStatusService = terminalStatusService;
    }

    /**
     * Sweeps the expired sessions into ABANDONED.
     */
    @Scheduled(fixedDelayString = "${ekyc.session.abandonment-sweep-interval-ms:60000}")
    public void sweep() {
        try {
            terminalStatusService.abandonExpiredSessions(Instant.now(),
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
