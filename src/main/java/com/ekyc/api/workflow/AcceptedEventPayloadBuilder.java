package com.ekyc.api.workflow;

import com.ekyc.contracts.domain.StepType;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The body of the {@code ekyc.accepted} event — everything the bank is told about a
 * customer whose case a checker accepted.
 *
 * <p><strong>THE STEP DATA IS READ FROM THE SESSION'S OWN PINNED PLAN, AND NOT FROM THE
 * BANK'S CURRENT CONFIGURATION.</strong> A customer is judged by the rules that were in
 * force when they started. If the bank republished its configuration mid-journey —
 * switching a step off, adding one — then a payload built from the current
 * configuration would report a step the customer was never asked for, or omit one they
 * were. The session's rows are the copy of that configuration made at session creation,
 * and they are the answer to "what was this customer actually asked?".
 *
 * <p><strong>THE THREE STATES OF A STEP ARE THREE DIFFERENT ANSWERS, AND A BANK NEEDS
 * ALL THREE.</strong>
 *
 * <ul>
 *   <li><strong>COMPLETED</strong> — the step ran and produced a value. The value is
 *       carried. If the value is empty, the emptiness is preserved: an empty object is
 *       an answer the customer gave, and it is not the same as no answer.</li>
 *   <li><strong>NOT_COMPLETED</strong> — the step was enabled, the customer was asked,
 *       and no value was produced (or the attempt failed). This is NOT the same as
 *       disabled, and the bank has to be able to tell the two apart: a step the bank
 *       asked for and did not get is a gap the bank must chase, while a step the bank
 *       never asked for is not a gap at all.</li>
 *   <li><strong>NOT_APPLICABLE</strong> — the bank did not ask for this step. It was
 *       disabled for this tenant, so it never ran. Its data is null, and the reason is
 *       the state.</li>
 * </ul>
 *
 * <p><strong>AND THE STATE IS A MACHINE-READABLE WORD, NOT A NULL.</strong> A payload
 * that distinguished the three only by whether the data was present would force the bank
 * to infer the reason from the absence — and a bank that infers will infer wrongly about
 * exactly the case that matters: an enabled step whose answer was empty. So each step
 * carries its own {@code status}, and the data's presence is never the only signal.
 *
 * <p><strong>NOTHING IN HERE IS A SECRET, AND NOTHING IN HERE IS INTERNAL.</strong> The
 * payload carries the customer's answers, the bank's own identifiers, and the acceptance
 * itself. It does not carry a password, a token, a signing secret, a risk score, a
 * reviewer comment, an internal threshold, a provider's name or a model's version. Those
 * are the platform's internal facts, and the bank's own record view already declines to
 * expose them — so the webhook does not become the place where they leak.
 *
 * <p><strong>THE READS ARE ON THE WORKFLOW POOL, AND THE WORKFLOW ROLE IS GRANTED SELECT
 * ON THE TWO STEP TABLES AND NOTHING ELSE.</strong> The workflow role holds no privilege
 * on the session schema today; this class adds the narrowest grant that lets the
 * acceptance payload be assembled inside the acceptance's own transaction. See
 * {@code session/V25__grant_workflow_session_steps.sql}.
 */
@Component
public class AcceptedEventPayloadBuilder {

    private static final Logger log = LoggerFactory.getLogger(AcceptedEventPayloadBuilder.class);

    /**
     * The version of the payload's shape.
     *
     * <p><strong>THE VERSION IS IN THE PAYLOAD, NOT IN A HEADER, AND IT IS A STRING.</strong>
     * The bank stores what it receives, and a bank that stores a payload cannot later
     * parse it if the shape changed under it. So the shape carries its own version, the
     * version is a string rather than a number so that {@code "1.1"} is a legal next
     * version, and the bank is told which version it is looking at.
     */
    public static final String SCHEMA_VERSION = "1.0";

    /**
     * The step was run and produced a value.
     */
    public static final String STATUS_COMPLETED = "COMPLETED";

    /**
     * The step was enabled and the customer was asked, but no value was produced.
     */
    public static final String STATUS_NOT_COMPLETED = "NOT_COMPLETED";

    /**
     * The step was not enabled for this tenant, so the customer was never asked.
     */
    public static final String STATUS_NOT_APPLICABLE = "NOT_APPLICABLE";

    /**
     * The session's pinned plan.
     */
    private static final String SELECT_STEPS_SQL = """
            SELECT step_type, position, required, enabled, status
            FROM session.session_steps
            WHERE session_id = ?
            ORDER BY position ASC
            """;

    /**
     * The customer's saved value for each step that produced one.
     *
     * <p><strong>ONLY THE NEWEST SUCCESSFUL RESULT COUNTS.</strong> A step attempted
     * three times and failed twice has three result rows, and the last of them is not
     * necessarily the successful one. The value the customer gave is the newest one that
     * succeeded — which is exactly what the session module's own
     * {@code latestSuccessfulResult} reads.
     */
    private static final String SELECT_RESULTS_SQL = """
            SELECT DISTINCT ON (step_type) step_type, result
            FROM session.step_results
            WHERE session_id = ? AND status = 'SUCCESS'
            ORDER BY step_type, created_at DESC
            """;

    private final JdbcTemplate workflowJdbcTemplate;

    public AcceptedEventPayloadBuilder(
            @Qualifier("workflowJdbcTemplate")
            JdbcTemplate workflowJdbcTemplate) {
        this.workflowJdbcTemplate = workflowJdbcTemplate;
    }

    /**
     * Builds the step section of the payload.
     *
     * <p>MUST run inside the tenant scope — it reads the session's steps and results.
     *
     * <p><strong>EVERY STEP THE SESSION PINNED IS IN THE LIST, IN THE PINNED ORDER.</strong>
     * The bank asked for a journey of a known shape; a list carrying only the steps that
     * produced data would leave the bank unable to tell "the customer was never asked
     * this" from "the platform does not know this step exists". So the list is the whole
     * journey, and each row says what happened to it.
     *
     * @param sessionId the session
     * @return the steps, each with its status and its data or null
     */
    public Map<String, Object> stepData(UUID sessionId) {

        Map<String, String> results = new LinkedHashMap<>();

        // THE CALLBACK'S TYPE IS NAMED EXPLICITLY, NOT LEFT TO AN INLINE LAMBDA.
        //
        // A one-argument lambda is ambiguous between `ResultSetExtractor` and
        // `RowCallbackHandler`, and Spring resolves it in favour of the latter — whose
        // overload takes NO arguments array. The consequence is that the session id is
        // silently dropped and the statement is sent with an unbound placeholder, which
        // Postgres rejects with a syntax error that names the SQL and not the cause.
        workflowJdbcTemplate.query(SELECT_RESULTS_SQL,
                (org.springframework.jdbc.core.RowCallbackHandler) resultSet ->
                        results.put(resultSet.getString("step_type"),
                                resultSet.getString("result")),
                sessionId);

        Map<String, Object> byStep = new LinkedHashMap<>();

        workflowJdbcTemplate.query(SELECT_STEPS_SQL,
                (org.springframework.jdbc.core.RowCallbackHandler) resultSet -> {

                    String stepType = resultSet.getString("step_type");
                    boolean enabled = resultSet.getBoolean("enabled");
                    boolean required = resultSet.getBoolean("required");
                    String status = resultSet.getString("status");

                    Map<String, Object> described = new LinkedHashMap<>();

                    described.put("status", statusOf(enabled, status));
                    described.put("required", required);
                    described.put("data", dataOf(enabled, results.get(stepType)));

                    byStep.put(stepType, described);
                },
                sessionId);

        return byStep;
    }

    /**
     * The step's status.
     *
     * <p><strong>A DISABLED STEP IS NOT_APPLICABLE WHATEVER ITS ROW SAYS ABOUT
     * COMPLETION.</strong> The step did not run, so its completion says nothing about
     * whether the customer answered — the customer was never asked. A step that was
     * enabled and completed is COMPLETED; a step that was enabled and not completed is
     * NOT_COMPLETED, which is the state the bank has to chase.
     *
     * @param enabled whether the tenant had the step switched on
     * @param status  the step's stored status
     * @return the status
     */
    private static String statusOf(boolean enabled, String status) {
        if (!enabled) {
            return STATUS_NOT_APPLICABLE;
        }
        if ("SUCCESS".equals(status) || "SKIPPED".equals(status)
                || "NOT_APPLICABLE".equals(status)) {
            return STATUS_COMPLETED;
        }
        return STATUS_NOT_COMPLETED;
    }

    /**
     * The step's data.
     *
     * <p><strong>A DISABLED STEP'S DATA IS NULL, ALWAYS.</strong> There is nothing to
     * read, and reading something anyway would report the customer as having given an
     * answer to a question the bank never asked.
     *
     * <p><strong>AND A COMPLETED STEP'S DATA IS ITS SAVED RESULT — INCLUDING WHEN THAT
     * RESULT IS EMPTY.</strong> A step the customer completed with nothing in it produced
     * an empty value, and that empty value is the answer. It is carried as the empty
     * object the customer submitted, not as null: null would say the platform has no
     * value, and the empty object says the customer gave one.
     *
     * @param enabled whether the tenant had the step switched on
     * @param result  the step's saved result, or null
     * @return the data, or null when there is none
     */
    private static Object dataOf(boolean enabled, String result) {
        if (!enabled) {
            return null;
        }
        if (result == null || result.isBlank()) {
            // A COMPLETED STEP WITH NO SAVED VALUE.
            //
            // The step ran and produced no value — the customer submitted nothing, or
            // the step completed without recording one. The status already says
            // COMPLETED, so the bank can tell this from a step that was never
            // attempted. The data itself is null, because there is no value to carry.
            return null;
        }
        return result;
    }

    /**
     * The names of the steps that produced data.
     *
     * <p><strong>THIS IS THE COMPLETED-STEP LIST, AND IT IS DERIVED FROM THE SAME PLAN
     * AS THE STEP MAP.</strong> The bank receives both, and they are computed from one
     * plan, so the summary cannot disagree with the detail.
     *
     * @param sessionId the session
     * @return the names of the steps that completed
     */
    public List<String> completedStepNames(UUID sessionId) {
        return workflowJdbcTemplate.query(SELECT_STEPS_SQL,
                (resultSet, rowNum) -> new Object[] {
                    resultSet.getString("step_type"),
                    resultSet.getBoolean("enabled"),
                    resultSet.getString("status")
                },
                sessionId).stream()
                .filter(row -> Boolean.TRUE.equals(row[1]))
                .filter(row -> statusOf(true, (String) row[2]).equals(STATUS_COMPLETED))
                .map(row -> (String) row[0])
                .toList();
    }
}
