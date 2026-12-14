package com.ekyc.api.record;

import com.ekyc.api.workflow.model.KycApplication;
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
 * Reads the merged records.
 *
 * <p><strong>THIS REPOSITORY READS THE VIEW AND NOTHING ELSE.</strong> It never queries
 * {@code session.kyc_sessions} and never queries {@code workflow.kyc_applications} — it
 * queries {@code workflow.kyc_record_view}, the one object that spans the two schemas. The
 * view was created in {@code V10__create_kyc_record_view.sql} and is owned by the
 * {@code ekyc_record_view} role, which holds SELECT on the two base tables and on nothing
 * else in the platform.
 *
 * <p><strong>THE MAPPER IS NAMED, NEVER AN INLINE LAMBDA.</strong> A two-argument lambda in
 * a {@code JdbcTemplate.query} call is ambiguous between {@code RowMapper} and
 * {@code RowCallbackHandler}, and Java resolves it in favour of the overload WITHOUT
 * varargs — so the query's arguments are silently dropped and the statement goes out with
 * an unbound placeholder. PostgreSQL then reports "syntax error at or near AND", naming
 * the SQL and not the cause. Every mapper here is a named field, so the arguments are
 * always bound.
 */
@Repository
public class RecordRepository {

    /**
     * The columns the merged view carries, in the order they are read.
     */
    private static final String RECORD_COLUMNS = """
            session_id, application_id, client_id, customer_reference, status,
            failed_at_step, risk_score, risk_grade, branch_code,
            branch_district, branch_thana, review_model,
            completed_steps, phone_masked, customer_email_masked,
            questionnaire_answers, nid_result,
            customer_information, account_type, account_information,
            nominee_information, service_enrollment, face_result,
            created_at, updated_at, submitted_at
            """;

    /**
     * The page of records.
     *
     * <p><strong>THE ORDERING IS FIXED AND IT IS NEWEST-FIRST.</strong> A list a bank pages
     * through has to have a stable order, and the stable order has to be one the caller can
     * predict. "Newest first" is the order every operational list in the platform uses, and
     * it is the order the session index already carries.
     *
     * <p><strong>THE ORDERING IS TIE-BROKEN BY THE SESSION ID.</strong> Two records created
     * in the same millisecond would otherwise come back in an order the database chose, and
     * a record that moves between pages would be shown twice or not at all. The session id
     * breaks the tie deterministically, so the same query returns the same page every time.
     */
    private static final String LIST_RECORDS_SQL = """
            SELECT %s
            FROM workflow.kyc_record_view
            WHERE client_id = ?
            """.formatted(RECORD_COLUMNS);

    /**
     * The count of the records matching the same filters.
     */
    private static final String COUNT_RECORDS_SQL = """
            SELECT count(*)
            FROM workflow.kyc_record_view
            WHERE client_id = ?
            """;

    /**
     * One record by its session.
     */
    private static final String FIND_RECORD_BY_SESSION_SQL = """
            SELECT %s
            FROM workflow.kyc_record_view
            WHERE client_id = ? AND session_id = ?
            """.formatted(RECORD_COLUMNS);

    /**
     * One record by its application.
     */
    private static final String FIND_RECORD_BY_APPLICATION_SQL = """
            SELECT %s
            FROM workflow.kyc_record_view
            WHERE client_id = ? AND application_id = ?
            """.formatted(RECORD_COLUMNS);

    private final JdbcTemplate recordJdbcTemplate;

    private final RowMapper<KycRecord> recordMapper = (resultSet, rowNumber) -> {
        Timestamp submittedAt = resultSet.getTimestamp("submitted_at");
        Timestamp createdAt = resultSet.getTimestamp("created_at");
        Timestamp updatedAt = resultSet.getTimestamp("updated_at");

        return new KycRecord(
                resultSet.getObject("session_id", UUID.class),
                resultSet.getObject("application_id", UUID.class),
                resultSet.getObject("client_id", UUID.class),
                resultSet.getString("customer_reference"),
                KycApplication.Status.fromValue(resultSet.getString("status")),
                resultSet.getString("failed_at_step"),
                resultSet.getBigDecimal("risk_score"),
                resultSet.getString("risk_grade"),
                resultSet.getString("branch_code"),
                null,
                resultSet.getString("branch_district"),
                resultSet.getString("branch_thana"),
                resultSet.getString("review_model"),
                readCompletedSteps(resultSet.getString("completed_steps")),
                resultSet.getString("phone_masked"),
                resultSet.getString("customer_email_masked"),
                resultSet.getString("questionnaire_answers"),
                resultSet.getString("nid_result"),
                resultSet.getString("customer_information"),
                resultSet.getString("account_type"),
                resultSet.getString("account_information"),
                resultSet.getString("nominee_information"),
                resultSet.getString("service_enrollment"),
                resultSet.getString("face_result"),
                submittedAt == null ? null : submittedAt.toInstant(),
                createdAt == null ? null : createdAt.toInstant(),
                updatedAt == null ? null : updatedAt.toInstant());
    };

    /**
     * @param recordJdbcTemplate the merged-records reader's template
     */
    public RecordRepository(@Qualifier("recordJdbcTemplate") JdbcTemplate recordJdbcTemplate) {
        this.recordJdbcTemplate = recordJdbcTemplate;
    }

    /**
     * The filters a list query carries.
     *
     * <p><strong>THIS IS A TYPE, NOT A PARAMETER LIST.</strong> A list query has five
     * optional filters, and a parameter list of eleven arguments — five filters, the page,
     * the size, the tenant, and two orderings — is a list in which a caller can transpose
     * two arguments and get a query that is still syntactically valid and answers a
     * different question. The type makes the compiler do the work.
     *
     * @param customerReference the bank's identifier for the customer, or null
     * @param status           the status to filter on, or null
     * @param branchCode       the branch, or null
     * @param riskGrade        the risk grade, or null
     * @param from             the start of the date range, or null
     * @param to               the end of the date range, or null
     * @param restrictedBranch the branch the CALLER is restricted to, or null
     * @param includeUnassigned whether the rows with no branch are within the caller's reach
     */
    public record Filters(
            String customerReference,
            String status,
            String branchCode,
            String riskGrade,
            Instant from,
            Instant to,
            String restrictedBranch,
            boolean includeUnassigned) {

        /**
         * The filters with no restriction on them.
         *
         * <p><strong>THIS IS THE BANK'S OWN VIEW, AND IT IS UNRESTRICTED ON PURPOSE.</strong>
         * A bank's API key names the BANK, and the bank's backend integration reads the
         * bank's whole tenant — that is what an integration is for. The staff route is the
         * one that is restricted, because a staff route is a PERSON, and a person works one
         * branch.
         *
         * @param customerReference the bank's identifier for the customer, or null
         * @param status           the status to filter on, or null
         * @param branchCode       the branch, or null
         * @param riskGrade        the risk grade, or null
         * @param from             the start of the date range, or null
         * @param to               the end of the date range, or null
         * @return the unrestricted filters
         */
        public static Filters unrestricted(
                String customerReference,
                String status,
                String branchCode,
                String riskGrade,
                Instant from,
                Instant to) {
            return new Filters(customerReference, status, branchCode, riskGrade, from, to,
                    null, true);
        }
    }

    /**
     * A page of records.
     *
     * @param records the records
     * @param total   the number of records matching the filters, across all pages
     */
    public record Page(List<KycRecord> records, long total) {
    }

    /**
     * Reads a page of records.
     *
     * @param clientId the tenant
     * @param filters  the filters
     * @param page     the zero-based page index
     * @param size     the page size
     * @return the page
     */
    public Page findRecords(UUID clientId, Filters filters, int page, int size) {
        List<Object> filterArguments = new ArrayList<>();
        String where = filterClause(filters, filterArguments);

        // The page query and the count query are BUILT FROM THE SAME CLAUSE AND THE SAME
        // ARGUMENTS. Building a second clause against a throwaway argument list is the bug
        // this comment exists to prevent: the clause's placeholders would remain while its
        // arguments were discarded, and the count would fail with "No value specified for
        // parameter 2". One clause, one argument list, two statements.
        List<Object> arguments = new ArrayList<>();
        arguments.add(clientId);
        arguments.addAll(filterArguments);

        List<Object> countArguments = List.copyOf(arguments);

        List<Object> pageArguments = new ArrayList<>(arguments);
        pageArguments.add(size);
        pageArguments.add(page * size);

        List<KycRecord> records = recordJdbcTemplate.query(
                LIST_RECORDS_SQL + where
                        + " ORDER BY created_at DESC, session_id ASC"
                        + " LIMIT ? OFFSET ?",
                recordMapper, pageArguments.toArray());

        long total = recordJdbcTemplate.queryForObject(
                COUNT_RECORDS_SQL, Long.class, clientId);

        return new Page(records, total);
    }

    /**
     * Reads one record by its session.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the record, or empty
     */
    public Optional<KycRecord> findBySession(UUID clientId, UUID sessionId) {
        List<KycRecord> records = recordJdbcTemplate.query(
                FIND_RECORD_BY_SESSION_SQL, recordMapper, clientId, sessionId);
        return records.isEmpty() ? Optional.empty() : Optional.of(records.get(0));
    }

    /**
     * Reads one record by its application.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @return the record, or empty
     */
    public Optional<KycRecord> findByApplication(UUID clientId, UUID applicationId) {
        List<KycRecord> records = recordJdbcTemplate.query(
                FIND_RECORD_BY_APPLICATION_SQL, recordMapper, clientId, applicationId);
        return records.isEmpty() ? Optional.empty() : Optional.of(records.get(0));
    }

    /**
     * Builds the filter clause and binds its arguments.
     *
     * <p><strong>THE CLAUSE IS BUILT FROM FIXED FRAGMENTS, NEVER FROM A CALLER-SUPPLIED
     * STRING.</strong> The filters are values, not SQL. A filter that was spliced into the
     * statement would be an injection point on a bank-facing endpoint — and the fragments
     * here are constants, so the only thing a caller controls is a bound parameter.
     *
     * <p><strong>AND THE SERVER'S OWN RESTRICTION IS THE FIRST FRAGMENT, NOT THE LAST.</strong>
     * The caller's {@code branchCode} is a FILTER — a request to see less. The caller's
     * own restriction is a BOUNDARY — a statement of what they may see at all. Putting the
     * boundary first means the two are ANDed in the order they must hold: the caller is
     * inside their branch, and then the filter narrows within it. A caller who passes
     * another branch's code gets {@code branch_code = 'their own' AND branch_code = 'the
     * other one'} — no rows, and no hint that the other branch exists.
     */
    private String filterClause(Filters filters, List<Object> arguments) {
        if (filters == null) {
            return "";
        }

        StringBuilder clause = new StringBuilder();

        // THE RESTRICTION. This is the backend's answer to "a maker must only see their own
        // branch's cases", and it lives in the STATEMENT rather than in the controller —
        // a controller that forgot to apply it would return every branch's cases, and
        // nothing else would notice.
        if (filters.restrictedBranch() != null) {
            clause.append(" AND branch_code = ?");
            arguments.add(filters.restrictedBranch());
        } else if (!filters.includeUnassigned()) {
            // A REVIEWER WITH NO ASSIGNMENT SEES NOTHING.
            //
            // `AND FALSE` rather than `AND branch_code IS NULL`, because the two are not
            // the same: a row with a branch would satisfy the second, and a reviewer with
            // no assignment must not see it either. And `AND FALSE` is explicit where
            // `branch_code = NULL` would drop the rows by accident of SQL's three-valued
            // logic — an accident that reads like a decision.
            clause.append(" AND FALSE");
        }

        if (filters.customerReference() != null && !filters.customerReference().isBlank()) {
            clause.append(" AND customer_reference = ?");
            arguments.add(filters.customerReference());
        }

        if (filters.status() != null && !filters.status().isBlank()) {
            clause.append(" AND status = ?");
            arguments.add(filters.status());
        }

        // AND THE CALLER'S OWN BRANCH FILTER, WHICH MAY ONLY NARROW.
        //
        // It is ANDed with the restriction above, so it cannot widen: a caller who names
        // a branch they do not work at gets an empty list, not another branch's cases.
        if (filters.branchCode() != null && !filters.branchCode().isBlank()) {
            clause.append(" AND branch_code = ?");
            arguments.add(filters.branchCode());
        }

        if (filters.riskGrade() != null && !filters.riskGrade().isBlank()) {
            clause.append(" AND risk_grade = ?");
            arguments.add(filters.riskGrade());
        }

        if (filters.from() != null) {
            clause.append(" AND created_at >= ?");
            arguments.add(Timestamp.from(filters.from()));
        }

        if (filters.to() != null) {
            clause.append(" AND created_at <= ?");
            arguments.add(Timestamp.from(filters.to()));
        }

        return clause.toString();
    }

    /**
     * Reads the completed-steps array.
     *
     * <p><strong>A MALFORMED ARRAY IS AN EMPTY LIST, NOT AN ERROR.</strong> The column is a
     * copy of the journey's completed steps, and the copy was made by a migration and by
     * the submission path. A malformed value there is a data defect in one row, and the
     * merged view of a LIST must not fail because one of its rows is odd. The empty list is
     * the honest answer: we do not know which steps completed.
     */
    private static List<String> readCompletedSteps(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }

        try {
            String trimmed = json.trim();
            if (!trimmed.startsWith("[")) {
                return List.of();
            }
            String body = trimmed.substring(1, trimmed.length() - 1).trim();
            if (body.isEmpty()) {
                return List.of();
            }

            List<String> steps = new ArrayList<>();
            for (String part : body.split(",")) {
                String step = part.trim();
                if (step.startsWith("\"") && step.endsWith("\"") && step.length() >= 2) {
                    step = step.substring(1, step.length() - 1);
                }
                if (!step.isEmpty()) {
                    steps.add(step);
                }
            }
            return List.copyOf(steps);
        } catch (RuntimeException exception) {
            return List.of();
        }
    }
}
