package com.ekyc.api.client;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The staff assigned to a branch.
 *
 * <p><strong>THIS IS A SEPARATE REPOSITORY BECAUSE THE DATA IS IN ANOTHER SCHEMA, AND THE
 * OTHER SCHEMA HAS A DIFFERENT ROLE.</strong> The branches live in {@code client}, and the
 * staff live in {@code auth}. Each schema has its own connection pool and its own
 * database role, and the roles do not overlap: {@code ekyc_client_app} has no {@code USAGE}
 * on the {@code auth} schema at all.
 *
 * <p><strong>THE FAILURE WAS A 500, AND IT WAS FOUND BY RUNNING THE CODE.</strong> The
 * first version of this read sat in {@link BranchRepository}, which is wired to the CLIENT
 * pool. Closing a branch therefore failed with
 * {@code ERROR: permission denied for schema auth} — a bad SQL grammar error surfaced as
 * an HTTP 500 with the message "An unexpected error occurred". The unit test did not catch
 * it, because the unit test mocks the repository and the mock never touches a database.
 *
 * <p><strong>THE POOL IS NOT A DETAIL — IT IS THE TENANT SETTING.</strong> The RLS policy
 * reads {@code app.client_id}, which is set for the current transaction only. A query that
 * runs on a DIFFERENT connection from the one that set it never sees the tenant — and the
 * policy then fails CLOSED, returning zero rows rather than an error. So a read of an
 * {@code auth} table must run inside {@link AuthTenantScope}, which opens its transaction
 * on the AUTH pool. See {@link PlatformClientService} for the same reasoning applied to the
 * staff listing.
 */
@Repository
public class StaffBranchRepository {

    /**
     * How many staff are assigned to a branch.
     *
     * <p><strong>THE JOIN IS ON BOTH THE ID AND THE TENANT.</strong> A user id is unique on
     * its own, so joining on the id alone would be enough for correctness — but the tenant
     * is in the join so that a row from another tenant cannot be counted, and so that the
     * RLS policy on {@code auth.users} applies to the users table as well as to the
     * assignment table. Both tables are RLS-protected, and the count reads the assignment
     * table under the tenant's policy and the users table under its own.
     */
    private static final String COUNT_ASSIGNED = """
            SELECT count(*)
            FROM auth.user_branches ub
            JOIN auth.users u ON u.id = ub.user_id AND u.client_id = ub.client_id
            WHERE ub.client_id = ? AND ub.branch_code = ? AND u.status = 'ACTIVE'
            """;

    private final JdbcTemplate authJdbcTemplate;

    public StaffBranchRepository(
            @org.springframework.beans.factory.annotation.Qualifier("authJdbcTemplate")
            JdbcTemplate authJdbcTemplate) {
        this.authJdbcTemplate = authJdbcTemplate;
    }

    /**
     * How many ACTIVE staff are assigned to a branch.
     *
     * <p><strong>ONLY ACTIVE STAFF ARE COUNTED.</strong> A staff member who has been
     * deactivated is not on the branch any more — they cannot pick up a case there — so
     * counting them would refuse a close for a reason that does not exist.
     *
     * @param clientId the tenant
     * @param code     the branch's code
     * @return how many staff are assigned
     */
    public int countAssignedStaff(UUID clientId, String code) {
        Integer count = authJdbcTemplate.queryForObject(
                COUNT_ASSIGNED, Integer.class, clientId, code);
        return count == null ? 0 : count;
    }
}
