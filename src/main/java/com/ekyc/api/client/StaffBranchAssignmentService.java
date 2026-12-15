package com.ekyc.api.client;

import com.ekyc.api.auth.AuthTenantScope;
import com.ekyc.api.auth.BranchAvailability;
import com.ekyc.api.auth.StaffBranchResolver;
import com.ekyc.api.auth.model.UserRole;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * MOVES A STAFF MEMBER TO ANOTHER BRANCH — and writes down that it happened.
 *
 * <p><strong>THE ASSIGNMENT LIVES IN THE AUTH SCHEMA, AND THE BRANCH LIVES IN THE CLIENT
 * ONE.</strong> The row that says "this maker works at Rangpur" is in
 * {@code auth.user_branches}, on the AUTH pool. The branch it names is in
 * {@code client.tenant_branches}, on the CLIENT pool. The two schemas cannot read each
 * other, so the question "is this branch one this bank currently offers?" is asked through
 * {@link BranchAvailability} — the interface that exists for exactly this crossing — and
 * the answer comes back as a boolean rather than as a row.
 *
 * <p><strong>AND A MAKER OR A CHECKER MUST HAVE A BRANCH, WHILE AN ADMINISTRATOR MUST NOT.</strong>
 * The rule is the same one the invitation path already enforces, and it is enforced here
 * too rather than being assumed: a maker with no branch has no queue, and an
 * administrator with a branch has been told they work somewhere they do not.
 *
 * <p><strong>AND THE MOVE IS AUDITED, WITH BOTH BRANCHES NAMED.</strong> The trail answers
 * "who moved, when, from where to where". A person moved from no branch at all has an old
 * value of nothing, and the trail says so rather than claiming they were somewhere they
 * never were.
 */
@Component
public class StaffBranchAssignmentService {

    private static final Logger log = LoggerFactory.getLogger(StaffBranchAssignmentService.class);

    /**
     * The code of a refusal to assign a branch to somebody who must not have one.
     */
    public static final String BRANCH_REQUIRED_CODE = "client.branch_required";

    /**
     * The code of a refusal to assign a branch that is not one this bank offers.
     */
    public static final String BRANCH_NOT_OPEN_CODE = "client.branch_not_open";

    /**
     * The code of a refusal to assign a branch to an administrator.
     */
    public static final String BRANCH_NOT_ALLOWED_CODE = "client.branch_not_allowed";

    /**
     * The code of a refusal to move somebody who is not this bank's staff.
     */
    public static final String STAFF_MEMBER_NOT_FOUND_CODE = "client.staff_member_not_found";

    /**
     * The assignment read.
     */
    private static final String CURRENT_ASSIGNMENT_SQL = """
            SELECT branch_code FROM auth.user_branches
            WHERE client_id = ? AND user_id = ?
            """;

    /**
     * The assignment write. The primary key is {@code (user_id, client_id)}, so a person
     * has AT MOST ONE assignment and this is an upsert rather than an insert.
     */
    private static final String UPSERT_ASSIGNMENT_SQL = """
            INSERT INTO auth.user_branches (client_id, user_id, branch_code, created_at, updated_at)
            VALUES (?, ?, ?, now(), now())
            ON CONFLICT (user_id, client_id)
            DO UPDATE SET branch_code = EXCLUDED.branch_code, updated_at = now()
            """;

    /**
     * The assignment's removal.
     */
    private static final String DELETE_ASSIGNMENT_SQL = """
            DELETE FROM auth.user_branches WHERE client_id = ? AND user_id = ?
            """;

    /**
     * The roles a staff member holds.
     */
    private static final String ROLES_SQL = """
            SELECT role FROM auth.user_roles WHERE client_id = ? AND user_id = ?
            """;

    private final JdbcTemplate authJdbcTemplate;

    private final AuthTenantScope authTenantScope;

    private final BranchAvailability branchAvailability;

    private final StaffBranchResolver branchResolver;

    private final ClientAuditService auditService;

    private final ClientTenantScope clientTenantScope;

    public StaffBranchAssignmentService(
            @Qualifier("authJdbcTemplate") JdbcTemplate authJdbcTemplate,
            AuthTenantScope authTenantScope,
            BranchAvailability branchAvailability,
            StaffBranchResolver branchResolver,
            ClientAuditService auditService,
            ClientTenantScope clientTenantScope) {
        this.authJdbcTemplate = authJdbcTemplate;
        this.authTenantScope = authTenantScope;
        this.branchAvailability = branchAvailability;
        this.branchResolver = branchResolver;
        this.auditService = auditService;
        this.clientTenantScope = clientTenantScope;
    }

    /**
     * Moves a staff member to a branch, or takes them off one.
     *
     * <p><strong>A NULL BRANCH IS NOT ALWAYS AN ERROR.</strong> A maker with no branch is a
     * real state the platform allows — the bank administrator can assign one later — so
     * the assignment can be REMOVED. What is refused is a maker being left with no branch
     * by accident: the caller must say which they mean.
     *
     * @param clientId   the tenant
     * @param userId     the staff member being moved
     * @param branchCode the branch they are moved to, or null to remove the assignment
     * @param actorId    the administrator making the change
     * @return the branch code they are now at, or null
     */
    public String assign(UUID clientId, UUID userId, String branchCode, UUID actorId) {

        List<String> roles = rolesOf(clientId, userId);

        if (roles.isEmpty()) {
            // THE PERSON IS NOT THIS BANK'S STAFF. The read is tenant-scoped, so a user
            // id from another bank resolves to no roles at all — and a move for somebody
            // who is not here is a refusal, not a silent no-op.
            log.warn("Refused to move staff member {} of tenant {}, who is not this bank's "
                    + "staff", userId, clientId);
            throw new ClientExceptions.Unprocessable(
                    STAFF_MEMBER_NOT_FOUND_CODE,
                    "That person is not on this bank's staff list.",
                    Map.of("userId", String.valueOf(userId)));
        }

        boolean assignedToBranch = roles.stream()
                .anyMatch(role -> role.equals(UserRole.MAKER.code())
                        || role.equals(UserRole.CHECKER.code()));

        String wanted = branchCode == null || branchCode.isBlank() ? null : branchCode.trim();

        if (assignedToBranch && wanted == null) {
            // THE CALLER MEANT TO MOVE THEM AND FORGOT TO SAY WHERE.
            //
            // Removing a maker's assignment is a real operation, and the console has a
            // button for it — but it is a DIFFERENT operation from "move this person to
            // this branch", and this endpoint is the second one. So a maker moved with
            // no branch named is refused rather than quietly left with no queue.
            log.warn("Refused to move the maker or checker {} of tenant {} with no branch "
                    + "named", userId, clientId);
            throw new ClientExceptions.Unprocessable(
                    BRANCH_REQUIRED_CODE,
                    "A maker or a checker must be assigned to a branch, because a queue "
                            + "with no branch can never be routed to.",
                    Map.of("role", roles.toString()));
        }

        if (!assignedToBranch && wanted != null) {
            log.warn("Refused to assign a branch to the administrator {} of tenant {}",
                    userId, clientId);
            throw new ClientExceptions.Unprocessable(
                    BRANCH_NOT_ALLOWED_CODE,
                    "An administrator administers the whole bank, so they are not assigned "
                            + "to a branch.",
                    Map.of("roles", roles.toString()));
        }

        if (wanted != null && !branchAvailability.isOpenBranch(clientId, wanted)) {
            log.warn("Refused to assign the staff member {} of tenant {} to a branch that "
                    + "is not open", userId, clientId);
            throw new ClientExceptions.Unprocessable(
                    BRANCH_NOT_OPEN_CODE,
                    "That branch is not one this bank currently offers. Pick one of the "
                            + "bank's open branches.",
                    Map.of("branchCode", wanted));
        }

        String before = currentAssignment(clientId, userId);

        writeAssignment(clientId, userId, wanted);

        // THE MOVE IS AUDITED, AND THE TWO BRANCHES ARE NAMED.
        //
        // A person moved from no branch at all has an old value of nothing, and the trail
        // says so rather than claiming they were somewhere they never were.
        //
        // AND THE AUDIT WRITE RUNS INSIDE THE CLIENT TENANT'S OWN SCOPE.
        //
        // THIS IS NOT A STYLE CHOICE — IT IS WHAT MAKES THE WRITE HAPPEN AT ALL.
        // client.client_change_audit carries FORCE ROW LEVEL SECURITY, and its policy
        // reads the tenant from current_setting('app.client_id'). The assignment above
        // is written on the AUTH pool, inside the AUTH scope; the audit row is written
        // on the CLIENT pool, and the CLIENT pool's connection has no tenant set — so
        // the RLS policy refuses the row and the whole move fails with a 500.
        //
        // ClientAuditService.record deliberately does NOT open a scope of its own: it
        // runs inside the caller's transaction, so the audit row commits with the
        // change it describes, or does not commit at all. So the CALLER must have the
        // scope open — and the callers that get this right (the branch service, the
        // KYC-steps service) open it around the whole operation. This one did not, and
        // the defect was found by RUNNING the endpoint: every other assertion passed,
        // and the move itself 500'd.
        clientTenantScope.inScope(clientId, () -> {
            auditService.record(clientId,
                    ClientAuditService.ChangeType.STAFF_BRANCH_CHANGED,
                    before,
                    wanted,
                    actorId);
            return null;
        });

        return wanted;
    }

    /**
     * The staff member's roles, from the table.
     *
     * @param clientId the tenant
     * @param userId   the staff member
     * @return the role codes
     */
    private List<String> rolesOf(UUID clientId, UUID userId) {
        return authTenantScope.inScope(clientId, () -> authJdbcTemplate.query(
                ROLES_SQL,
                (resultSet, rowNum) -> resultSet.getString("role"),
                clientId, userId));
    }

    /**
     * The branch the staff member is at now.
     *
     * @param clientId the tenant
     * @param userId   the staff member
     * @return the branch code, or null
     */
    private String currentAssignment(UUID clientId, UUID userId) {
        Optional<String> assigned = branchResolver.assignedBranch(clientId, userId);
        return assigned.orElse(null);
    }

    /**
     * Writes the assignment, or removes it.
     *
     * @param clientId   the tenant
     * @param userId     the staff member
     * @param branchCode the branch, or null to remove the assignment
     */
    private void writeAssignment(UUID clientId, UUID userId, String branchCode) {
        authTenantScope.inScope(clientId, () -> {
            if (branchCode == null) {
                authJdbcTemplate.update(DELETE_ASSIGNMENT_SQL, clientId, userId);
            } else {
                authJdbcTemplate.update(UPSERT_ASSIGNMENT_SQL, clientId, userId, branchCode);
            }
            return null;
        });
    }
}
