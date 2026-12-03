package com.ekyc.api.observability;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Samples the number of KYC sessions in flight and publishes it as a gauge.
 *
 * <p><strong>WHY THIS IS A SAMPLED READ RATHER THAN A COUNTER.</strong> The number of
 * sessions that exist right now is a gauge, not a counter: a journey that finishes
 * leaves the count, so the number goes down as well as up. It cannot be derived from a
 * counter of creations either, because the API does not know when a journey finishes —
 * that happens in the workflow module, in another process.
 *
 * <p>So the count is read from the database. That is a query on a timer, which is why
 * the interval is a minute rather than the scrape interval.
 *
 * <p><strong>WHY THE QUERY CALLS A FUNCTION INSTEAD OF SELECTING THE TABLE.</strong> The
 * obvious query is:
 *
 * <pre>
 *   SELECT count(*) FROM session.kyc_sessions WHERE status = 'IN_PROGRESS';
 * </pre>
 *
 * and it returns ZERO ROWS — not an error, zero rows — for the API's own session role.
 * The table carries a default-deny RLS policy over {@code client_id} with FORCE ROW
 * LEVEL SECURITY, and every role that can log in is NOSUPERUSER NOBYPASSRLS. A statement
 * with no tenant context matches nothing.
 *
 * <p>That is the policy working, and it is also why the dashboard panel would otherwise
 * be permanently empty — and an empty panel and a broken panel look identical to
 * whoever is on call.
 *
 * <p>So the count comes from {@code session.active_session_counts()}, a SECURITY DEFINER
 * function owned by a NOLOGIN role that cannot be connected to. The function returns
 * COUNTS, not rows and not identifiers, so there is no way to use it to reach a tenant's
 * data. See {@code db/migration/session/V14__create_session_metrics_function.sql}.
 *
 * <p><strong>WHY NO TENANT SCOPE IS OPENED AROUND THE CALL.</strong> The function is
 * SECURITY DEFINER and owned by a role with BYPASSRLS, so it reads past the policy on
 * its own. Opening a tenant scope would be pointless — and the scope's whole purpose is
 * to make reads FAIL CLOSED for a role that cannot bypass the policy. This call is the
 * one place in the API where a read is legitimately not tenant-scoped, and it is
 * deliberately narrow: it asks a counting question and gets a number back.
 */
@Component
public class SessionActivitySampler {

    private static final Logger log = LoggerFactory.getLogger(SessionActivitySampler.class);

    /**
     * The counting function. Owned by the NOLOGIN discovery role; see the class
     * javadoc and the migration.
     */
    private static final String COUNT_SQL = "SELECT status, sessions FROM session.active_session_counts()";

    private final JdbcTemplate sessionJdbcTemplate;

    private final ApiMetrics metrics;

    /**
     * Creates the sampler.
     *
     * @param sessionJdbcTemplate the SESSION pool's template — the pool whose role may
     *                            EXECUTE the counting function
     * @param metrics            the platform's meters
     */
    public SessionActivitySampler(
            @Qualifier("sessionJdbcTemplate") JdbcTemplate sessionJdbcTemplate,
            ApiMetrics metrics) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
        this.metrics = metrics;
    }

    /**
     * Reads the session counts and pushes them into the gauges.
     *
     * <p>A failure is logged and swallowed, for the same reason the worker's outbox
     * sampler's is: this job makes a number visible, and a stale number is better than
     * none. Letting the exception escape would kill the scheduled task, and Spring's
     * scheduler would then log the failure every minute forever while the gauges stayed
     * frozen.
     */
    @Scheduled(fixedDelayString = "${ekyc.session.activity-sample-interval-ms:60000}")
    public void sample() {
        try {
            Map<String, Long> counts = new java.util.LinkedHashMap<>();
            sessionJdbcTemplate.query(COUNT_SQL, rs -> {
                counts.put(rs.getString("status"), rs.getLong("sessions"));
            });

            long total = 0;
            for (Map.Entry<String, Long> entry : counts.entrySet()) {
                metrics.setActiveSessionsByStatus(entry.getKey(), entry.getValue());
                total += entry.getValue();
            }
            metrics.setActiveSessions(total);

            log.debug("sampled {} session(s) across {} status(es)", total, counts.size());

        } catch (Exception e) {
            log.warn("could not sample the session activity: {}", e.getMessage());
        }
    }
}
