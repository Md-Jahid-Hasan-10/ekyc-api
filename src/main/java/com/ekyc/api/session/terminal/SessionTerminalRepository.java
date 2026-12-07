package com.ekyc.api.session.terminal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Writes the session's own terminal status.
 *
 * <p><strong>EVERY STATEMENT HERE RUNS INSIDE THE TENANT SCOPE.</strong> The table
 * carries a default-deny RLS policy over {@code client_id} with FORCE ROW LEVEL
 * SECURITY, so a statement outside the scope matches zero rows and writes nothing —
 * silently. See {@code UniquenessRepository} for the same argument.
 *
 * <p><strong>WHY THIS IS A SEPARATE REPOSITORY AND NOT A PART OF
 * {@code SessionStepRepository}.</strong> The step repository writes the step's
 * state; this one writes the SESSION's state. They are different facts, in different
 * tables, with different transaction disciplines — and the step repository's
 * statements are about a step that may be retried, while these are about a journey
 * that has stopped.
 *
 * <p><strong>AND NOT A PART OF {@code StepEngine}.</strong> The step engine is
 * already the largest class in the session module, and the terminal-status concern
 * needs a different transaction boundary: the status must COMMIT, and the refusal
 * that follows it must be raised afterwards. Two transaction boundaries in one class
 * is how the D99-class defect comes back.
 */
@Repository
public class SessionTerminalRepository {

    /**
     * The write that marks a session FAILED, and records which step did it.
     *
     * <p><strong>THE {@code status = 'IN_PROGRESS'} IN THE WHERE CLAUSE IS THE GUARD,
     * AND IT IS DOING THREE JOBS.</strong>
     *
     * <ol>
     *   <li><strong>IT MAKES THE WRITE IDEMPOTENT.</strong> Two concurrent final
     *       attempts both try to mark the session FAILED; one wins and the other
     *       matches zero rows. The session is FAILED exactly once.</li>
     *   <li><strong>IT MAKES THE WRITE RACE-SAFE.</strong> A customer cannot have
     *       two terminal statuses, because only one transition out of IN_PROGRESS
     *       can ever take effect.</li>
     *   <li><strong>IT PROTECTS THE OTHER TERMINAL STATUSES.</strong> A session that
     *       has been submitted ({@code PENDING_MAKER}) and a session that has been
     *       abandoned are both left alone. A late-arriving step failure cannot
     *       overwrite a review the bank has already started.</li>
     * </ol>
     *
     * <p><strong>THE {@code client_id} IS STATED EXPLICITLY.</strong> It is not
     * strictly needed — the RLS policy filters by it — but stating it makes the
     * binding visible and lets the statement use the session's index, exactly as
     * {@code ResumeRepository.REDEEM_TOKEN_SQL} does.
     */
    private static final String MARK_FAILED_SQL = """
            UPDATE session.kyc_sessions
            SET status = 'FAILED',
                failed_at_step = ?,
                updated_at = ?
            WHERE id = ? AND client_id = ? AND status = 'IN_PROGRESS'
            """;

    /**
     * The read of a session's terminal facts.
     */
    private static final String FIND_TERMINAL_SQL = """
            SELECT id, status, failed_at_step
            FROM session.kyc_sessions
            WHERE id = ? AND client_id = ?
            """;

    /**
     * The abandonment sweep — a call to the SECURITY DEFINER function, NOT an UPDATE.
     *
     * <p><strong>THIS IS THE CROSS-TENANT WRITE, AND IT CANNOT BE AN UPDATE.</strong> The
     * statement would need no tenant context, and the table carries FORCE ROW LEVEL
     * SECURITY with the app role NOBYPASSRLS — so an UPDATE with no tenant set matches
     * zero rows and writes nothing, silently. The sweep would report "swept 0
     * sessions" forever.
     *
     * <p>So it goes through a function owned by a NOLOGIN BYPASSRLS role. The API's own
     * role holds EXECUTE on it and nothing else — no UPDATE on the table, no
     * BYPASSRLS, no way to connect as the owner.
     *
     * <p><strong>WHY THE FIRST ARGUMENT IS CAST EXPLICITLY (D148).</strong> The
     * function's signature is {@code (p_now timestamptz, p_limit integer)}, and the
     * value passed in is a {@link java.sql.Timestamp}. Postgres types a
     * {@code java.sql.Timestamp} as {@code timestamp} — <em>without</em> the time zone —
     * so the parameter arrives as {@code unknown} and the call fails to resolve:
     *
     * <pre>
     *   ERROR: function session.abandon_expired_sessions(unknown, integer) does not exist
     *   Hint: No function matches the given name and argument types.
     * </pre>
     *
     * <p><strong>THIS WAS NOT A THEORETICAL DEFECT — IT WAS MEASURED, IN EVERY TEST
     * CONTEXT THAT BOOTED THE SCHEDULER.</strong> The sweep fired on its schedule and
     * failed every time, logging *"The abandonment sweep failed and will run again at
     * the next interval"* — so the abandonment mechanism was dead in the running
     * service, silently, while every test that asserted on it directly still passed
     * because it called the service in-process rather than through the scheduler.
     *
     * <p>The cast is on the parameter, not on the function: {@code ?::timestamptz} tells
     * Postgres the exact type before overload resolution, so the one function matches.
     */
    private static final String ABANDON_EXPIRED_SQL = """
            SELECT session.abandon_expired_sessions(?::timestamptz, ?::integer)
            """;

    private final JdbcTemplate sessionJdbcTemplate;

    public SessionTerminalRepository(@Qualifier("sessionJdbcTemplate") JdbcTemplate sessionJdbcTemplate) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
    }

    /**
     * Marks a session FAILED, and records the step that stopped it.
     *
     * <p><strong>MUST run inside the tenant scope.</strong>
     *
     * @param clientId     the tenant
     * @param sessionId    the session
     * @param failedAtStep which step failed, in the {@link com.ekyc.contracts.domain.StepType}
     *                     vocabulary
     * @param now          the moment of the transition
     * @return true if the session was transitioned, false if it was not IN_PROGRESS
     */
    public boolean markFailed(UUID clientId, UUID sessionId, String failedAtStep, Instant now) {
        int rows = sessionJdbcTemplate.update(MARK_FAILED_SQL,
                failedAtStep, Timestamp.from(now), sessionId, clientId);
        return rows == 1;
    }

    /**
     * Reads a session's terminal facts.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the session's status and failed step, or empty if this tenant has no
     *         such session
     */
    public java.util.Optional<TerminalState> findTerminalState(UUID clientId, UUID sessionId) {
        List<TerminalState> rows = sessionJdbcTemplate.query(FIND_TERMINAL_SQL,
                (resultSet, rowNum) -> new TerminalState(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("status"),
                        resultSet.getString("failed_at_step")),
                sessionId, clientId);
        return rows.stream().findFirst();
    }

    /**
     * Sweeps the expired sessions into ABANDONED.
     *
     * <p><strong>THIS RUNS OUTSIDE THE TENANT SCOPE, AND IT MUST NOT RUN INSIDE
     * ONE.</strong> The scope sets one tenant for the transaction, and the sweep is
     * about every tenant. Running it inside a scope would scope the FUNCTION CALL to
     * one tenant — and because the function is SECURITY DEFINER, the caller's tenant
     * setting would not filter its rows at all: it would abandon sessions belonging
     * to other tenants while the log claimed it was working for one.
     *
     * <p>The function's own predicate ({@code status = 'IN_PROGRESS'}) is what decides
     * which sessions are swept, and it is the SAME predicate for every tenant.
     *
     * @param now   the moment the sweep is taken at
     * @param limit how many sessions one pass abandons
     * @return how many sessions were abandoned
     */
    public int abandonExpiredSessions(Instant now, int limit) {
        Long abandoned = sessionJdbcTemplate.queryForObject(ABANDON_EXPIRED_SQL,
                Long.class, Timestamp.from(now), limit);
        return abandoned == null ? 0 : abandoned.intValue();
    }

    /**
     * A session's terminal facts.
     *
     * @param sessionId    the session's identifier
     * @param status       the session's status
     * @param failedAtStep which step failed, or null
     */
    public record TerminalState(UUID sessionId, String status, String failedAtStep) {
    }
}
