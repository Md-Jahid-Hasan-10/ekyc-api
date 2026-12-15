package com.ekyc.api.client;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.auth.AuthTenantScope;
import com.ekyc.api.auth.InvitationService;
import com.ekyc.api.auth.StaffEmail;
import com.ekyc.api.auth.StaffEmailUniquenessService;
import com.ekyc.api.auth.model.UserRole;
import com.ekyc.api.client.model.Client;
import com.ekyc.contracts.envelope.Environment;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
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
     * The platform tier's own role code.
     *
     * <p><strong>SEPARATE FROM {@link #ADMINISTRATOR_ROLES} ON PURPOSE.</strong> The two
     * lists answer different questions. The administrator list answers "may this person
     * administer a tenant"; this one answers "is this person the PLATFORM tier", and the
     * platform tier is refused on the tenant-scoped routes. A platform administrator IS an
     * administrator — so they appear in both — but the two must not be folded together, or
     * the refusal on the tenant-scoped routes would disappear.
     */
    private static final String PLATFORM_ADMIN_ROLE = "PLATFORM_ADMIN";

    /**
     * The code the last-administrator refusal carries.
     *
     * <p><strong>A MACHINE CODE, BECAUSE THE CLIENT HAS TO BRANCH ON IT.</strong> The
     * console renders this refusal in the customer's language, and it cannot do that from a
     * sentence — so the client matches on the code and shows its own Bangla text. The same
     * reason {@code auth.unknown_role} and {@code auth.forbidden} carry codes.
     */
    static final String LAST_ADMIN_CODE = "client.last_tenant_admin";

    /**
     * The most invitations one bulk request may carry.
     *
     * <p><strong>THE FIRST CAP ON INVITATIONS IN THIS CODEBASE.</strong> There was no cap
     * before, because there was no bulk operation — one invitation at a time cannot flood
     * anything. A batch endpoint can, so the bound belongs here: a hundred rows is a
     * whole department, and anything larger is a mistake or an attack.
     */
    static final int MAX_BULK_INVITATIONS = 100;

    /**
     * The cross-tenant listing.
     *
     * <p>A call to the SECURITY DEFINER function. A plain SELECT would return zero rows
     * under the tenant's own policy — silently — and a platform admin would see an empty
     * list and conclude there were no tenants.
     *
     * <p><strong>THE MARKER IS IN THE COLUMN LIST, NOT ONLY IN THE SINGLE-TENANT
     * READ.</strong> The console's row mapper reads {@code is_platform} for every tenant
     * it lists — that is how the platform tenant's row is told apart from a bank's. A
     * listing that omitted the column would make the mapper fail on the first row, and
     * the platform administrator would see a 500 on the directory instead of a list.
     */
    private static final String LIST_ALL_SQL = """
            SELECT id, name, environment, status, contact_email, created_at, updated_at,
                   is_platform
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
            SELECT id, name, environment, status, contact_email, created_at, updated_at,
                   is_platform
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
     * The status change.
     *
     * <p><strong>A CALL TO THE SECURITY DEFINER FUNCTION, AND NOT A PLAIN UPDATE.</strong> A
     * plain {@code UPDATE client.clients} from the platform administrator's own scope
     * matches ZERO rows — the tenant-isolation policy filters the row out, silently, and
     * the platform administrator would be told the bank does not exist. The function is
     * owned by a role that may see every tenant, and it is the only door past the policy.
     *
     * <p>The function returns the tenant's PREVIOUS status, or NULL when there is no such
     * tenant. Both answers are needed by the caller, and one round trip carries them.
     */
    private static final String SET_STATUS_SQL = """
            SELECT client.set_client_status(?, ?)
            """;

    /**
     * The permanent erasure.
     *
     * <p><strong>A CALL TO THE SECURITY DEFINER FUNCTION, AND NOT A LOOP OF DELETES.</strong>
     * Two reasons, and both are structural facts about this database rather than
     * preferences.
     *
     * <p><strong>THE REASON IS THE TRANSACTION.</strong> {@code SchemaDataSourceConfig}
     * builds five separate Hikari pools from the same JDBC URL, differing only in
     * username. Five pools mean five connections mean five transactions. A Java loop
     * of {@code DELETE}s across {@code auth}, {@code client}, {@code session},
     * {@code workflow} and {@code shared} is therefore FIVE TRANSACTIONS: it cannot be
     * atomic and it cannot roll back. A failure at step nine of ten would leave a
     * HALF-ERASED TENANT — the worst possible outcome for an operation whose whole
     * promise is that either all of it goes or none of it goes. One function is one
     * transaction.
     *
     * <p><strong>THE OTHER REASON IS THAT THE APP ROLES CANNOT DELETE WHAT MUST BE
     * DELETED.</strong> {@code ekyc_client_app} has SELECT, INSERT, UPDATE on
     * {@code client.clients} and no DELETE. {@code auth.users},
     * {@code session.kyc_sessions} and {@code shared.outbox} are likewise not deletable
     * by their app roles. And {@code audit.audit_events} is append-only BY DESIGN — only
     * the dedicated retention role holds DELETE there, so the job that deletes cannot
     * forge and the role that writes cannot erase. The function is owned by
     * {@code ek_admin}, which holds BYPASSRLS, so it is not stopped by any of that.
     *
     * <p>The function returns the deleted tenant's NAME, or NULL when there was no such
     * tenant. Both answers are needed by the caller, and one round trip carries them.
     */
    private static final String DELETE_CLIENT_SQL = """
            SELECT client.delete_client(?)
            """;

    /**
     * The platform tenant's own id.
     *
     * <p><strong>A FUNCTION AND NOT A SELECT, BECAUSE THE PLATFORM TENANT IS OUTSIDE THE
     * CALLER'S SCOPE.</strong> {@code client.clients} carries FORCE ROW LEVEL SECURITY
     * with a policy of {@code id = current_setting('app.client_id')}, and the platform
     * tenant is the one row that is deliberately outside every tenant's scope — that is
     * what makes it the platform. So it cannot be read with a plain SELECT, and the
     * discovery function is the same door {@link #LIST_ALL_SQL} already uses.
     *
     * <p><strong>AND THE AUDIT ROW OF A DELETION IS WRITTEN UNDER THIS TENANT.</strong>
     * {@code client.client_change_audit.client_id} references
     * {@code client.clients(id)} with ON DELETE CASCADE, so a row written under the
     * DELETED bank's own id would be destroyed by the very cascade that deleted the
     * bank — the record of the erasure would erase itself. The platform tenant is a
     * different tenant, so a row written under its id survives.
     */
    private static final String PLATFORM_CLIENT_ID_SQL = """
            SELECT client.platform_client_id()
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
     *
     * <p><strong>THE BRANCH COMES ALONG, BECAUSE AN ADMINISTRATOR WHO CANNOT SEE THE
     * ASSIGNMENT CANNOT MAINTAIN IT.</strong> "Ensure branch assignments are maintained and
     * correctly reflected throughout the application" is part of the platform's own rules,
     * and a list that did not carry the branch would make the assignment invisible to the
     * only person who can change it.
     *
     * <p><strong>THE JOIN DOES NOT FAN OUT.</strong> {@code auth.user_branches}'s primary key
     * is {@code (user_id, client_id)}, so a user has AT MOST ONE branch and the join adds
     * no rows. That matters, because the grouping-by-user logic below would otherwise see
     * each user twice — once per branch — and would list them as two people.
     *
     * <p><strong>AND IT IS A LEFT JOIN, BECAUSE AN ADMINISTRATOR HAS NO BRANCH.</strong> An
     * inner join would drop every administrator from the staff list, and the last
     * administrator is precisely the person the admin most needs to see.
     */
    private static final String STAFF_ROLES_SQL = """
            SELECT u.id, u.email, u.status, u.must_change_password, u.created_at,
                   u.last_login_at, ur.role, ub.branch_code
            FROM auth.users u
            LEFT JOIN auth.user_roles ur
                   ON ur.user_id = u.id AND ur.client_id = u.client_id
            LEFT JOIN auth.user_branches ub
                   ON ub.user_id = u.id AND ub.client_id = u.client_id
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

    private final DefaultJourneySeeder defaultJourneySeeder;

    /**
     * The branch names, resolved on the client pool.
     *
     * <p><strong>THE CODE COMES FROM THE AUTH POOL AND THE NAME FROM THE CLIENT ONE.</strong>
     * The assignment is in {@code auth.user_branches} and the branch is in
     * {@code client.tenant_branches}, and the two schemas cannot read each other. So the
     * codes are read where the assignments are, and the names are read afterwards on the
     * pool where the branches are — the same two-step crossing
     * {@link BranchDisplayNames} exists for.
     */
    private final BranchDisplayNames branchDisplayNames;

    /**
     * The scope for the CLIENT tables, opened around a cross-tenant write.
     *
     * <p><strong>WHY THE STATUS CHANGE NEEDS THIS ONE AND NOT THE AUTH SCOPE.</strong> The
     * change is written on the CLIENT pool, and the audit row that describes it is written
     * on the CLIENT pool too. {@link ClientTenantScope} opens its transaction on the CLIENT
     * pool, so the tenant setting and the writes share one connection BY CONSTRUCTION —
     * and the audit row commits with the change it describes, or does not commit at all.
     *
     * <p><strong>AND THE SCOPE IS THE TARGET TENANT'S, NOT THE CALLER'S.</strong> The audit
     * table's policy reads {@code client_id = current_setting('app.client_id')}, so the row
     * being written about the bank being deactivated has to be written with THAT bank's
     * tenant applied. {@link StaffBranchAssignmentService} does exactly this, and the
     * comment there records what happens otherwise: the policy refuses the row and the
     * whole operation fails with a 500.
     */
    private final ClientTenantScope clientTenantScope;

    /**
     * The trail.
     *
     * <p><strong>THE SERVICE WROTE NO AUDIT ROWS BEFORE THIS.</strong> It creates
     * tenants and reads tenants; it did not change one. The trail is needed now because a
     * bank's standing is a change worth recording, and because a change that leaves no
     * trace is a change nobody can be shown to have made.
     */
    private final ClientAuditService auditService;

    public PlatformClientService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            @org.springframework.beans.factory.annotation.Qualifier("authJdbcTemplate")
            JdbcTemplate authJdbcTemplate,
            AuthTenantScope authTenantScope,
            AuthService authService,
            InvitationService invitationService,
            StaffEmailUniquenessService emailUniqueness,
            DefaultJourneySeeder defaultJourneySeeder,
            BranchDisplayNames branchDisplayNames,
            ClientTenantScope clientTenantScope,
            ClientAuditService auditService) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.authJdbcTemplate = authJdbcTemplate;
        this.authTenantScope = authTenantScope;
        this.authService = authService;
        this.invitationService = invitationService;
        this.emailUniqueness = emailUniqueness;
        this.defaultJourneySeeder = defaultJourneySeeder;
        this.branchDisplayNames = branchDisplayNames;
        this.clientTenantScope = clientTenantScope;
        this.auditService = auditService;
    }

    /**
     * Whether a staff address is still free, ANYWHERE in the platform.
     *
     * <p>See {@link StaffEmailUniquenessService} for the rule and for why the answer must
     * not name the bank that holds the address.
     */
    private final StaffEmailUniquenessService emailUniqueness;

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
                        resultSet.getTimestamp("updated_at").toInstant(),
                        resultSet.getBoolean("is_platform")));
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

        // THE ADMINISTRATOR'S ADDRESS IS CHECKED BEFORE THE BANK IS CREATED.
        //
        // The order matters, and it is the whole point of this check being here rather
        // than only inside the invitation.
        //
        // The tenant is created by `client.create_client(...)` on the CLIENT pool, and the
        // invitation is written by `InvitationService.invite` on the AUTH pool. TWO POOLS,
        // TWO TRANSACTIONS — the `@Transactional` on this method binds to the CLIENT pool's
        // transaction manager, and the invitation's own scope opens a transaction on the
        // AUTH pool. So the two writes CANNOT be one atomic unit, and a `@Transactional`
        // here would not make them so.
        //
        // That leaves the ordering as the guarantee. The address is checked FIRST, so a
        // duplicate address is refused BEFORE anything exists: no bank, no invitation, no
        // partial tenant left behind for the platform administrator to clean up.
        //
        // The invitation's own check remains, because between this one and the
        // invitation the address could be claimed — and that race is exactly what the
        // unique index exists to stop.
        emailUniqueness.requireFree(StaffEmail.forStorage(adminEmail));

        clientJdbcTemplate.queryForObject(CREATE_SQL, String.class,
                clientId, name, environment.name(), contactEmail);

        log.info("Tenant {} created with name {}", clientId, name);

        // THE TENANT IS GIVEN THE PLATFORM'S DEFAULT JOURNEY, SO IT CAN START ONE.
        //
        // **WHY THIS IS HERE AND NOT LEFT TO THE BANK.** A session pins the published
        // configuration version it is verified under, so a tenant with no published
        // version cannot start a journey at all. The only route that publishes a version
        // is `/api/v1/client/config-versions` — the BANK'S OWN SERVER calling in, which
        // needs an API key the tenant does not have until it has been onboarded AND
        // configured. So a tenant that has just been onboarded sits in a gap: the thing
        // that would give it a journey is not yet reachable.
        //
        // **AND THE CONSEQUENCE OF THE GAP WAS A BROKEN BUTTON.** The tenant
        // administrator's console offers "Create link", and the steps toggle is on the
        // page too — so the administrator could switch every step on and still be told
        // the platform was broken when they pressed the button. The bank was onboarded
        // and could do nothing with it.
        //
        // **THE BANK STILL OWNS ITS JOURNEY.** This writes the DEFAULT, and only for a
        // tenant that has none. A tenant that publishes its own version keeps it, and the
        // bank's server can publish a new one at any time.
        defaultJourneySeeder.seedIfAbsent(clientId);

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
        //
        // **AND THE BRANCH IS NULL, BECAUSE THE ROLE IS AN ADMINISTRATOR.** The first
        // administrator of a bank administers the whole bank — every branch — and a branch
        // on them would be a lie. They are assigned to no branch.
        String token = invitationService.invite(clientId, adminEmail, UserRole.TENANT_ADMIN,
                invitedBy, null);

        Client created = clientJdbcTemplate.queryForObject(READ_ONE_SQL,
                (resultSet, rowNum) -> new Client(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("name"),
                        Environment.valueOf(resultSet.getString("environment")),
                        resultSet.getString("status"),
                        resultSet.getString("contact_email"),
                        resultSet.getTimestamp("created_at").toInstant(),
                        resultSet.getTimestamp("updated_at").toInstant(),
                        resultSet.getBoolean("is_platform")),
                clientId);

        return new CreatedTenant(created, adminEmail, token);
    }

    // -------------------------------------------------------------------------
    //  A BANK'S STANDING
    //
    //  The platform tier may take a bank out of service and put it back. The
    //  rule that governs BOTH is the same: nothing is deleted, and nothing is
    //  recreated. The bank still exists, its staff still sign in, its makers
    //  and checkers still work the cases already in their queue, and its
    //  session history is still readable.
    //
    //  The one thing that changes is whether the bank may START a customer's
    //  verification — and that is enforced where the session row is written,
    //  not here.
    // -------------------------------------------------------------------------

    /**
     * Takes a bank out of service.
     *
     * <p><strong>NOTHING IS DELETED. THE BANK'S STAFF, ITS REQUESTS, ITS SESSION
     * HISTORY AND ITS CONFIGURATION ALL SURVIVE.</strong> What changes is the bank's
     * standing: it may no longer start a customer's verification.
     *
     * <p><strong>AND IT IS STILL ABLE TO SIGN IN.</strong> A deactivated bank's staff
     * must be able to sign in and find out why — that is the only way they can ask
     * the platform to reactivate them. So the deactivation does not touch the auth
     * tables, and it does not touch the API key.
     *
     * @param clientId the bank
     * @param actorId  the platform administrator doing it
     * @return the bank, with its new standing
     */
    @Transactional
    public Client deactivateTenant(UUID clientId, UUID actorId) {
        return changeTenantStatus(clientId, actorId,
                Client.STATUS_SUSPENDED,
                ClientAuditService.ChangeType.TENANT_DEACTIVATED);
    }

    /**
     * Puts a bank back into service.
     *
     * <p><strong>ACTIVATION RESTORES THE STANDING AND CREATES NOTHING.</strong> Nothing was
     * deleted when the bank was deactivated, so nothing is recreated when it is activated.
     * The bank may start a customer's verification again.
     *
     * @param clientId the bank
     * @param actorId  the platform administrator doing it
     * @return the bank, with its new standing
     */
    @Transactional
    public Client activateTenant(UUID clientId, UUID actorId) {
        return changeTenantStatus(clientId, actorId,
                Client.STATUS_ACTIVE,
                ClientAuditService.ChangeType.TENANT_ACTIVATED);
    }

    /**
     * Erases a bank permanently. Everything it owned goes with it.
     *
     * <p><strong>THIS IS NOT THE THIRD FORM OF THE STATUS CHANGE. IT IS THE OPPOSITE
     * ONE.</strong> Deactivation took a bank out of service and left every byte of it in
     * place; this removes the bank and everything it owned — its staff, its customers,
     * its cases, its audit trail, its configuration. Nothing here can be undone, which
     * is why the caller's typed confirmation is enforced below and not merely suggested
     * by the dialog.
     *
     * <p><strong>THE FOUR CHECKS, IN THE ORDER THEY ARE MADE.</strong>
     *
     * <ol>
     *   <li>The caller must be a platform administrator. A tenant administrator, a
     *       maker and a checker are all refused — and they are refused by the ROLE
     *       check, before the target is even looked at.
     *   <li>The bank must exist. A bank that is not there is a missing resource, not a
     *       rule violation, so the caller is told it is missing rather than being told
     *       it may not be erased.
     *   <li>The platform tenant itself may not be erased. The check is made HERE, in
     *       Java, so the refusal carries a message a human can act on — AND the
     *       function refuses it too, inside the transaction, where it cannot be raced
     *       or bypassed by a future caller.
     *   <li>The typed name must be the bank's exact name. This is the server-side half
     *       of the confirmation dialog, and it is the half that matters: the dialog
     *       disabling its button is a convenience, while this is the rule.
     * </ol>
     *
     * <p><strong>WHY THE TYPED NAME IS CHECKED AT ALL, AND WHY IT IS CHECKED HERE.</strong>
     * "Delete" is one click away from "Deactivate", and the two sit on the same row. A
     * bank that was onboarded by mistake is erased on the strength of a mis-click, and
     * the bank is gone for good. Making the administrator type the bank's name turns
     * that one click into a deliberate act. But a UI gate is not a rule: a request made
     * directly against the API carries no dialog at all, so the rule has to live where
     * every request passes through. The dialog and this check read the SAME comparison
     * — exact, case-sensitive, trimmed — so the two can never disagree about what
     * counts as a confirmation.
     *
     * <p><strong>AND A REFUSAL DELETES NOTHING.</strong> Every check above is made
     * BEFORE the erasure function is called, so a refused request leaves the bank
     * exactly as it was — with its staff, its sessions and its trail all intact. A
     * refusal that had already begun the erasure would be worse than no refusal at all.
     *
     * <p><strong>THE AUDIT ROW IS WRITTEN AFTER THE ERASURE, UNDER THE PLATFORM
     * TENANT.</strong> {@code client.client_change_audit.client_id} references
     * {@code client.clients(id)} with ON DELETE CASCADE, so a row written under the
     * DELETED bank's own id would be destroyed by the very cascade that deleted the
     * bank — the record of the erasure would erase itself, and the platform would be
     * left with no trace of the act at all. The platform tenant is a DIFFERENT tenant,
     * so a row written under its id survives. And that is also where the row belongs:
     * the platform's trail records platform-level operations.
     *
     * <p><strong>THE OLD VALUE IS THE BANK'S LAST STANDING.</strong> It is the only
     * trace of the bank that outlives the bank — everything else about it is gone.
     *
     * @param clientId  the bank to erase
     * @param actorId   the platform administrator doing it
     * @param typedName the bank's name, typed by the administrator to confirm
     * @return the name of the bank that was erased
     */
    @Transactional
    public String deleteTenant(UUID clientId, UUID actorId, String typedName) {

        // THE CALLER MUST BE A PLATFORM ADMINISTRATOR. This is the authorisation, and
        // it is the same check the other platform-only actions use — the role is read
        // from the stored rows rather than from the token, so a revoked role stops
        // working now and not when the token expires.
        requirePlatformAdmin(actorId);

        // THE BANK MUST EXIST.
        Client tenant = readTenant(clientId);
        if (tenant == null) {
            log.warn("Platform admin {} tried to erase a tenant that does not exist: {}",
                    actorId, clientId);
            throw new ClientExceptions.NotFound("No bank with that id exists.");
        }

        // THE PLATFORM TENANT IS REFUSED. The Java check gives a message a human can
        // act on; the function's own check is the authority, because it sits inside
        // the transaction where it cannot be raced.
        if (isPlatformTenant(tenant)) {
            log.warn("Platform admin {} tried to erase the platform tenant {}", actorId,
                    clientId);
            throw new ClientExceptions.Unprocessable(
                    "client.platform_tenant_protected",
                    "The platform tenant cannot be deleted: it holds the platform "
                            + "administrator's own account.",
                    java.util.Map.of("clientId", clientId.toString()));
        }

        // THE TYPED NAME MUST BE THE BANK'S EXACT NAME. Trimmed, and case-sensitive:
        // a confirmation that accepts any casing is a confirmation that can be
        // satisfied by muscle memory, and this is the one check standing between a
        // mis-click and an irreversible loss.
        if (typedName == null || !tenant.name().equals(typedName.trim())) {
            log.warn("Platform admin {} tried to erase tenant {} without typing its name",
                    actorId, clientId);
            throw new ClientExceptions.Unprocessable(
                    "client.tenant_name_mismatch",
                    "Type the bank's exact name to confirm the deletion.",
                    java.util.Map.of("expectedName", tenant.name()));
        }

        // THE ERASURE. One function, one transaction, thirteen schemas. It either
        // removes everything or removes nothing.
        String deletedName = clientJdbcTemplate.queryForObject(
                DELETE_CLIENT_SQL, String.class, clientId);

        if (deletedName == null) {
            // The row was gone by the time the function ran — another administrator
            // erased it a moment ago. The read above proved it existed, so this is a
            // race, and the truth is that it is not there.
            log.warn("Tenant {} vanished between the read and the erasure", clientId);
            throw new ClientExceptions.NotFound("No bank with that id exists.");
        }

        // THE TRAIL. Written AFTER the erasure, under the PLATFORM tenant's id — the
        // deleted bank's own id would have been cascaded away by the erasure itself.
        //
        // The FIVE-ARGUMENT overload is used on purpose: it reads the actor's kind
        // from the CREDENTIAL rather than taking it as an argument, so the row cannot
        // claim a kind of actor the caller was not.
        UUID platformClientId = readPlatformClientId();
        clientTenantScope.inScope(platformClientId, () -> {
            auditService.record(platformClientId,
                    ClientAuditService.ChangeType.TENANT_DELETED,
                    tenant.status(),
                    "DELETED",
                    actorId);
            return null;
        });

        log.info("Tenant {} ({}) was erased by platform admin {}", clientId, deletedName,
                actorId);

        return deletedName;
    }

    /**
     * Whether this tenant is the platform tenant.
     *
     * <p><strong>THE MARKER IS A COLUMN, NOT A NAME.</strong> {@code client.clients} has
     * an {@code is_platform} column, backfilled once by name at migration time
     * (client/V34). A name-based guard would have stopped protecting the platform the
     * moment somebody edited a label, and would have started erasing a bank that
     * legitimately called itself "eKYC Platform".
     *
     * <p><strong>AND IT COMES OFF THE ROW THE READ ALREADY FETCHED.</strong> The listing
     * function carries the marker in its return set, so the tenant that was read for the
     * existence check already carries the answer — and a second query would be a second
     * chance for the two reads to disagree.
     *
     * @param tenant the tenant, as it was read
     * @return true when this tenant is the platform tenant
     */
    private boolean isPlatformTenant(Client tenant) {
        return tenant.isPlatform();
    }

    /**
     * The platform tenant's id.
     *
     * <p>Read through the SECURITY DEFINER discovery function, because the platform
     * tenant is outside every tenant's RLS scope.
     *
     * @return the platform tenant's id
     */
    private UUID readPlatformClientId() {
        UUID platformClientId = clientJdbcTemplate.queryForObject(
                PLATFORM_CLIENT_ID_SQL, UUID.class);
        if (platformClientId == null) {
            // The marker is set by migration and the platform tenant exists from the
            // first boot, so this cannot happen — but if it DID, the erasure would
            // have happened with no trail, and a silent trail is worse than a failed
            // erasure.
            throw new IllegalStateException(
                    "The platform tenant is missing, so a tenant erasure cannot be recorded.");
        }
        return platformClientId;
    }

    /**
     * The change itself, and the trail that records it.
     *
     * <p><strong>THE TENANT MUST EXIST, AND THE READ CROSSES THE BOUNDARY.</strong> The
     * read goes through {@link #READ_ONE_SQL}, which is the SECURITY DEFINER function's
     * result filtered by id — so no scope is needed for it, and no tenant is applied
     * that is not the bank's own.
     *
     * <p><strong>THE SCOPE IS THE TARGET BANK'S, AND THAT IS WHAT MAKES THE AUDIT ROW
     * POSSIBLE.</strong> The audit table's policy reads
     * {@code client_id = current_setting('app.client_id')}, and the row being written is
     * the TARGET bank's row — so the target bank's tenant must be applied to the
     * connection the row is written on. The scope is opened around BOTH the change and
     * the trail, on the CLIENT pool, so the two commit together or not at all.
     *
     * <p><strong>AND "ALREADY IN THAT STATE" IS A NO-OP THAT SUCCEEDS.</strong> A human
     * WILL double-click. The function returns the previous status, and when it is already
     * the wanted one nothing changed — so nothing is written to the trail, and the
     * bank's "last changed" timestamp does not move either.
     *
     * @param clientId     the bank
     * @param actorId      the platform administrator doing it
     * @param wantedStatus the standing the bank is to be put into
     * @param changeType   the kind of change, for the trail
     * @return the bank, with its new standing
     */
    private Client changeTenantStatus(UUID clientId, UUID actorId,
            String wantedStatus, ClientAuditService.ChangeType changeType) {

        // THE TENANT MUST EXIST. A bank that is not there is a missing resource,
        // not a rule violation — so the caller is told it is missing, rather
        // than being told it may not be changed.
        if (readTenant(clientId) == null) {
            log.warn("Platform admin {} tried to change the standing of a tenant that does not "
                    + "exist: {}", actorId, clientId);
            throw new ClientExceptions.NotFound(
                    "No bank with that id exists.");
        }

        return clientTenantScope.inScope(clientId, () -> {

            // THE CHANGE. The function returns the PREVIOUS status, or NULL when
            // there is no such tenant — which cannot happen here, because the read
            // above proved the row exists, but it is checked rather than assumed.
            String previous = clientJdbcTemplate.queryForObject(
                    SET_STATUS_SQL, String.class, clientId, wantedStatus);

            if (previous == null) {
                throw new ClientExceptions.NotFound("No bank with that id exists.");
            }

            // ALREADY IN THAT STATE. Nothing changed, so nothing is written to the
            // trail — and the bank's "last changed" timestamp did not move, which
            // is exactly what the function did.
            if (wantedStatus.equals(previous)) {
                log.info("Tenant {} was already {}, so nothing was changed", clientId,
                        wantedStatus);
                return readTenant(clientId);
            }

            // THE TRAIL. Written INSIDE the scope above, because the row is the
            // target bank's row and the policy is keyed on the scope's tenant.
            //
            // The FIVE-ARGUMENT overload is used on purpose: it reads the actor's
            // kind from the CREDENTIAL rather than taking it as an argument, so
            // the row cannot claim a kind of actor the caller was not.
            auditService.record(clientId, changeType, previous, wantedStatus, actorId);

            log.info("Tenant {} moved from {} to {} by platform admin {}", clientId,
                    previous, wantedStatus, actorId);

            return readTenant(clientId);
        });
    }

    /**
     * Reads one tenant, across the tenant boundary.
     *
     * <p>The listing function returns a set, so the filter is applied to its result.
     *
     * @param clientId the tenant
     * @return the tenant, or null when there is no such tenant
     */
    private Client readTenant(UUID clientId) {
        List<Client> found = clientJdbcTemplate.query(READ_ONE_SQL,
                (resultSet, rowNum) -> new Client(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("name"),
                        Environment.valueOf(resultSet.getString("environment")),
                        resultSet.getString("status"),
                        resultSet.getString("contact_email"),
                        resultSet.getTimestamp("created_at").toInstant(),
                        resultSet.getTimestamp("updated_at").toInstant(),
                        resultSet.getBoolean("is_platform")),
                clientId);

        if (found.isEmpty()) {
            return null;
        }

        return found.get(0);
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
        List<StaffMember> rows = authTenantScope.inScope(clientId, () -> {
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
                String branchCode = resultSet.getString("branch_code");

                if (!byId.containsKey(id)) {
                    byId.put(id, new StaffMember(id, email, status, mustChangePassword, createdAt,
                            lastLoginAt, List.of(), branchCode, null));
                    rolesByUser.put(id, new java.util.ArrayList<>());
                }

                if (role != null) {
                    java.util.List<String> roles = rolesByUser.get(id);
                    if (!roles.contains(role)) {
                        roles.add(role);
                    }
                }
            }, clientId);

            List<StaffMember> listed = new java.util.ArrayList<>();
            for (StaffMember member : byId.values()) {
                listed.add(new StaffMember(member.id(), member.email(), member.status(),
                        member.mustChangePassword(), member.createdAt(), member.lastLoginAt(),
                        rolesByUser.get(member.id()), member.branchCode(), null));
            }

            return listed;
        });

        // THE NAMES ARE RESOLVED AFTER THE AUTH SCOPE HAS CLOSED.
        //
        // The names live on the client pool, so they are read on the client pool, in the
        // client scope. Reading them inside the auth scope would put the client query on
        // a connection whose tenant setting was never set — and the policy would fail
        // CLOSED, and the names would come back empty.
        java.util.List<String> codes = new java.util.ArrayList<>();
        for (StaffMember member : rows) {
            if (member.branchCode() != null && !codes.contains(member.branchCode())) {
                codes.add(member.branchCode());
            }
        }

        java.util.Map<String, String> names = branchDisplayNames.namesOf(clientId, codes);

        List<StaffMember> named = new java.util.ArrayList<>();
        for (StaffMember member : rows) {
            named.add(new StaffMember(member.id(), member.email(), member.status(),
                    member.mustChangePassword(), member.createdAt(), member.lastLoginAt(),
                    member.roles(),
                    member.branchCode(),
                    member.branchCode() == null ? null : names.get(member.branchCode())));
        }

        return named;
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
     * <p><strong>THE LAST ADMINISTRATOR CANNOT BE REMOVED.</strong> A bank with no
     * administrator is a bank nobody can run: only an administrator may issue an
     * invitation, so an unstaffable bank is a bank that can never hire again. The refusal
     * is a 422 — the request is well-formed and the target exists, but the tenant's current
     * state does not permit it.
     *
     * <p><strong>THE CHECK COMES BEFORE THE UPDATE, AND THAT IS LOAD-BEARING.</strong> If
     * the count came afterwards, the administrator would already be deactivated when the
     * refusal was raised — and the transaction would have to roll back to undo it. Counting
     * first means the refusal is raised while the tenant is still in its original state.
     *
     * @param clientId the tenant
     * @param userId   the user being deactivated
     * @return true when the user was deactivated, false when they were already inactive
     */
    @Transactional
    public boolean deactivateStaff(UUID clientId, UUID userId) {
        return authTenantScope.inScope(clientId, () -> {
            // IS THE TARGET AN ACTIVE TENANT ADMINISTRATOR AT ALL?
            //
            // The role comes from the STORED rows, not from the caller's token — a role
            // revoked since the token was issued lives only in the table.
            //
            // AND THE USER MUST BE ACTIVE. A DEACTIVATED administrator still holds the
            // role row, but they are not one of the tenant's active administrators and the
            // UPDATE below would not touch them — so the last-admin check must not count
            // them, or the answer would be "you must appoint another administrator" when
            // the truth is "there is no such active staff member".
            //
            // AND IT IS TENANT_ADMIN, NOT "ANY ADMINISTRATIVE ROLE". The count the
            // refusal is measured against counts TENANT_ADMINs, so the test for the
            // target has to use the same role — otherwise the two disagree about who
            // counts, and a platform admin anchored at this tenant would look like a
            // tenant administrator who cannot be removed.
            boolean targetIsActiveAdmin = authJdbcTemplate.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1
                        FROM auth.users u
                        JOIN auth.user_roles ur
                          ON ur.user_id = u.id AND ur.client_id = u.client_id
                        WHERE u.id = ?
                          AND u.client_id = ?
                          AND u.status = 'ACTIVE'
                          AND ur.role = 'TENANT_ADMIN'
                    )
                    """, Boolean.class, userId, clientId) == Boolean.TRUE;

            if (targetIsActiveAdmin) {
                long activeAdmins = countActiveTenantAdmins(clientId);

                // THE COUNT IS THE ADMINISTRATORS, NOT THE USERS. One person holding two
                // roles is one administrator, and the function counts DISTINCT users.
                //
                // The refusal is raised only when this administrator is the LAST one — a
                // tenant with two administrators can still lose one of them.
                if (activeAdmins <= 1) {
                    log.warn("Refused to deactivate the last administrator of tenant {}",
                            clientId);
                    throw new ClientExceptions.Unprocessable(
                            LAST_ADMIN_CODE,
                            "A bank must keep at least one administrator. Appoint another "
                                    + "administrator before removing this one.",
                            java.util.Map.of("clientId", clientId.toString()));
                }
            }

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
     * Counts a tenant's active administrators.
     *
     * <p>A call to the SECURITY DEFINER function. A plain COUNT would be filtered by the
     * tenant policy — silently, returning zero — and a tenant with two administrators would
     * read as a tenant with none, so the last administrator would be removable.
     *
     * @param clientId the tenant
     * @return how many active administrators the tenant has
     */
    private long countActiveTenantAdmins(UUID clientId) {
        Long count = authJdbcTemplate.queryForObject(
                "SELECT admin_count FROM auth.count_active_tenant_admins(?)",
                Long.class, clientId);

        return count == null ? 0L : count;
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
     * Refuses a PLATFORM ADMINISTRATOR on a TENANT-SCOPED staff route.
     *
     * <p><strong>THE PLATFORM TIER MANAGES BANKS; THE BANK MANAGES ITS OWN PEOPLE.</strong>
     * The two are different in kind, and the platform administrator is not a superset of
     * the tenant administrator — they are a DIFFERENT tier. A platform administrator may
     * READ any bank's staff through the platform console, which is the support tool the
     * platform team works with; what they may not do is hire and fire that bank's people.
     * That is the bank's own decision, and a platform administrator who could make it
     * could change who vets that bank's customers without the bank knowing.
     *
     * <p><strong>WHY THIS IS A SEPARATE CHECK AND NOT A NARROWING OF
     * {@link #requireTenantAdministrator}.</strong> That method answers "is this an
     * administrator of this tenant", and its refusal is a 422 — the request's SHAPE was
     * wrong for this tenant, which is what a MAKER hitting it is. A platform administrator
     * hitting it is a different thing: the request is well-formed, the caller is
     * authenticated, and the caller is simply not allowed to make it. So the refusal is
     * Spring's {@code AccessDeniedException}, which the gateway maps to a 403
     * {@code auth.forbidden} — the same mechanism the tenant-settings routes already use.
     * Narrowing the shared method instead would have turned the MAKER's 422 into a 403 and
     * broken a contract the existing tests pin.
     *
     * <p><strong>THE ROLE IS READ FROM THE TABLE, NOT FROM THE TOKEN.</strong> The same
     * reason as everywhere else: a revoked role has to stop working now, not when the token
     * expires.
     *
     * @param clientId the tenant
     * @param userId   the caller
     */
    public void refusePlatformAdministrator(UUID clientId, UUID userId) {
        List<String> roles = authService.rolesOf(clientId, userId);

        boolean isPlatformAdmin = roles.stream()
                .anyMatch(PLATFORM_ADMIN_ROLE::equals);

        if (isPlatformAdmin) {
            log.warn("Platform administrator {} attempted a tenant-scoped staff action on "
                    + "tenant {}", userId, clientId);
            throw new AccessDeniedException(
                    "The platform tier manages banks; a bank's own staff are managed by that "
                            + "bank's tenant administrator.");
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
     * <p><strong>THE BRANCH IS REQUIRED FOR A MAKER OR A CHECKER, AND FORBIDDEN FOR AN
     * ADMINISTRATOR.</strong> The rule is enforced in {@link InvitationService}, which
     * owns the invitation table and the schema's CHECK constraint that backs it. This
     * method carries the branch through; it does not decide what a branch means.
     *
     * @param clientId   the tenant
     * @param email      the address to invite
     * @param role       the role the invitee will hold
     * @param invitedBy  the staff user sending the invitation
     * @param branchCode the branch they are hired at, or null for an administrator
     * @return the PLAINTEXT invitation token
     */
    public String invite(UUID clientId, String email, UserRole role, UUID invitedBy,
            String branchCode) {
        return invitationService.invite(clientId, email, role, invitedBy, branchCode);
    }

    /**
     * Issues several invitations at once.
     *
     * <p><strong>ONE BAD ROW DOES NOT FAIL THE BATCH.</strong> A bank onboarding twenty
     * people has one typo in it — an address without an {@code @} — and that must not cost
     * them the other nineteen invitations. So each row is validated on its own, the rows
     * that are well-formed are issued, and the rows that are not come back as failures
     * with a reason. The response says exactly which ones were issued and which were not.
     *
     * <p><strong>A DUPLICATE ADDRESS IS A 422, AND THAT IS THE ONE THING THAT FAILS THE
     * WHOLE BATCH.</strong> The address is the identity of the invitation — {@code UNIQUE
     * (client_id, email)} — so two rows for the same address cannot both be issued. Which
     * of them wins is not a question this method can answer without a rule the caller did
     * not give it, so the batch is refused before anything is written and the caller is
     * told which addresses collided. A duplicate is a mistake in the request, not a
     * property of one row of it, so it fails the request rather than failing one row.
     *
     * <p><strong>THE COMPARISON IS CASE-INSENSITIVE, BECAUSE THE COLUMN IS
     * {@code citext}.</strong> {@code Bank@Example.com} and {@code bank@example.com} are the
     * SAME address to the database, so they are the same address here. Comparing them
     * case-sensitively would let a request through that the database then refuses with a
     * duplicate-key error — a 500 for something the caller got wrong.
     *
     * @param clientId   the tenant
     * @param invitations the addresses and roles to invite
     * @param invitedBy  the staff user sending the invitations
     * @return the issued invitations and the rows that could not be issued
     */
    public BulkInvitations inviteBulk(
            UUID clientId, List<BulkInvitationEntry> invitations, UUID invitedBy) {

        if (invitations.isEmpty()) {
            throw new ClientExceptions.Unprocessable(
                    "client.empty_bulk",
                    "No invitations were given to issue.",
                    java.util.Map.of());
        }

        if (invitations.size() > MAX_BULK_INVITATIONS) {
            throw new ClientExceptions.Unprocessable(
                    "client.bulk_too_large",
                    "At most " + MAX_BULK_INVITATIONS
                            + " invitations can be issued in one request.",
                    java.util.Map.of("maximum", MAX_BULK_INVITATIONS, "given", invitations.size()));
        }

        // THE DUPLICATE CHECK, BEFORE ANYTHING IS WRITTEN.
        //
        // The map is keyed by the LOWERCASED address, because the column is citext and the
        // database compares case-insensitively. The value is the first row that used the
        // address, so the refusal can name it.
        java.util.Map<String, BulkInvitationEntry> seen = new java.util.LinkedHashMap<>();
        for (BulkInvitationEntry entry : invitations) {
            String key = entry.email().trim().toLowerCase(java.util.Locale.ROOT);

            BulkInvitationEntry first = seen.putIfAbsent(key, entry);

            if (first != null) {
                throw new ClientExceptions.Unprocessable(
                        "client.duplicate_bulk_email",
                        "The same address appears more than once in the request.",
                        java.util.Map.of(
                                "email", entry.email().trim(),
                                "firstRole", first.role()));
            }
        }

        // THE PER-ROW VALIDATION.
        //
        // A row that names a role the platform does not know is a failure of that row, not
        // of the batch — so the role is resolved here and the reason is kept with the row.
        // THE SAME IS TRUE OF THE BRANCH: a row whose branch is missing, or whose branch
        // is closed, is a failure of that row. A bank hiring a department has one typo in
        // it, and that must not cost them the other nineteen invitations.
        java.util.List<InvitationService.BulkInvitationRequest> issuable =
                new java.util.ArrayList<>();
        java.util.List<BulkInvitationFailure> failures = new java.util.ArrayList<>();

        for (BulkInvitationEntry entry : invitations) {
            String email = entry.email().trim();

            if (email.isEmpty()) {
                failures.add(new BulkInvitationFailure(email, entry.role(),
                        "The address is empty."));
                continue;
            }

            try {
                UserRole role = resolveRole(entry.role());

                // THE BRANCH IS CHECKED HERE, PER ROW, FOR THE SAME REASON THE ROLE IS.
                //
                // The check is the SAME check the single invitation makes — a maker or a
                // checker must name a branch that is open, and an administrator must not
                // name one — so there is ONE rule rather than two that can drift. The
                // reason it is made HERE rather than only in the service is that the
                // service's own check refuses the whole batch, and a batch is allowed to
                // have bad rows: the admin needs to know WHICH row failed and why.
                invitationService.requireAssignableBranch(clientId, role, entry.branchCode());

                issuable.add(new InvitationService.BulkInvitationRequest(
                        email, role, entry.branchCode()));
            } catch (com.ekyc.api.gateway.UnprocessableEntityException refused) {
                // THE BASE CLASS, NOT ONE OF THE MODULE'S OWN.
                //
                // The role's refusal comes from the client module and the branch's from
                // the auth module, and the two are siblings — neither is a subclass of the
                // other. Catching one of them would let the other's refusal escape the
                // batch and fail the whole request, which is exactly what a batch must
                // not do: one bad row must not cost the admin the other nineteen
                // invitations.
                failures.add(new BulkInvitationFailure(email, entry.role(), refused.getMessage()));
            }
        }

        if (issuable.isEmpty()) {
            return new BulkInvitations(List.of(), failures);
        }

        List<InvitationService.IssuedInvitation> issued = invitationService.inviteBulk(
                clientId, issuable, invitedBy);

        log.info("{} invitations issued at tenant {} in one batch, {} refused",
                issued.size(), clientId, failures.size());

        return new BulkInvitations(issued, failures);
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
     * One row of a bulk invitation request, as the caller wrote it.
     *
     * <p><strong>THE ROLE IS A STRING HERE, AND AN ENUM ONE LEVEL DOWN.</strong> The caller
     * may name a role the platform does not know, and that has to be a failure of that row
     * rather than a 500 — so the raw code is carried this far and resolved per row.
     *
     * <p><strong>AND THE BRANCH IS A ROW FIELD, NOT A BATCH FIELD.</strong> A department is
     * not hired at one place — a bank's head office hires a maker for the Dhaka branch and a
     * checker for Chittagong, in the same request. So the branch belongs to the row.
     *
     * @param email      the address to invite
     * @param role       the role code the caller named
     * @param branchCode the branch they are hired at, or null for an administrator
     */
    public record BulkInvitationEntry(String email, String role, String branchCode) {
    }

    /**
     * A row of a bulk request that could not be issued.
     *
     * <p><strong>THE REASON IS IN THE RESPONSE, NOT ONLY IN THE LOG.</strong> The admin
     * needs to know WHICH row failed and WHY, or the request is a guessing game: they would
     * fix one address, resubmit, and find the next one broken.
     *
     * @param email  the address that failed
     * @param role   the role that was asked for
     * @param reason what was wrong with the row
     */
    public record BulkInvitationFailure(String email, String role, String reason) {
    }

    /**
     * The answer to a bulk invitation request.
     *
     * <p><strong>BOTH HALVES, ALWAYS.</strong> The issued invitations and the failures.
     * A response that only said "here are your tokens" would leave the admin unable to
     * tell whether the nineteen people they invited are all invited.
     *
     * @param issued   the invitations that were issued, each with its token
     * @param failures the rows that could not be issued, each with a reason
     */
    public record BulkInvitations(
            List<InvitationService.IssuedInvitation> issued,
            List<BulkInvitationFailure> failures) {

        public BulkInvitations {
            issued = issued == null ? List.of() : List.copyOf(issued);
            failures = failures == null ? List.of() : List.copyOf(failures);
        }
    }

    /**
     * A member of a tenant's staff.
     *
     * <p><strong>THE ROLES ARE A LIST, NOT A STRING.</strong> A person may hold more than one
     * role, and a comma-joined string would make the caller parse it to answer "is this
     * person an administrator" — which is the only question the console really asks.
     *
     * <p><strong>AND THE BRANCH IS HERE, NULLABLE, BECAUSE AN ADMINISTRATOR HAS NONE.</strong>
     * A MAKER or a CHECKER works at one branch; a TENANT_ADMIN administers every branch and
     * belongs to none. The null is a fact about the person, not missing data.
     *
     * @param id                  the user's identifier
     * @param email               the login address
     * @param status              ACTIVE or DEACTIVATED
     * @param mustChangePassword  whether they must still choose a password
     * @param createdAt           when they joined
     * @param lastLoginAt         their last successful login, or null
     * @param roles               the roles they hold
     * @param branchCode          the branch they work at, or null for an administrator
     * @param branchName          the branch's name, or null when they have no branch or
     *                            the bank no longer has the one they were given
     */
    public record StaffMember(
            UUID id,
            String email,
            String status,
            boolean mustChangePassword,
            java.time.Instant createdAt,
            java.time.Instant lastLoginAt,
            List<String> roles,
            String branchCode,
            String branchName) {

        public StaffMember {
            roles = roles == null ? List.of() : List.copyOf(roles);
        }
    }
}
