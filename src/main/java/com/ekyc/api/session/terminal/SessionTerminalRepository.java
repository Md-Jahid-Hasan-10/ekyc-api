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

    /**
     * The sweep that reports WHICH sessions it abandoned.
     *
     * <p><strong>THIS IS A SECOND FUNCTION, NOT A WIDERED ONE.</strong> The count-returning
     * function above is still the right function for a caller that wants a number, and the
     * caller that wants the ids — the one that publishes the {@code session.abandoned}
     * events — needs a different thing entirely. See
     * {@code session/V21__widen_abandonment_sweep_for_events.sql}.
     *
     * <p><strong>THE SAME CAST IS REQUIRED, AND FOR THE SAME REASON (D148).</strong> A
     * {@link java.sql.Timestamp} is typed by Postgres as {@code timestamp} — without the
     * time zone — so without the explicit cast the call does not resolve:
     *
     * <pre>
     *   ERROR: function session.abandon_expired_sessions_with_ids(unknown, integer) does not exist
     * </pre>
     *
     * <p><strong>THE CALL IS IN THE {@code FROM} FORM, AND IT MUST STAY THERE.</strong>
     * {@code SELECT func(...) } and {@code SELECT * FROM func(...) } return the SAME
     * rows — but they are not the same to a JDBC driver. Measured against
     * PostgreSQL 16 and driver 42.7:
     *
     * <pre>
     *   SELECT s.f(1)            -&gt;  one column, labelled "f"
     *   SELECT * FROM s.f(1)     -&gt;  three columns, labelled "out_a", "out_b", "out_c"
     * </pre>
     *
     * <p>The select-list form collapses the function's record into a single column named
     * after the FUNCTION, and the {@code RETURNS TABLE} output names are lost. So the
     * select-list form would need the row mapper to read a column called
     * {@code abandon_expired_sessions_with_ids} that holds three values — which is not
     * something JDBC can express.
     *
     * <p>The {@code FROM} form is also the only one that is correct when the function
     * returns ZERO rows: the select-list form still reports the single collapsed column,
     * so the mapper's column names are wrong on every call, and the failure only shows
     * when a row actually comes back.
     *
     * <p><strong>THE RESULT COLUMNS ARE READ UNDER THEIR {@code out_} NAMES.</strong> The
     * function's {@code RETURNS TABLE} declares output PARAMETERS, and they are prefixed
     * with {@code out_} so that no column of {@code session.kyc_sessions} can collide with
     * one — an ambiguous column reference is a runtime error in PL/pgSQL, and the migration
     * that creates the function cannot detect it. See the migration's own comment.
     */
    private static final String ABANDON_EXPIRED_WITH_IDS_SQL = """
            SELECT * FROM session.abandon_expired_sessions_with_ids(?::timestamptz, ?::integer)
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
     * Sweeps the expired sessions into ABANDONED, and reports WHICH ones.
     *
     * <p><strong>THIS RUNS OUTSIDE THE TENANT SCOPE, AND IT MUST NOT RUN INSIDE
     * ONE.</strong> The scope sets one tenant for the transaction, and the sweep is
     * about every tenant. See {@link #abandonExpiredSessions} for the full argument.
     *
     * <p><strong>THE RETURNED ROWS ARE EXACTLY THE SESSIONS THIS CALL ABANDONED.</strong>
     * They come from the UPDATE's own RETURNING clause, so a session another instance
     * swept a moment earlier is not among them — that instance's UPDATE matched zero
     * rows for it, because the status guard had already moved it. So two concurrent
     * sweeps produce DISJOINT result sets, and each publishes events for exactly the
     * sessions it abandoned.
     *
     * @param now   the moment the sweep is taken at
     * @param limit how many sessions one pass abandons
     * @return the sessions this call abandoned
     */
    public List<AbandonedSession> abandonExpiredSessionsWithIds(Instant now, int limit) {
        return sessionJdbcTemplate.query(ABANDON_EXPIRED_WITH_IDS_SQL,
                (resultSet, rowNumber) -> new AbandonedSession(
                        resultSet.getObject("out_session_id", UUID.class),
                        resultSet.getObject("out_client_id", UUID.class),
                        resultSet.getString("out_customer_reference")),
                Timestamp.from(now), limit);
    }

    /**
     * A session the sweep abandoned.
     *
     * @param sessionId         the session
     * @param clientId          the tenant it belongs to
     * @param customerReference the bank's identifier for the customer
     */
    public record AbandonedSession(UUID sessionId, UUID clientId, String customerReference) {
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
