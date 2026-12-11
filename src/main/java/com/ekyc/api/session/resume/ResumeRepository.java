package com.ekyc.api.session.resume;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes the resume tokens and the resume OTP challenges.
 *
 * <p><strong>EVERY STATEMENT HERE RUNS ON THE SESSION POOL, INSIDE THE TENANT SCOPE —
 * EXCEPT THE ONE THAT CANNOT BE.</strong> The resume token is presented before the tenant
 * is known, so its lookup goes through the SECURITY DEFINER function
 * {@code session.resolve_resume_token}, exactly as the handoff code's lookup goes through
 * {@code session.find_by_handoff_code}. Everything else is tenant-scoped.
 */
@Repository
public class ResumeRepository {

    /**
     * The resume-token lookup — a call to the SECURITY DEFINER function, NOT a query on
     * the table.
     *
     * <p><strong>WHY A FUNCTION AND NOT A SELECT.</strong> The resume token is presented
     * before the tenant is known — the token RESOLVES to the session, and the session
     * carries the tenant — so {@code app.client_id} has never been set and the table's RLS
     * policy matches no rows. Querying the table directly returned zero rows for every
     * token, including a valid one. The reasoning for SECURITY DEFINER rather than a
     * BYPASSRLS role is in {@code client/V2__create_api_keys.sql}.
     */
    private static final String RESOLVE_TOKEN_SQL = """
            SELECT id, client_id, session_id, channel, expires_at, used_at
            FROM session.resolve_resume_token(?)
            """;

    /**
     * The insert of a resume token.
     */
    private static final String INSERT_TOKEN_SQL = """
            INSERT INTO session.resume_tokens
                (client_id, session_id, token_hash, channel, expires_at, created_at)
            VALUES (?, ?, ?, ?, ?, ?)
            RETURNING id
            """;

    /**
     * The atomic redemption of a resume token.
     *
     * <p><strong>THE {@code used_at IS NULL} IN THE WHERE CLAUSE IS THE SINGLE-USE
     * MUTEX.</strong> The update marks the token spent and returns the session's identity,
     * all in one statement. Two concurrent redemptions of the same token both try to update
     * the same row; the second blocks on the row lock until the first commits, and then
     * matches zero rows — because {@code used_at} has already been set. So exactly one
     * redemption can ever succeed, and the loser sees a row count of zero and gets the
     * generic refusal.
     *
     * <p>Doing this as a SELECT followed by an UPDATE would leave the window open, and the
     * window is exactly where a race lives.
     */
    private static final String REDEEM_TOKEN_SQL = """
            UPDATE session.resume_tokens
            SET used_at = ?
            WHERE client_id = ?
              AND token_hash = ?
              AND used_at IS NULL
              AND expires_at > ?
            RETURNING id, session_id
            """;

    /**
     * The lookup for the resume OTP challenge.
     */
    private static final String FIND_CHALLENGE_SQL = """
            SELECT id, client_id, session_id, phone_hash, code_hash, attempts, expires_at,
                   verified_at, resends, resend_window_started_at, created_at
            FROM session.resume_otp_challenges
            WHERE session_id = ? AND phone_hash = ?
            """;

    /**
     * The insert of a resume OTP challenge — an upsert.
     *
     * <p><strong>AT MOST ONE LIVE CHALLENGE PER (SESSION, PHONE).</strong> Issuing a new
     * code REPLACES the old one, so a customer who asks for a resend because the first
     * code was lost cannot make the first code work as well.
     */
    private static final String UPSERT_CHALLENGE_SQL = """
            INSERT INTO session.resume_otp_challenges
                (client_id, session_id, phone_hash, code_hash, attempts, expires_at,
                 resends, resend_window_started_at, created_at)
            VALUES (?, ?, ?, ?, 0, ?, ?, now(), ?)
            ON CONFLICT (session_id, phone_hash) DO UPDATE
                SET code_hash = EXCLUDED.code_hash,
                    attempts = 0,
                    expires_at = EXCLUDED.expires_at,
                    verified_at = NULL,
                    resends = EXCLUDED.resends,
                    created_at = EXCLUDED.created_at
            RETURNING id
            """;

    /**
     * The attempt that is ADMITTED — the one that both increments the counter and checks
     * the budget, in a single statement.
     *
     * <p><strong>THE {@code WHERE} CLAUSE IS THE MUTEX, AND THE HASH IS NOT IN IT.</strong>
     * The counter moves for EVERY submission — right code or wrong — because the budget
     * exists to limit wrong guesses. Whether the submitted code was the live one is
     * answered by returning the row's stored hash for the caller to compare.
     *
     * <p>This is the same correction task 8.3's OTP module made: a counter whose increment
     * carried {@code code_hash = ?} counted SUCCESSES, not attempts, and the brute-force
     * lockout did not exist.
     */
    private static final String CONSUME_ATTEMPT_SQL = """
            UPDATE session.resume_otp_challenges
            SET attempts = attempts + 1
            WHERE session_id = ?
              AND phone_hash = ?
              AND verified_at IS NULL
              AND expires_at > ?
              AND attempts < ?
            RETURNING id, attempts, expires_at, code_hash
            """;

    /**
     * The read of the challenge's state, for the refusal the race above beats.
     */
    private static final String READ_CHALLENGE_STATE_SQL = """
            SELECT attempts, verified_at, expires_at, code_hash
            FROM session.resume_otp_challenges
            WHERE session_id = ? AND phone_hash = ?
            """;

    /**
     * The mark of a verified challenge.
     *
     * <p><strong>THE {@code code_hash = ?} IS LOAD-BEARING.</strong> The mark is applied to
     * the row the code matched, so a code superseded by a resend between the check and the
     * mark cannot verify the new challenge.
     */
    private static final String VERIFY_CHALLENGE_SQL = """
            UPDATE session.resume_otp_challenges
            SET verified_at = ?
            WHERE session_id = ? AND phone_hash = ? AND code_hash = ? AND verified_at IS NULL
            RETURNING id
            """;

    /**
     * The resend counter's increment — and the budget's check, in ONE statement.
     *
     * <p><strong>THE BUDGET IS IN THE WHERE CLAUSE, AND THAT IS THE WHOLE POINT.</strong>
     * The statement increments the counter and refuses the resend that would exceed the
     * budget in the same breath, so two concurrent resends cannot both be admitted as the
     * third.
     *
     * <p><strong>THE WINDOW CHECK IS IN THE CASE, NOT IN THE WHERE CLAUSE.</strong> If the
     * window has expired the counter resets to one and the resend is admitted; if it has
     * not, the counter goes up by one and the budget applies. So the window's expiry
     * makes the budget whole again, which is what "three per hour" means.
     */
    private static final String CONSUME_RESEND_SQL = """
            UPDATE session.resume_otp_challenges
            SET resends = CASE
                    WHEN resend_window_started_at <= ? THEN 1
                    ELSE resends + 1
                END,
                resend_window_started_at = CASE
                    WHEN resend_window_started_at <= ? THEN ?
                    ELSE resend_window_started_at
                END
            WHERE session_id = ?
              AND phone_hash = ?
              AND (
                    resend_window_started_at <= ?
                    OR resends < ?
                  )
            RETURNING resends
            """;

    /**
     * The sessions that carry a given phone hash, for a tenant.
     *
     * <p><strong>THIS IS A PRE-TENANT-SCOPED LOOKUP, AND IT IS NOT ONE.</strong> The
     * resume OTP fallback begins with the customer typing their phone number — and the
     * tenant is not known at that point, because the caller has no credential at all. So
     * this lookup cannot be a plain SELECT on {@code session.kyc_sessions}: with no
     * {@code app.client_id} set, the forced RLS policy matches no rows.
     *
     * <p>Instead the lookup goes through a SECURITY DEFINER function that returns ONLY the
     * session ids whose bound phone matches — and nothing about the phone itself. The
     * caller learns which sessions a phone could resume, which is exactly what it needs to
     * send a code, and nothing more.
     */
    private static final String FIND_SESSIONS_BY_PHONE_SQL = """
            SELECT id, client_id
            FROM session.find_sessions_by_phone_hash(?)
            """;

    /**
     * The sessions a phone number is bound to, in EVERY status.
     *
     * <p><strong>THIS IS A DIFFERENT FUNCTION FROM THE ONE ABOVE, AND THE DIFFERENCE IS
     * THE POINT.</strong> The function above answers "which LIVE sessions could this phone
     * resume?" and filters on {@code status = 'IN_PROGRESS'} — which is what makes it safe
     * for the enumeration-guarded path, where a caller must not learn whether a phone
     * belongs to a decided application.
     *
     * <p>This one answers "what is this phone bound to, and what state is each in?", and
     * it returns EVERY status. The resume-after-cancel flow needs that, because the two
     * situations it must tell apart look identical to the narrow function: a session the
     * customer abandoned is {@code ABANDONED}, and a session whose application was
     * submitted is {@code PENDING_MAKER}. Neither is {@code IN_PROGRESS}, so the narrow
     * function hides both — and the customer who abandoned their journey (the one who most
     * needs to resume) is exactly the customer the narrow function cannot find.
     *
     * <p><strong>THE CALLER HAS ALREADY PROVED OWNERSHIP BEFORE CALLING THIS.</strong> It
     * is used on the path where the customer has just verified an OTP sent to that
     * number, which is why it is safe for it to answer a question the narrow function
     * must not.
     */
    private static final String FIND_SESSIONS_BY_PHONE_ALL_STATUSES_SQL = """
            SELECT id, client_id, status, expires_at
            FROM session.find_sessions_by_phone_hash_all_statuses(?)
            """;

    /**
     * The latest SUCCESSFUL result for a step — the saved data the customer gave.
     *
     * <p><strong>THE STATUS PREDICATE IS NOT OPTIONAL.</strong> A step that was attempted
     * three times and failed twice has three result rows, and the LAST one is not
     * necessarily the successful one. The resume must show the customer what they
     * successfully submitted, so the row read is the latest one whose status is
     * {@code SUCCESS} — not the latest row of any kind.
     */
    private static final String FIND_SUCCESS_RESULT_SQL = """
            SELECT step_type, result
            FROM session.step_results
            WHERE session_id = ? AND step_type = ? AND status = 'SUCCESS'
            ORDER BY created_at DESC
            LIMIT 1
            """;

    /**
     * The replacement of the session's token hash.
     *
     * <p><strong>THE WHERE CLAUSE IS THE GUARD, AND IT ADMITS TWO STATUSES, NOT
     * ONE.</strong>
     *
     * <p>The session must be resumable: {@code IN_PROGRESS} (the journey is running)
     * or {@code ABANDONED} (the customer walked away, or the session expired, and the
     * journey is still resumable). PRD §5.5 says "The customer may abandon at any
     * point. They can return later and resume" — and the resume link exists
     * <em>precisely</em> for the customer who walked away. A guard that admitted only
     * {@code IN_PROGRESS} would kill the abandoned customer's only way back.
     *
     * <p>So the guard is "resumable", not "live". A session that COMPLETED between the
     * redemption and this write is still not given a fresh token, and a session that
     * completed long ago is not resurrected by a stale resume link — because neither
     * {@code PENDING_MAKER} nor {@code ACCEPTED} nor {@code REJECTED} nor
     * {@code FAILED} is in the list.
     *
     * <p><strong>AND A RESUMED SESSION BECOMES {@code IN_PROGRESS} AGAIN.</strong> The
     * customer came back. The journey is live again, and the bank must read it as
     * live — a session that says ABANDONED while the customer is actively working
     * through it is a record of a journey that is happening.
     *
     * <p><strong>IT REPLACES THE HASH; IT NEVER ADDS A SECOND ONE.</strong> The row
     * carries ONE session token. A resumed session gets a FRESH one and the old hash is
     * overwritten, so there is never a second live credential for the same session and
     * the token the customer had before they abandoned the journey stops working.
     */
    private static final String REPLACE_SESSION_TOKEN_SQL = """
            UPDATE session.kyc_sessions
            SET session_token_hash = ?, updated_at = ?, status = 'IN_PROGRESS'
            WHERE id = ? AND client_id = ?
              AND status IN ('IN_PROGRESS', 'ABANDONED')
            """;

    /**
     * The session's own identity, for the resume's response.
     */
    private static final String FIND_SESSION_SQL = """
            SELECT id, customer_reference, status, current_step, current_step_index,
                   config_version_id, expires_at, created_at
            FROM session.kyc_sessions
            WHERE id = ? AND client_id = ?
            """;

    private final JdbcTemplate sessionJdbcTemplate;

    public ResumeRepository(@Qualifier("sessionJdbcTemplate") JdbcTemplate sessionJdbcTemplate) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
    }

    /**
     * Resolves a resume token to the session it resumes.
     *
     * <p><strong>THIS RUNS OUTSIDE THE TENANT SCOPE, AND THAT IS WHY IT IS A FUNCTION.</strong>
     * The tenant is not known until the token is resolved, so {@code app.client_id} has
     * never been set and the table's RLS policy matches no rows.
     *
     * @param tokenHash the token's hash
     * @return the target, or empty if no token carries that hash
     */
    public Optional<ResumeTokenTarget> resolveToken(String tokenHash) {
        List<ResumeTokenTarget> rows = sessionJdbcTemplate.query(RESOLVE_TOKEN_SQL,
                (resultSet, rowNum) -> new ResumeTokenTarget(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getObject("session_id", UUID.class),
                        resultSet.getString("channel"),
                        resultSet.getTimestamp("expires_at").toInstant(),
                        resultSet.getTimestamp("used_at") == null
                                ? null
                                : resultSet.getTimestamp("used_at").toInstant()),
                tokenHash);
        return rows.stream().findFirst();
    }

    /**
     * Issues a resume token.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId   the tenant
     * @param sessionId  the session the token resumes
     * @param tokenHash  the token's hash
     * @param channel    how the customer is given the token
     * @param expiresAt  when the token stops working
     * @return the token's id
     */
    public UUID insertToken(UUID clientId, UUID sessionId, String tokenHash, String channel,
            Instant expiresAt) {
        UUID id = sessionJdbcTemplate.queryForObject(INSERT_TOKEN_SQL, UUID.class,
                clientId, sessionId, tokenHash, channel,
                Timestamp.from(expiresAt), Timestamp.from(Instant.now()));
        if (id == null) {
            throw new IllegalStateException("The resume token was not issued.");
        }
        return id;
    }

    /**
     * Redeems a resume token — atomically, and only once.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId  the tenant
     * @param tokenHash the token's hash
     * @param now       the moment of redemption
     * @return the session the token resumes, or empty if the token was unknown, expired or
     *         already spent
     */
    public Optional<UUID> redeemToken(UUID clientId, String tokenHash, Instant now) {
        List<UUID> rows = sessionJdbcTemplate.query(REDEEM_TOKEN_SQL,
                (resultSet, rowNum) -> resultSet.getObject("session_id", UUID.class),
                Timestamp.from(now), clientId, tokenHash, Timestamp.from(now));
        return rows.stream().findFirst();
    }

    /**
     * Replaces the session's token hash with a fresh one.
     *
     * <p><strong>MUST run inside the tenant scope, on the SAME connection as the
     * redemption.</strong> A second scope would open a second transaction on a second
     * connection — and on that connection the tenant setting would not be in place for
     * the statement's transaction, so the forced RLS policy would make the row invisible
     * and the UPDATE would match ZERO ROWS and write nothing, silently. The customer
     * would hold a token the database has never heard of.
     *
     * <p>This is the D73-class defect: the tenant setting landing on the wrong
     * connection, failing silently for exactly the same reason.
     *
     * @param clientId     the tenant
     * @param sessionId    the session
     * @param tokenHash    the fresh token's hash
     * @param now          the moment of the replacement
     * @return true if a row was replaced, false if the session was not live
     */
    public boolean replaceSessionToken(UUID clientId, UUID sessionId, String tokenHash,
            Instant now) {
        int rows = sessionJdbcTemplate.update(REPLACE_SESSION_TOKEN_SQL,
                tokenHash, Timestamp.from(now), sessionId, clientId);
        return rows == 1;
    }

    /**
     * The sessions a phone number could resume.
     *
     * <p><strong>THIS IS A PRE-TENANT-SCOPED LOOKUP, AND IT IS THE ONLY ONE THE RESUME
     * FLOW MAKES.</strong> See {@link #FIND_SESSIONS_BY_PHONE_SQL}.
     *
     * @param phoneHash the phone's hash
     * @return the candidate sessions
     */
    public List<PhoneSession> findSessionsByPhoneHash(String phoneHash) {
        return sessionJdbcTemplate.query(FIND_SESSIONS_BY_PHONE_SQL,
                (resultSet, rowNum) -> new PhoneSession(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class)),
                phoneHash);
    }

    /**
     * The sessions a phone number is bound to, in every status.
     *
     * <p><strong>THIS IS A PRE-TENANT-SCOPED LOOKUP.</strong> The phone number is
     * presented before the tenant is known — the number resolves to the session, and the
     * session carries the tenant — so {@code app.client_id} has never been set and the
     * table's RLS policy matches no rows. See
     * {@link #FIND_SESSIONS_BY_PHONE_ALL_STATUSES_SQL}.
     *
     * @param phoneHash the phone's hash
     * @return every session that phone is bound to, newest first
     */
    public List<PhoneSession> findSessionsByPhoneHashAllStatuses(String phoneHash) {
        return sessionJdbcTemplate.query(FIND_SESSIONS_BY_PHONE_ALL_STATUSES_SQL,
                (resultSet, rowNum) -> new PhoneSession(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getString("status"),
                        resultSet.getTimestamp("expires_at") == null
                                ? null
                                : resultSet.getTimestamp("expires_at").toInstant()),
                phoneHash);
    }

    /**
     * The saved result of a step the customer completed.
     *
     * <p><strong>MUST run inside the tenant scope.</strong>
     *
     * @param sessionId the session
     * @param stepType  the step
     * @return the step's payload, or empty if the step has no successful result
     */
    public Optional<SavedResult> findSavedResult(UUID sessionId, String stepType) {
        List<SavedResult> rows = sessionJdbcTemplate.query(FIND_SUCCESS_RESULT_SQL,
                (resultSet, rowNum) -> new SavedResult(
                        resultSet.getString("step_type"),
                        resultSet.getString("result")),
                sessionId, stepType);
        return rows.stream().findFirst();
    }

    /**
     * Reads a session, scoped to the tenant.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the session's identity, or empty if this tenant has no such session
     */
    public Optional<SessionIdentity> findSession(UUID clientId, UUID sessionId) {
        List<SessionIdentity> rows = sessionJdbcTemplate.query(FIND_SESSION_SQL,
                (resultSet, rowNum) -> new SessionIdentity(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("customer_reference"),
                        resultSet.getString("status"),
                        resultSet.getString("current_step"),
                        resultSet.getInt("current_step_index"),
                        resultSet.getObject("config_version_id", UUID.class),
                        resultSet.getTimestamp("expires_at").toInstant(),
                        resultSet.getTimestamp("created_at").toInstant()),
                sessionId, clientId);
        return rows.stream().findFirst();
    }

    /**
     * The live challenge for a session and phone.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param sessionId the session
     * @param phoneHash the phone's hash
     * @return the challenge, or empty if there is none
     */
    public Optional<ResumeChallenge> findChallenge(UUID sessionId, String phoneHash) {
        List<ResumeChallenge> rows = sessionJdbcTemplate.query(FIND_CHALLENGE_SQL,
                (resultSet, rowNum) -> new ResumeChallenge(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("session_id", UUID.class),
                        resultSet.getString("phone_hash"),
                        resultSet.getString("code_hash"),
                        resultSet.getInt("attempts"),
                        resultSet.getTimestamp("expires_at").toInstant(),
                        resultSet.getTimestamp("verified_at") == null
                                ? null
                                : resultSet.getTimestamp("verified_at").toInstant(),
                        resultSet.getInt("resends"),
                        resultSet.getTimestamp("resend_window_started_at").toInstant()),
                sessionId, phoneHash);
        return rows.stream().findFirst();
    }

    /**
     * Issues a challenge, replacing any live one for the phone.
     *
     * <p><strong>IT DOES NOT TOUCH {@code resend_window_started_at} ON CONFLICT.</strong>
     * The resend window belongs to {@link #CONSUME_RESEND_SQL}, which is the statement
     * that owns the resend budget and therefore the statement that owns the window. If
     * the upsert reset the window on every issue, the window would slide forward with
     * each resend and "three resends per hour" would become "three resends per rolling
     * hour measured from the last one" — a budget that never actually runs out.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param phoneHash the phone's hash
     * @param codeHash  the code's hash
     * @param expiresAt when the code stops working
     * @param resends   the resend counter to write
     * @return the challenge's id
     */
    public UUID upsertChallenge(UUID clientId, UUID sessionId, String phoneHash, String codeHash,
            Instant expiresAt, int resends) {
        UUID id = sessionJdbcTemplate.queryForObject(UPSERT_CHALLENGE_SQL, UUID.class,
                clientId, sessionId, phoneHash, codeHash,
                Timestamp.from(expiresAt), resends,
                Timestamp.from(Instant.now()));
        if (id == null) {
            throw new IllegalStateException("The resume OTP challenge was not issued.");
        }
        return id;
    }

    /**
     * Consumes one attempt at the live code.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param sessionId   the session
     * @param phoneHash   the phone's hash
     * @param now         the moment of the attempt
     * @param maxAttempts the attempt budget
     * @return the new attempt count and the row's stored hash, or empty if the attempt was
     *         not admitted
     */
    public Optional<AttemptState> consumeAttempt(UUID sessionId, String phoneHash, Instant now,
            int maxAttempts) {
        List<AttemptState> rows = sessionJdbcTemplate.query(CONSUME_ATTEMPT_SQL,
                (resultSet, rowNum) -> new AttemptState(
                        resultSet.getInt("attempts"),
                        resultSet.getTimestamp("expires_at").toInstant(),
                        resultSet.getString("code_hash")),
                sessionId, phoneHash, Timestamp.from(now), maxAttempts);
        return rows.stream().findFirst();
    }

    /**
     * The challenge's current state, for the refusal the race beats.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param sessionId the session
     * @param phoneHash the phone's hash
     * @return the state, or empty if there is no challenge
     */
    public Optional<ChallengeState> readState(UUID sessionId, String phoneHash) {
        List<ChallengeState> rows = sessionJdbcTemplate.query(READ_CHALLENGE_STATE_SQL,
                (resultSet, rowNum) -> new ChallengeState(
                        resultSet.getInt("attempts"),
                        resultSet.getTimestamp("verified_at") == null
                                ? null
                                : resultSet.getTimestamp("verified_at").toInstant(),
                        resultSet.getTimestamp("expires_at").toInstant(),
                        resultSet.getString("code_hash")),
                sessionId, phoneHash);
        return rows.stream().findFirst();
    }

    /**
     * Marks a challenge verified.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param sessionId the session
     * @param phoneHash the phone's hash
     * @param codeHash  the code's hash
     * @param now       the moment of verification
     * @return the challenge's id, or empty if it was already verified or superseded
     */
    public Optional<UUID> verify(UUID sessionId, String phoneHash, String codeHash, Instant now) {
        List<UUID> rows = sessionJdbcTemplate.query(VERIFY_CHALLENGE_SQL,
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                Timestamp.from(now), sessionId, phoneHash, codeHash);
        return rows.stream().findFirst();
    }

    /**
     * Consumes one resend from the budget.
     *
     * <p><strong>MUST run inside the tenant scope.</strong>
     *
     * <p><strong>THE RETURN IS EMPTY WHEN THE BUDGET IS SPENT, AND THAT IS THE REFUSAL.</strong>
     * The statement matches no row when the window is open and the counter has already
     * reached the budget, so an empty result is the database refusing the resend — not a
     * missing challenge. The two are distinguished by whether a challenge exists at all,
     * which the caller reads separately.
     *
     * @param sessionId   the session
     * @param phoneHash   the phone's hash
     * @param windowStart when a window that has expired is considered closed
     * @param now         the moment of the resend
     * @param maxResends  the resend budget
     * @return the new resend count, or empty if the budget is spent
     */
    public Optional<Integer> consumeResend(UUID sessionId, String phoneHash, Instant windowStart,
            Instant now, int maxResends) {
        List<Integer> rows = sessionJdbcTemplate.query(CONSUME_RESEND_SQL,
                (resultSet, rowNum) -> resultSet.getInt("resends"),
                Timestamp.from(windowStart), Timestamp.from(windowStart), Timestamp.from(now),
                sessionId, phoneHash, Timestamp.from(windowStart), maxResends);
        return rows.stream().findFirst();
    }

    /**
     * What a resume token points at.
     *
     * @param tokenId   the token's id
     * @param clientId  the tenant the token belongs to
     * @param sessionId the session the token resumes
     * @param channel   how the customer was given the token
     * @param expiresAt when the token stops working
     * @param usedAt    when the token was spent, or null if it has not been
     */
    public record ResumeTokenTarget(
            UUID tokenId,
            UUID clientId,
            UUID sessionId,
            String channel,
            Instant expiresAt,
            Instant usedAt) {
    }

    /**
     * A session a phone number could resume.
     *
     * <p><strong>THE STATUS AND THE EXPIRY ARE ON THIS RECORD BECAUSE THE RESUME NEEDS TO
     * TELL THE CUSTOMER WHY THEY CANNOT CONTINUE.</strong> "That code is not correct" is
     * the wrong answer to a customer whose application was decided last week, and it is
     * the wrong answer to a customer whose session expired. Both of those are facts about
     * the session, and the session is what this record names.
     *
     * <p>The narrow lookup — {@link #FIND_SESSIONS_BY_PHONE_SQL} — returns only the
     * session's id and its tenant, because the enumeration guard needs nothing more. So
     * the status and the expiry are null on that path, and every reader of them must
     * treat null as "not read" rather than as "unknown".
     *
     * @param sessionId the session
     * @param clientId  the tenant it belongs to
     * @param status    the session's status, or null when it was not read
     * @param expiresAt when the session expires, or null when it was not read
     */
    public record PhoneSession(
            UUID sessionId,
            UUID clientId,
            String status,
            Instant expiresAt) {

        /**
         * A candidate whose status and expiry were not read.
         *
         * @param sessionId the session
         * @param clientId  the tenant it belongs to
         */
        public PhoneSession(UUID sessionId, UUID clientId) {
            this(sessionId, clientId, null, null);
        }
    }

    /**
     * A step's saved result — what the customer submitted.
     *
     * @param stepType which step
     * @param result   the payload, as JSON
     */
    public record SavedResult(String stepType, String result) {
    }

    /**
     * A session's identity, as the resume's response carries it.
     *
     * @param sessionId          the session's identifier
     * @param customerReference  the bank's identifier for the customer
     * @param status             the session's status
     * @param currentStep        the step the customer is on, or null
     * @param currentStepIndex   the index of that step
     * @param configVersionId    the PINNED configuration version
     * @param expiresAt          when the session expires
     * @param createdAt          when the session was created
     */
    public record SessionIdentity(
            UUID sessionId,
            String customerReference,
            String status,
            String currentStep,
            int currentStepIndex,
            UUID configVersionId,
            Instant expiresAt,
            Instant createdAt) {
    }

    /**
     * A live resume challenge.
     *
     * @param id                 the challenge's id
     * @param sessionId          the session
     * @param phoneHash          the phone's hash
     * @param codeHash           the code's hash
     * @param attempts           how many times it has been submitted
     * @param expiresAt          when the code stops working
     * @param verifiedAt         when it was verified, or null
     * @param resends            how many times it has been resent
     * @param resendWindowStarted when the resend window opened
     */
    public record ResumeChallenge(
            UUID id,
            UUID sessionId,
            String phoneHash,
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
     */
    public record AttemptState(int attempts, Instant expiresAt, String codeHash) {
    }

    /**
     * A challenge's current state.
     *
     * @param attempts   the attempt count
     * @param verifiedAt when it was verified, or null
     * @param expiresAt  when the code stops working
     * @param codeHash   the code's hash
     */
    public record ChallengeState(
            int attempts,
            Instant verifiedAt,
            Instant expiresAt,
            String codeHash) {
    }
}
