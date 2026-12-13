package com.ekyc.api.auth;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Answers the one question a reviewer's authority depends on: <em>which cases is this
 * person allowed to see?</em>
 *
 * <p><strong>THE BRANCH IS NOT ON THE TOKEN, AND IT IS NOT ON THE CASE.</strong> It is on
 * the STAFF MEMBER — in {@code auth.user_branches} — and it is the join between the two
 * that makes a queue a queue. A maker works the cases raised at the branch they are
 * assigned to; a checker does the same. Without that join, every maker in a bank works
 * every case, which is not a routing rule but the absence of one.
 *
 * <p><strong>THE READ IS ON THE AUTH POOL, INSIDE THE AUTH SCOPE, AND THE ANSWER IS CARRIED
 * DOWN AS A PARAMETER.</strong> The assignment lives in {@code auth}, and the queues are
 * served from the RECORD pool (role {@code ekyc_record_view}) and the WORKFLOW pool. The
 * record role holds SELECT on exactly two tables and nothing else — it has no
 * {@code USAGE} on the {@code auth} schema — and the same is true of the workflow role. So
 * the question is asked HERE, on the pool that may read the answer, and the ANSWER is what
 * travels onward as a bound SQL parameter.
 *
 * <p>This is the same shape as {@code client.StaffBranchRepository.countAssignedStaff} and
 * {@code client.PlatformClientService}'s staff listing, which both read
 * {@code auth.user_branches} through the {@code authJdbcTemplate} and the
 * {@link AuthTenantScope}. The dependency runs one way: the auth module knows nothing about
 * the record and workflow modules, and they know nothing about how the branch is found.
 *
 * <p><strong>AND A SECURITY DEFINER FUNCTION IS DELIBERATELY NOT USED.</strong> The
 * {@code auth.resolve_*} functions exist to read across a boundary that row-level security
 * forbids <em>before the tenant is known</em> (the login path) or <em>across tenants</em>
 * (the platform administrator's discovery). Here the tenant IS known, the table is
 * tenant-scoped, and a SECURITY DEFINER read would bypass the very policy that makes the
 * table safe — and would need an {@code EXECUTE} grant for a second role, widening the
 * record role's reach for no reason.
 */
@Component
public class StaffBranchResolver {

    /**
     * The role that administers the whole bank, and the role that administers the whole
     * platform.
     *
     * <p><strong>THESE ARE THE TWO ROLES THAT ARE NOT RESTRICTED TO A BRANCH.</strong> An
     * administrator administers every branch, so an assignment row on them would say "this
     * person works at Dhaka" when they work at all eight. Their authority is not a branch;
     * it is the absence of one.
     */
    private static final List<String> TENANT_WIDE_ROLES = List.of("TENANT_ADMIN", "PLATFORM_ADMIN");

    /**
     * The assignment read.
     *
     * <p><strong>BOTH THE TENANT AND THE USER ARE IN THE WHERE CLAUSE.</strong> A user id
     * is unique on its own, so the tenant is not needed for correctness — but it is in the
     * clause so that a row belonging to another tenant can never be counted as this one's,
     * and so that the RLS policy on {@code auth.user_branches} is exercised rather than
     * bypassed. The policy is the braces; the predicate is the belt.
     *
     * <p><strong>AND NO JOIN, BECAUSE THE ASSIGNMENT IS ALREADY THE FACT.</strong>
     * {@code auth.user_branches}'s primary key is {@code (user_id, client_id)}, so a user
     * has AT MOST ONE assignment. There is nothing to join for and nothing to aggregate.
     */
    private static final String ASSIGNED_BRANCH_SQL = """
            SELECT branch_code
            FROM auth.user_branches
            WHERE client_id = ? AND user_id = ?
            """;

    private final JdbcTemplate authJdbcTemplate;

    private final AuthTenantScope tenantScope;

    /**
     * @param authJdbcTemplate the auth pool's template
     * @param tenantScope      the auth scope, which owns the transaction
     */
    public StaffBranchResolver(
            @Qualifier("authJdbcTemplate") JdbcTemplate authJdbcTemplate,
            AuthTenantScope tenantScope) {
        this.authJdbcTemplate = authJdbcTemplate;
        this.tenantScope = tenantScope;
    }

    /**
     * What a reviewer is allowed to see.
     *
     * <p><strong>THE TWO FIELDS ANSWER TWO DIFFERENT QUESTIONS, AND THE SECOND ONE IS WHY
     * A NULL BRANCH IS NOT AMBIGUOUS.</strong> {@code branchCode} says which branch, and
     * {@code tenantWide} says whether there is one at all. Without the second field, "no
     * branch" would mean two very different things — "an administrator, who sees every
     * branch" and "a reviewer with no assignment, who sees none" — and the caller would
     * have to guess which it was holding.
     *
     * @param branchCode the branch they are assigned to, or null
     * @param tenantWide whether they see the whole tenant, whatever its branches
     */
    public record BranchScope(String branchCode, boolean tenantWide) {

        /**
         * The scope of somebody who is assigned to no branch and is not an administrator.
         *
         * <p><strong>THIS IS "SEES NOTHING", AND IT IS NOT THE SAME AS "SEES EVERYTHING".</strong>
         * A reviewer with no assignment row has no queue. They are not an administrator, so
         * the tenant-wide case does not apply to them, and they are not assigned, so they
         * are not restricted to one branch either. The honest answer is that there is
         * nothing for them to work.
         */
        public static final BranchScope NOTHING = new BranchScope(null, false);

        /**
         * The scope of somebody who administers every branch.
         */
        public static final BranchScope EVERY_BRANCH = new BranchScope(null, true);

        /**
         * Whether this scope lets the holder see every branch's cases.
         *
         * @return true when the holder is not restricted to a branch
         */
        public boolean coversEveryBranch() {
            return tenantWide;
        }

        /**
         * Whether this scope restricts the holder to one branch.
         *
         * @return true when the holder works exactly one branch
         */
        public boolean isBranchRestricted() {
            return !tenantWide && branchCode != null;
        }
    }

    /**
     * The branch a staff member is assigned to.
     *
     * @param clientId the tenant
     * @param userId   the staff member
     * @return the branch code, or empty when the member has no assignment
     */
    public Optional<String> assignedBranch(UUID clientId, UUID userId) {
        if (clientId == null) {
            throw new IllegalArgumentException("clientId must not be null");
        }
        if (userId == null) {
            throw new IllegalArgumentException("userId must not be null");
        }

        // THE SCOPE, AND IT IS THE AUTH SCOPE.
        //
        // The transaction has to run on the AUTH pool, because that is the pool whose
        // connection the tenant setting has to land on. The `@Transactional` annotation
        // binds to the ADMINISTRATIVE pool, so a transaction opened by the annotation
        // would leave the policy seeing no tenant — and the policy fails CLOSED, so the
        // read would return zero rows and the reviewer would be told they have no branch.
        return tenantScope.inScope(clientId, () -> {
            List<String> branches = authJdbcTemplate.query(
                    ASSIGNED_BRANCH_SQL,
                    (resultSet, rowNum) -> resultSet.getString("branch_code"),
                    clientId, userId);

            return branches.isEmpty() ? Optional.empty() : Optional.of(branches.get(0));
        });
    }

    /**
     * What this reviewer is allowed to see.
     *
     * <p><strong>THE ROLES DECIDE WHETHER THERE IS A RESTRICTION AT ALL, AND THE
     * ASSIGNMENT DECIDES WHICH BRANCH.</strong> The two questions are asked in that order,
     * and neither is asked on the other's behalf:
     *
     * <ul>
     *   <li>An administrator sees every branch — {@link BranchScope#EVERY_BRANCH}.</li>
     *   <li>A maker or a checker is assigned to one branch —
     *       {@code new BranchScope(code, false)}.</li>
     *   <li>A reviewer with no assignment row sees nothing —
     *       {@link BranchScope#NOTHING}.</li>
     * </ul>
     *
     * <p><strong>AND THE ROLES ARE THE STORED ONES, NOT THE TOKEN'S.</strong> The access
     * token carries the roles the user held when it was issued; a role granted or revoked
     * since then lives only in the table. A restriction that read the token would honour a
     * revoked role until the token expired. The caller passes the roles it read from the
     * database, which is the same list the reviewer's standing was checked against.
     *
     * @param clientId the tenant
     * @param userId   the reviewer
     * @param roles    the reviewer's stored staff roles
     * @return what the reviewer may see
     */
    public BranchScope resolve(UUID clientId, UUID userId, List<String> roles) {
        if (roles != null && roles.stream().anyMatch(TENANT_WIDE_ROLES::contains)) {
            return BranchScope.EVERY_BRANCH;
        }

        return assignedBranch(clientId, userId)
                .map(code -> new BranchScope(code, false))
                .orElse(BranchScope.NOTHING);
    }
}
