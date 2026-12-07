package com.ekyc.api.session.terminal;

import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Decides WHEN a session stops, and writes that decision.
 *
 * <p><strong>THE TWO TERMINAL STATUSES, AND WHY THEY ARE NOT THE SAME FACT.</strong>
 *
 * <ul>
 *   <li><strong>FAILED</strong> — a step definitively failed. The journey is over;
 *       the customer may start a fresh one immediately (PRD §13.4). The fact that
 *       matters to the bank is WHICH STEP failed.</li>
 *   <li><strong>ABANDONED</strong> — the customer stopped, or the session expired.
 *       Nothing was decided. The journey is resumable, and the fact that matters to
 *       the bank is only that the customer walked away.</li>
 * </ul>
 *
 * <p><strong>WHY A FAILED SESSION IS NOT RESUMABLE AND AN ABANDONED ONE IS.</strong>
 * That asymmetry is the PRD's own: §13.2 says a step that definitively fails leads
 * to FAILED, "resumable if policy allows", while the ABANDONED branch of the same
 * diagram says "Resumable — not a decision". No policy allowing a failed journey to
 * be resumed exists in this platform, and PRD §13.4 gives the customer a fresh
 * journey instead — so a FAILED session is not resumed, and the customer is never
 * locked out by their own failure.
 *
 * <p><strong>WHY THE ABANDONED SWEEP IS HERE AND NOT IN A SCHEDULER BEAN.</strong>
 * The logic is here so it can be tested without Spring — the same split
 * {@code AuditRetentionJob}/{@code AuditRetentionService} uses in the worker. The
 * scheduler is a thin caller.
 */
@Service
public class SessionTerminalStatusService {

    private static final Logger log = LoggerFactory.getLogger(SessionTerminalStatusService.class);

    /**
     * The status of a journey that stopped because a step definitively failed.
     */
    public static final String STATUS_FAILED = "FAILED";

    /**
     * The status of a journey the customer walked away from.
     */
    public static final String STATUS_ABANDONED = "ABANDONED";

    /**
     * How many sessions one sweep pass abandons.
     *
     * <p><strong>BOUNDED, SO ONE PASS CANNOT HOLD AN UNBOUNDED NUMBER OF LOCKS.</strong>
     * A sweep that took everything at once would hold row locks for the length of a
     * transaction that grows with the table. A bounded pass that runs again a minute
     * later converges, and the intermediate state is invisible — a session one minute
     * past expiry is indistinguishable from one one second past it.
     */
    public static final int SWEEP_LIMIT = 500;

    private final SessionTerminalRepository repository;

    public SessionTerminalStatusService(SessionTerminalRepository repository) {
        this.repository = repository;
    }

    /**
     * Marks a session FAILED because a step definitively failed.
     *
     * <p><strong>MUST run inside the tenant scope, in the SAME transaction as the step
     * attempt that failed.</strong> The step attempt and the session's terminal status
     * are one fact — "this journey stopped here" — and they must commit together or
     * not at all. A session row saying IN_PROGRESS next to a step row saying FAILED
     * with its budget spent is a contradiction the bank would read as "still running".
     *
     * <p><strong>THE WRITE IS IDEMPOTENT, SO CALLING THIS TWICE IS SAFE.</strong> The
     * statement's {@code status = 'IN_PROGRESS'} guard means the second call matches
     * zero rows and changes nothing.
     *
     * @param clientId     the tenant
     * @param sessionId    the session
     * @param failedAtStep the step that failed, in the StepType vocabulary
     * @param now          the moment of the transition
     * @return true if the session was transitioned to FAILED
     */
    public boolean markFailed(UUID clientId, UUID sessionId, String failedAtStep, Instant now) {
        boolean transitioned = repository.markFailed(clientId, sessionId, failedAtStep, now);

        if (transitioned) {
            log.info("Session {} marked FAILED — the {} step failed definitively.",
                    sessionId, failedAtStep);
        }

        return transitioned;
    }

    /**
     * Marks a session FAILED only if it is still IN_PROGRESS.
     *
     * <p><strong>THIS IS THE SELF-HEALING PATH, AND IT IS SEPARATE ON PURPOSE.</strong>
     *
     * <p>A session can be found FAILED by its step row without the session row having
     * been marked FAILED — a session created before this code shipped, or a failure
     * recorded by a path that does not go through the step engine. In that state the
     * customer is refused with "this step cannot be attempted again" while the bank
     * reads the record as IN_PROGRESS. The refusal and the record disagree.
     *
     * <p>So when the step engine refuses an attempt because the step has already
     * failed, it ALSO ensures the session says FAILED. This method is that call.
     *
     * @param clientId     the tenant
     * @param sessionId    the session
     * @param failedAtStep the step that failed
     * @param now          the moment of the transition
     * @return true if the session was transitioned
     */
    public boolean ensureFailed(UUID clientId, UUID sessionId, String failedAtStep, Instant now) {
        return markFailed(clientId, sessionId, failedAtStep, now);
    }

    /**
     * Reads a session's terminal facts.
     *
     * <p><strong>MUST run inside the tenant scope.</strong>
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the session's status and failed step, or empty if this tenant has no such
     *         session
     */
    public java.util.Optional<SessionTerminalRepository.TerminalState> findTerminalState(
            UUID clientId, UUID sessionId) {
        return repository.findTerminalState(clientId, sessionId);
    }

    /**
     * Sweeps the expired sessions into ABANDONED.
     *
     * <p><strong>THIS RUNS OUTSIDE THE TENANT SCOPE, AND THAT IS WHY IT GOES THROUGH
     * A FUNCTION.</strong> It touches many tenants' rows at once, and
     * {@code set_config('app.client_id', ?, true)} sets ONE tenant per transaction.
     * Discovering which tenants have sessions is itself a cross-tenant read that RLS
     * forbids, and one transaction per tenant would be an N+1 over the tenant table.
     *
     * <p>And a plain UPDATE with no tenant set is worse than an error: under FORCE
     * ROW LEVEL SECURITY it matches zero rows and writes nothing, SILENTLY. The sweep
     * would report "swept 0 sessions" forever and nobody would notice.
     *
     * @param now   the moment the sweep is taken at
     * @param limit how many sessions one pass abandons
     * @return how many sessions were abandoned
     */
    public int abandonExpiredSessions(Instant now, int limit) {
        int abandoned = repository.abandonExpiredSessions(now, limit);

        if (abandoned > 0) {
            log.info("Abandonment sweep marked {} expired session(s) ABANDONED.", abandoned);
        }

        return abandoned;
    }
}
