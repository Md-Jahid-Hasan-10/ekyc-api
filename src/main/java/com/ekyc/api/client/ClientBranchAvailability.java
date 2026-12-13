package com.ekyc.api.client;

import com.ekyc.api.auth.BranchAvailability;
import com.ekyc.api.client.model.Branch;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Answers the auth module's question about a branch.
 *
 * <p><strong>THIS IS THE CLIENT-SIDE HALF OF {@link BranchAvailability}, AND IT EXISTS SO
 * THE PACKAGES DO NOT DEPEND ON EACH OTHER.</strong> The auth module asks whether a branch
 * is open; the answer comes from {@code client.tenant_branches}, on the CLIENT pool, whose
 * role cannot read the auth schema. The interface is declared in the auth package and
 * implemented here, so the dependency runs one way.
 *
 * <p><strong>THE SCOPE IS THE CLIENT SCOPE, BECAUSE THE QUERY RUNS ON THE CLIENT POOL.</strong>
 * {@link ClientTenantScope} opens its transaction on the CLIENT pool, so its
 * {@code set_config('app.client_id', …)} lands on the same connection the query uses. The
 * auth scope would set the setting on the AUTH pool, and the query would never see it — the
 * policy would fail closed and the branch would read as not open.
 *
 * <p><strong>AND THE QUERY NAMES THE TENANT AS WELL.</strong> The RLS policy filters on the
 * session's tenant, and the explicit predicate filters on the tenant the caller asked about.
 * The two are independent: the policy is the braces, the predicate is the belt, and a
 * cross-tenant code cannot pass either of them.
 */
@Component
public class ClientBranchAvailability implements BranchAvailability {

    private final BranchRepository repository;

    private final ClientTenantScope tenantScope;

    public ClientBranchAvailability(BranchRepository repository, ClientTenantScope tenantScope) {
        this.repository = repository;
        this.tenantScope = tenantScope;
    }

    /**
     * Whether a branch is one the tenant currently offers.
     *
     * <p><strong>THE TENANT IS PART OF THE LOOKUP, NOT JUST OF THE SCOPE.</strong> A branch
     * code is only unique within a tenant — two banks may both have a {@code BRANCH-001} —
     * so a lookup that omitted the tenant would find another bank's branch and call it this
     * bank's.
     *
     * @param clientId the tenant
     * @param code     the branch's code
     * @return true when the branch exists, belongs to this tenant, and is open
     */
    @Override
    public boolean isOpenBranch(UUID clientId, String code) {
        if (clientId == null || code == null || code.isBlank()) {
            return false;
        }

        return tenantScope.inScope(clientId,
                () -> repository.findByCode(clientId, code)
                        .map(Branch::isActive)
                        .orElse(false));
    }
}
