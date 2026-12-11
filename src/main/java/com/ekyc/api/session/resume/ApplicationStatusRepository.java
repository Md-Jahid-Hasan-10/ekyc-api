package com.ekyc.api.session.resume;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads the CURRENT status of a submitted application.
 *
 * <p><strong>WHY THE SESSION MODULE CANNOT READ {@code workflow.kyc_applications} ITSELF.</strong>
 * It cannot, and that is correct. {@code ekyc-api} gives each capability schema its own Postgres
 * role, and the boundary is enforced by grants: {@code ekyc_session_app} holds USAGE on
 * {@code session} and on nothing else, so a query against the {@code workflow} schema fails with
 * "permission denied for schema workflow" rather than returning the wrong answer.
 *
 * <p><strong>SO THIS READS THE ONE SANCTIONED CROSS-SCHEMA OBJECT.</strong>
 * {@code workflow.kyc_record_view} is owned by the {@code ekyc_record_view} role — NOSUPERUSER,
 * NOBYPASSRLS, granted SELECT on exactly two tables — and it projects
 * {@code COALESCE(a.status, s.status) AS status}: the application's status when the application
 * exists, and the session's own status when it does not.
 *
 * <p>The view is declared {@code WITH (security_invoker = true)}, so it runs as the CALLER. The
 * caller's {@code app.client_id} applies and BOTH sides' forced row-level-security policies filter
 * the rows. That is why this repository is read through
 * {@link com.ekyc.api.record.RecordTenantScope} and not through the session's own scope: the
 * tenant setting is TRANSACTION-scoped, and a record-pool query inside a session-pool transaction
 * would have no tenant at all — and row-level security fails CLOSED, so the read would return
 * zero rows silently.
 *
 * <p><strong>AND IT IS A TWO-COLUMN READ ON PURPOSE.</strong> The customer path needs the
 * application's status and nothing else. This is deliberately not
 * {@link com.ekyc.api.record.RecordRepository} — that is the BANK's 24-column record API, and the
 * customer's thank-you page must not sit on the bank's read model.
 */
@Repository
public class ApplicationStatusRepository {

    /**
     * The application's current status, for a session that has one.
     *
     * <p><strong>THE {@code application_id IS NOT NULL} IS LOAD-BEARING.</strong> The view
     * LEFT JOINs the applications onto the sessions, so it produces a row for EVERY session — and
     * for a session that was never submitted, that row's status is the SESSION's status, because
     * the {@code COALESCE} found no application to prefer. Without this predicate a session with
     * no application would be indistinguishable from one whose application had not yet been
     * decided, and the resume would report a decision that was never made.
     *
     * <p>The predicate is in the SQL rather than in the caller, so that every reader of this
     * repository gets the same distinction.
     *
     * <p>The view is qualified explicitly. The record pool's {@code search_path} points at
     * {@code workflow}, but relying on that would make the statement's meaning depend on a
     * connection setting rather than on the statement itself.
     */
    private static final String FIND_APPLICATION_STATUS_SQL = """
            SELECT status
            FROM workflow.kyc_record_view
            WHERE client_id = ?
              AND session_id = ?
              AND application_id IS NOT NULL
            """;

    private final JdbcTemplate recordJdbcTemplate;

    /**
     * @param recordJdbcTemplate the merged-records reader's template
     */
    public ApplicationStatusRepository(
            @Qualifier("recordJdbcTemplate") JdbcTemplate recordJdbcTemplate) {
        this.recordJdbcTemplate = recordJdbcTemplate;
    }

    /**
     * Reads the current status of the application for a session.
     *
     * <p><strong>THE STATUS IS A RAW STRING, AND IT IS DELIBERATELY NOT PARSED INTO AN
     * ENUM.</strong> {@code KycApplication.Status.fromValue} throws on a value it does not know,
     * and a value the database holds and the enum does not is a divergence that should be visible
     * rather than swallowed — but it must not become an exception on a customer-facing path, where
     * the caller has a safe fallback. So the status is carried as the database's own text and the
     * caller decides what it means.
     *
     * <p><strong>MUST run inside the record pool's tenant scope.</strong> See the class javadoc.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the application's current status, or empty when this session has no application
     */
    public Optional<String> findStatus(UUID clientId, UUID sessionId) {
        List<String> statuses = recordJdbcTemplate.queryForList(
                FIND_APPLICATION_STATUS_SQL, String.class, clientId, sessionId);

        return statuses.isEmpty() ? Optional.empty() : Optional.of(statuses.get(0));
    }
}
