package com.ekyc.api.session.duplicate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes the facts the one-KYC-per-bank rule is decided on.
 *
 * <p><strong>EVERY STATEMENT HERE RUNS INSIDE THE TENANT SCOPE.</strong> The tenant is
 * known when the rule is decided — the customer has just proved their number in a
 * journey that belongs to one bank — so the read is the ordinary scoped one, and the
 * table's row-level security policy is enforced the way the database enforces it.
 *
 * <p><strong>THE LOOKUP IS ON THE NATIONAL HASH, AND NOT ON THE CONTACT HASH.</strong> The
 * rule is about the PERSON, and a person who typed their number with the country code
 * and a person who typed it without are one person. The contact hash cannot see that; the
 * national hash can. See {@link NationalPhoneNormaliser}.
 *
 * <p><strong>AND THE LOOKUP IS ON THE BINDING TABLE, NOT ON THE SESSION ROW.</strong> The
 * binding table holds one row per (tenant, national number), and the row says which
 * session owns that number. The session row does not carry the national hash, and the
 * reason is a timing fact: the number is written to the session row when the code is
 * ISSUED, but the rule may only be decided when the number is PROVED — and a unique
 * constraint on the session row fired at the wrong moment, refusing the customer with a
 * database error instead of the rule's answer. See
 * {@code db/migration/session/V24__one_kyc_per_phone_per_bank.sql}.
 */
@Repository
public class DuplicateKycRepository {

    /**
     * The binding for this national hash at this bank.
     *
     * <p><strong>AND THE SUPERSEDED SESSIONS ARE NOT IN THE LIST.</strong> A superseded
     * session is a shell — it is not the customer's journey — and it must not be offered
     * as one. They are excluded in the statement rather than filtered afterwards, so the
     * list cannot contain one by accident.
     */
    private static final String FIND_BY_NATIONAL_HASH_SQL = """
            SELECT b.session_id, b.client_id, s.status, s.expires_at, s.created_at
            FROM session.kyc_phone_bindings b
            JOIN session.kyc_sessions s ON s.id = b.session_id
            WHERE b.client_id = ? AND b.national_phone_hash = ?
              AND s.status <> 'SUPERSEDED'
            ORDER BY s.created_at DESC
            """;

    /**
     * The status update that marks a session superseded.
     *
     * <p><strong>IT IS GUARDED BY THE STATUS IT IS MOVING FROM.</strong> Two things can
     * try to supersede the same session at once — the duplicate rule and the abandonment
     * sweep — and the guard makes the second one a no-op rather than a rewrite.
     *
     * <p><strong>AND AN UPDATE THAT MATCHES NO ROWS IS A SUCCESS IN POSTGRESQL.</strong> It
     * raises nothing. So the caller must check the count, and this method returns it.
     */
    private static final String SUPERSEDE_SQL = """
            UPDATE session.kyc_sessions
            SET status = 'SUPERSEDED', updated_at = ?
            WHERE id = ? AND client_id = ? AND status = 'IN_PROGRESS'
            """;

    /**
     * The statement that moves the live journey's credential to a fresh one.
     *
     * <p><strong>IT IS GUARDED BY THE STATUSES THAT CAN STILL BE PICKED UP.</strong> A
     * journey that has moved on — submitted, failed, superseded — is not one the customer
     * may be handed, and its token must not be reissued. So the statement admits only the
     * live ones, and the customer who arrives for a journey that closed in the meantime is
     * refused rather than given a credential for it.
     */
    private static final String REPLACE_TOKEN_SQL = """
            UPDATE session.kyc_sessions
            SET session_token_hash = ?, updated_at = ?, status = 'IN_PROGRESS'
            WHERE id = ? AND client_id = ?
              AND status IN ('IN_PROGRESS', 'ABANDONED')
            """;

    /**
     * The insert that binds a number to a session.
     *
     * <p><strong>THE UNIQUE CONSTRAINT IS THE DATABASE'S HALF OF THE RULE.</strong> Two
     * customers confirming the same number at the same bank at the same instant would both
     * pass the service's check, and both would try to bind; the second one's INSERT is
     * refused here.
     *
     * <p><strong>AND IT IS AN UPSERT ON THE OWNER, NOT ON THE KEY.</strong> The owner is
     * moved rather than the row refused — because the owner IS moved when the customer
     * arrives through a fresh link and is handed over to their live journey. The
     * constraint on (client_id, national_phone_hash) is the rule's backstop and it still
     * holds: this statement can only ever leave ONE row for that number at that bank.
     */
    private static final String BIND_SQL = """
            INSERT INTO session.kyc_phone_bindings
                (client_id, national_phone_hash, session_id, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (client_id, national_phone_hash)
            DO UPDATE SET session_id = EXCLUDED.session_id,
                          updated_at = EXCLUDED.updated_at
            """;

    /**
     * The statement that releases a binding, so a superseded shell does not hold the
     * number against the journey that is.
     *
     * <p><strong>IT IS GUARDED BY THE OWNER.</strong> Only the session that actually owns
     * the binding can release it — so a shell that never owned the number cannot take it
     * away from the live journey.
     */
    private static final String RELEASE_SQL = """
            UPDATE session.kyc_phone_bindings
            SET updated_at = ?
            WHERE client_id = ? AND national_phone_hash = ? AND session_id = ?
            """;

    /**
     * The statement that moves the binding to the live journey.
     */
    private static final String MOVE_BINDING_SQL = """
            UPDATE session.kyc_phone_bindings
            SET session_id = ?, updated_at = ?
            WHERE client_id = ? AND national_phone_hash = ?
            """;

    private final JdbcTemplate sessionJdbcTemplate;

    public DuplicateKycRepository(
            @Qualifier("sessionJdbcTemplate") JdbcTemplate sessionJdbcTemplate) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
    }

    /**
     * The sessions this tenant already holds for this national hash.
     *
     * @param clientId         the tenant
     * @param nationalHash     the national form's hash
     * @return the sessions, newest first
     */
    public List<ExistingKyc> findByNationalHash(UUID clientId, String nationalHash) {
        return sessionJdbcTemplate.query(FIND_BY_NATIONAL_HASH_SQL,
                (resultSet, rowNum) -> new ExistingKyc(
                        resultSet.getObject("session_id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getString("status"),
                        resultSet.getTimestamp("expires_at") == null
                                ? null
                                : resultSet.getTimestamp("expires_at").toInstant(),
                        resultSet.getTimestamp("created_at") == null
                                ? null
                                : resultSet.getTimestamp("created_at").toInstant()),
                clientId,
                nationalHash);
    }

    /**
     * Marks a session superseded, and reports whether it did.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param now       the moment of the change
     * @return whether the session was moved
     */
    public boolean supersede(UUID clientId, UUID sessionId, Instant now) {
        int changed = sessionJdbcTemplate.update(SUPERSEDE_SQL,
                Timestamp.from(now), sessionId, clientId);
        return changed > 0;
    }

    /**
     * Moves the live journey's credential to a fresh one, so the customer can be handed
     * that journey instead of the empty shell they arrived through.
     *
     * <p>MUST run inside the tenant scope.</p>
     * <p>The table's row-level security policy is enforced by the database, and a write
     * outside the scope matches no rows — silently, which would leave the customer holding
     * a token the database has never heard of.</p>
     *
     * @param clientId  the tenant
     * @param sessionId the live journey
     * @param tokenHash the fresh token's hash
     * @param now       the moment of the replacement
     * @return whether the credential was moved
     */
    public boolean replaceToken(UUID clientId, UUID sessionId, String tokenHash,
            Instant now) {
        int changed = sessionJdbcTemplate.update(REPLACE_TOKEN_SQL,
                tokenHash, Timestamp.from(now), sessionId, clientId);
        return changed > 0;
    }

    /**
     * Binds a number to a session, moving the binding if the number is already bound.
     *
     * <p><strong>MUST run inside the tenant scope.</strong></p>
     * <p>The binding table has a FORCED row-level security policy, and a write outside
     * the scope is refused by the database.</p>
     *
     * @param clientId     the tenant
     * @param nationalHash the national form's hash
     * @param sessionId    the session that owns the number
     * @param now          the moment of the binding
     */
    public void bind(UUID clientId, String nationalHash, UUID sessionId, Instant now) {
        sessionJdbcTemplate.update(BIND_SQL,
                clientId,
                nationalHash,
                sessionId,
                Timestamp.from(now),
                Timestamp.from(now));
    }

    /**
     * Moves the binding for a number to a different session.
     *
     * <p><strong>THIS IS THE HANDOVER.</strong> The customer arrived through a fresh
     * dashboard link, and the number they proved already belongs to an unfinished
     * application at this bank. So the binding moves to the live journey — one row, one
     * owner, and the shell does not hold the number against the journey that is.</p>
     *
     * @param clientId     the tenant
     * @param nationalHash the national form's hash
     * @param sessionId    the session that now owns the number
     * @param now          the moment of the move
     */
    public void moveBinding(UUID clientId, String nationalHash, UUID sessionId,
            Instant now) {
        sessionJdbcTemplate.update(MOVE_BINDING_SQL,
                sessionId, Timestamp.from(now), clientId, nationalHash);
    }

    /**
     * Releases a binding, so a shell that owns the number does not hold it against the
     * journey that is.
     *
     * @param clientId     the tenant
     * @param nationalHash the national form's hash
     * @param sessionId    the session that owns the binding
     * @param now          the moment of the release
     * @return whether a binding was released
     */
    public boolean release(UUID clientId, String nationalHash, UUID sessionId,
            Instant now) {
        int changed = sessionJdbcTemplate.update(RELEASE_SQL,
                Timestamp.from(now), clientId, nationalHash, sessionId);
        return changed > 0;
    }

    /**
     * One session the tenant already holds for this number.
     *
     * @param sessionId the session
     * @param clientId  the tenant
     * @param status    the session's status
     * @param expiresAt when the session's window closes, or null
     * @param createdAt when the session was created, or null
     */
    public record ExistingKyc(
            UUID sessionId,
            UUID clientId,
            String status,
            Instant expiresAt,
            Instant createdAt) {
    }
}
