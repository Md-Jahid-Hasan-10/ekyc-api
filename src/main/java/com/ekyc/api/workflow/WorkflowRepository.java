package com.ekyc.api.workflow;

import com.ekyc.api.workflow.model.CaseAuditEvent;
import com.ekyc.api.workflow.model.CaseComment;
import com.ekyc.api.workflow.model.CaseCorrection;
import com.ekyc.api.workflow.model.CaseLock;
import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.CaseStatusTransition;
import com.ekyc.api.workflow.model.FinalVerdict;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.ReviewModel;
import com.ekyc.contracts.domain.RiskGrade;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes the workflow module's facts.
 *
 * <p><strong>EVERY STATEMENT HERE RUNS INSIDE THE TENANT SCOPE.</strong> The tenant is
 * known before any of this module's work begins — the bank's credential has already been
 * resolved to a tenant by the time a request reaches it — so there is no pre-tenant-scoped
 * lookup to make, and the tables' row-level security policies are enforced the ordinary
 * way.
 *
 * <p><strong>THE MAPPER IS NAMED, NEVER AN INLINE LAMBDA.</strong> A two-argument lambda
 * in a {@code JdbcTemplate.query} call is ambiguous between {@code RowMapper} and
 * {@code RowCallbackHandler}, and Java resolves it in favour of the overload WITHOUT
 * varargs — so the query's arguments are silently dropped and the statement goes out with
 * an unbound placeholder. PostgreSQL then reports "syntax error at or near AND", naming
 * the SQL and not the cause. Every mapper here is a named field, so the arguments are
 * always bound.
 */
@Repository
public class WorkflowRepository {

    /**
     * The insert of an application.
     *
     * <p><strong>THE CONFLICT IS HANDLED IN THE STATEMENT, NOT CAUGHT AS AN EXCEPTION.</strong>
     * A constraint violation ABORTS the transaction, so the loser of a concurrent
     * double-submit could not read the winner's application and the whole submission would
     * have to be unwound. {@code ON CONFLICT ... DO NOTHING} does not raise, so the
     * transaction stays usable and the caller can read the winner's row in the next
     * statement — a fresh snapshot under READ COMMITTED.
     *
     * <p>The conflict target is the unique index on {@code session_id}, and the predicate
     * is carried, because a partial index's predicate must be in the conflict target for
     * PostgreSQL to infer it.
     */
    private static final String INSERT_APPLICATION_SQL = """
            INSERT INTO workflow.kyc_applications
                (client_id, session_id, customer_reference, status, review_model,
                 risk_score, risk_grade, branch_code, branch_district, branch_thana,
                 completed_steps, failed_at_step,
                 questionnaire_answers, nid_result,
                 customer_information, account_type, account_information,
                 nominee_information, service_enrollment, face_result,
                 submitted_at, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?::jsonb, ?::jsonb,
                    ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb,
                    ?, now(), now())
            ON CONFLICT (session_id) DO NOTHING
            RETURNING id
            """;

    /**
     * The read of an application by its identifier.
     *
     * <p><strong>THE TENANT FILTER IS NOT IN THE STATEMENT.</strong> The row-level
     * security policy is the tenant filter — it is applied by the database, it cannot be
     * forgotten, and it cannot be bypassed by a caller who builds their own SQL. Writing
     * {@code WHERE client_id = ?} as well would be redundant, and redundancy in a
     * security boundary is how two filters start to disagree.
     */
    private static final String FIND_APPLICATION_SQL = """
            SELECT id, client_id, session_id, customer_reference, status, review_model,
                   risk_score, risk_grade, branch_code, branch_district, branch_thana,
                   completed_steps, failed_at_step,
                   questionnaire_answers, nid_result,
                   customer_information, account_type, account_information,
                   nominee_information, service_enrollment, face_result,
                   submitted_at, created_at, updated_at, version
            FROM workflow.kyc_applications
            WHERE id = ?
            """;

    /**
     * The read of an application by the session that produced it.
     *
     * <p>One session produces at most one application, so this is the read the loser of a
     * concurrent double-submit makes to find the winner's row.
     */
    private static final String FIND_APPLICATION_BY_SESSION_SQL = """
            SELECT id, client_id, session_id, customer_reference, status, review_model,
                   risk_score, risk_grade, branch_code, branch_district, branch_thana,
                   completed_steps, failed_at_step,
                   questionnaire_answers, nid_result,
                   customer_information, account_type, account_information,
                   nominee_information, service_enrollment, face_result,
                   submitted_at, created_at, updated_at, version
            FROM workflow.kyc_applications
            WHERE session_id = ?
            """;

    /**
     * The update of an application's status.
     *
     * <p><strong>THE UPDATE IS GUARDED BY THE STATUS IT IS MOVING FROM, AND BY THE VERSION
     * IT WAS READ AT.</strong> The {@code WHERE} clause names the expected current status,
     * so two reviewers acting at once cannot both move the case: the first one's UPDATE
     * matches a row and the second one's matches none.
     *
     * <p><strong>AND THE VERSION IS THE SECOND GUARD, AND IT GUARDS SOMETHING THE STATUS
     * CANNOT.</strong> The status predicate catches a case that has moved ON. The version
     * predicate catches a case that has changed and come BACK — and a case's status is not
     * monotonic, because the correction path (MASTER.md D3, workflow.md §6.6) sends a case
     * backwards: PENDING_MAKER → PENDING_CHECKER → PENDING_MAKER. A reviewer who read a
     * case at PENDING_MAKER, who was slow, and who acts after a correction put it back at
     * PENDING_MAKER, has a stale copy — and the status predicate would wave them through.
     *
     * <p><strong>AND AN UPDATE THAT MATCHES NO ROWS IS A SUCCESS IN POSTGRESQL.</strong>
     * It raises nothing and reports nothing. A caller that does not check the row count
     * has written a truthful-looking trail and changed nothing at all — which is exactly
     * the defect class that turns a concurrent review into a lost decision. Every caller
     * of this statement must check the count.
     *
     * <p><strong>THE VERSION IS ADVANCED BY THE SAME STATEMENT THAT MOVES THE STATUS.</strong>
     * A caller cannot move a case without advancing its version, and cannot advance a
     * version without moving the case — so the two cannot be changed independently, which
     * is the whole point of the column.
     */
    private static final String UPDATE_STATUS_SQL = """
            UPDATE workflow.kyc_applications
            SET status = ?, version = version + 1, updated_at = now()
            WHERE id = ? AND status = ? AND version = ?
            """;

    /**
     * The insert of a review.
     *
     * <p>A review is an ACTION, and the action is recorded whether the case went on to be
     * approved or rejected. The rows are what explain a verdict.
     */
    private static final String INSERT_REVIEW_SQL = """
            INSERT INTO workflow.case_reviews
                (client_id, application_id, reviewer_id, role, action, reason_code,
                 comment, decided_at, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, now())
            RETURNING id
            """;

    /**
     * The read of a case's reviews, oldest first.
     *
     * <p>The order matters: the four-eyes check is a check on the SEQUENCE of two acts on
     * one case, so the trail has to be read in the order the acts happened.
     */
    private static final String FIND_REVIEWS_SQL = """
            SELECT id, client_id, application_id, reviewer_id, role, action, reason_code,
                   comment, decided_at
            FROM workflow.case_reviews
            WHERE application_id = ?
            ORDER BY decided_at ASC, created_at ASC
            """;

    /**
     * The insert of a final verdict.
     *
     * <p>One verdict per case, enforced by the unique constraint on {@code
     * application_id}. The conflict is handled in the statement for the same reason as
     * every other conflict here.
     *
     * <p><strong>AND THE CONFLICT IS HANDLED IN THE STATEMENT, NOT BY THE CALLER CATCHING
     * IT.</strong> A constraint violation ABORTS the transaction in PostgreSQL — so an
     * insert that raced and lost would take the whole transaction down with it, and the
     * loser would surface as a server error rather than as a refusal. {@code ON CONFLICT
     * DO NOTHING} makes the loser return no rows instead, and the caller reads the
     * winner's verdict and is told it lost the race.
     */
    private static final String INSERT_VERDICT_SQL = """
            INSERT INTO workflow.final_verdicts
                (client_id, application_id, verdict, decision_source, maker_id, checker_id,
                 reason_code, decided_at, round, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, now())
            ON CONFLICT (application_id, round) DO NOTHING
            RETURNING id
            """;

    /**
     * The read of a case's CURRENT verdict.
     *
     * <p><strong>THE HIGHEST ROUND WINS, AND THE ORDER IS BY ROUND RATHER THAN BY
     * TIME.</strong> Two review rounds can be decided within the same millisecond, and
     * {@code decided_at} has no tie-break — so ordering by it would make "the current
     * verdict" depend on which row the planner happened to return first. The round is an
     * integer that counts, and it cannot tie.
     */
    private static final String FIND_VERDICT_SQL = """
            SELECT id, client_id, application_id, verdict, decision_source, maker_id,
                   checker_id, reason_code, decided_at, round
            FROM workflow.final_verdicts
            WHERE application_id = ?
            ORDER BY round DESC
            LIMIT 1
            """;

    /**
     * The read of a case's WHOLE verdict history, oldest round first.
     *
     * <p><strong>THIS IS RULE 6's READ.</strong> "The previous final verdict stays in
     * history" — so the history has to be readable, and it is what the bank sees when it
     * asks what happened to a case that was corrected.
     */
    private static final String FIND_VERDICT_HISTORY_SQL = """
            SELECT id, client_id, application_id, verdict, decision_source, maker_id,
                   checker_id, reason_code, decided_at, round
            FROM workflow.final_verdicts
            WHERE application_id = ?
            ORDER BY round ASC
            """;

    /**
     * The insert of a status transition.
     *
     * <p>The first transition's {@code from_status} is null, so the column is written from
     * a nullable parameter rather than from a previous row.
     */
    private static final String INSERT_TRANSITION_SQL = """
            INSERT INTO workflow.case_status_history
                (client_id, application_id, from_status, to_status, actor_id, actor_role,
                 reason_code, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, now())
            RETURNING id
            """;

    /**
     * The read of a case's status history, oldest first.
     */
    private static final String FIND_TRANSITIONS_SQL = """
            SELECT id, client_id, application_id, from_status, to_status, actor_id,
                   actor_role, reason_code, created_at
            FROM workflow.case_status_history
            WHERE application_id = ?
            ORDER BY created_at ASC
            """;

    /**
     * The insert of a case lock.
     *
     * <p><strong>THE LOCK IS AN INSERT AND THE UNIQUE CONSTRAINT IS THE MECHANISM.</strong>
     * There is no check-then-insert, so there is no window in which two reviewers both
     * decide they hold the lock. The conflict is handled in the statement, so the loser
     * does not abort the transaction.
     */
    private static final String INSERT_LOCK_SQL = """
            INSERT INTO workflow.case_locks
                (client_id, application_id, locked_by, locked_at, expires_at)
            VALUES (?, ?, ?, now(), ?)
            ON CONFLICT (application_id) DO NOTHING
            RETURNING id
            """;

    /**
     * The read of a case's live lock.
     *
     * <p><strong>THE EXPIRY IS IN THE STATEMENT, NOT IN THE SERVICE.</strong> An expired
     * lock is not a lock, and a service-side filter would fetch expired rows and decide
     * about them in Java — which is the same place a mistake would go unnoticed. Putting
     * the predicate in the {@code WHERE} clause means the query and the index agree by
     * construction.
     */
    private static final String FIND_LIVE_LOCK_SQL = """
            SELECT id, client_id, application_id, locked_by, locked_at, expires_at
            FROM workflow.case_locks
            WHERE application_id = ? AND expires_at > now()
            """;

    /**
     * The release of a lock.
     *
     * <p><strong>ONLY THE HOLDER RELEASES IT.</strong> The {@code locked_by} predicate is
     * load-bearing: a reviewer whose lock expired cannot release a lock that a later
     * reviewer has taken.
     */
    private static final String RELEASE_LOCK_SQL = """
            DELETE FROM workflow.case_locks
            WHERE application_id = ? AND locked_by = ?
            """;

    /**
     * The removal of expired locks.
     *
     * <p>An expired lock row must be removable before the case can be locked again, because
     * the unique constraint on {@code application_id} refuses a second row whatever its
     * expiry. So the expiry is enforced by DELETING the row, not by ignoring it.
     */
    private static final String DELETE_EXPIRED_LOCKS_SQL = """
            DELETE FROM workflow.case_locks
            WHERE application_id = ? AND expires_at <= now()
            """;

    /**
     * The insert of a comment.
     */
    private static final String INSERT_COMMENT_SQL = """
            INSERT INTO workflow.case_comments
                (client_id, application_id, author_id, body, comment_type, internal,
                 created_at)
            VALUES (?, ?, ?, ?, ?, ?, now())
            RETURNING id
            """;

    /**
     * The read of a case's comments, oldest first.
     */
    private static final String FIND_COMMENTS_SQL = """
            SELECT id, client_id, application_id, author_id, body, comment_type, internal,
                   created_at
            FROM workflow.case_comments
            WHERE application_id = ?
            ORDER BY created_at ASC
            """;

    /**
     * The reviewer's own decisions on a case — the check the four-eyes rule is built on.
     *
     * <p><strong>THIS IS THE SEQUENCE, AND THE SEQUENCE IS THE RULE.</strong> A CHECK
     * constraint can only see one row, so it could say "maker_id &lt;&gt; checker_id" on a
     * verdict row but could not stop the same person making two review rows. This query is
     * what answers that question, and it is asked in the order the acts happened.
     */
    private static final String FIND_REVIEWS_BY_REVIEWER_SQL = """
            SELECT id, client_id, application_id, reviewer_id, role, action, reason_code,
                   comment, decided_at
            FROM workflow.case_reviews
            WHERE application_id = ? AND reviewer_id = ?
            ORDER BY decided_at ASC, created_at ASC
            """;

    /**
     * The decision trail for a case — task 5.13's read half.
     *
     * <p><strong>THE TRAIL IS READ HERE, ON THE WORKFLOW POOL, AND NOT ON THE RECORD
     * POOL.</strong> `workflow.case_audit_view` is granted to `ekyc_workflow_app`, which
     * owns the schema it lives in. The `ekyc_record_view` role is granted SELECT on
     * exactly TWO tables — the session and the application — and on the merged view. It
     * holds no grant on the audit projection's view.
     *
     * <p>That is deliberate. The record role exists to be a reader of ONE object; every
     * grant it holds is a grant the merged view needs and nothing else. A role whose
     * grants grow is a role whose boundary is one migration away from being gone. So the
     * trail — which the workflow role can already read — is read by the workflow role.
     */
    private static final String FIND_TRAIL_SQL = """
            SELECT event_id, sequence_number, event_type, action, resource_type,
                   resource_id, actor_type, actor_id, occurred_at, recorded_at,
                   correlation_id
            FROM workflow.case_audit_view
            WHERE application_id = ?
            ORDER BY sequence_number ASC
            """;

    // -------------------------------------------------------------------------
    //  Corrections
    // -------------------------------------------------------------------------

    /**
     * The insert of a correction.
     *
     * <p><strong>THE CONFLICT IS HANDLED IN THE STATEMENT.</strong> A constraint violation
     * ABORTS the transaction in PostgreSQL, so an insert that raced and lost would take the
     * whole transaction down with it and the loser would surface as a server error rather
     * than as a refusal. {@code ON CONFLICT DO NOTHING} makes the loser return no rows
     * instead, so the transaction stays usable.
     *
     * <p><strong>AND THE CONFLICT TARGET IS THE CORRECTED DECISION.</strong> Two
     * corrections of the SAME decision are a double correction — the second one has
     * nothing to correct, because the first already re-opened the case. So the unique
     * constraint is on {@code (application_id, corrected_decision_id)}: one correction per
     * decision.
     */
    private static final String INSERT_CORRECTION_SQL = """
            INSERT INTO workflow.case_corrections
                (client_id, application_id, corrected_decision_id, actor_id, on_behalf_of,
                 role, corrected_role, reason_code, comment, from_status, to_status,
                 corrected_at, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now())
            ON CONFLICT (application_id, corrected_decision_id) DO NOTHING
            RETURNING id
            """;

    /**
     * The read of a case's corrections, oldest first.
     */
    private static final String FIND_CORRECTIONS_SQL = """
            SELECT id, client_id, application_id, corrected_decision_id, actor_id,
                   on_behalf_of, role, corrected_role, reason_code, comment,
                   from_status, to_status, corrected_at
            FROM workflow.case_corrections
            WHERE application_id = ?
            ORDER BY corrected_at ASC, created_at ASC
            """;

    /**
     * The read of a case's corrections BY A GIVEN ACTOR.
     *
     * <p><strong>THIS IS THE FOUR-EYES CHECK'S CORRECTION HALF.</strong> PRD §9.2 rule 2
     * says the corrector cannot be the sole approver of their own correction. The check
     * that enforces it reads "has this person already acted on this case", and a
     * correction IS an act — so the check has to read the corrections as well as the
     * reviews. This statement is that read.
     */
    private static final String FIND_CORRECTIONS_BY_ACTOR_SQL = """
            SELECT id, client_id, application_id, corrected_decision_id, actor_id,
                   on_behalf_of, role, corrected_role, reason_code, comment,
                   from_status, to_status, corrected_at
            FROM workflow.case_corrections
            WHERE application_id = ? AND actor_id = ?
            ORDER BY corrected_at ASC, created_at ASC
            """;

    /**
     * The count of a case's corrections — the NEXT review round.
     *
     * <p><strong>THE ROUND IS THE NUMBER OF CORRECTIONS, PLUS ONE.</strong> A case with no
     * corrections is in round 1; a case with one correction is in round 2. So the next
     * round is {@code count + 1}, and it is computed from the COUNT rather than from a
     * stored counter — a counter that could drift from the rows it counts is a second
     * source of truth, and the second source of truth is where the bug lives.
     */
    private static final String COUNT_CORRECTIONS_SQL = """
            SELECT count(*)
            FROM workflow.case_corrections
            WHERE application_id = ?
            """;

    private final JdbcTemplate workflowJdbcTemplate;

    /**
     * The application mapper — NAMED, not an inline lambda.
     *
     * <p>See the class javadoc for why.
     */
    private final RowMapper<KycApplication> applicationMapper = (resultSet, rowNumber) ->
            new KycApplication(
                    resultSet.getObject("id", UUID.class),
                    resultSet.getObject("client_id", UUID.class),
                    resultSet.getObject("session_id", UUID.class),
                    resultSet.getString("customer_reference"),
                    KycApplication.Status.fromValue(resultSet.getString("status")),
                    ReviewModel.valueOf(resultSet.getString("review_model")),
                    resultSet.getBigDecimal("risk_score"),
                    resultSet.getString("risk_grade") == null
                            ? null : RiskGrade.valueOf(resultSet.getString("risk_grade")),
                    resultSet.getString("branch_code"),
                    resultSet.getString("branch_district"),
                    resultSet.getString("branch_thana"),
                    completedSteps(resultSet.getString("completed_steps")),
                    resultSet.getString("failed_at_step"),
                    resultSet.getString("questionnaire_answers"),
                    resultSet.getString("nid_result"),
                    resultSet.getString("customer_information"),
                    resultSet.getString("account_type"),
                    resultSet.getString("account_information"),
                    resultSet.getString("nominee_information"),
                    resultSet.getString("service_enrollment"),
                    resultSet.getString("face_result"),
                    resultSet.getTimestamp("submitted_at") == null
                            ? null : resultSet.getTimestamp("submitted_at").toInstant(),
                    resultSet.getTimestamp("created_at").toInstant(),
                    resultSet.getTimestamp("updated_at").toInstant(),
                    resultSet.getInt("version"));

    /**
     * The review mapper — NAMED.
     */
    private final RowMapper<CaseReview> reviewMapper = (resultSet, rowNumber) ->
            new CaseReview(
                    resultSet.getObject("id", UUID.class),
                    resultSet.getObject("client_id", UUID.class),
                    resultSet.getObject("application_id", UUID.class),
                    resultSet.getObject("reviewer_id", UUID.class),
                    KycApplication.ReviewerRole.fromValue(resultSet.getString("role")),
                    KycApplication.ReviewAction.fromValue(resultSet.getString("action")),
                    ReasonCode.fromCode(resultSet.getString("reason_code")),
                    resultSet.getString("comment"),
                    resultSet.getTimestamp("decided_at").toInstant());

    /**
     * The verdict mapper — NAMED.
     */
    private final RowMapper<FinalVerdict> verdictMapper = (resultSet, rowNumber) ->
            new FinalVerdict(
                    resultSet.getObject("id", UUID.class),
                    resultSet.getObject("client_id", UUID.class),
                    resultSet.getObject("application_id", UUID.class),
                    KycApplication.Verdict.fromValue(resultSet.getString("verdict")),
                    KycApplication.DecisionSource.fromValue(resultSet.getString("decision_source")),
                    resultSet.getObject("maker_id", UUID.class),
                    resultSet.getObject("checker_id", UUID.class),
                    ReasonCode.fromCode(resultSet.getString("reason_code")),
                    resultSet.getTimestamp("decided_at").toInstant(),
                    resultSet.getInt("round"));

    /**
     * The transition mapper — NAMED.
     */
    private final RowMapper<CaseStatusTransition> transitionMapper = (resultSet, rowNumber) ->
            new CaseStatusTransition(
                    resultSet.getObject("id", UUID.class),
                    resultSet.getObject("client_id", UUID.class),
                    resultSet.getObject("application_id", UUID.class),
                    resultSet.getString("from_status") == null
                            ? null : KycApplication.Status.fromValue(resultSet.getString("from_status")),
                    KycApplication.Status.fromValue(resultSet.getString("to_status")),
                    resultSet.getObject("actor_id", UUID.class),
                    resultSet.getString("actor_role") == null
                            ? null : KycApplication.ReviewerRole.fromValue(resultSet.getString("actor_role")),
                    ReasonCode.fromCode(resultSet.getString("reason_code")),
                    resultSet.getTimestamp("created_at").toInstant());

    /**
     * The correction mapper — NAMED.
     *
     * <p>The reason code is read with the contracts' own {@code fromCode}, which returns
     * null for an absent code — but a correction's reason code is NOT NULL, so the null
     * branch is unreachable here. It is read the same way anyway, because a mapper that
     * reads a column two different ways in two mappers is a mapper that will read it two
     * different ways one day.
     */
    private final RowMapper<CaseCorrection> correctionMapper = (resultSet, rowNumber) ->
            new CaseCorrection(
                    resultSet.getObject("id", UUID.class),
                    resultSet.getObject("client_id", UUID.class),
                    resultSet.getObject("application_id", UUID.class),
                    resultSet.getObject("corrected_decision_id", UUID.class),
                    resultSet.getObject("actor_id", UUID.class),
                    resultSet.getObject("on_behalf_of", UUID.class),
                    KycApplication.ReviewerRole.fromValue(resultSet.getString("role")),
                    KycApplication.ReviewerRole.fromValue(resultSet.getString("corrected_role")),
                    ReasonCode.fromCode(resultSet.getString("reason_code")),
                    resultSet.getString("comment"),
                    KycApplication.Status.fromValue(resultSet.getString("from_status")),
                    KycApplication.Status.fromValue(resultSet.getString("to_status")),
                    resultSet.getTimestamp("corrected_at").toInstant());

    /**
     * The lock mapper — NAMED.
     */
    private final RowMapper<CaseLock> lockMapper = (resultSet, rowNumber) ->
            new CaseLock(
                    resultSet.getObject("id", UUID.class),
                    resultSet.getObject("client_id", UUID.class),
                    resultSet.getObject("application_id", UUID.class),
                    resultSet.getObject("locked_by", UUID.class),
                    resultSet.getTimestamp("locked_at").toInstant(),
                    resultSet.getTimestamp("expires_at").toInstant());

    /**
     * The comment mapper — NAMED.
     */
    private final RowMapper<CaseComment> commentMapper = (resultSet, rowNumber) ->
            new CaseComment(
                    resultSet.getObject("id", UUID.class),
                    resultSet.getObject("client_id", UUID.class),
                    resultSet.getObject("application_id", UUID.class),
                    resultSet.getObject("author_id", UUID.class),
                    resultSet.getString("body"),
                    CaseComment.CommentType.fromValue(resultSet.getString("comment_type")),
                    resultSet.getBoolean("internal"),
                    resultSet.getTimestamp("created_at").toInstant());

    /**
     * The decision trail's mapper — NAMED, not an inline lambda.
     *
     * <p><strong>THE PAYLOAD AND THE HASHES ARE NOT READ.</strong> The projection carries
     * the payload — which can hold the provider's raw answer, the threshold that was
     * applied and the score that was computed — and the chain's hashes, which are the
     * tamper-evidence artefact rather than the bank's operational view. Reading them here
     * would put them in a Java object that something might later serialise. So they are
     * not selected, and the omission is in the STATEMENT rather than in a filter
     * afterwards.
     */
    private final RowMapper<CaseAuditEvent> auditEventMapper = (resultSet, rowNumber) ->
            new CaseAuditEvent(
                    resultSet.getObject("event_id", UUID.class),
                    resultSet.getLong("sequence_number"),
                    resultSet.getString("event_type"),
                    resultSet.getString("action"),
                    resultSet.getString("resource_type"),
                    resultSet.getString("resource_id"),
                    resultSet.getString("actor_type"),
                    resultSet.getString("actor_id"),
                    resultSet.getTimestamp("occurred_at").toInstant(),
                    resultSet.getTimestamp("recorded_at").toInstant(),
                    resultSet.getString("correlation_id"));

    /**
     * @param workflowJdbcTemplate the workflow template
     */
    public WorkflowRepository(@Qualifier("workflowJdbcTemplate") JdbcTemplate workflowJdbcTemplate) {
        this.workflowJdbcTemplate = workflowJdbcTemplate;
    }

    /**
     * The template this repository works through.
     *
     * <p><strong>EXPOSED FOR THE TESTS THAT NEED TO WATCH THE DATABASE.</strong> The
     * Redis fast path and the database lock refuse with the same exception type, so the
     * type cannot tell them apart — only whether the database was consulted can. A test
     * that wraps this repository needs the same template, so that the wrapper and the
     * repository it delegates to are talking to the same pool.
     *
     * @return the workflow template
     */
    public JdbcTemplate workflowJdbcTemplate() {
        return workflowJdbcTemplate;
    }

    // -------------------------------------------------------------------------
    //  Applications
    // -------------------------------------------------------------------------

    /**
     * Creates an application for a submitted session.
     *
     * @param clientId          the tenant
     * @param sessionId         the session that was submitted
     * @param customerReference the bank's identifier for the customer
     * @param status            the status it starts in
     * @param reviewModel       the review model the case was admitted under
     * @param riskScore         the risk score, or null
     * @param riskGrade         the risk grade, or null
     * @param branchCode        the branch it was routed to, or null
     * @param branchDistrict    the district the customer named, or null
     * @param branchThana       the thana the customer named, or null
     * @param completedSteps    the steps that completed successfully
     * @param failedAtStep      the step it failed at, or null
     * @param questionnaireAnswers the customer's questionnaire answers, as JSON, or null
     * @param nidResult            the NID verification's result, as JSON, or null
     * @param customerInformation  the customer's particulars, as JSON, or null
     * @param accountType          the account type, as JSON, or null
     * @param accountInformation   the account's money side, as JSON, or null
     * @param nomineeInformation   the nominations, as JSON, or null
     * @param serviceEnrollment    the service choices, as JSON, or null
     * @param faceResult           the selfie step's result, as JSON, or null
     * @param submittedAt       when it was submitted
     * @return the new application's identifier, or empty if the session already has one
     */
    public Optional<UUID> insertApplication(UUID clientId,
            UUID sessionId,
            String customerReference,
            KycApplication.Status status,
            ReviewModel reviewModel,
            BigDecimal riskScore,
            RiskGrade riskGrade,
            String branchCode,
            String branchDistrict,
            String branchThana,
            List<String> completedSteps,
            String failedAtStep,
            String questionnaireAnswers,
            String nidResult,
            String customerInformation,
            String accountType,
            String accountInformation,
            String nomineeInformation,
            String serviceEnrollment,
            String faceResult,
            Instant submittedAt) {

        List<String> steps = completedSteps == null ? List.of() : completedSteps;

        List<UUID> inserted = workflowJdbcTemplate.query(INSERT_APPLICATION_SQL,
                (resultSet, rowNumber) -> resultSet.getObject("id", UUID.class),
                clientId,
                sessionId,
                customerReference,
                status.value(),
                reviewModel.name(),
                riskScore,
                riskGrade == null ? null : riskGrade.name(),
                branchCode,
                branchDistrict,
                branchThana,
                toJsonArray(steps),
                failedAtStep,
                toJsonbOrNull(questionnaireAnswers),
                toJsonbOrNull(nidResult),
                toJsonbOrNull(customerInformation),
                toJsonbOrNull(accountType),
                toJsonbOrNull(accountInformation),
                toJsonbOrNull(nomineeInformation),
                toJsonbOrNull(serviceEnrollment),
                toJsonbOrNull(faceResult),
                Timestamp.from(submittedAt));

        return inserted.isEmpty() ? Optional.empty() : Optional.of(inserted.get(0));
    }

    /**
     * A JSON payload, or null.
     *
     * <p><strong>THE PAYLOAD IS PASSED THROUGH, NOT PARSED AND RE-SERIALISED.</strong> It
     * is the customer's own JSON and the platform's step-result shape; the platform does
     * not interpret it, so it must not re-shape it either. A blank payload is treated as
     * no payload, because an empty string is not valid JSON and `?::jsonb` would refuse
     * it.
     *
     * @param payload the JSON, or null
     * @return the JSON, or null
     */
    private static String toJsonbOrNull(String payload) {
        return payload == null || payload.isBlank() ? null : payload;
    }

    /**
     * Reads an application.
     *
     * @param applicationId the application's identifier
     * @return the application, or empty if it does not exist or is not this tenant's
     */
    public Optional<KycApplication> findApplication(UUID applicationId) {
        List<KycApplication> found =
                workflowJdbcTemplate.query(FIND_APPLICATION_SQL, applicationMapper, applicationId);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
    }

    /**
     * Reads an application by the session that produced it.
     *
     * @param sessionId the session
     * @return the application, or empty if the session has not been submitted
     */
    public Optional<KycApplication> findApplicationBySession(UUID sessionId) {
        List<KycApplication> found = workflowJdbcTemplate.query(FIND_APPLICATION_BY_SESSION_SQL,
                applicationMapper, sessionId);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
    }

    /**
     * Moves an application's status.
     *
     * <p><strong>THE RETURN VALUE IS THE WHOLE POINT.</strong> An UPDATE that matches zero
     * rows is a SUCCESS in PostgreSQL — it raises nothing. A caller that does not check
     * the count has written a truthful-looking trail and changed nothing at all.
     *
     * <p><strong>AND THE VERSION IS THE CALLER'S COPY, NOT THE COLUMN'S CURRENT VALUE.</strong>
     * A caller that stated the column's current value would be stating a value that always
     * matches, and the guard would guard against nothing. The version is what the caller
     * read, and it is compared against what the column holds now.
     *
     * @param applicationId the application
     * @param from          the status it is expected to be in
     * @param to            the status to move it to
     * @param version       the version it is expected to be at
     * @return whether the row was moved
     */
    public boolean updateStatus(UUID applicationId,
            KycApplication.Status from,
            KycApplication.Status to,
            int version) {
        int updated = workflowJdbcTemplate.update(UPDATE_STATUS_SQL, to.value(), applicationId,
                from.value(), version);
        return updated == 1;
    }

    // -------------------------------------------------------------------------
    //  Reviews
    // -------------------------------------------------------------------------

    /**
     * Records a reviewer's action.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param reviewerId    who acted
     * @param role          the role they held
     * @param action        what they did
     * @param reasonCode    the reason code, or null
     * @param comment       the comment, or null
     * @param decidedAt     when they acted
     * @return the new review's identifier
     */
    public UUID insertReview(UUID clientId,
            UUID applicationId,
            UUID reviewerId,
            KycApplication.ReviewerRole role,
            KycApplication.ReviewAction action,
            ReasonCode reasonCode,
            String comment,
            Instant decidedAt) {
        return workflowJdbcTemplate.queryForObject(INSERT_REVIEW_SQL, UUID.class,
                clientId,
                applicationId,
                reviewerId,
                role.value(),
                action.value(),
                reasonCode == null ? null : reasonCode.code(),
                comment,
                Timestamp.from(decidedAt));
    }

    /**
     * Reads a case's reviews, oldest first.
     *
     * @param applicationId the case
     * @return the reviews, in the order they happened
     */
    public List<CaseReview> findReviews(UUID applicationId) {
        return workflowJdbcTemplate.query(FIND_REVIEWS_SQL, reviewMapper, applicationId);
    }

    /**
     * Reads the reviews ONE reviewer made on one case.
     *
     * <p><strong>THIS IS THE FOUR-EYES CHECK'S FACT.</strong> It is a sequence, so it is
     * read in order — and it is asked about one person, because the rule is about people.
     *
     * @param applicationId the case
     * @param reviewerId    the reviewer
     * @return their reviews, in the order they happened
     */
    public List<CaseReview> findReviewsBy(UUID applicationId, UUID reviewerId) {
        return workflowJdbcTemplate.query(FIND_REVIEWS_BY_REVIEWER_SQL, reviewMapper,
                applicationId, reviewerId);
    }

    // -------------------------------------------------------------------------
    //  Verdicts
    // -------------------------------------------------------------------------

    /**
     * Records the outcome of a case's review.
     *
     * <p><strong>THE ROUND IS STATED BY THE CALLER, AND THE CALLER GETS IT FROM THE
     * CORRECTION COUNT.</strong> A case with no corrections is in round 1; a case with one
     * correction is in round 2. The repository does not compute it, because the count is
     * a fact about the case's corrections and the caller is the one that has just written
     * them — so the caller knows the round and the repository does not.
     *
     * @param clientId       the tenant
     * @param applicationId  the case
     * @param verdict        APPROVE or REJECT
     * @param decisionSource where the decision came from
     * @param makerId        the maker, or null
     * @param checkerId      the checker, or null
     * @param reasonCode     the reason code, or null
     * @param decidedAt      when the decision was made
     * @param round          which review round produced this verdict — 1 for the first
     * @return the new verdict's identifier, or empty if the case already has one in this
     *         round
     */
    public Optional<UUID> insertVerdict(UUID clientId,
            UUID applicationId,
            KycApplication.Verdict verdict,
            KycApplication.DecisionSource decisionSource,
            UUID makerId,
            UUID checkerId,
            ReasonCode reasonCode,
            Instant decidedAt,
            int round) {
        List<UUID> inserted = workflowJdbcTemplate.query(INSERT_VERDICT_SQL,
                (resultSet, rowNumber) -> resultSet.getObject("id", UUID.class),
                clientId,
                applicationId,
                verdict.value(),
                decisionSource.value(),
                makerId,
                checkerId,
                reasonCode == null ? null : reasonCode.code(),
                Timestamp.from(decidedAt),
                round);

        return inserted.isEmpty() ? Optional.empty() : Optional.of(inserted.get(0));
    }

    /**
     * Reads a case's verdict.
     *
     * @param applicationId the case
     * @return the verdict, or empty if the case has none
     */
    public Optional<FinalVerdict> findVerdict(UUID applicationId) {
        List<FinalVerdict> found =
                workflowJdbcTemplate.query(FIND_VERDICT_SQL, verdictMapper, applicationId);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
    }

    /**
     * Reads a case's WHOLE verdict history, oldest round first.
     *
     * <p><strong>THIS IS RULE 6's READ: "The previous final verdict stays in
     * history".</strong> A corrected case has more than one verdict, and the bank has to
     * be able to see that the first one existed — otherwise the trail shows an approval
     * with no sign that a rejection came before it, and the bank's own reporting is
     * wrong.
     *
     * @param applicationId the case
     * @return the verdicts, oldest round first
     */
    public List<FinalVerdict> findVerdictHistory(UUID applicationId) {
        return workflowJdbcTemplate.query(FIND_VERDICT_HISTORY_SQL, verdictMapper,
                applicationId);
    }

    // -------------------------------------------------------------------------
    //  Corrections
    // -------------------------------------------------------------------------

    /**
     * Records a correction.
     *
     * @param clientId            the tenant
     * @param applicationId       the case
     * @param correctedDecisionId the review row being corrected
     * @param actorId             who performed the act
     * @param onBehalfOf          whose decision is being corrected, or null
     * @param role                the queue the actor acted in
     * @param correctedRole       the queue the corrected decision was made in
     * @param reasonCode          why the correction was made
     * @param comment             the reviewer's explanation, or null
     * @param fromStatus          the case's status before the correction
     * @param toStatus            the case's status after the correction
     * @param correctedAt         when the correction was made
     * @return the new correction's identifier, or empty if the decision was already
     *         corrected
     */
    public Optional<UUID> insertCorrection(UUID clientId,
            UUID applicationId,
            UUID correctedDecisionId,
            UUID actorId,
            UUID onBehalfOf,
            KycApplication.ReviewerRole role,
            KycApplication.ReviewerRole correctedRole,
            ReasonCode reasonCode,
            String comment,
            KycApplication.Status fromStatus,
            KycApplication.Status toStatus,
            Instant correctedAt) {
        List<UUID> inserted = workflowJdbcTemplate.query(INSERT_CORRECTION_SQL,
                (resultSet, rowNumber) -> resultSet.getObject("id", UUID.class),
                clientId,
                applicationId,
                correctedDecisionId,
                actorId,
                onBehalfOf,
                role.value(),
                correctedRole.value(),
                reasonCode.code(),
                comment,
                fromStatus.value(),
                toStatus.value(),
                Timestamp.from(correctedAt));

        return inserted.isEmpty() ? Optional.empty() : Optional.of(inserted.get(0));
    }

    /**
     * Reads a case's corrections, oldest first.
     *
     * @param applicationId the case
     * @return the corrections, in the order they happened
     */
    public List<CaseCorrection> findCorrections(UUID applicationId) {
        return workflowJdbcTemplate.query(FIND_CORRECTIONS_SQL, correctionMapper,
                applicationId);
    }

    /**
     * Reads a case's corrections made BY a given actor.
     *
     * <p><strong>THIS IS THE FOUR-EYES CHECK'S CORRECTION HALF, AND IT IS A SEPARATE
     * READ.</strong> The check asks "has this person already acted on this case", and a
     * correction is an act. So the check reads the corrections as well as the reviews —
     * and if it read only the reviews, a checker who corrected their own rejection could
     * then act in the maker queue and approve the case alone, which is exactly the route
     * by which PRD §9.2 rule 2 says a segregation control would be defeated.
     *
     * @param applicationId the case
     * @param actorId       the actor
     * @return the corrections they made, in the order they happened
     */
    public List<CaseCorrection> findCorrectionsByActor(UUID applicationId, UUID actorId) {
        return workflowJdbcTemplate.query(FIND_CORRECTIONS_BY_ACTOR_SQL, correctionMapper,
                applicationId, actorId);
    }

    /**
     * Counts a case's corrections — which is what makes the NEXT review round.
     *
     * <p><strong>THE COUNT IS THE SOURCE OF THE ROUND, NOT A STORED COUNTER.</strong> A
     * counter column could drift from the rows it counts, and a drift here would put two
     * verdicts in the same round or skip a round — either of which loses a decision from
     * the history. So the round is computed from the rows themselves.
     *
     * @param applicationId the case
     * @return how many corrections the case has
     */
    public int countCorrections(UUID applicationId) {
        Integer count = workflowJdbcTemplate.queryForObject(COUNT_CORRECTIONS_SQL,
                Integer.class, applicationId);
        return count == null ? 0 : count;
    }

    // -------------------------------------------------------------------------
    //  Status history
    // -------------------------------------------------------------------------

    /**
     * Records a status transition.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param fromStatus    where it came from, or null for the first transition
     * @param toStatus      where it went
     * @param actorId       who moved it, or null for a system-driven transition
     * @param actorRole     the role they acted in, or null
     * @param reasonCode    the reason behind it, or null
     * @return the new transition's identifier
     */
    public UUID insertTransition(UUID clientId,
            UUID applicationId,
            KycApplication.Status fromStatus,
            KycApplication.Status toStatus,
            UUID actorId,
            KycApplication.ReviewerRole actorRole,
            ReasonCode reasonCode) {
        return workflowJdbcTemplate.queryForObject(INSERT_TRANSITION_SQL, UUID.class,
                clientId,
                applicationId,
                fromStatus == null ? null : fromStatus.value(),
                toStatus.value(),
                actorId,
                actorRole == null ? null : actorRole.value(),
                reasonCode == null ? null : reasonCode.code());
    }

    /**
     * Reads a case's status history, oldest first.
     *
     * @param applicationId the case
     * @return the transitions, in the order they happened
     */
    public List<CaseStatusTransition> findTransitions(UUID applicationId) {
        return workflowJdbcTemplate.query(FIND_TRANSITIONS_SQL, transitionMapper, applicationId);
    }

    // -------------------------------------------------------------------------
    //  Locks
    // -------------------------------------------------------------------------

    /**
     * Acquires the lock on a case.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param lockedBy      who is taking it
     * @param expiresAt     when it lapses
     * @return the lock's identifier, or empty if the case is already locked
     */
    public Optional<UUID> insertLock(UUID clientId,
            UUID applicationId,
            UUID lockedBy,
            Instant expiresAt) {
        List<UUID> inserted = workflowJdbcTemplate.query(INSERT_LOCK_SQL,
                (resultSet, rowNumber) -> resultSet.getObject("id", UUID.class),
                clientId,
                applicationId,
                lockedBy,
                Timestamp.from(expiresAt));

        return inserted.isEmpty() ? Optional.empty() : Optional.of(inserted.get(0));
    }

    /**
     * Reads a case's live lock.
     *
     * @param applicationId the case
     * @return the lock, or empty if the case is not locked
     */
    public Optional<CaseLock> findLiveLock(UUID applicationId) {
        List<CaseLock> found =
                workflowJdbcTemplate.query(FIND_LIVE_LOCK_SQL, lockMapper, applicationId);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
    }

    /**
     * Removes a case's expired lock.
     *
     * <p><strong>THE EXPIRED LOCK MUST BE DELETED, NOT JUST IGNORED.</strong> The unique
     * constraint on {@code application_id} refuses a second row whatever its expiry — so a
     * case whose lock has expired cannot be locked again until the expired row is gone.
     *
     * @param applicationId the case
     * @return how many expired rows were removed
     */
    public int deleteExpiredLock(UUID applicationId) {
        return workflowJdbcTemplate.update(DELETE_EXPIRED_LOCKS_SQL, applicationId);
    }

    /**
     * Releases a lock.
     *
     * @param applicationId the case
     * @param lockedBy      who is releasing it — only the holder may
     * @return how many rows were removed
     */
    public int releaseLock(UUID applicationId, UUID lockedBy) {
        return workflowJdbcTemplate.update(RELEASE_LOCK_SQL, applicationId, lockedBy);
    }

    // -------------------------------------------------------------------------
    //  Comments
    // -------------------------------------------------------------------------

    /**
     * Records a comment on a case.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param authorId      who wrote it, or null for a SYSTEM comment
     * @param body          the text
     * @param commentType   what kind of comment it is
     * @param internal      whether it is invisible to the customer
     * @return the new comment's identifier
     */
    public UUID insertComment(UUID clientId,
            UUID applicationId,
            UUID authorId,
            String body,
            CaseComment.CommentType commentType,
            boolean internal) {
        return workflowJdbcTemplate.queryForObject(INSERT_COMMENT_SQL, UUID.class,
                clientId,
                applicationId,
                authorId,
                body,
                commentType.value(),
                internal);
    }

    /**
     * Reads a case's comments, oldest first.
     *
     * @param applicationId the case
     * @return the comments, in the order they were written
     */
    public List<CaseComment> findComments(UUID applicationId) {
        return workflowJdbcTemplate.query(FIND_COMMENTS_SQL, commentMapper, applicationId);
    }

    // -------------------------------------------------------------------------
    //  The decision trail
    // -------------------------------------------------------------------------

    /**
     * Reads a case's decision trail.
     *
     * <p><strong>THE ORDER IS THE CHAIN'S ORDER.</strong> The sequence number is the
     * tenant's chain position, and it is the only ordering that means anything — the
     * timestamps could tie, and the chain cannot, because the chain is the tamper-evident
     * artefact and a chain with two events at the same position is not a chain.
     *
     * @param applicationId the case
     * @return the trail, oldest first
     */
    public List<CaseAuditEvent> findTrail(UUID applicationId) {
        return workflowJdbcTemplate.query(FIND_TRAIL_SQL, auditEventMapper, applicationId);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Renders a list of step types as a JSON array.
     *
     * <p>The {@code completed_steps} column is {@code jsonb}, and the parameter is cast
     * with {@code ?::jsonb} in the statement — so the value handed over must already be
     * JSON text, and it must be JSON TEXT and not a Java list's {@code toString()}.
     *
     * @param steps the step types
     * @return the JSON array
     */
    private static String toJsonArray(List<String> steps) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < steps.size(); i++) {
            if (i > 0) {
                json.append(",");
            }
            json.append('"').append(steps.get(i).replace("\\", "\\\\").replace("\"", "\\\""))
                    .append('"');
        }
        return json.append("]").toString();
    }

    /**
     * Reads a JSON array column into a list of strings.
     *
     * <p>The column is {@code jsonb}, and the JDBC driver returns it as a {@code PGobject}
     * whose string form is the JSON text. The parsing is deliberately minimal — the
     * column holds a list of step-type names, and nothing else has ever been able to
     * write anything else into it.
     *
     * @param json the JSON text
     * @return the step types
     */
    private static List<String> completedSteps(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }

        List<String> steps = new ArrayList<>();
        String trimmed = json.trim();
        if (trimmed.startsWith("[")) {
            trimmed = trimmed.substring(1);
        }
        if (trimmed.endsWith("]")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isBlank()) {
            return List.of();
        }

        for (String part : trimmed.split(",")) {
            String value = part.trim();
            if (value.startsWith("\"")) {
                value = value.substring(1);
            }
            if (value.endsWith("\"")) {
                value = value.substring(0, value.length() - 1);
            }
            if (!value.isEmpty()) {
                steps.add(value);
            }
        }
        return List.copyOf(steps);
    }
}
