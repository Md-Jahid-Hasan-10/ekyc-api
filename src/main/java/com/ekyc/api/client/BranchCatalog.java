package com.ekyc.api.client;

import com.ekyc.api.client.model.Branch;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The tenant's branches, in the shape the customer's step configuration expects.
 *
 * <p><strong>THE BRANCH LIST IS READ LIVE, NOT FROM THE PINNED CONFIGURATION VERSION.</strong>
 * The list used to live inside the tenant's published config payload, where it was pinned
 * with everything else — which meant a branch the bank closed today kept being offered
 * to every customer whose journey had already started, because their session reads the
 * version it pinned.
 *
 * <p>So the list is a table, read at the moment the customer is shown it. The MODE stays
 * in the pinned payload — whether the customer chooses or the bank assigns is part of the
 * journey they agreed to — and the LIST comes from here.
 *
 * <p><strong>THE SHAPE IS THE ONE THE CLIENT ALREADY UNDERSTANDS.</strong> The web's
 * {@code readBranches} reads an array of {@code {id, name, nameEn, district}}, and this
 * produces exactly that. The contract did not change; where the data comes from did.
 */
@Component
public class BranchCatalog {

    /**
     * The key the branch list is written under in a step's configuration.
     *
     * <p>The same key the payload used, so the client's reader needs no change.
     */
    public static final String BRANCHES_KEY = "branches";

    private final BranchRepository repository;

    private final ClientTenantScope tenantScope;

    public BranchCatalog(BranchRepository repository, ClientTenantScope tenantScope) {
        this.repository = repository;
        this.tenantScope = tenantScope;
    }

    /**
     * The tenant's OPEN branches, in the client's shape.
     *
     * <p><strong>ONLY OPEN BRANCHES, AND THE STATUS IS NOT CARRIED THROUGH.</strong> The
     * list a customer is offered contains branches they can choose, and a closed branch is
     * not one of them. The status is not sent either — a client that rendered "this
     * branch is closed" would be rendering a branch that is not in the list.
     *
     * @param clientId the tenant
     * @return the open branches
     */
    public List<Map<String, Object>> branchOptions(UUID clientId) {
        List<Branch> active = tenantScope.inScope(clientId,
                () -> repository.findActive(clientId));

        List<Map<String, Object>> options = new ArrayList<>();
        for (Branch branch : active) {
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("id", branch.code());
            option.put("name", branch.name());
            if (branch.nameEn() != null) {
                option.put("nameEn", branch.nameEn());
            }
            if (branch.district() != null) {
                option.put("district", branch.district());
            }
            options.add(option);
        }
        return options;
    }

    /**
     * The tenant's open branches, by code.
     *
     * <p>Used when a customer's submitted branch is checked — the check is "is this code
     * one of the tenant's open branches", and this is the set that answers it.
     *
     * @param clientId the tenant
     * @return each open branch's code
     */
    public java.util.Set<String> activeBranchCodes(UUID clientId) {
        List<Branch> active = tenantScope.inScope(clientId,
                () -> repository.findActive(clientId));

        java.util.Set<String> codes = new java.util.LinkedHashSet<>();
        for (Branch branch : active) {
            codes.add(branch.code());
        }
        return codes;
    }
}
