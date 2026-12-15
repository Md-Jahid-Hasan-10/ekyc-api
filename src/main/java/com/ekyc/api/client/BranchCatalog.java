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

    /**
     * The key the branch-selection MODE is written under in a step's configuration.
     *
     * <p>The same key the payload used.
     */
    public static final String MODE_KEY = "mode";

    /**
     * The mode a tenant that named none is given.
     *
     * <p><strong>THE DEFAULT IS "THE CUSTOMER CHOOSES", AND THAT IS THE POINT.</strong>
     * A branch list is the bank's list of the places it takes applications. A customer
     * who is shown that list is being asked to pick one — which is what every customer
     * of a branch-taking bank wants to do. So when the tenant's published configuration
     * names no mode, the customer chooses.
     *
     * <p><strong>WHY THE OPPOSITE DEFAULT WAS WRONG, AND WHAT IT COST.</strong> The mode
     * used to default to {@code BANK_FIXED} — the branch is the bank's, the customer does
     * not choose. Under that default a tenant whose published configuration carried no
     * mode was shown "Your branch has already been assigned", was shown NO branch list
     * at all, and was submitted an empty branch id, which the server refused with
     * "branchId — is required". The customer was stuck on a step they could neither
     * complete nor see, and the message told them the bank had already chosen for them
     * — which was not true of anything.
     *
     * <p><strong>AND WHY THE DEFAULT IS SAFE WHEN A TENANT REALLY MEANS BANK_FIXED.</strong>
     * A tenant that wants the bank to assign the branch says so: it publishes
     * {@code BANK_FIXED} in its configuration. The default is what happens when the
     * tenant said NOTHING — and a tenant that said nothing about a step it made
     * mandatory is a tenant that wants the step to work.
     */
    public static final String DEFAULT_MODE = "CUSTOMER_SELECT";

    /**
     * The modes that mean "the bank assigns the branch; the customer does not choose".
     *
     * <p><strong>THE THREE SPELLINGS, AND WHY ALL THREE ARE HERE.</strong> The shared
     * contracts name the mode {@code BANK_FIXED}; the API's own {@code client_settings}
     * column carries a CHECK constraint of {@code CUSTOMER_SELECT | AUTO_ASSIGN |
     * FIXED}. So a tenant's configuration may say any of them, and all three mean the
     * same thing: the bank assigns the branch.
     */
    private static final java.util.Set<String> BANK_ASSIGNED_MODES =
            java.util.Set.of("BANK_FIXED", "FIXED", "AUTO_ASSIGN");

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
     * <p><strong>AND THE PLACE IS CARRIED IN FULL — THE DISTRICT, THE THANa, AND THEIR
     * CODES.</strong> The customer chooses a district and a thana before they choose a
     * branch, so the client needs to know which branches are in which thana, and it needs
     * the codes because those are what the platform validates the customer's answer
     * against. The names are carried too, because the customer reads a name.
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
            if (branch.districtCode() != null) {
                option.put("districtCode", branch.districtCode());
            }
            if (branch.thana() != null) {
                option.put("thana", branch.thana());
            }
            if (branch.thanaCode() != null) {
                option.put("thanaCode", branch.thanaCode());
            }
            if (branch.address() != null) {
                option.put("address", branch.address());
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

    /**
     * The branch step's whole configuration — the mode and the list, together.
     *
     * <p><strong>THIS IS THE CONFIGURATION THE CUSTOMER'S PAGE IS RENDERED FROM.</strong>
     * The mode says whether the customer chooses; the list says what they choose from.
     * They are ONE fact about the bank, so they are built here together, and the mode is
     * never left to a guess on the client.
     *
     * <p><strong>AND THE MODE THE TENANT PUBLISHED IS KEPT.</strong> A tenant that
     * published {@code BANK_FIXED} keeps it: the branch is the bank's, and the customer
     * does not choose. This method only supplies a mode for a tenant that named none.
     *
     * @param clientId the tenant
     * @param published the step's configuration as the tenant published it, or null
     * @return the step's configuration, with the mode and the branch list
     */
    public Map<String, Object> branchStepConfig(UUID clientId,
            Map<String, Object> published) {

        Map<String, Object> config = new java.util.LinkedHashMap<>();
        if (published != null) {
            config.putAll(published);
        }

        if (!config.containsKey(MODE_KEY)) {
            // THE TENANT SAID NOTHING ABOUT THE MODE, SO THE CUSTOMER CHOOSES.
            config.put(MODE_KEY, DEFAULT_MODE);
        }

        config.put(BRANCHES_KEY, branchOptions(clientId));

        return config;
    }

    /**
     * Whether a mode means "the bank assigns the branch; the customer does not choose".
     *
     * @param mode the mode as the tenant published it
     * @return true when the customer does not choose
     */
    public static boolean isBankAssigned(String mode) {
        if (mode == null) {
            return false;
        }
        return BANK_ASSIGNED_MODES.contains(mode.trim().toUpperCase());
    }
}
