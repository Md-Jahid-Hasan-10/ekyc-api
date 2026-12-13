package com.ekyc.api.risk;

import com.ekyc.api.client.ClientTenantScope;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * THE TENANT'S DROPDOWN OPTIONS, IN THE SHAPE THE CUSTOMER'S FORM NEEDS.
 *
 * <p><strong>THE CUSTOMER SEES NO POINTS.</strong> The customer is choosing an answer,
 * not being told what it costs. A dropdown that read "Salaried — 1 point" would tell a
 * customer how to game the bank's scoring, and it would put the bank's rules in front of
 * the person the rules are about. So the customer's list carries the option's CODE and
 * its LABEL, and nothing else.
 *
 * <p><strong>ONLY ACTIVE OPTIONS ARE OFFERED.</strong> An option the bank has deactivated
 * is not one its customers may choose any more. It is not deleted — a case that chose it
 * still has to read correctly — but it is not offered either.
 *
 * <p><strong>AND ONLY THE THREE CUSTOMER-ANSWERED FACTORS ARE OFFERED AT ALL.</strong>
 * The account type, the branch and the NID status are DERIVED: the platform observes them
 * from what the customer did, so there is no question for the customer to answer and no
 * dropdown to render.
 */
@Component
public class RiskOptionCatalog {

    /**
     * The key the option lists are written under in a step's configuration.
     *
     * <p>The same shape the branch list uses, so the client's reader needs no new
     * convention — one step's configuration carries a list of choosable things under a
     * known key, and the customer's form renders them.
     */
    public static final String OPTIONS_KEY = "options";

    private final RiskMatrixService matrixService;

    private final ClientTenantScope tenantScope;

    public RiskOptionCatalog(RiskMatrixService matrixService, ClientTenantScope tenantScope) {
        this.matrixService = matrixService;
        this.tenantScope = tenantScope;
    }

    /**
     * The tenant's ACTIVE options for the customer-answered factors, in display order.
     *
     * <p><strong>THE LIST IS READ LIVE, NOT FROM THE PINNED CONFIGURATION VERSION.</strong>
     * The same rule the branch list follows. A bank that deactivates an option today must
     * not keep offering it to a customer whose journey started yesterday — and a bank that
     * ADDS one must be able to offer it to a customer already in the middle of their form.
     * The matrix version is recorded on the score, so the answer's own history is kept;
     * but the LIST is what the customer is shown now.
     *
     * @param clientId the tenant
     * @return each factor's options, keyed by factor code
     */
    public Map<String, List<Map<String, Object>>> optionLists(UUID clientId) {

        RiskMatrix matrix = tenantScope.inScope(clientId,
                () -> matrixService.loadActive(clientId));

        Map<String, List<Map<String, Object>>> lists = new LinkedHashMap<>();

        for (RiskFactorDefinition factor : matrix.factors()) {
            if (!RiskFactorCatalogue.isCustomerAnswered(factor.code())) {
                continue;
            }

            List<Map<String, Object>> options = new ArrayList<>();
            for (RiskFactorValue value : factor.values()) {
                if (value.missing() || !value.active()) {
                    continue;
                }
                Map<String, Object> option = new LinkedHashMap<>();
                option.put("id", value.code());
                option.put("label", value.label());
                options.add(option);
            }
            lists.put(factor.code(), options);
        }

        return lists;
    }

    /**
     * The tenant's ACTIVE option codes for one factor.
     *
     * <p>Used when a customer's submitted answer is checked — the check is "is this code
     * one of the tenant's active options for that factor", and this is the set that
     * answers it.
     *
     * @param clientId   the tenant
     * @param factorCode the factor
     * @return the active option codes
     */
    public Set<String> activeOptionCodes(UUID clientId, String factorCode) {
        RiskMatrix matrix = tenantScope.inScope(clientId,
                () -> matrixService.loadActive(clientId));

        Set<String> codes = new java.util.LinkedHashSet<>();
        for (RiskFactorDefinition factor : matrix.factors()) {
            if (!factor.code().equals(factorCode)) {
                continue;
            }
            for (RiskFactorValue value : factor.values()) {
                if (value.missing() || !value.active()) {
                    continue;
                }
                codes.add(value.code());
            }
        }
        return codes;
    }
}
