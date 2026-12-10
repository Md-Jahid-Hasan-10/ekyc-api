package com.ekyc.api.client;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.auth.AuthTenantScope;
import com.ekyc.api.auth.InvitationService;
import com.ekyc.api.auth.model.UserRole;
import com.ekyc.api.client.model.Client;
import com.ekyc.contracts.envelope.Environment;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The PLATFORM ADMIN's view of the tenants — and the tenant's staff.
 *
 * <p><strong>TWO TIERS, AND THE TIER IS THE SCOPE.</strong>
 *
 * <ul>
 *   <li>A <strong>PLATFORM_ADMIN</strong> manages every bank. They create tenants, they see
 *       every tenant's staff, and they are the ones who onboard a new bank.</li>
 *   <li>A <strong>TENANT_ADMIN</strong> manages their own bank only. They invite staff,
 *       they remove leavers from the staff list, and they see nobody else's bank.</li>
 * </ul>
 *
 * <p><strong>THE PLATFORM ADMIN IS ANCHORED AT A TENANT, BECAUSE THE SCHEMA SAYS SO.</strong>
 * {@code auth.users.client_id} is {@code NOT NULL} — "there are no global users in this
 * table" — so a platform admin is a staff user at a dedicated platform tenant. This service
 * does not care which tenant that is; it asks the auth module whether the caller holds the
 * role, and the auth module answers from the STORED rows, cross-tenant, through the
 * discovery function.
 *
 * <p><strong>THE ROLE CHECK IS NOT THE TOKEN'S ROLES.</strong> The access token carries the
 * roles the user held when it was issued; a role revoked since then lives only in the table.
 * A check that read the token would honour a revoked platform-admin role until the token
 * expired.
 *
 * <p><strong>THE LISTING CROSSES THE TENANT BOUNDARY, AND RLS WILL NOT LET IT.</strong>
 * {@code client.clients}'s policy is {@code id = <the caller's tenant>}, so a cross-tenant
 * SELECT returns zero rows — SILENTLY, which is the dangerous kind. The listing therefore
 * goes through {@code client.list_all_clients()}, a SECURITY DEFINER function owned by the
 * schema owner. See the migration for the full reasoning.
 */
@Service
public class PlatformClientService {

    private static final Logger log = LoggerFactory.getLogger(PlatformClientService.class);

    /**
     * The roles that may administer a tenant's staff.
     *
     * <p><strong>ADMINISTRATIVE ROLES ONLY, AND NOT "ANY ROLE".</strong> The same list the
     * auth module's own invitation endpoint uses, for the same reason: an invitation
     * creates somebody who will be able to review cases, so the people who may issue one
     * are the people who administer the tenant — not the people who work in it.
     */
    private static final List<String> ADMINISTRATOR_ROLES =
            List.of("TENANT_ADMIN", "PLATFORM_ADMIN");

    /**
     * The cross-tenant listing.
     *
     * <p>A call to the SECURITY DEFINER function. A plain SELECT would return zero rows
     * under the tenant's own policy — silently — and a platform admin would see an empty
     * list and conclude there were no tenants.
     */
    private static final String LIST_ALL_SQL = """
            SELECT id, name, environment, status, contact_email, created_at, updated_at
            FROM client.list_all_clients()
            """;

    /**
     * Reads ONE tenant, across the tenant boundary.
     *
     * <p>The listing function returns a set, so it cannot be filtered by a WHERE clause
     * attached to it. The read is a separate query against the same function, with the
     * filter applied to the result — which is why the function is the only thing in this
     * service that touches the table.
     */
    private static final String READ_ONE_SQL = """
            SELECT id, name, environment, status, contact_email, created_at, updated_at
            FROM client.list_all_clients() c
            WHERE c.id = ?
            """;

    /**
     * The tenant creation.
     *
     * <p>A call to the SECURITY DEFINER function. It writes the tenant row AND its settings
     * row, in one transaction, so a tenant can never exist half-onboarded.
     */
    private static final String CREATE_SQL = """
            SELECT client.create_client(?, ?, ?, ?)
            """;

    /**
     * The staff listing for one tenant, as a single row per role.
     *
     * <p>Unlike {@link #LIST_ALL_SQL} this is tenant-scoped, so it runs inside the tenant
     * scope and through the ordinary RLS policy. A platform admin reads another tenant's
     * staff by opening that tenant's scope explicitly — the scope is the tenant the CALLER
     * asked about, not the caller's own.
     *
     * <p>One row per user-role pair rather than an aggregated array, and the service groups
     * them: the answer is "this person is a MAKER and a CHECKER", not "this person is a
     * row".
     */
    private static final String STAFF_ROLES_SQL = """
            SELECT u.id, u.email, u.status, u.must_change_password, u.created_at,
                   u.last_login_at, ur.role
            FROM auth.users u
            LEFT JOIN auth.user_roles ur
                   ON ur.user_id = u.id AND ur.client_id = u.client_id
            WHERE u.client_id = ?
            ORDER BY u.email, ur.role
            """;

    private final JdbcTemplate clientJdbcTemplate;

    private final JdbcTemplate authJdbcTemplate;

    /**
     * The scope for the AUTH tables.
     *
     * <p><strong>WHY THE STAFF OPERATIONS NEED THIS ONE AND NOT THE CLIENT SCOPE.</strong>
     * {@code auth.users} and {@code auth.user_roles} carry a tenant-isolation RLS policy,
     * and the queries that read them run on the AUTH pool. {@link ClientTenantScope} opens
     * its transaction on the CLIENT pool, so its {@code set_config('app.client_id', …)}
     * lands on a DIFFERENT CONNECTION than the one the staff query uses — and the setting
     * never reaches it.
     *
     * <p><strong>THE FAILURE WAS SILENT, WHICH IS THE DANGEROUS KIND.</strong> With the
     * setting absent, the policy's {@code current_setting('app.client_id', true)} returns
     * NULL, the comparison is false for every row, and the SELECT returns ZERO ROWS. A
     * tenant with three staff users read as a tenant with none — the platform admin opened
     * the staff page and saw an empty table, with no error anywhere to explain it.
     *
     * <p>{@link AuthTenantScope} opens its transaction on the AUTH pool, so the setting and
     * the query share one connection BY CONSTRUCTION. This is the same reasoning the class
     * javadoc gives for the client scope, applied to the other pool.
     */
    private final AuthTenantScope authTenantScope;

    private final AuthService authService;

    private final InvitationService invitationService;

    public PlatformClientService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            @org.springframework.beans.factory.annotation.Qualifier("authJdbcTemplate")
            JdbcTemplate authJdbcTemplate,
            AuthTenantScope authTenantScope,
            AuthService authService,
            InvitationService invitationService) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.authJdbcTemplate = authJdbcTemplate;
        this.authTenantScope = authTenantScope;
        this.authService = authService;
        this.invitationService = invitationService;
    }

    // -------------------------------------------------------------------------
    //  The platform tier
    // -------------------------------------------------------------------------

    /**
     * Lists every tenant.
     *
     * <p><strong>THE LISTING IS NOT TENANT-SCOPED, AND THAT IS THE WHOLE POINT.</strong> A
     * platform admin's job is to see across every bank. The read goes through the SECURITY
     * DEFINER function because the ordinary policy would filter the rows to the caller's own
     * tenant — and it would do so silently.
     *
     * @return every tenant, by name
     */
    public List<Client> listTenants() {
        return clientJdbcTemplate.query(LIST_ALL_SQL,
                (resultSet, rowNum) -> new Client(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("name"),
                        Environment.valueOf(resultSet.getString("environment")),
                        resultSet.getString("status"),
                        resultSet.getString("contact_email"),
                        resultSet.getTimestamp("created_at").toInstant(),
                        resultSet.getTimestamp("updated_at").toInstant()));
    }

    /**
     * Creates a tenant and invites its first administrator.
     *
     * <p><strong>THE FIRST ADMIN IS INVITED, NOT CREATED WITH A PASSWORD.</strong> The
     * invitation carries a token and NO password — {@link InvitationService#invite} has no
     * password parameter at all, so there is no way for this method to mint one. The invitee
     * sets their own password when they accept, through the same flow every other staff
     * member uses.
     *
     * <p><strong>THE INVITATION TOKEN IS RETURNED ONCE.</strong> Only its hash is stored, so
     * it cannot be shown again. The caller must hand it over personally.
     *
     * @param name         the bank's name
     * @param environment  the environment the tenant lives in
     * @param contactEmail the bank's contact address, or null
     * @param adminEmail   the first TENANT_ADMIN's address
     * @param invitedBy    the platform admin issuing the invitation
     * @return the new tenant, and the invitation token
     */
    @Transactional
    public CreatedTenant createTenant(
            String name,
            Environment environment,
            String contactEmail,
            String adminEmail,
            UUID invitedBy) {

        UUID clientId = UUID.randomUUID();

        clientJdbcTemplate.queryForObject(CREATE_SQL, String.class,
                clientId, name, environment.name(), contactEmail);

        log.info("Tenant {} created with name {}", clientId, name);

        // The invitation is scoped to the NEW tenant by `InvitationService.invite` itself,
        // which opens the AUTH scope around its own INSERT — the table has a WITH CHECK
        // clause, so without the tenant it would be refused.
        //
        // **WHY THERE IS NO OUTER SCOPE HERE.** An earlier version wrapped this call in
        // `tenantScope.inScope(clientId, …)`. That scope opens a transaction on the CLIENT
        // pool, and the invitation's own scope opens one on the AUTH pool — two different
        // transactions, and the outer one was doing nothing except holding a connection.
        // Worse, it gave the reader the impression that the scope was what made the
        // invitation safe, when it was the callee's own scope all along.
        String token = invitationService.invite(clientId, adminEmail, UserRole.TENANT_ADMIN,
                invitedBy);

        Client created = clientJdbcTemplate.queryForObject(READ_ONE_SQL,
                (resultSet, rowNum) -> new Client(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("name"),
                        Environment.valueOf(resultSet.getString("environment")),
                        resultSet.getString("status"),
                        resultSet.getString("contact_email"),
                        resultSet.getTimestamp("created_at").toInstant(),
                        resultSet.getTimestamp("updated_at").toInstant()),
                clientId);

        return new CreatedTenant(created, adminEmail, token);
    }

    /**
     * Lists a tenant's staff.
     *
     * <p><strong>THE SCOPE IS THE TENANT BEING ASKED ABOUT.</strong> A platform admin asks
     * about somebody else's tenant, so the scope is that tenant — established explicitly,
     * because the caller's own tenant is a different one and the policy filters on the
     * scope, not on the caller.
     *
     * <p><strong>THE ROLES COME FROM THE TABLE, JOINED PER USER.</strong> One row per
     * user-role pair, grouped here — because the answer is "this person is a MAKER and a
     * CHECKER", not "this person is a row".
     *
     * @param clientId the tenant
     * @return the tenant's staff
     */
    public List<StaffMember> listStaff(UUID clientId) {
        return authTenantScope.inScope(clientId, () -> {
            // The rows arrive one per user-role pair, so they are GROUPED here. The
            // accumulator holds a mutable list of roles and the record is built at the end
            // — a record's list is immutable, so it cannot be built first and added to.
            java.util.Map<UUID, java.util.List<String>> rolesByUser = new java.util.LinkedHashMap<>();
            java.util.Map<UUID, StaffMember> byId = new java.util.LinkedHashMap<>();

            authJdbcTemplate.query(STAFF_ROLES_SQL, resultSet -> {
                UUID id = resultSet.getObject("id", UUID.class);
                String email = resultSet.getString("email");
                String status = resultSet.getString("status");
                boolean mustChangePassword = resultSet.getBoolean("must_change_password");
                java.time.Instant createdAt =
                        resultSet.getTimestamp("created_at").toInstant();
                java.time.Instant lastLoginAt = resultSet.getTimestamp("last_login_at") == null
                        ? null
                        : resultResultSetInstant(resultSet, "last_login_at");
                String role = resultSet.getString("role");

                if (!byId.containsKey(id)) {
                    byId.put(id, new StaffMember(id, email, status, mustChangePassword, createdAt,
                            lastLoginAt, List.of()));
                    rolesByUser.put(id, new java.util.ArrayList<>());
                }

                if (role != null) {
                    java.util.List<String> roles = rolesByUser.get(id);
                    if (!roles.contains(role)) {
                        roles.add(role);
                    }
                }
            }, clientId);

            List<StaffMember> rows = new java.util.ArrayList<>();
            for (StaffMember member : byId.values()) {
                rows.add(new StaffMember(member.id(), member.email(), member.status(),
                        member.mustChangePassword(), member.createdAt(), member.lastLoginAt(),
                        rolesByUser.get(member.id())));
            }

            return rows;
        });
    }

    /**
     * Reads a nullable timestamp column as an instant.
     *
     * @param resultSet the row
     * @param column    the column name
     * @return the instant, or null when the column is null
     */
    private java.time.Instant resultResultSetInstant(java.sql.ResultSet resultSet, String column)
            throws java.sql.SQLException {
        java.sql.Timestamp timestamp = resultSet.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    /**
     * Removes a leaver from the tenant's staff list.
     *
     * <p><strong>DEACTIVATION, NOT DELETION.</strong> The row stays, because the audit trail
     * has to be able to say who was there and when they left. The status flips to
     * DEACTIVATED, and the user can no longer log in — the login lookup filters on
     * {@code status = 'ACTIVE'}, and the JWT filter refuses their outstanding tokens.
     *
     * <p><strong>THE TOKEN VERSION IS BUMPED, AND THAT IS THE POINT.</strong> Without it, the
     * leaver's outstanding access token would keep working until it expired — fifteen
     * minutes of a person who no longer works at the bank still holding a valid credential.
     * Bumping the version makes every outstanding token stop working IMMEDIATELY, which is
     * the same reason the JWT filter re-reads the stored user on every request.
     *
     * @param clientId the tenant
     * @param userId   the user being deactivated
     * @return true when the user was deactivated, false when they were already inactive
     */
    @Transactional
    public boolean deactivateStaff(UUID clientId, UUID userId) {
        return authTenantScope.inScope(clientId, () -> {
            int updated = authJdbcTemplate.update("""
                    UPDATE auth.users
                    SET status = 'DEACTIVATED', token_version = token_version + 1, updated_at = ?
                    WHERE id = ? AND client_id = ? AND status = 'ACTIVE'
                    """, java.sql.Timestamp.from(java.time.Instant.now()), userId, clientId);

            if (updated == 0) {
                // Either there is no such user at this tenant, or they are already
                // deactivated. The message is the same for both — a cross-tenant probe must
                // not be able to tell them apart.
                throw new ClientExceptions.NotFound("No active staff member with that id exists.");
            }

            log.info("Staff member {} deactivated at tenant {}", userId, clientId);

            return true;
        });
    }

    /**
     * Refuses a caller who is not a platform admin.
     *
     * <p><strong>THE CHECK IS CROSS-TENANT, AND IT READS THE STORED ROWS.</strong> A platform
     * admin is anchored at some tenant, and the caller's own tenant is not the one being
     * administered — so {@link AuthService#rolesOf}, which is tenant-scoped, cannot answer
     * it. {@link AuthService#isPlatformAdmin} can: it reads the stored role rows through a
     * discovery function that returns ids.
     *
     * @param userId the caller
     */
    public void requirePlatformAdmin(UUID userId) {
        if (!authService.isPlatformAdmin(userId)) {
            log.warn("User {} attempted a platform-only action without the role", userId);
            throw new ClientExceptions.Unprocessable(
                    "auth.forbidden",
                    "Only a platform administrator may perform this action.",
                    java.util.Map.of("requiredRole", "PLATFORM_ADMIN"));
        }
    }

    /**
     * Refuses a caller who does not administer their own tenant.
     *
     * <p><strong>THE CHECK IS FOR AN ADMINISTRATIVE ROLE, NOT FOR "SOME ROLE".</strong> The
     * reviewer routes accept a MAKER, a CHECKER or an admin, because any of them may act on
     * a case. This is different in kind: it creates or removes a person who will be able
     * to act on cases. A MAKER who could invite could mint the second pair of eyes on a case
     * and defeat the four-eyes rule alone.
     *
     * <p><strong>THE ROLES COME FROM THE TABLE, NOT FROM THE TOKEN.</strong> The token's roles
     * are a snapshot from the moment it was issued; a role revoked since then lives only in
     * the table, and a check that read the token would honour the revoked role until the
     * token expired.
     *
     * @param clientId the tenant
     * @param userId   the caller
     */
    public void requireTenantAdministrator(UUID clientId, UUID userId) {
        List<String> roles = authService.rolesOf(clientId, userId);

        boolean isAdministrator = roles.stream()
                .anyMatch(ADMINISTRATOR_ROLES::contains);

        if (!isAdministrator) {
            log.warn("User {} of tenant {} attempted a staff-management action without an "
                    + "administrative role", userId, clientId);
            throw new ClientExceptions.Unprocessable(
                    "auth.forbidden",
                    "Only a tenant administrator may manage staff.",
                    java.util.Map.of("requiredRole", "TENANT_ADMIN"));
        }
    }

    /**
     * The role the invitation names.
     *
     * <p><strong>AN UNKNOWN ROLE IS A 422, NOT A 400.</strong> The request is well-formed —
     * it is the VALUE that is not one the platform knows. The house pattern for that is a
     * 422 that names the legal values, so the caller is told which roles exist rather than
     * being told their request was malformed.
     *
     * @param code the role code the caller sent
     * @return the role
     */
    public UserRole resolveRole(String code) {
        for (UserRole candidate : UserRole.values()) {
            if (candidate.code().equals(code)) {
                return candidate;
            }
        }

        throw new ClientExceptions.Unprocessable(
                "auth.unknown_role",
                "That role is not one the platform knows. Valid values are: "
                        + java.util.Arrays.stream(UserRole.values())
                                .map(UserRole::code)
                                .collect(java.util.stream.Collectors.joining(", ")) + ".",
                java.util.Map.of("role", code));
    }

    /**
     * Issues an invitation to join the tenant.
     *
     * @param clientId  the tenant
     * @param email     the address to invite
     * @param role      the role the invitee will hold
     * @param invitedBy the staff user sending the invitation
     * @return the PLAINTEXT invitation token
     */
    public String invite(UUID clientId, String email, UserRole role, UUID invitedBy) {
        return invitationService.invite(clientId, email, role, invitedBy);
    }

    /**
     * How long an invitation stays open.
     *
     * @return the invitation's lifetime
     */
    public java.time.Duration invitationTtl() {
        return invitationService.invitationTtl();
    }

    // -------------------------------------------------------------------------
    //  Records
    // -------------------------------------------------------------------------

    /**
     * The result of creating a tenant.
     *
     * @param tenant      the tenant that was created
     * @param adminEmail  the first administrator's address
     * @param inviteToken the invitation token — shown ONCE
     */
    public record CreatedTenant(Client tenant, String adminEmail, String inviteToken) {
    }

    /**
     * A member of a tenant's staff.
     *
     * <p><strong>THE ROLES ARE A LIST, NOT A STRING.</strong> A person may hold more than one
     * role, and a comma-joined string would make the caller parse it to answer "is this
     * person an administrator" — which is the only question the console really asks.
     *
     * @param id                  the user's identifier
     * @param email               the login address
     * @param status              ACTIVE or DEACTIVATED
     * @param mustChangePassword  whether they must still choose a password
     * @param createdAt           when they joined
     * @param lastLoginAt         their last successful login, or null
     * @param roles               the roles they hold
     */
    public record StaffMember(
            UUID id,
            String email,
            String status,
            boolean mustChangePassword,
            java.time.Instant createdAt,
            java.time.Instant lastLoginAt,
            List<String> roles) {

        public StaffMember {
            roles = roles == null ? List.of() : List.copyOf(roles);
        }
    }
}
