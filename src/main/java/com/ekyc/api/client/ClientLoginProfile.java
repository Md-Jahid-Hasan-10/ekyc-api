package com.ekyc.api.client;

import com.ekyc.api.auth.LoginProfile;
import com.ekyc.api.auth.StaffBranchResolver;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Answers the auth module's question about who has just signed in.
 *
 * <p><strong>THIS IS THE CLIENT-SIDE HALF OF {@link LoginProfile}, AND IT EXISTS SO THE
 * PACKAGES DO NOT DEPEND ON EACH OTHER.</strong> The bank's name and the branch's name
 * live in {@code client}, on the CLIENT pool, whose role cannot read the auth schema. The
 * interface is declared in the auth package and implemented here, so the dependency runs
 * one way — exactly as {@link ClientBranchAvailability} does it for the other question.
 *
 * <p><strong>THE ASSIGNMENT IS READ ON THE AUTH POOL AND THE NAMES ON THE CLIENT POOL.</strong>
 * The two schemas cannot read each other, so the answer is assembled in two steps — the
 * same two-step crossing {@code CurrentStaffService} and {@code BranchDisplayNames} make.
 * The assignment names a code; the names turn that code into something a person reads.
 *
 * <p><strong>AND A PLATFORM ADMINISTRATOR IS AT NO BANK.</strong> They work for every
 * bank, so there is no one name to give. The rule is held here, where the answer is
 * produced, rather than only in the console — a console that had to work this out for
 * itself would have to re-implement the rule and could get it wrong.
 */
@Component
public class ClientLoginProfile implements LoginProfile {

    /**
     * The role that means "this person is not tied to one bank".
     */
    private static final String PLATFORM_ADMIN = "PLATFORM_ADMIN";

    private final StaffBranchResolver branchResolver;

    private final BranchDisplayNames branchDisplayNames;

    private final TenantInfoService tenantInfoService;

    public ClientLoginProfile(StaffBranchResolver branchResolver,
            BranchDisplayNames branchDisplayNames,
            TenantInfoService tenantInfoService) {
        this.branchResolver = branchResolver;
        this.branchDisplayNames = branchDisplayNames;
        this.tenantInfoService = tenantInfoService;
    }

    /**
     * The facts about the person who has just signed in.
     *
     * @param clientId the tenant
     * @param userId   the staff member
     * @param roles    the roles the person holds, read from the table
     * @return the facts
     */
    @Override
    public Profile profileOf(UUID clientId, UUID userId, List<String> roles) {

        // THE ROLE DECIDES WHETHER THERE IS A BANK AT ALL.
        //
        // A platform administrator IS anchored at a row of their own — `auth.users` has a
        // NOT NULL `client_id` — so a lookup by tenant alone would hand them that
        // tenant's name and paint it across their console as though it were a bank they
        // run. The role is the only thing that can tell the two apart.
        if (roles != null && roles.contains(PLATFORM_ADMIN)) {
            return new Profile(null, null, null);
        }

        String bankName = tenantInfoService.findOwnTenant(clientId)
                .map(TenantInfoService.TenantInfo::name)
                .orElse(null);

        Optional<String> branchCode = branchResolver.assignedBranch(clientId, userId);

        if (branchCode.isEmpty()) {
            return new Profile(bankName, null, null);
        }

        String code = branchCode.get();

        // THE NAME IS LOOKED UP BY ITS OWN CODE, AND AN ABSENT NAME IS NOT AN ERROR.
        //
        // A bank may close a branch and a staff member may still be assigned to it, so the
        // code is the fact and the name is a convenience. A branch the bank has since
        // deleted leaves the code with no name — and the header shows the code alone,
        // which is truer than showing no branch at all.
        String branchName = branchDisplayNames.namesOf(clientId, List.of(code))
                .get(code);

        return new Profile(bankName, code, branchName);
    }
}
