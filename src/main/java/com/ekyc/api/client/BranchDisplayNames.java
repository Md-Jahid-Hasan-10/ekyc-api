package com.ekyc.api.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Resolves a branch code to the name a human reads.
 *
 * <p><strong>THE BRANCH'S NAME IS IN THE CLIENT SCHEMA, AND NOBODY ELSE CAN READ IT.</strong>
 * The name lives on {@code client.tenant_branches}, and the record role
 * ({@code ekyc_record_view}) is granted SELECT on exactly two tables — the session and the
 * application — and on nothing else. So a case's branch code cannot be turned into a name
 * by the record pool: it would fail with "permission denied for schema client".
 *
 * <p><strong>SO THE NAME IS RESOLVED WHERE THE BRANCH LIST IS READ.</strong> This class
 * asks the question on the CLIENT pool, inside the client scope, and hands back the names.
 * The case's own district and thana are NOT resolved here: those are copied onto the
 * application at submission (see {@code workflow/V16}), so the reviewer reads the place
 * the customer named rather than the bank's current branch list — and the place the
 * customer named is a fact of the case, not a reading of the branch table.
 *
 * <p><strong>AND THE CODES ARE RESOLVED IN ONE QUERY, NOT ONE PER CASE.</strong> A page
 * of twenty records that names twenty branches must not be twenty queries against the
 * branch table. So the whole page's codes are asked for at once, and the answers are
 * matched in memory.
 *
 * <p><strong>A BRANCH THAT NO LONGER EXISTS IS NOT AN ERROR.</strong> A bank may close a
 * branch and the case still names it, and a case filed before the branch list was ever
 * kept may name a branch nobody has. The name is simply absent, and the reviewer sees the
 * code — which is what they saw before this existed, and is a true answer.
 */
@Component
public class BranchDisplayNames {

    /**
     * The names of several branches at once.
     */
    private static final String SELECT_NAMES = """
            SELECT code, name
            FROM client.tenant_branches
            WHERE client_id = ? AND code = ANY(?)
            """;

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    /**
     * @param clientJdbcTemplate the client pool's template
     * @param tenantScope        the client scope, which owns the transaction
     */
    public BranchDisplayNames(
            @Qualifier("clientJdbcTemplate") JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
    }

    /**
     * The names of the given branches, by code.
     *
     * <p><strong>THE CODES ARE DEDUPLICATED BEFORE THE QUERY.</strong> Twenty records
     * naming the same branch ask the question once, and the answer is a map keyed by code
     * — so the caller can look up each record's branch without knowing whether another
     * record already asked.
     *
     * @param clientId the tenant
     * @param codes    the branch codes
     * @return each code's name, and only the codes this tenant actually has
     */
    public Map<String, String> namesOf(UUID clientId, List<String> codes) {
        if (codes == null || codes.isEmpty()) {
            return Map.of();
        }

        List<String> distinct = new ArrayList<>(new java.util.LinkedHashSet<>(codes));

        return tenantScope.inScope(clientId, () -> {
            Map<String, String> names = new HashMap<>();

            clientJdbcTemplate.query(SELECT_NAMES, resultSet -> {
                names.put(resultSet.getString("code"), resultSet.getString("name"));
            }, clientId, distinct.toArray(new String[0]));

            return Map.copyOf(names);
        });
    }
}
