package com.ekyc.api.client;

import com.ekyc.api.auth.AuthTenantScope;
import com.ekyc.api.auth.StaffBranchResolver;
import com.ekyc.api.client.model.Branch;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * READS WHO THE SIGNED-IN STAFF MEMBER IS — from the database, every time.
 *
 * <p><strong>THE BRANCH IS READ FRESH, AND NOT FROM THE TOKEN.</strong> The access token
 * is a snapshot from the moment it was issued, and a bank's administrator may move a
 * maker to another branch while that maker's token is still valid. If the branch were
 * read from the token, the maker would keep seeing the old one until the token expired —
 * and a header that names the wrong branch is worse than no header at all, because the
 * maker would believe they are working the wrong queue. So the branch is read from the
 * table on every call, and the page reload shows the change.
 *
 * <p><strong>AND THE BRANCH NAME LIVES IN THE CLIENT SCHEMA, WHILE THE ASSIGNMENT LIVES IN
 * THE AUTH SCHEMA — SO THE ANSWER IS ASSEMBLED FROM BOTH.</strong> The two schemas cannot
 * read each other: there is no grant from one to the other, and the migration order
 * forbids a cross-schema foreign key. So the ASSIGNMENT is read on the auth pool, inside
 * the auth scope, and the branch's DETAILS are read on the client pool, inside the client
 * scope — the same two-step crossing {@code BranchDisplayNames} and
 * {@code StaffBranchResolver} already make.
 *
 * <p><strong>AND A MISSING BRANCH IS NOT AN ERROR.</strong> A maker who has not been
 * assigned to a branch yet is a real state — the platform allows it, and the bank
 * administrator can assign one later. So the branch is simply absent, and the console says
 * so. What must never happen is the assignment being read from somewhere else and the
 * details from somewhere else again, and the two disagreeing.
 */
@Component
public class CurrentStaffService {

    private static final Logger log = LoggerFactory.getLogger(CurrentStaffService.class);

    /**
     * The role that means "this person is not tied to one bank".
     */
    private static final String PLATFORM_ADMIN = "PLATFORM_ADMIN";

    /**
     * The staff member's own address.
     *
     * <p><strong>THE READ IS ON THE AUTH POOL, BECAUSE THE USER ROW LIVES THERE.</strong>
     * The user is in {@code auth.users} and the tenant row is in {@code auth.clients}, so
     * the email is asked for where the email is.
     */
    private static final String OWN_EMAIL_SQL = """
            SELECT email FROM auth.users WHERE client_id = ? AND id = ?
            """;

    private final JdbcTemplate authJdbcTemplate;

    private final AuthTenantScope authTenantScope;

    private final StaffBranchResolver branchResolver;

    private final BranchRepository branchRepository;

    private final ClientTenantScope clientTenantScope;

    private final TenantInfoService tenantInfoService;

    public CurrentStaffService(
            @Qualifier("authJdbcTemplate") JdbcTemplate authJdbcTemplate,
            AuthTenantScope authTenantScope,
            StaffBranchResolver branchResolver,
            BranchRepository branchRepository,
            ClientTenantScope clientTenantScope,
            TenantInfoService tenantInfoService) {
        this.authJdbcTemplate = authJdbcTemplate;
        this.authTenantScope = authTenantScope;
        this.branchResolver = branchResolver;
        this.branchRepository = branchRepository;
        this.clientTenantScope = clientTenantScope;
        this.tenantInfoService = tenantInfoService;
    }

    /**
     * The signed-in staff member, as the dashboard header needs them.
     *
     * @param clientId the tenant, from the JWT
     * @param userId   the staff member, from the JWT
     * @param roles    the roles they hold, read from the table
     * @return who they are
     */
    public CurrentStaffMember describe(UUID clientId, UUID userId, List<String> roles) {

        String email = ownEmail(clientId, userId);

        List<String> roleLabels = roles.stream()
                .map(CurrentStaffMember::labelFor)
                .toList();

        // A PLATFORM ADMINISTRATOR WORKS FOR EVERY BANK, SO THEY ARE NOT AT ONE.
        //
        // The rule is decided by the ROLE and not by the tenant's presence: the platform
        // administrator IS anchored at a row of their own, so a naive lookup would hand
        // them that tenant's name and paint it across their console as though it were a
        // bank.
        boolean platformWide = roles.contains(PLATFORM_ADMIN);

        UUID tenantId = platformWide ? null : clientId;
        String tenantName = platformWide ? null : ownTenantName(clientId);

        CurrentStaffMember.AssignedBranch branch = platformWide
                ? null
                : ownBranch(clientId, userId);

        return new CurrentStaffMember(
                userId,
                email,
                email,
                roles,
                roleLabels,
                tenantId,
                tenantName,
                branch);
    }

    /**
     * The staff member's own address.
     *
     * @param clientId the tenant
     * @param userId   the staff member
     * @return their address, or null when the row cannot be read
     */
    private String ownEmail(UUID clientId, UUID userId) {
        List<String> found = authTenantScope.inScope(clientId, () -> authJdbcTemplate.query(
                OWN_EMAIL_SQL,
                (resultSet, rowNum) -> resultSet.getString("email"),
                clientId, userId));

        return found.isEmpty() ? null : found.get(0);
    }

    /**
     * The tenant's own display name.
     *
     * @param clientId the tenant
     * @return the name, or null when the tenant has no row
     */
    private String ownTenantName(UUID clientId) {
        return tenantInfoService.findOwnTenant(clientId)
                .map(TenantInfoService.TenantInfo::name)
                .orElse(null);
    }

    /**
     * The branch the staff member is assigned to, with the details a person reads.
     *
     * <p><strong>THE ASSIGNMENT IS READ FIRST, AND THE DETAILS SECOND.</strong> The
     * assignment names a code; the details turn that code into a name, a district and a
     * thana. A code the bank has since deleted resolves to no branch, and the answer is
     * no branch — the same honest answer {@code BranchDisplayNames} gives when a case
     * names a branch that no longer exists.
     *
     * @param clientId the tenant
     * @param userId   the staff member
     * @return the branch, or null when they have none
     */
    private CurrentStaffMember.AssignedBranch ownBranch(UUID clientId, UUID userId) {
        Optional<String> assigned = branchResolver.assignedBranch(clientId, userId);
        if (assigned.isEmpty()) {
            return null;
        }

        String code = assigned.get();

        Optional<Branch> branch = clientTenantScope.inScope(clientId,
                () -> branchRepository.findByCode(clientId, code));

        if (branch.isEmpty()) {
            // THE ASSIGNMENT NAMES A BRANCH THE BANK NO LONGER HAS.
            //
            // The code is still what the person works at, so it is returned — with no
            // name, because there is none to give. A header that shows the code alone is
            // a truer answer than one that shows no branch at all.
            log.warn("The staff member {} of tenant {} is assigned to branch {}, which the "
                    + "bank no longer has", userId, clientId, code);
            return new CurrentStaffMember.AssignedBranch(code, null, null, null, false);
        }

        Branch found = branch.get();
        return new CurrentStaffMember.AssignedBranch(
                found.code(),
                found.name(),
                found.district(),
                found.thana(),
                found.isActive());
    }
}
