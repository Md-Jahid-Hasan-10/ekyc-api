package com.ekyc.api.session.step;

import com.ekyc.contracts.domain.StepType;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/**
 * Reads and writes {@code session.session_steps} and {@code session.step_results}.
 *
 * <p><strong>THE REPOSITORY IS TENANT-SCOPED BY ITS CALLER, NOT BY ITSELF.</strong> Every
 * query here runs inside a {@link com.ekyc.api.session.SessionTenantScope}, which applies
 * the tenant to the session pool's connection. The queries do not carry
 * {@code client_id = ?} in their WHERE clauses — not because the tenant is unimportant, but
 * because the RLS policy is what enforces it, and stating it in the query as well would be
 * a second, weaker copy of the same rule.
 *
 * <p><strong>AND THAT IS A D73-CLASS TRAP, WHICH IS WHY IT IS WRITTEN DOWN HERE.</strong> A
 * query in this class that ran OUTSIDE the scope would match zero rows rather than error —
 * the forced policy has a {@code USING} clause and no {@code WITH CHECK}, so an update
 * outside the tenant's scope silently matches nothing. Every public method here therefore
 * documents that it must be called inside the scope, and the engine that calls them holds
 * one scope open for the whole attempt.
 */
@Component
public class SessionStepRepository {

    /**
     * The session's steps, in their pinned order.
     */
    private static final String SELECT_STEPS_SQL = """
            SELECT step_type, position, required, enabled, status, depends_on::text,
                   attempts, started_at, completed_at
            FROM session.session_steps
            WHERE session_id = ?
            ORDER BY position
            """;

    /**
     * One step of one session.
     */
    private static final String SELECT_STEP_SQL = """
            SELECT step_type, position, required, enabled, status, depends_on::text,
                   attempts, started_at, completed_at
            FROM session.session_steps
            WHERE session_id = ? AND step_type = ?
            """;

    /**
     * The steps that have reached a completed status.
     */
    private static final String SELECT_PASSED_SQL = """
            SELECT step_type
            FROM session.session_steps
            WHERE session_id = ? AND status = 'SUCCESS'
            """;

    /**
     * The session's own facts — the reference the bank knows the customer by, and the
     * status the customer's journey is in.
     *
     * <p><strong>WHY THE PROGRESS NEEDS THESE, AND NOT ONLY THE STEPS.</strong> The step
     * list alone cannot tell the client whether the journey is finished or failed, and
     * the client needs both: a finished journey has no next step, and a failed one has to
     * say WHICH step failed. The session row is where both facts live.
     *
     * <p><strong>WHY THE REFERENCE IS THE CUSTOMER'S AND NOT THE BANK'S INTERNAL ID.</strong>
     * The customer reads their own reference back to confirm they are on the right
     * journey — it is the identifier the bank will quote to them. The session's UUID is
     * the platform's identifier and means nothing to either party.
     */
    private static final String SELECT_SESSION_FACTS_SQL = """
            SELECT customer_reference, status, failed_at_step, expires_at, config_version_id
            FROM session.kyc_sessions
            WHERE id = ?
            """;

    /**
     * The insert of a pinned step.
     */
    private static final String INSERT_STEP_SQL = """
            INSERT INTO session.session_steps
                (client_id, session_id, step_type, position, required, enabled,
                 status, depends_on, attempts)
            VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?::jsonb, 0)
            """;

    /**
     * The update that records an attempt.
     *
     * <p><strong>THE {@code attempts < ?} IN THE WHERE CLAUSE IS THE RETRY BUDGET.</strong>
     * The increment and the budget check are in the SAME statement, so two concurrent
     * attempts at the same step cannot both be admitted: one wins the row lock and takes
     * the counter past the budget, and the other blocks, re-reads the new value, and
     * matches no row.
     *
     * <p>A COUNT over {@code step_results} would have the same problem as the OTP
     * attempt counter had: the window between the count and the insert. The counter on the
     * row closes it, and it closes it in the DATABASE rather than in the service.
     *
     * <p><strong>THE STATUS IS WRITTEN IN THE SAME STATEMENT.</strong> There is no window
     * in which the attempt count has gone up but the status has not, or the other way
     * round.
     */
    private static final String RECORD_ATTEMPT_SQL = """
            UPDATE session.session_steps
            SET attempts = attempts + 1,
                status = ?,
                started_at = COALESCE(started_at, ?),
                completed_at = CASE WHEN ? IN ('SUCCESS', 'FAILED', 'SKIPPED', 'NOT_APPLICABLE')
                                    THEN ? ELSE completed_at END
            WHERE session_id = ? AND step_type = ? AND attempts < ?
            RETURNING attempts, status
            """;

    /**
     * The insert of a step result — one attempt's evidence.
     */
    private static final String INSERT_RESULT_SQL = """
            INSERT INTO session.step_results
                (client_id, session_id, step_type, status, result, provider_name,
                 model_version, reason_code, reason_detail)
            VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)
            """;

    /**
     * The update that completes a step verified OUTSIDE the generic step endpoint.
     *
     * <p><strong>WHY THIS EXISTS, AND WHY IT IS NOT THE SAME STATEMENT AS
     * {@link #RECORD_ATTEMPT_SQL}.</strong> A step is normally completed by
     * {@code POST /verify/v1/steps/{stepType}}, which is where the four gates live. But
     * the OTP steps are completed by the OTP module's own endpoints, because proving
     * ownership of a phone number is a two-request conversation (send, then verify) and
     * not a single submission. The OTP module therefore completes the step itself — and
     * if it did not, the step would stay PENDING forever and the customer would be
     * refused every later step by the prerequisite gate.
     *
     * <p><strong>THE GATES ARE NOT BYPASSED, THEY ARE NOT APPLICABLE.</strong> The
     * tenant-enabled gate and the prerequisite gate are about whether a step may be
     * attempted; the OTP module cannot attempt a step the tenant disabled, because the
     * pinned step row carries {@code enabled = false} and this statement matches on the
     * step type alone. So this statement MUST also refuse to complete a step that is
     * disabled, and it does — the {@code enabled} predicate is in the WHERE clause, so a
     * disabled step matches no row and the completion is refused.
     *
     * <p><strong>THE REPLAY GUARD IS HONOURED BY THE SAME PREDICATE.</strong> A step
     * that has already passed cannot be completed a second time: {@code status <> 'SUCCESS'}
     * is in the WHERE clause, so a second verification matches no row.
     *
     * <p><strong>THE ATTEMPT COUNTER MOVES TOO.</strong> The step row's {@code attempts}
     * is the step's budget, and a verification is an attempt at the step. Leaving it at
     * zero would mean the step engine's fourth gate — the retry budget — could never
     * fire for a step the OTP module owns.
     */
    private static final String COMPLETE_EXTERNAL_SQL = """
            UPDATE session.session_steps
            SET attempts = attempts + 1,
                status = 'SUCCESS',
                started_at = COALESCE(started_at, ?),
                completed_at = ?
            WHERE session_id = ? AND step_type = ? AND enabled = true
              AND status <> 'SUCCESS'
            RETURNING attempts
            """;

    /**
     * The update that OVERWRITES an already-passed step's result.
     *
     * <p><strong>THIS IS NOT {@link #RECORD_ATTEMPT_SQL}, AND THE DIFFERENCE IS THE
     * POINT.</strong> Two things are wrong with reusing the record-attempt statement for a
     * correction:
     *
     * <ol>
     *   <li><strong>IT SPENDS THE RETRY BUDGET.</strong> The statement increments
     *       {@code attempts}, and the budget is a budget of ATTEMPTS. But {@code attempts}
     *       counts the times a customer tried and FAILED — a correction a customer makes
     *       before the final submit is not a retry of a failure, and spending the budget
     *       on it would refuse the customer's next real correction.</li>
     *   <li><strong>IT CARRIES THE BUDGET PREDICATE.</strong> {@code attempts < ?} is in
     *       the WHERE clause, so a step whose budget is 1 — {@code BRANCH_DETAILS} — would
     *       match NO row on the second submission. The correction would be silently
     *       dropped, and the customer would be told nothing.</li>
     * </ol>
     *
     * <p>So the overwrite is its own statement: it does not touch {@code attempts}, and it
     * does not carry the budget predicate. It only updates a step that has ALREADY
     * passed — {@code status = 'SUCCESS'} — because a correction of a completed step is
     * the only thing this statement is for.
     *
     * <p><strong>AND THE EVIDENCE IS STILL APPENDED, NOT REPLACED.</strong> The step row
     * carries the CURRENT value; the result rows carry the HISTORY. A step corrected
     * twice has three result rows and the newest one is what the customer sees.
     */
    private static final String RECOMPLETE_STEP_SQL = """
            UPDATE session.session_steps
            SET status = 'SUCCESS',
                completed_at = ?
            WHERE session_id = ? AND step_type = ? AND enabled = true
              AND status = 'SUCCESS'
            RETURNING attempts
            """;

    /**
     * The latest SUCCESSFUL result for a step — the customer's current value for it.
     *
     * <p><strong>THE NEWEST WINS, AND THAT IS WHAT "THE CURRENT VALUE" MEANS.</strong>
     * A step corrected twice has two SUCCESS result rows; the newest is the value the
     * customer gave last, and that is the one a prefill must show.
     */
    private static final String LATEST_SUCCESS_RESULT_SQL = """
            SELECT step_type, result
            FROM session.step_results
            WHERE session_id = ? AND step_type = ? AND status = 'SUCCESS'
            ORDER BY created_at DESC
            LIMIT 1
            """;

    private final JdbcTemplate sessionJdbcTemplate;

    public SessionStepRepository(
            @Qualifier("sessionJdbcTemplate") JdbcTemplate sessionJdbcTemplate) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
    }

    /**
     * The session's steps, in their pinned order.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param sessionId the session
     * @return the steps, ordered by position
     */
    public List<SessionStep> steps(UUID sessionId) {
        return sessionJdbcTemplate.query(SELECT_STEPS_SQL, this::mapStep, sessionId);
    }

    /**
     * One step of one session.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param sessionId the session
     * @param stepType  which step
     * @return the step, or empty if this session has no such step
     */
    public Optional<SessionStep> step(UUID sessionId, StepType stepType) {
        return sessionJdbcTemplate.query(SELECT_STEP_SQL, this::mapStep,
                sessionId, stepType.name()).stream().findFirst();
    }

    /**
     * The steps that have PASSED.
     *
     * <p>MUST run inside the tenant scope.
     *
     * <p><strong>ONLY {@code SUCCESS} COUNTS.</strong> A skipped prerequisite has not
     * passed, so a step that depends on it cannot run. See
     * {@link StepStatus#isPassed()}.
     *
     * @param sessionId the session
     * @return the step types that have passed
     */
    public List<StepType> passedSteps(UUID sessionId) {
        // THE ROW MAPPER IS PASSED EXPLICITLY AS A {@code RowMapper} VARIABLE, NOT AS AN
        // INLINE LAMBDA.
        //
        // An inline two-argument lambda is ambiguous between {@code RowMapper} and
        // {@code RowCallbackHandler}, and Spring resolves it in favour of the latter —
        // whose overload takes NO arguments array. The consequence is that the session id
        // is silently dropped and the statement is sent with an unbound placeholder, which
        // Postgres rejects with "syntax error at or near AND" — an error that names the
        // SQL and not the cause.
        //
        // Naming the type removes the ambiguity. The argument is then bound, and the
        // query reads the session's own steps.
        RowMapper<StepType> mapper =
                (resultSet, rowNum) -> StepType.valueOf(resultSet.getString("step_type"));
        return sessionJdbcTemplate.query(SELECT_PASSED_SQL, mapper, sessionId);
    }

    /**
     * The session's own facts — the customer's reference, the journey's status, the step
     * it failed on, when it expires, and which configuration version it pinned.
     *
     * <p>MUST run inside the tenant scope.
     *
     * <p><strong>WHY THE CLIENT NEEDS ALL OF THESE.</strong> The customer reads their
     * reference back to confirm they are on the right journey. The status is what
     * separates "finished every step" from "already submitted" — the client renders a
     * review screen for the first and a confirmation for the second, and it cannot tell
     * them apart from the step list alone. The failed step is what the failure screen
     * names. The expiry is what the client uses to tell the customer to resume.
     *
     * <p><strong>WHY THE PINNED CONFIG VERSION COMES FROM HERE.</strong> The per-step
     * configuration — the branch list, the questionnaire — is part of the config version
     * the session pinned, so the session row is what says WHICH version to read. The
     * session is the only thing that carries that fact, and it carries it because the
     * snapshot has to be the one the customer started under.
     *
     * @param sessionId the session
     * @return the facts, or empty if the session is not in this tenant
     */
    public Optional<SessionFacts> sessionFacts(UUID sessionId) {
        return sessionJdbcTemplate.query(SELECT_SESSION_FACTS_SQL,
                (resultSet, rowNum) -> new SessionFacts(
                        resultSet.getString("customer_reference"),
                        resultSet.getString("status"),
                        resultSet.getString("failed_at_step"),
                        resultSet.getTimestamp("expires_at") == null
                                ? null : resultSet.getTimestamp("expires_at").toInstant(),
                        resultSet.getObject("config_version_id", UUID.class)),
                sessionId)
                .stream().findFirst();
    }

    /**
     * The session's own facts.
     *
     * @param customerReference the bank's identifier for the customer
     * @param status           the journey's status
     * @param failedAtStep     the step the journey failed on, or null
     * @param expiresAt        when the session expires
     * @param configVersionId  the configuration version the session pinned, or null
     */
    public record SessionFacts(
            String customerReference,
            String status,
            String failedAtStep,
            Instant expiresAt,
            UUID configVersionId) {
    }

    /**
     * Inserts a pinned step.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId     the tenant
     * @param sessionId    the session
     * @param stepType     which step
     * @param position     the position in the pinned order
     * @param required     whether the journey cannot complete without it
     * @param enabled      whether it runs at all
     * @param dependsOn    the steps that must have passed first
     */
    public void insert(UUID clientId, UUID sessionId, StepType stepType, int position,
            boolean required, boolean enabled, List<StepType> dependsOn) {
        sessionJdbcTemplate.update(INSERT_STEP_SQL,
                clientId, sessionId, stepType.name(), position, required, enabled,
                toJsonArray(dependsOn));
    }

    /**
     * Records an attempt at a step.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param sessionId   the session
     * @param stepType    which step
     * @param status      the outcome of this attempt
     * @param maxAttempts the step's attempt budget
     * @param now         the attempt's timestamp
     * @return the step's new attempt count and status, or empty if the budget was exhausted
     */
    public Optional<AttemptOutcome> recordAttempt(UUID sessionId, StepType stepType,
            StepStatus status, int maxAttempts, Instant now) {
        Timestamp timestamp = Timestamp.from(now);
        return sessionJdbcTemplate.query(RECORD_ATTEMPT_SQL,
                (resultSet, rowNum) -> new AttemptOutcome(
                        resultSet.getInt("attempts"),
                        StepStatus.fromStored(resultSet.getString("status"))),
                status.name(), timestamp, status.name(), timestamp,
                sessionId, stepType.name(), maxAttempts)
                .stream().findFirst();
    }

    /**
     * Records a step result — one attempt's evidence.
     *
     * <p>MUST run inside the tenant scope.
     *
     * <p><strong>THE PROVIDER AND MODEL VERSION ARE WRITTEN ON EVERY RESULT, AND THE
     * RESULT'S STATUS MUST MATCH THE STEP'S.</strong> A result without a provider cannot
     * be distinguished from an OSS result, and the platform's whole claim about the
     * sandbox is that an OSS result can never be mistaken for a real one. So the provider
     * is written on every row — including for a step that used no provider at all, where
     * it is the platform's own name.
     *
     * @param clientId      the tenant
     * @param sessionId     the session
     * @param stepType      which step
     * @param status        the outcome
     * @param result        the result payload, as JSON
     * @param providerName  which provider produced it
     * @param modelVersion  which model version of that provider
     * @param reasonCode    the reason code, or null on success
     * @param reasonDetail  the human-readable detail, or null
     */
    public void insertResult(UUID clientId, UUID sessionId, StepType stepType,
            StepStatus status, String result, String providerName, String modelVersion,
            String reasonCode, String reasonDetail) {
        sessionJdbcTemplate.update(INSERT_RESULT_SQL,
                clientId, sessionId, stepType.name(), status.name(),
                result == null ? "{}" : result,
                providerName, modelVersion, reasonCode, reasonDetail);
    }

    /**
     * Completes a step that was verified outside the generic step endpoint.
     *
     * <p>MUST run inside the tenant scope.
     *
     * <p><strong>THIS IS THE PATH THE OTP MODULE USES, AND IT IS THE REASON A CUSTOMER
     * CAN FINISH THE JOURNEY AT ALL.</strong> The step engine's prerequisite gate reads
     * {@code session_steps.status = 'SUCCESS'}. If a verified OTP did not write that,
     * then a customer who had proved they own their phone number would still be told
     * "the PHONE_OTP step must be completed first" when they attempted the next step —
     * a journey that verifies the contact and then refuses to continue.
     *
     * <p><strong>AND IT IS APPEND-ONLY ON THE EVIDENCE SIDE.</strong> The step row's
     * status is the current state; the result row is the history. A step that has been
     * verified once has one result row, and a second verification is refused by the
     * predicate before it can append a second one.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param stepType  which step
     * @param result    the result payload, as JSON
     * @param providerName  which provider produced it
     * @param modelVersion  which model version of that provider
     * @param now         the moment of the verification
     * @return the step's attempt count after the completion, or empty if the step was
     *         already passed, disabled, or is not part of this session
     */
    public Optional<Integer> completeExternalVerification(UUID clientId, UUID sessionId,
            StepType stepType, String result, String providerName, String modelVersion,
            Instant now) {

        Timestamp timestamp = Timestamp.from(now);

        Optional<Integer> attempts = sessionJdbcTemplate.query(COMPLETE_EXTERNAL_SQL,
                (resultSet, rowNum) -> resultSet.getInt("attempts"),
                timestamp, timestamp, sessionId, stepType.name())
                .stream().findFirst();

        if (attempts.isEmpty()) {
            // The step is disabled, already passed, or is not part of this session. No
            // result row is appended either — a result for a step that did not complete
            // would be evidence of something that did not happen.
            return Optional.empty();
        }

        insertResult(clientId, sessionId, stepType, StepStatus.SUCCESS,
                result, providerName, modelVersion, null, null);

        return attempts;
    }

    /**
     * Overwrites an already-passed step's current value, without spending its budget.
     *
     * <p>MUST run inside the tenant scope.
     *
     * <p><strong>A CORRECTION IS NOT A RETRY, AND THIS IS WHERE THAT IS WRITTEN DOWN.</strong>
     * The customer completed a step, went back, and changed an answer before the final
     * submit. That is a correction, not a retry of a failure — so the attempt counter does
     * not move. See {@link #RECOMPLETE_STEP_SQL} for why the record-attempt statement
     * cannot be used here.
     *
     * @param clientId the tenant
     * @param sessionId the session
     * @param stepType which step
     * @param status   the step's new status
     * @param result   the new result payload, as JSON
     * @param now      the moment of the correction
     * @return the step's attempt count, or empty if the step has not passed, is disabled,
     *         or is not part of this session
     */
    public Optional<Integer> recompleteStep(UUID clientId, UUID sessionId,
            StepType stepType, StepStatus status, String result, Instant now) {

        Timestamp timestamp = Timestamp.from(now);

        Optional<Integer> attempts = sessionJdbcTemplate.query(RECOMPLETE_STEP_SQL,
                (resultSet, rowNum) -> resultSet.getInt("attempts"),
                timestamp, sessionId, stepType.name())
                .stream().findFirst();

        if (attempts.isEmpty()) {
            // The step has not passed, is disabled, or is not part of this session. A
            // result row is NOT appended either — evidence of a completion that did not
            // happen.
            return Optional.empty();
        }

        insertResult(clientId, sessionId, stepType, status,
                result, StepOutcomeParser.PLATFORM_PROVIDER,
                StepOutcomeParser.PLATFORM_MODEL_VERSION, null, null);

        return attempts;
    }

    /**
     * The latest SUCCESSFUL result for a step — the customer's current value for it.
     *
     * <p>MUST run inside the tenant scope.
     *
     * <p><strong>ONLY {@code SUCCESS} COUNTS.</strong> A step that was attempted three
     * times and failed twice has three result rows, and the last of them is not
     * necessarily the successful one. The value the customer gave is the newest one that
     * succeeded.
     *
     * @param sessionId the session
     * @param stepType  which step
     * @return the saved result, or empty if the step has no successful result
     */
    public Optional<SavedResult> latestSuccessfulResult(UUID sessionId, StepType stepType) {
        return sessionJdbcTemplate.query(LATEST_SUCCESS_RESULT_SQL,
                (resultSet, rowNum) -> new SavedResult(
                        StepType.valueOf(resultSet.getString("step_type")),
                        resultSet.getString("result")),
                sessionId, stepType.name())
                .stream().findFirst();
    }

    /**
     * A step's saved result.
     *
     * @param stepType which step
     * @param result   the result payload, as JSON
     */
    public record SavedResult(StepType stepType, String result) {
    }

    /**
     * Maps one row.
     */
    private SessionStep mapStep(java.sql.ResultSet resultSet, int rowNum)
            throws java.sql.SQLException {
        return new SessionStep(
                null,
                StepType.valueOf(resultSet.getString("step_type")),
                resultSet.getInt("position"),
                resultSet.getBoolean("required"),
                resultSet.getBoolean("enabled"),
                StepStatus.fromStored(resultSet.getString("status")),
                parseDependsOn(resultSet.getString("depends_on")),
                resultSet.getInt("attempts"),
                resultSet.getTimestamp("started_at") == null
                        ? null : resultSet.getTimestamp("started_at").toInstant(),
                resultSet.getTimestamp("completed_at") == null
                        ? null : resultSet.getTimestamp("completed_at").toInstant());
    }

    /**
     * The outcome of an attempt.
     *
     * @param attempts the step's attempt count after the attempt
     * @param status   the step's status after the attempt
     */
    public record AttemptOutcome(int attempts, StepStatus status) {
    }

    /**
     * Serialises a step-type list for the jsonb column.
     *
     * <p>The dependency list is stored as jsonb, and it belongs to ONE row, is always read
     * as a whole, and is never queried across rows — which is what makes jsonb the right
     * shape for it and a join table the wrong one.
     *
     * @param values the step types
     * @return the JSON text
     */
    static String toJsonArray(List<StepType> values) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(values.stream().map(Enum::name).toList());
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException(
                    "The dependency list could not be serialised. It came from the registry, "
                            + "so this is a defect, not bad input.", exception);
        }
    }

    /**
     * Parses a step-type list back from the jsonb column.
     *
     * @param json the JSON text
     * @return the step types
     */
    static List<StepType> parseDependsOn(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> names = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, new com.fasterxml.jackson.core.type.TypeReference<>() {
                    });
            return names.stream().map(StepType::valueOf).toList();
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException(
                    "The stored dependency list could not be parsed. It was written by this "
                            + "service, so this is a defect, not bad data.", exception);
        }
    }
}
