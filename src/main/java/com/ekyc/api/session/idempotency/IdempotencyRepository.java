package com.ekyc.api.session.idempotency;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes the idempotency records.
 *
 * <p><strong>EVERY STATEMENT HERE RUNS INSIDE THE TENANT SCOPE.</strong> The tenant is
 * known before the record is written — the bank's API key has already been resolved to a
 * tenant by the time the request reaches the session module — so there is no
 * pre-tenant-scoped lookup to make, and the table's RLS policy is enforced the ordinary
 * way.
 *
 * <p><strong>THE RECORD IS WRITTEN TWICE, AND THE ORDER IS THE DESIGN.</strong> The
 * {@link #claim} insert comes first — it is the CLAIM on the key, and the unique
 * constraint is the mutex. The {@link #complete} update comes second, and only the
 * request that won the claim runs it.
 *
 * <p><strong>WHY THE CLAIM COMES FIRST, RATHER THAN THE SESSION.</strong> Because a
 * session insert made first would collide with V1's partial unique index — "one active
 * session per (tenant, customerReference)" — before the idempotency constraint was ever
 * reached. The wrong constraint would be deciding the race, and the losers would be
 * refused with an error about a duplicate customer instead of being handed the original
 * session. This was found by RUNNING the concurrency test with the idempotency
 * constraint deleted: it still passed, because the customer-reference index was doing the
 * work the test claimed to be proving.
 */
@Repository
public class IdempotencyRepository {

    /**
     * The lookup of a live record for a (tenant, key) pair.
     *
     * <p><strong>THE TTL IS IN THE WHERE CLAUSE, NOT IN THE SERVICE.</strong> A record
     * whose {@code expires_at} has passed is treated as absent — so the same key may be
     * used again the next day for what is genuinely a new request. Putting the check in
     * the statement means there is no window between "the service decided it expired"
     * and "the service read it anyway".
     */
    private static final String FIND_SQL = """
            SELECT id, client_id, idempotency_key, request_fingerprint, session_id,
                   handoff_code_ciphertext, handoff_base_url, response_url,
                   session_expires_at, expires_at
            FROM session.idempotency_keys
            WHERE client_id = ? AND idempotency_key = ? AND expires_at > ?
            """;

    /**
     * The lookup of a record for a (tenant, key) pair, IGNORING THE TTL.
     *
     * <p><strong>WHY THERE IS A SECOND LOOKUP, AND WHY IT IS NEEDED.</strong> The unique
     * constraint on {@code (client_id, idempotency_key)} covers the row whether it has
     * expired or not — a unique constraint cannot be conditional on {@code now()}. So a
     * key whose record has expired still OCCUPIES the constraint, and the claim for the
     * next request with that key fails with a violation.
     *
     * <p>That is not a bug to be papered over — it is the constraint doing exactly what a
     * constraint does. The handling is: read the row WITHOUT the TTL filter, see that it
     * has expired, and reclaim it. A live record is replayed; an expired one is reclaimed.
     */
    private static final String FIND_ANY_SQL = """
            SELECT id, client_id, idempotency_key, request_fingerprint, session_id,
                   handoff_code_ciphertext, handoff_base_url, response_url,
                   session_expires_at, expires_at
            FROM session.idempotency_keys
            WHERE client_id = ? AND idempotency_key = ?
            """;

    /**
     * The removal of an expired record.
     *
     * <p><strong>THE TTL IS IN THE WHERE CLAUSE, SO A LIVE RECORD IS NEVER DELETED BY
     * THIS.</strong> The statement matches no row unless the record has actually expired,
     * so a concurrent request that has just claimed the key cannot have its live record
     * deleted out from under it by a reclaiming request that raced it.
     */
    private static final String DELETE_EXPIRED_SQL = """
            DELETE FROM session.idempotency_keys
            WHERE client_id = ? AND idempotency_key = ? AND expires_at <= ?
            """;

    /**
     * The CLAIM — the insert that takes the key.
     *
     * <p><strong>THERE IS NO {@code ON CONFLICT} CLAUSE, AND THAT IS THE POINT.</strong>
     * The insert is expected to fail with a unique violation when the key is already
     * taken, and the caller handles that by reading the stored response. An
     * {@code ON CONFLICT DO NOTHING} would make the violation invisible, and the caller
     * would have to do a second statement to find out whether it had won or lost — which
     * is the select-then-insert race the task forbids.
     *
     * <p><strong>THE RESPONSE COLUMNS ARE WRITTEN AS NULL.</strong> The claim does not
     * know the session id, because the session has not been created yet — the claim is
     * what decides that this request is the one that gets to create it. The {@link
     * #complete} update fills them in, in the same transaction.
     */
    private static final String CLAIM_SQL = """
            INSERT INTO session.idempotency_keys
                (client_id, idempotency_key, request_fingerprint, expires_at, created_at)
            VALUES (?, ?, ?, ?, ?)
            """;

    /**
     * The COMPLETION — the update that puts the response on the claimed record.
     *
     * <p><strong>THE WHERE CLAUSE REQUIRES THE RECORD TO BE INCOMPLETE.</strong> A
     * completed record has a session id, so the update matches no row against it. That
     * makes the completion idempotent: a request that somehow completed the same record
     * twice cannot overwrite the first completion.
     */
    private static final String COMPLETE_SQL = """
            UPDATE session.idempotency_keys
            SET session_id = ?,
                handoff_code_ciphertext = ?,
                handoff_base_url = ?,
                response_url = ?,
                session_expires_at = ?
            WHERE client_id = ? AND idempotency_key = ? AND session_id IS NULL
            """;

    private final JdbcTemplate sessionJdbcTemplate;

    public IdempotencyRepository(@Qualifier("sessionJdbcTemplate") JdbcTemplate sessionJdbcTemplate) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
    }

    /**
     * Finds the live record for a (tenant, key) pair.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId the tenant
     * @param key      the caller's key
     * @param now      the moment of the lookup
     * @return the record, or empty if the key is unused or its record has expired
     */
    public Optional<IdempotencyRecord> find(UUID clientId, String key, Instant now) {
        List<IdempotencyRecord> rows = sessionJdbcTemplate.query(FIND_SQL,
                (resultSet, rowNum) -> read(resultSet),
                clientId, key, Timestamp.from(now));
        return rows.stream().findFirst();
    }

    /**
     * Finds the record for a (tenant, key) pair, WHETHER IT HAS EXPIRED OR NOT.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId the tenant
     * @param key      the caller's key
     * @return the record, or empty if there is none
     */
    public Optional<IdempotencyRecord> findAny(UUID clientId, String key) {
        List<IdempotencyRecord> rows = sessionJdbcTemplate.query(FIND_ANY_SQL,
                (resultSet, rowNum) -> read(resultSet),
                clientId, key);
        return rows.stream().findFirst();
    }

    /**
     * Removes an EXPIRED record, so that its key may be used again.
     *
     * <p>MUST run inside the tenant scope, IN THE SAME TRANSACTION AS THE RECLAIMING
     * CLAIM.
     *
     * @param clientId the tenant
     * @param key      the caller's key
     * @param now      the moment of the reclaim
     * @return true if an expired record was removed
     */
    public boolean deleteExpired(UUID clientId, String key, Instant now) {
        int rows = sessionJdbcTemplate.update(DELETE_EXPIRED_SQL,
                clientId, key, Timestamp.from(now));
        return rows == 1;
    }

    /**
     * CLAIMS a key.
     *
     * <p><strong>THIS IS THE MUTEX, AND THE VIOLATION IS EXPECTED.</strong> When two
     * requests race with the same key, one of them gets a
     * {@code DuplicateKeyException} here — and the caller handles it by reading the
     * winner's stored response. Postgres makes the loser WAIT on the winner's row lock
     * until the winner commits, so by the time the violation fires the response is
     * readable.
     *
     * <p><strong>MUST run inside the tenant scope, IN THE SAME TRANSACTION AS THE SESSION
     * INSERT AND THE COMPLETION.</strong> The claim, the session and the completed record
     * are one unit of work: if any of them fails, all of them roll back, and the key is
     * free again.
     *
     * @param clientId    the tenant
     * @param key         the caller's key
     * @param fingerprint  the hash of the request's meaningful fields
     * @param expiresAt   when the record stops being replayable
     */
    public void claim(UUID clientId, String key, String fingerprint, Instant expiresAt) {
        sessionJdbcTemplate.update(CLAIM_SQL,
                clientId,
                key,
                fingerprint,
                Timestamp.from(expiresAt),
                Timestamp.from(Instant.now()));
    }

    /**
     * COMPLETES a claimed record by putting the response on it.
     *
     * <p><strong>MUST run inside the tenant scope, IN THE SAME TRANSACTION AS THE CLAIM
     * AND THE SESSION.</strong>
     *
     * @param clientId     the tenant
     * @param key          the caller's key
     * @param sessionId    the session this request created
     * @param codeCipher   the handoff code, encrypted
     * @param handoffBase  the hosted flow's base URL, as it was when the session was made
     * @param responseUrl  the URL the caller was given, verbatim — the FULL URL
     * @param sessionUntil when the session expires
     * @return true if the record was completed, false if it was already completed
     */
    public boolean complete(UUID clientId, String key, UUID sessionId, byte[] codeCipher,
            String handoffBase, String responseUrl, Instant sessionUntil) {
        int rows = sessionJdbcTemplate.update(COMPLETE_SQL,
                sessionId,
                codeCipher,
                handoffBase,
                responseUrl,
                Timestamp.from(sessionUntil),
                clientId,
                key);
        return rows == 1;
    }

    /**
     * Reads one row.
     *
     * <p><strong>THE RESPONSE COLUMNS ARE NULLABLE, SO THE READ HAS TO HANDLE NULLS.</strong>
     * A claimed-but-not-yet-completed record has no session id and no handoff code. Such
     * a record is invisible to other transactions — it is uncommitted — so a reader only
     * ever sees a completed one. But the read must not throw if it ever does see a
     * claimed record, so the nulls are read as nulls.
     */
    private IdempotencyRecord read(java.sql.ResultSet resultSet) throws java.sql.SQLException {
        return new IdempotencyRecord(
                resultSet.getObject("id", UUID.class),
                resultSet.getObject("client_id", UUID.class),
                resultSet.getString("idempotency_key"),
                resultSet.getString("request_fingerprint"),
                resultSet.getObject("session_id", UUID.class),
                resultSet.getBytes("handoff_code_ciphertext"),
                resultSet.getString("handoff_base_url"),
                resultSet.getString("response_url"),
                resultSet.getTimestamp("session_expires_at") == null
                        ? null
                        : resultSet.getTimestamp("session_expires_at").toInstant(),
                resultSet.getTimestamp("expires_at").toInstant());
    }

    /**
     * A stored idempotency record.
     *
     * @param id             the record's id
     * @param clientId       the tenant
     * @param key            the caller's key
     * @param fingerprint    the hash of the request's meaningful fields
     * @param sessionId      the session this request created, or null if the record is
     *                       claimed but not yet completed
     * @param codeCiphertext the handoff code, encrypted, or null if not yet completed
     * @param handoffBaseUrl the hosted flow's base URL, as it was when the session was
     *                       made, or null if not yet completed
     * @param responseUrl    the URL the caller was given, verbatim, or null if the record
     *                       was written before V17 or is not yet completed
     * @param sessionExpiresAt when the session expires, or null if not yet completed
     * @param expiresAt      when the record stops being replayable
     */
    public record IdempotencyRecord(
            UUID id,
            UUID clientId,
            String key,
            String fingerprint,
            UUID sessionId,
            byte[] codeCiphertext,
            String handoffBaseUrl,
            String responseUrl,
            Instant sessionExpiresAt,
            Instant expiresAt) {

        /**
         * Whether this record carries a completed response.
         *
         * <p><strong>A RECORD WITHOUT A SESSION IS A CLAIM, NOT A RESPONSE.</strong> It
         * cannot be replayed — there is nothing to replay — so the caller must not treat
         * it as one.
         */
        public boolean completed() {
            return sessionId != null && codeCiphertext != null;
        }
    }
}
