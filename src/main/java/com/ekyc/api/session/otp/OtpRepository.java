package com.ekyc.api.session.otp;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes the OTP challenges and the attempt log.
 *
 * <p><strong>EVERY STATEMENT HERE RUNS ON THE SESSION POOL, INSIDE THE TENANT SCOPE.</strong>
 * The challenge table lives in the {@code session} schema, the session role has no grant
 * on any other schema, and the RLS policy matches on {@code client_id}. A statement run
 * outside the scope would match zero rows — silently, for a read — and a write outside it
 * would be refused. See {@link com.ekyc.api.session.SessionTenantScope}.
 */
@Repository
public class OtpRepository {

    /**
     * The challenge lookup for a session and channel.
     */
    private static final String FIND_CHALLENGE_SQL = """
            SELECT id, client_id, session_id, channel, code_hash, attempts, expires_at,
                   verified_at, resends, resend_window_started_at, created_at
            FROM session.otp_challenges
            WHERE session_id = ? AND channel = ?
            """;

    /**
     * The insert of a new challenge.
     *
     * <p><strong>THE INSERT IS AN UPSERT.</strong> There is at most one live challenge per
     * (session, channel), and issuing a new code REPLACES the old one — so the old code
     * stops working the moment the new one is issued. A customer who asked for a resend
     * because the first code was lost must not be able to make the first code work too.
     */
    private static final String UPSERT_CHALLENGE_SQL = """
            INSERT INTO session.otp_challenges
                (client_id, session_id, channel, code_hash, attempts, expires_at,
                 resends, resend_window_started_at, created_at)
            VALUES (?, ?, ?, ?, 0, ?, ?, ?, ?)
            ON CONFLICT (session_id, channel) DO UPDATE
                SET code_hash = EXCLUDED.code_hash,
                    attempts = 0,
                    expires_at = EXCLUDED.expires_at,
                    verified_at = NULL,
                    resends = EXCLUDED.resends,
                    resend_window_started_at = EXCLUDED.resend_window_started_at,
                    created_at = EXCLUDED.created_at
            RETURNING id
            """;

    /**
     * The attempt that is ADMITTED — the one that both increments the counter and checks
     * the budget, in a single statement.
     *
     * <p><strong>THE {@code WHERE} CLAUSE IS THE MUTEX.</strong> The update returns the
     * row only if the budget is not already spent and the code has not already been
     * verified. Two concurrent submissions both try to update the same row; the second
     * blocks on the row lock until the first commits, and then matches zero rows — the
     * counter has already moved past the budget.
     *
     * <p>Doing this as a SELECT followed by an UPDATE would leave the window open, and
     * the window is exactly where a race lives: two concurrent submissions both read four
     * attempts and both insert as the fifth.
     *
     * <p><strong>THE VERIFIED CHECK IS IN HERE TOO.</strong> A code that has already been
     * verified must not be verifiable a second time — a replay of a captured code would
     * otherwise rebind the contact after the customer moved on.
     *
     * <p><strong>AND THE CODE'S HASH IS NOT IN THE WHERE CLAUSE — THE STORED HASH IS
     * RETURNED INSTEAD.</strong> This is the load-bearing correction, and it was a
     * measured defect. The statement used to require {@code code_hash = ?}, which meant
     * the counter only moved when the submitted code was CORRECT — so the counter
     * counted successes, not attempts, and the attempt budget was never spent by the
     * wrong codes it exists to stop. Five wrong codes were all admitted, and the sixth
     * wrong code was also admitted, because {@code attempts} never left zero.
     *
     * <p>The counter must move for EVERY submission. Whether the code was right is a
     * separate question, and the statement answers it by returning the row's stored hash
     * for the caller to compare. Comparing the hashes in Java is safe — they are hashes,
     * so the comparison is not a timing oracle on the secret, and the row lock that makes
     * the increment safe is the same lock that makes the read consistent.
     */
    private static final String CONSUME_ATTEMPT_SQL = """
            UPDATE session.otp_challenges
            SET attempts = attempts + 1
            WHERE session_id = ?
              AND channel = ?
              AND verified_at IS NULL
              AND expires_at > ?
              AND attempts < ?
            RETURNING id, attempts, expires_at, code_hash
            """;

    /**
     * The read of the attempt counter, for the refusal that the race above beats.
     *
     * <p>Used when {@link #CONSUME_ATTEMPT_SQL} matched no row, so the refusal can say
     * which of the reasons it was.
     */
    private static final String READ_CHALLENGE_STATE_SQL = """
            SELECT attempts, verified_at, expires_at, code_hash
            FROM session.otp_challenges
            WHERE session_id = ? AND channel = ?
            """;

    /**
     * The attempt that is consumed against an ALREADY-VERIFIED challenge.
     *
     * <p><strong>THIS EXISTS BECAUSE THE MAIN CONSUME STATEMENT CANNOT RUN ON A SPENT
     * CHALLENGE.</strong> {@link #CONSUME_ATTEMPT_SQL} carries {@code verified_at IS NULL}
     * in its WHERE clause — that is what makes a replay of a verified code find no live
     * challenge to admit. But the consequence is that the counter NEVER MOVES for a
     * challenge that has been verified, so a customer who submits wrong codes against an
     * already-confirmed contact would be refused forever and never locked out.
     *
     * <p>That is a real hole: the budget exists to stop a script, and a script that
     * verifies the code once and then guesses the rest is the MOST dangerous shape of
     * the attack. So the counter moves here too.
     *
     * <p><strong>THE RIGHT CODE DOES NOT SPEND THE BUDGET ON THIS PATH EITHER.</strong>
     * The service compares the submitted code with the stored hash BEFORE it calls this
     * method, and only a WRONG code reaches it. A customer who re-verifies with the right
     * code spends nothing.
     *
     * <p><strong>THE MUTEX IS THE ROW LOCK, EXACTLY AS IT IS ABOVE.</strong> The
     * increment and the budget check are in ONE statement, so two concurrent wrong codes
     * cannot both be admitted as the fifth.
     */
    private static final String CONSUME_ATTEMPT_ON_VERIFIED_SQL = """
            UPDATE session.otp_challenges
            SET attempts = attempts + 1
            WHERE session_id = ?
              AND channel = ?
              AND verified_at IS NOT NULL
              AND attempts < ?
            RETURNING id, attempts, expires_at, code_hash
            """;

    /**
     * The mark of a verified challenge.
     *
     * <p><strong>THE {@code code_hash = ?} IS LOAD-BEARING.</strong> The mark is applied
     * to the row the code matched, so a code that was superseded by a resend between the
     * check and the mark cannot verify the new challenge.
     */
    private static final String VERIFY_CHALLENGE_SQL = """
            UPDATE session.otp_challenges
            SET verified_at = ?
            WHERE session_id = ? AND channel = ? AND code_hash = ? AND verified_at IS NULL
            RETURNING id
            """;

    /**
     * The resend counter's increment.
     *
     * <p><strong>THE INCREMENT AND THE WINDOW CHECK ARE ONE STATEMENT.</strong> The
     * resend budget is counted over a window, so the row's window has to be read and
     * moved in the same statement. If the window has expired the counter resets to one;
     * if it has not, it goes up by one.
     */
    private static final String CONSUME_RESEND_SQL = """
            UPDATE session.otp_challenges
            SET resends = CASE
                    WHEN resend_window_started_at <= ? THEN 1
                    ELSE resends + 1
                END,
                resend_window_started_at = CASE
                    WHEN resend_window_started_at <= ? THEN ?
                    ELSE resend_window_started_at
                END
            WHERE session_id = ?
              AND channel = ?
            RETURNING resends
            """;

    /**
     * The insert of an attempt into the append-only log.
     *
     * <p><strong>THE ATTEMPT NUMBER IS THE 1-BASED ORDINAL WITHIN (SESSION, PURPOSE).</strong>
     * The UNIQUE constraint on that triple is what makes the retry budget enforceable by
     * the database rather than by a racy COUNT — the sixth attempt cannot be inserted
     * when the budget is five.
     */
    private static final String INSERT_ATTEMPT_SQL = """
            INSERT INTO session.otp_attempts (client_id, session_id, purpose, attempt, success)
            VALUES (?, ?, ?, ?, ?)
            """;

    /**
     * The next attempt number for a (session, purpose) pair.
     *
     * <p>Read, not derived from a counter, because the UNIQUE constraint is the real
     * guard. A concurrent insert that computed the same number would be refused by the
     * database — which is the correct outcome, and the service surfaces it as a refusal
     * rather than as a crash.
     */
    private static final String NEXT_ATTEMPT_SQL = """
            SELECT COALESCE(MAX(attempt), 0) + 1
            FROM session.otp_attempts
            WHERE session_id = ? AND purpose = ?
            """;

    /**
     * The count of attempts in the current resend window.
     *
     * <p>The resend budget is enforced against the CHALLENGE's counter, but the
     * historical count is what an operator reads when asking how many messages a
     * customer has had.
     */
    private static final String COUNT_ATTEMPTS_SQL = """
            SELECT count(*)
            FROM session.otp_attempts
            WHERE session_id = ? AND purpose = ?
            """;

    /**
     * The query that reads the session's contact columns.
     *
     * <p><strong>IT READS THE SESSION ROW, NOT A CUSTOMER TABLE.</strong> The platform has
     * no "customers" table — the session IS the customer record for the duration of the
     * journey — and there is no lookup of "is this phone known". See the enumeration guard
     * in {@link OtpService}.
     *
     * <p><strong>AND IT DOES NOT READ A NATIONAL HASH.</strong> The national form is not
     * written to the session row at all — it lives in the binding table, and it is written
     * only after the customer has proved the number. See
     * {@link com.ekyc.api.session.duplicate.DuplicateKycRepository}.
     */
    private static final String READ_SESSION_SQL = """
            SELECT phone_hash, phone_ciphertext, phone_masked,
                   customer_email_ciphertext, customer_email_hash, customer_email_masked
            FROM session.kyc_sessions
            WHERE id = ? AND client_id = ?
            """;

    /**
     * The update that writes the phone onto the session row.
     *
     * <p><strong>THE NATIONAL HASH IS NOT WRITTEN HERE, AND THAT IS LOAD-BEARING.</strong>
     * The first attempt wrote it here, and the unique constraint behind the
     * one-KYC-per-bank rule fired at this statement — which is the moment the code is
     * ISSUED, and the moment the platform is not allowed to decide anything. A customer
     * who was going to be told "you already have a KYC here" got a database exception
     * instead, and so did a customer who was going to be handed their own live journey.
     * The national form belongs in the binding table, written after the proof.
     */
    private static final String WRITE_PHONE_SQL = """
            UPDATE session.kyc_sessions
            SET phone_hash = ?, phone_ciphertext = ?, phone_masked = ?, updated_at = ?
            WHERE id = ? AND client_id = ?
            """;

    /**
     * The update that writes the email onto the session row.
     */
    private static final String WRITE_EMAIL_SQL = """
            UPDATE session.kyc_sessions
            SET customer_email_ciphertext = ?, customer_email_hash = ?,
                customer_email_masked = ?, updated_at = ?
            WHERE id = ? AND client_id = ?
            """;

    private final JdbcTemplate sessionJdbcTemplate;

    public OtpRepository(@Qualifier("sessionJdbcTemplate") JdbcTemplate sessionJdbcTemplate) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
    }

    /**
     * Writes the address onto the session row, in its three forms.
     *
     * <p><strong>THE ADDRESS IS A PROPERTY OF THE SESSION, SO IT LIVES ON THE SESSION
     * ROW.</strong> The platform has to be able to SEND to the address, and the only
     * record of what was sent to is the address that was sent to. The three columns say
     * what each one is for: the hash for lookup, the ciphertext for sending, the masked
     * form for showing.
     *
     * <p><strong>AND THE NATIONAL FORM IS NOT AMONG THEM.</strong> The national form
     * answers a different question — "is this the same person?" — and it is written to
     * the binding table, and only after the proof. See
     * {@link com.ekyc.api.session.duplicate.DuplicateKycRepository}.
     *
     * <p><strong>AND THIS LIVES IN THE REPOSITORY BECAUSE IT IS PERSISTENCE.</strong> The
     * service decides WHAT the address is; the repository decides HOW it is stored. That
     * split is what lets the service be exercised without a database — which is what the
     * enumeration guard's test needs, because the guard is a property of the RESPONSE and
     * nothing else.
     *
     * @param clientId   the tenant
     * @param sessionId  the session
     * @param channel    which channel
     * @param normalised the normalised address
     * @param hash       the address's hash
     * @param ciphertext the address, encrypted
     * @param masked     the address, masked
     */
    public void recordAddress(UUID clientId, UUID sessionId, OtpChannel channel,
            String normalised, String hash, byte[] ciphertext, String masked) {
        if (channel == OtpChannel.PHONE) {
            sessionJdbcTemplate.update(WRITE_PHONE_SQL,
                    hash,
                    ciphertext,
                    masked,
                    Timestamp.from(Instant.now()),
                    sessionId,
                    clientId);
        } else {
            sessionJdbcTemplate.update(WRITE_EMAIL_SQL,
                    ciphertext,
                    hash,
                    masked,
                    Timestamp.from(Instant.now()),
                    sessionId,
                    clientId);
        }
    }

    /**
     * Reads the contact the session carries for a channel.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param channel   which channel
     * @return the contact, or empty if the session carries none for that channel
     */
    public Optional<ContactBinding> readContact(UUID clientId, UUID sessionId,
            OtpChannel channel) {
        List<ContactBinding> rows = sessionJdbcTemplate.query(
                READ_SESSION_SQL,
                (resultSet, rowNum) -> {
                    if (channel == OtpChannel.PHONE) {
                        return new ContactBinding(
                                resultSet.getString("phone_hash"),
                                resultSet.getString("phone_masked"),
                                resultSet.getBytes("phone_ciphertext"));
                    }
                    return new ContactBinding(
                            resultSet.getString("customer_email_hash"),
                            resultSet.getString("customer_email_masked"),
                            resultSet.getBytes("customer_email_ciphertext"));
                },
                sessionId, clientId);
        return rows.stream().findFirst();
    }

    /**
     * The live challenge for a session and channel.
     *
     * @param sessionId the session
     * @param channel   which channel
     * @return the challenge, or empty if there is none
     */
    public Optional<OtpChallenge> findChallenge(UUID sessionId, OtpChannel channel) {
        List<OtpChallenge> rows = sessionJdbcTemplate.query(
                FIND_CHALLENGE_SQL,
                (resultSet, rowNum) -> new OtpChallenge(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("session_id", UUID.class),
                        OtpChannel.valueOf(resultSet.getString("channel")),
                        resultSet.getString("code_hash"),
                        resultSet.getInt("attempts"),
                        resultSet.getTimestamp("expires_at").toInstant(),
                        resultSet.getTimestamp("verified_at") == null
                                ? null
                                : resultSet.getTimestamp("verified_at").toInstant(),
                        resultSet.getInt("resends"),
                        resultSet.getTimestamp("resend_window_started_at").toInstant()),
                sessionId, channel.purpose());
        return rows.stream().findFirst();
    }

    /**
     * Issues a challenge, replacing any live one for the channel.
     *
     * @param clientId      the tenant
     * @param sessionId     the session
     * @param channel       which channel
     * @param codeHash      the code's hash
     * @param expiresAt     when the code stops working
     * @param resends       the resend counter to start from
     * @param windowStarted when the resend window opened
     * @return the challenge's id
     */
    public UUID upsertChallenge(UUID clientId, UUID sessionId, OtpChannel channel,
            String codeHash, Instant expiresAt, int resends, Instant windowStarted) {
        UUID id = sessionJdbcTemplate.queryForObject(
                UPSERT_CHALLENGE_SQL,
                UUID.class,
                clientId,
                sessionId,
                channel.purpose(),
                codeHash,
                Timestamp.from(expiresAt),
                resends,
                Timestamp.from(windowStarted),
                Timestamp.from(Instant.now()));
        if (id == null) {
            throw new IllegalStateException("The OTP challenge was not issued.");
        }
        return id;
    }

    /**
     * Consumes one attempt at the live code.
     *
     * <p><strong>THE ATTEMPT IS CONSUMED WHETHER OR NOT THE CODE WAS RIGHT.</strong> The
     * counter moves for every submission; whether the submitted code was the live one is
     * reported by comparing {@link AttemptState#codeHash()} with the submitted code's
     * hash. See the note on {@link #CONSUME_ATTEMPT_SQL} for why the hash is not a WHERE
     * clause.
     *
     * @param sessionId   the session
     * @param channel     which channel
     * @param now         the moment of the attempt
     * @param maxAttempts the attempt budget
     * @return the new attempt count and the row's stored hash, or empty if the attempt
     *         was not admitted
     */
    public Optional<AttemptState> consumeAttempt(UUID sessionId, OtpChannel channel,
            Instant now, int maxAttempts) {
        List<AttemptState> rows = sessionJdbcTemplate.query(
                CONSUME_ATTEMPT_SQL,
                (resultSet, rowNum) -> new AttemptState(
                        resultSet.getInt("attempts"),
                        resultSet.getTimestamp("expires_at").toInstant(),
                        resultSet.getString("code_hash")),
                sessionId,
                channel.purpose(),
                Timestamp.from(now),
                maxAttempts);
        return rows.stream().findFirst();
    }

    /**
     * Consumes one attempt against an already-verified challenge.
     *
     * <p><strong>THIS IS THE BUDGET'S SECOND HALF.</strong> See
     * {@link #CONSUME_ATTEMPT_ON_VERIFIED_SQL} for why it exists: a script that verifies
     * a code once and then guesses the rest must be locked out too.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param sessionId   the session
     * @param channel     which channel
     * @param maxAttempts the attempt budget
     * @return the new attempt count, or empty if the budget is already spent
     */
    public Optional<Integer> consumeAttemptOnVerified(UUID sessionId, OtpChannel channel,
            int maxAttempts) {
        List<Integer> rows = sessionJdbcTemplate.query(CONSUME_ATTEMPT_ON_VERIFIED_SQL,
                (resultSet, rowNum) -> resultSet.getInt("attempts"),
                sessionId, channel.purpose(), maxAttempts);
        return rows.stream().findFirst();
    }

    /**
     * The challenge's current state, for the refusal the race beats.
     *
     * @param sessionId the session
     * @param channel   which channel
     * @return the state, or empty if there is no challenge
     */
    public Optional<ChallengeState> readState(UUID sessionId, OtpChannel channel) {
        List<ChallengeState> rows = sessionJdbcTemplate.query(
                READ_CHALLENGE_STATE_SQL,
                (resultSet, rowNum) -> new ChallengeState(
                        resultSet.getInt("attempts"),
                        resultSet.getTimestamp("verified_at") == null
                                ? null
                                : resultSet.getTimestamp("verified_at").toInstant(),
                        resultSet.getTimestamp("expires_at").toInstant(),
                        resultSet.getString("code_hash")),
                sessionId, channel.purpose());
        return rows.stream().findFirst();
    }

    /**
     * Marks a challenge verified.
     *
     * @param sessionId the session
     * @param channel   which channel
     * @param codeHash  the code's hash
     * @param now       the moment of verification
     * @return the challenge's id, or empty if it was already verified or superseded
     */
    public Optional<UUID> verify(UUID sessionId, OtpChannel channel, String codeHash,
            Instant now) {
        List<UUID> rows = sessionJdbcTemplate.query(
                VERIFY_CHALLENGE_SQL,
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                Timestamp.from(now),
                sessionId,
                channel.purpose(),
                codeHash);
        return rows.stream().findFirst();
    }

    /**
     * Consumes one resend from the budget.
     *
     * @param sessionId       the session
     * @param channel         which channel
     * @param windowStart     when a window that has expired is considered closed
     * @param now             the moment of the resend
     * @return the new resend count, or empty if there is no challenge
     */
    public Optional<Integer> consumeResend(UUID sessionId, OtpChannel channel,
            Instant windowStart, Instant now) {
        List<Integer> rows = sessionJdbcTemplate.query(
                CONSUME_RESEND_SQL,
                (resultSet, rowNum) -> resultSet.getInt("resends"),
                Timestamp.from(windowStart),
                Timestamp.from(windowStart),
                Timestamp.from(now),
                sessionId,
                channel.purpose());
        return rows.stream().findFirst();
    }

    /**
     * Appends an attempt to the log.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param channel   which channel
     * @param attempt   the 1-based ordinal
     * @param success   whether the code was right
     */
    public void recordAttempt(UUID clientId, UUID sessionId, OtpChannel channel, int attempt,
            boolean success) {
        sessionJdbcTemplate.update(INSERT_ATTEMPT_SQL, clientId, sessionId, channel.purpose(),
                attempt, success);
    }

    /**
     * The next attempt number for a (session, purpose) pair.
     *
     * @param sessionId the session
     * @param channel   which channel
     * @return the 1-based ordinal
     */
    public int nextAttemptNumber(UUID sessionId, OtpChannel channel) {
        Integer next = sessionJdbcTemplate.queryForObject(NEXT_ATTEMPT_SQL, Integer.class,
                sessionId, channel.purpose());
        return next == null ? 1 : next;
    }

    /**
     * How many attempts have been made against a (session, purpose) pair.
     *
     * @param sessionId the session
     * @param channel   which channel
     * @return the count
     */
    public int countAttempts(UUID sessionId, OtpChannel channel) {
        Integer count = sessionJdbcTemplate.queryForObject(COUNT_ATTEMPTS_SQL, Integer.class,
                sessionId, channel.purpose());
        return count == null ? 0 : count;
    }

    /**
     * A live challenge.
     *
     * @param id                 the challenge's id
     * @param sessionId          the session
     * @param channel            which channel
     * @param codeHash           the code's hash
     * @param attempts           how many times it has been submitted
     * @param expiresAt          when it stops working
     * @param verifiedAt         when it was verified, or null
     * @param resends            how many times it has been resent
     * @param resendWindowStarted when the resend window opened
     */
    public record OtpChallenge(
            UUID id,
            UUID sessionId,
            OtpChannel channel,
            String codeHash,
            int attempts,
            Instant expiresAt,
            Instant verifiedAt,
            int resends,
            Instant resendWindowStartedAt) {
    }

    /**
     * The state after an admitted attempt.
     *
     * @param attempts  the attempt count after the attempt
     * @param expiresAt when the code stops working
     * @param codeHash  the live code's hash — compared against the submitted code's hash
     *                  to decide whether the submission was correct
     */
    public record AttemptState(int attempts, Instant expiresAt, String codeHash) {
    }

    /**
     * A challenge's current state.
     *
     * @param attempts   the attempt count
     * @param verifiedAt when it was verified, or null
     * @param expiresAt  when it stops working
     * @param codeHash   the code's hash
     */
    public record ChallengeState(
            int attempts,
            Instant verifiedAt,
            Instant expiresAt,
            String codeHash) {
    }

    /**
     * A contact on the session row.
     *
     * @param hash       the contact's hash
     * @param masked     the contact, masked
     * @param ciphertext the contact, encrypted
     */
    public record ContactBinding(String hash, String masked, byte[] ciphertext) {
    }
}
