package com.ekyc.api.session.uniqueness;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes the uniqueness rule's facts.
 *
 * <p><strong>EVERY STATEMENT HERE RUNS INSIDE THE TENANT SCOPE.</strong> The tenant is
 * known before the session is written — the bank's API key has already been resolved to a
 * tenant by the time the request reaches the session module — so there is no
 * pre-tenant-scoped lookup to make, and the table's RLS policy is enforced the ordinary
 * way.
 *
 * <p><strong>THE MUTEX IS THE PARTIAL UNIQUE INDEX, AND IT IS ADDRESSED WITH
 * {@code ON CONFLICT DO NOTHING} RATHER THAN CAUGHT AS AN EXCEPTION.</strong> That is the
 * single most important thing in this class, and the reason is a property of PostgreSQL
 * rather than a style preference: a constraint violation ABORTS the transaction. Every
 * subsequent statement in that transaction fails with "current transaction is aborted,
 * commands ignored until end of transaction block" — so the loser of the race could not
 * read the winner's session, and the whole creation would have to be unwound and retried
 * outside the transaction.
 *
 * <p>{@code ON CONFLICT ... DO NOTHING} does not raise, so the transaction stays usable.
 * The insert returns no row, and the loser reads the winner's row in the NEXT statement —
 * a fresh statement, and therefore a fresh snapshot under READ COMMITTED, which is what
 * makes the committed winner visible.
 *
 * <p><strong>AND THE LOSER WAITS RATHER THAN RACES.</strong> When the conflicting row is
 * being inserted by a transaction that has not committed, PostgreSQL makes the second
 * INSERT wait on the first's speculative insertion lock. Only when the first commits (and
 * the conflict is real) does the second do nothing. So by the time the loser reads, the
 * winner's row is committed and visible.
 */
@Repository
public class UniquenessRepository {

    /**
     * The insert of a new session, with the uniqueness conflict handled IN THE STATEMENT.
     *
     * <p><strong>THE CONFLICT TARGET IS THE PARTIAL INDEX, PREDICATE AND ALL.</strong>
     * PostgreSQL infers a partial unique index only when the conflict target carries the
     * index's own predicate. Writing {@code ON CONFLICT (client_id, customer_reference)}
     * without the {@code WHERE status = 'IN_PROGRESS'} clause would not match the index at
     * all — the statement would fail with "there is no unique or exclusion constraint
     * matching the ON CONFLICT specification".
     *
     * <p><strong>ONLY THE CUSTOMER-REFERENCE CONFLICT IS HANDLED.</strong> The target
     * names one specific index, so the table's other unique constraints — the session
     * token's, for one — still raise as they should. A swallowed uniqueness violation is
     * a silent bug; this statement swallows exactly one, deliberately, and the caller
     * checks whether it got a row back.
     *
     * <p>The step rows are written by the caller after this returns, and only when it
     * returns an id.
     */
    private static final String INSERT_SESSION_SQL = """
            INSERT INTO session.kyc_sessions
                (client_id, customer_reference, status, session_token_hash,
                 config_version_id, handoff_code_hash, handoff_expires_at,
                 expires_at, created_at, updated_at,
                 customer_email_ciphertext, customer_email_hash, customer_email_masked)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (client_id, customer_reference) WHERE status = 'IN_PROGRESS'
                DO NOTHING
            RETURNING id
            """;

    /**
     * The lookup for the session that blocks a new one.
     *
     * <p><strong>THE {@code IN_PROGRESS} PREDICATE IS IN THE STATEMENT, NOT IN THE
     * SERVICE.</strong> Putting it here means the read and the index agree by
     * construction: the query uses the partial index, and it cannot drift from the
     * constraint that decides the race.
     */
    private static final String FIND_ACTIVE_SQL = """
            SELECT id, status, expires_at, created_at, updated_at
            FROM session.kyc_sessions
            WHERE client_id = ?
              AND customer_reference = ?
              AND status = 'IN_PROGRESS'
            ORDER BY created_at DESC
            LIMIT 1
            """;

    /**
     * The lookup for an ABANDONED session that is still inside the retry window.
     *
     * <p><strong>THE WINDOW IS IN THE STATEMENT, AND IT IS THE SAME WINDOW THE SERVICE
     * USES.</strong> The service passes the cut-off instant; the statement compares against
     * it. There is no second place where "how long is an abandoned session still
     * blocking" is written down.
     */
    private static final String FIND_ABANDONED_SQL = """
            SELECT id, status, expires_at, created_at, updated_at
            FROM session.kyc_sessions
            WHERE client_id = ?
              AND customer_reference = ?
              AND status = 'ABANDONED'
              AND updated_at >= ?
            ORDER BY updated_at DESC
            LIMIT 1
            """;

    /**
     * The lookup for the session that won a race the caller lost.
     *
     * <p><strong>THIS IS A SEPARATE STATEMENT FROM THE INSERT ON PURPOSE.</strong> The
     * insert's {@code RETURNING} clause cannot name the row it conflicted with, and a
     * single combined statement would read the winner under the INSERT's snapshot — which,
     * under READ COMMITTED, was taken before the winner committed. A second statement takes
     * a fresh snapshot, and the committed winner is visible.
     */
    private static final String FIND_WINNER_SQL = """
            SELECT id, status, expires_at, created_at, updated_at
            FROM session.kyc_sessions
            WHERE client_id = ?
              AND customer_reference = ?
              AND status = 'IN_PROGRESS'
            ORDER BY created_at DESC
            LIMIT 1
            """;

    private final JdbcTemplate sessionJdbcTemplate;

    public UniquenessRepository(@Qualifier("sessionJdbcTemplate") JdbcTemplate sessionJdbcTemplate) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
    }

    /**
     * INSERTS a session, and REFUSES the insert if one is already active for this
     * customer reference.
     *
     * <p><strong>MUST run inside the tenant scope, in the same transaction as the session's
     * step rows.</strong>
     *
     * @param clientId      the tenant
     * @param customerReference the bank's identifier for the customer
     * @param sessionTokenHash the session token's hash
     * @param configVersionId the pinned configuration version
     * @param handoffCodeHash the handoff code's hash
     * @param handoffExpiresAt when the handoff code stops working
     * @param expiresAt     when the session expires
     * @param now           the moment of the creation
     * @param emailCiphertext the customer's email, encrypted, or null
     * @param emailHash     the customer's email's hash, or null
     * @param emailMasked   the customer's masked email, or null
     * @return the new session's id, or empty if an active session already exists
     */
    public Optional<UUID> insertSession(UUID clientId, String customerReference,
            String sessionTokenHash, UUID configVersionId, String handoffCodeHash,
            Instant handoffExpiresAt, Instant expiresAt, Instant now, byte[] emailCiphertext,
            String emailHash, String emailMasked) {

        List<UUID> ids = sessionJdbcTemplate.query(INSERT_SESSION_SQL,
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                clientId,
                customerReference,
                "IN_PROGRESS",
                sessionTokenHash,
                configVersionId,
                handoffCodeHash,
                Timestamp.from(handoffExpiresAt),
                Timestamp.from(expiresAt),
                Timestamp.from(now),
                Timestamp.from(now),
                emailCiphertext,
                emailHash,
                emailMasked);

        return ids.stream().findFirst();
    }

    /**
     * Finds the ACTIVE session for a customer reference, if there is one.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId         the tenant
     * @param customerReference the bank's identifier for the customer
     * @return the blocking session, or empty
     */
    public Optional<BlockingSession> findActive(UUID clientId, String customerReference) {
        List<BlockingSession> rows = sessionJdbcTemplate.query(FIND_ACTIVE_SQL,
                (resultSet, rowNum) -> read(resultSet),
                clientId, customerReference);
        return rows.stream().findFirst();
    }

    /**
     * Finds the ABANDONED session for a customer reference, if it is still inside the
     * retry window.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId         the tenant
     * @param customerReference the bank's identifier for the customer
     * @param windowStart      the cut-off: an abandoned session updated before this instant
     *                         is outside the window
     * @return the blocking session, or empty
     */
    public Optional<BlockingSession> findAbandonedWithinWindow(UUID clientId,
            String customerReference, Instant windowStart) {
        List<BlockingSession> rows = sessionJdbcTemplate.query(FIND_ABANDONED_SQL,
                (resultSet, rowNum) -> read(resultSet),
                clientId, customerReference, Timestamp.from(windowStart));
        return rows.stream().findFirst();
    }

    /**
     * Finds the session that won a race this request lost.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId         the tenant
     * @param customerReference the bank's identifier for the customer
     * @return the winner, or empty if there is none — which would mean the winner rolled
     *         back between our insert and this read
     */
    public Optional<BlockingSession> findWinner(UUID clientId, String customerReference) {
        List<BlockingSession> rows = sessionJdbcTemplate.query(FIND_WINNER_SQL,
                (resultSet, rowNum) -> read(resultSet),
                clientId, customerReference);
        return rows.stream().findFirst();
    }

    /**
     * Reads one row.
     */
    private BlockingSession read(java.sql.ResultSet resultSet) throws java.sql.SQLException {
        return new BlockingSession(
                resultSet.getObject("id", UUID.class),
                resultSet.getString("status"),
                resultSet.getTimestamp("expires_at").toInstant(),
                resultSet.getTimestamp("created_at").toInstant(),
                resultSet.getTimestamp("updated_at").toInstant());
    }

    /**
     * A session that blocks a new one.
     *
     * @param sessionId   the session's identifier
     * @param status      the session's status
     * @param expiresAt   when the session expires
     * @param createdAt   when the session was created
     * @param updatedAt   when the session last changed
     */
    public record BlockingSession(
            UUID sessionId,
            String status,
            Instant expiresAt,
            Instant createdAt,
            Instant updatedAt) {
    }
}
