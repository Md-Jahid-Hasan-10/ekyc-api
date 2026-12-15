package com.ekyc.api.client;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The calling tenant's own name and status.
 *
 * <p><strong>THE READ IS INSIDE THE TENANT'S OWN SCOPE, AND THAT IS THE POINT.</strong>
 * {@code client.clients} has FORCE ROW LEVEL SECURITY with a policy keyed on
 * {@code app.client_id}, so a plain query on the application's own role sees ONE bank's row
 * and no others. The caller here is a bank's OWN staff member, and the row they need is
 * their OWN bank's row — so the tenant-scoped read is exactly right, and it needs no
 * SECURITY DEFINER function, no cross-tenant grant and no new privilege.
 *
 * <p><strong>THE PLATFORM ADMINISTRATOR HAS NO BANK, AND THIS SAYS SO.</strong> A platform
 * administrator is not tied to one tenant, so there is no single row that is "their bank".
 * {@link #findOwnTenant} returns empty for them — their request carries no tenant at all —
 * and the caller renders no bank name. The absence is the answer, not a fallback value.
 */
@Service
public class TenantInfoService {

    private static final Logger log = LoggerFactory.getLogger(TenantInfoService.class);

    /**
     * The tenant's own row.
     *
     * <p><strong>THE TENANT IS NOT A PARAMETER, BECAUSE THE POLICY ALREADY KNOWS IT.</strong>
     * The query filters on the row's own id matching the session's tenant, which is what
     * the RLS policy does as well — so the {@code WHERE} clause here is belt and braces
     * rather than the mechanism. It is written anyway, because a read that names the
     * tenant it means is a read that cannot be pointed at another bank by accident.
     */
    private static final String OWN_TENANT_SQL = """
            SELECT id, name, status
            FROM client.clients
            WHERE id = ?
            """;

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    public TenantInfoService(
            @Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
    }

    /**
     * The calling tenant's own name and status.
     *
     * @param clientId the tenant, from the JWT
     * @return the tenant's own row, or empty when the tenant does not exist
     */
    public java.util.Optional<TenantInfo> findOwnTenant(UUID clientId) {

        List<TenantInfo> rows = tenantScope.inScope(clientId, () -> clientJdbcTemplate.query(
                OWN_TENANT_SQL,
                (resultSet, rowNum) -> new TenantInfo(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("name"),
                        resultSet.getString("status")),
                clientId));

        if (rows.isEmpty()) {
            // THE ROW IS MISSING, AND THAT IS NOT A NORMAL STATE.
            //
            // A tenant that authenticated but has no row is a data problem, not a
            // customer's problem — but it is logged, because an empty result here is
            // otherwise indistinguishable from "the tenant is suspended" at the call site.
            log.warn("Tenant {} authenticated but has no row in client.clients", clientId);
            return java.util.Optional.empty();
        }

        return java.util.Optional.of(rows.get(0));
    }

    /**
     * The calling tenant's own name and status.
     *
     * @param clientId the tenant, from the JWT
     * @return the tenant's own row
     * @throws ClientExceptions.Unprocessable when the tenant does not exist
     */
    public TenantInfo requireOwnTenant(UUID clientId) {
        return findOwnTenant(clientId).orElseThrow(() -> new ClientExceptions.Unprocessable(
                "client.tenant_not_found",
                "This bank is not registered with the platform.",
                java.util.Map.of()));
    }

    /**
     * A tenant's own row.
     *
     * @param id     the tenant's id
     * @param name   the bank's display name — the name the bank's staff see
     * @param status ACTIVE or SUSPENDED
     */
    public record TenantInfo(UUID id, String name, String status) {

        /**
         * Is this bank in good standing?
         *
         * <p><strong>A SUSPENDED BANK CAN AUTHENTICATE BUT MUST NOT DO BUSINESS.</strong>
         * The tenant's key still resolves and its staff can still sign in — the bank must
         * be able to sign in to find out why it is suspended. What it must not be able to
         * do is start a customer's journey.
         *
         * @return true when the bank is ACTIVE
         */
        public boolean isActive() {
            return "ACTIVE".equals(status);
        }
    }
}
