package com.ekyc.api.session;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes the session's own state, for the submission path.
 *
 * <p><strong>EVERY STATEMENT HERE RUNS INSIDE THE TENANT SCOPE.</strong> The table carries
 * a default-deny RLS policy over {@code client_id} with FORCE ROW LEVEL SECURITY, so a
 * statement outside the scope matches zero rows and writes nothing — silently. See
 * {@link SessionTerminalRepository} for the same argument.
 *
 * <p><strong>AND THE {@code client_id} IS STATED EXPLICITLY IN EVERY STATEMENT.</strong> It
 * is not strictly needed — the RLS policy filters by it — but stating it makes the binding
 * visible and lets the statement use the session's index.
 */
@Repository
public class SessionSubmissionRepository {

    /**
     * The status of a session that is still running.
     */
    public static final String STATUS_IN_PROGRESS = "IN_PROGRESS";

    /**
     * The status of a session that has been submitted and is waiting for a maker.
     */
    public static final String STATUS_PENDING_MAKER = "PENDING_MAKER";

    /**
     * The read of the session's own state.
     */
    private static final String FIND_STATE_SQL = """
            SELECT id, status, customer_reference
            FROM session.kyc_sessions
            WHERE id = ? AND client_id = ?
            """;

    /**
     * The write that moves a submitted session to PENDING_MAKER.
     *
     * <p><strong>THE {@code status = 'IN_PROGRESS'} IN THE WHERE CLAUSE IS THE GUARD, AND
     * IT IS DOING THREE JOBS.</strong>
     *
     * <ol>
     *   <li><strong>IT MAKES THE WRITE IDEMPOTENT.</strong> Two concurrent submissions
     *       both try to move the session; one wins and the other matches zero rows. The
     *       session is marked PENDING_MAKER exactly once.</li>
     *   <li><strong>IT MAKES THE WRITE RACE-SAFE AGAINST THE SWEEP.</strong> The
     *       abandonment sweep moves sessions to ABANDONED with its own predicate. A
     *       session that was abandoned between the validation and this write is left
     *       ABANDONED — a customer who walked away does not become a submitted case
     *       because a request was in flight.</li>
     *   <li><strong>IT PROTECTS THE OTHER TERMINAL STATUSES.</strong> A session that has
     *       already failed is left alone.</li>
     * </ol>
     *
     * <p><strong>AND {@code failed_at_step} IS NOT TOUCHED.</strong> The session's
     * {@code failed_at_step} column carries a CHECK constraint — a non-null failed step
     * implies a FAILED or ABANDONED status — so a submitted session must leave it null,
     * and it already is.
     */
    private static final String MARK_SUBMITTED_SQL = """
            UPDATE session.kyc_sessions
            SET status = 'PENDING_MAKER',
                updated_at = ?
            WHERE id = ? AND client_id = ? AND status = 'IN_PROGRESS'
            """;

    private final JdbcTemplate sessionJdbcTemplate;

    public SessionSubmissionRepository(
            @Qualifier("sessionJdbcTemplate") JdbcTemplate sessionJdbcTemplate) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
    }

    /**
     * Reads the session's own state.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the session's state, or empty if this tenant has no such session
     */
    public Optional<SessionState> findState(UUID clientId, UUID sessionId) {
        List<SessionState> rows = sessionJdbcTemplate.query(FIND_STATE_SQL,
                (resultSet, rowNumber) -> new SessionState(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("status"),
                        resultSet.getString("customer_reference")),
                sessionId, clientId);
        return rows.stream().findFirst();
    }

    /**
     * Moves a submitted session to PENDING_MAKER.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param now       when the submission happened
     * @return true if the session was transitioned
     */
    public boolean markSubmitted(UUID clientId, UUID sessionId, Instant now) {
        int rows = sessionJdbcTemplate.update(MARK_SUBMITTED_SQL,
                Timestamp.from(now), sessionId, clientId);
        return rows == 1;
    }

    /**
     * A session's own state.
     *
     * @param sessionId         the session
     * @param status            the session's status
     * @param customerReference the bank's identifier for the customer
     */
    public record SessionState(UUID sessionId, String status, String customerReference) {
    }
}
