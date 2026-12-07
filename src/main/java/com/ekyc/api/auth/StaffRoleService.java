package com.ekyc.api.auth;

import com.ekyc.api.auth.model.UserRole;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Reads the roles a staff user holds, from the STORED roles rather than from the token.
 *
 * <p><strong>THE TOKEN CARRIES THE ROLES, AND THEY ARE NOT AN AUTHORISATION INPUT.</strong>
 * The staff JWT has a {@code roles} claim, and {@code AuthService} puts the user's roles
 * into it so the dashboard can render its navigation without a second round trip. That is
 * the claim's whole job, and {@code AuthService}'s own javadoc says so: *"They are NOT an
 * authorisation input on the login path — authorisation is checked against the stored roles
 * on the request that needs them."*
 *
 * <p>So this service reads {@code auth.user_roles}. The distinction matters because a token
 * is a bearer credential that lives until it expires: a user who was demoted from CHECKER
 * to MAKER keeps a token carrying {@code CHECKER} until that token expires, and a
 * authorisation check that trusted the token would honour a role the user no longer holds.
 * Reading the stored roles means the check is against the CURRENT state.
 *
 * <p><strong>THE READ IS TENANT-SCOPED, AND IT GOES THROUGH THE AUTH POOL.</strong>
 * {@code auth.user_roles} has the canonical policy — {@code client_id = the session's
 * tenant} — and the tenant on a dashboard request comes from the JWT's {@code clientId}
 * claim. So the read happens inside {@link AuthTenantScope}, which applies the setting on
 * the auth pool's own connection. A role row belonging to another tenant is invisible here,
 * which is correct: the query is already scoped by {@code client_id = ?} as well, so the
 * two agree.
 *
 * <p><strong>AND THE SCOPE IS NEEDED AT ALL, WHICH THE JWT FILTER'S LOOKUP IS NOT.</strong>
 * The JWT filter resolves the user through {@code auth.resolve_staff_user}, a SECURITY
 * DEFINER function, because that lookup runs BEFORE the tenant exists — the token is what
 * names the tenant. This lookup happens AFTER, inside a request that has a tenant, so it
 * is an ordinary tenant-scoped read and goes through the policy like everything else.
 */
@Service
public class StaffRoleService {

    private final JdbcTemplate authJdbcTemplate;

    private final AuthTenantScope tenantScope;

    /**
     * @param authJdbcTemplate the auth template
     * @param tenantScope      the auth tenant scope
     */
    public StaffRoleService(
            @Qualifier("authJdbcTemplate") JdbcTemplate authJdbcTemplate,
            AuthTenantScope tenantScope) {
        this.authJdbcTemplate = authJdbcTemplate;
        this.tenantScope = tenantScope;
    }

    /**
     * The roles a user holds.
     *
     * @param clientId the tenant
     * @param userId   the user
     * @return the role codes — MAKER, CHECKER, TENANT_ADMIN, PLATFORM_ADMIN
     */
    public List<String> roles(UUID clientId, UUID userId) {
        return tenantScope.inScope(clientId, () -> {
            List<String> roles = authJdbcTemplate.query("""
                    SELECT role FROM auth.user_roles WHERE client_id = ? AND user_id = ?
                    """,
                    (resultSet, rowNum) -> resultSet.getString("role"),
                    clientId, userId);

            return roles.isEmpty() ? List.of() : roles;
        });
    }

    /**
     * Whether a user holds a role.
     *
     * @param clientId the tenant
     * @param userId   the user
     * @param role     the role
     * @return whether the user holds it
     */
    public boolean holds(UUID clientId, UUID userId, UserRole role) {
        return roles(clientId, userId).contains(role.code());
    }
}
