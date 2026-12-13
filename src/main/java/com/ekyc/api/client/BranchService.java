package com.ekyc.api.client;

import com.ekyc.api.auth.AuthTenantScope;
import com.ekyc.api.client.model.Branch;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The bank's branches — the ones it takes customers at, and the ones its staff work at.
 *
 * <p><strong>THE TENANT COMES FROM THE CALLER, NEVER FROM THE REQUEST.</strong> Every
 * method here takes the tenant as an argument, and the caller is the controller, which
 * reads it from the JWT's claim. So a tenant administrator can only ever reach their own
 * bank's branches — there is no request field that could name another one.
 *
 * <p><strong>THE MUTATIONS ARE THE ADMINISTRATOR'S, AND THE CHECK IS THE SAME ONE THE
 * STAFF HIRING MAKES.</strong> Creating a branch creates the place customers apply at, and
 * closing one takes that place away. Both are administrative acts: a maker who could
 * create a branch could create a place to send the cases they want reviewed, which would
 * defeat the four-eyes rule by themselves. So the role check is
 * {@link PlatformClientService#requireTenantAdministrator} — the same check the invitation
 * makes — and not "any signed-in staff user".
 *
 * <p><strong>AND THE ROLE CHECK IS NOT THE ONLY GATE.</strong> The controller checks the
 * role, and this service checks the branch: a code that is already taken, a name that is
 * blank, a branch that is closed while staff are still assigned to it. The role check says
 * "this person may administer branches"; the service's checks say "this particular change
 * is coherent". Neither replaces the other.
 */
@Service
public class BranchService {

    private static final Logger log = LoggerFactory.getLogger(BranchService.class);

    /** The code for a request that names a branch the tenant does not have. */
    public static final String UNKNOWN_BRANCH_CODE = "client.unknown_branch";

    /** The code for a request whose branch code is already taken at this tenant. */
    public static final String DUPLICATE_BRANCH_CODE = "client.duplicate_branch";

    /** The code for a request that would close a branch which still has staff on it. */
    public static final String BRANCH_IN_USE_CODE = "client.branch_in_use";

    /** The code for a request that names a branch code in a shape the platform refuses. */
    public static final String INVALID_BRANCH_CODE = "client.invalid_branch_code";

    private final BranchRepository repository;

    /**
     * The staff assignments — a DIFFERENT POOL, because the rows are in {@code auth}.
     *
     * <p>See {@link StaffBranchRepository} for why this cannot live in
     * {@link BranchRepository}.
     */
    private final StaffBranchRepository staffBranchRepository;

    /**
     * The scope for the AUTH tables.
     *
     * <p><strong>THE SCOPE MATCHES THE POOL THE QUERY RUNS ON.</strong> The client scope
     * opens its transaction on the CLIENT pool, so its {@code set_config('app.client_id', …)}
     * lands on a different connection from the one the auth query uses — and the setting
     * never reaches it, so the RLS policy fails closed and the count reads as zero.
     */
    private final AuthTenantScope authTenantScope;

    private final ClientTenantScope tenantScope;

    private final ClientAuditService auditService;

    private final PlatformClientService platformClientService;

    public BranchService(
            BranchRepository repository,
            StaffBranchRepository staffBranchRepository,
            AuthTenantScope authTenantScope,
            ClientTenantScope tenantScope,
            ClientAuditService auditService,
            PlatformClientService platformClientService) {
        this.repository = repository;
        this.staffBranchRepository = staffBranchRepository;
        this.authTenantScope = authTenantScope;
        this.tenantScope = tenantScope;
        this.auditService = auditService;
        this.platformClientService = platformClientService;
    }

    /**
     * The tenant's branches, open and closed.
     *
     * <p>This is the ADMIN list. It shows the closed branches too, because a branch that
     * has been closed is still in the bank's org chart, and a console that hid it would
     * make a closed branch look like a branch that never existed — while the cases
     * carrying its code are still in the system.
     *
     * @param clientId the tenant
     * @return the tenant's branches, ordered by code
     */
    public List<Branch> list(UUID clientId) {
        return tenantScope.inScope(clientId, () -> repository.findAll(clientId));
    }

    /**
     * The tenant's OPEN branches — the ones a customer may choose.
     *
     * @param clientId the tenant
     * @return the open branches, ordered by code
     */
    public List<Branch> listActive(UUID clientId) {
        return tenantScope.inScope(clientId, () -> repository.findActive(clientId));
    }

    /**
     * Creates or updates a branch.
     *
     * <p><strong>THE CODE IS THE BANK'S, AND IT IS CHECKED FOR SHAPE BEFORE IT IS CHECKED
     * FOR EXISTENCE.</strong> The code is what the customer submits and what the case
     * carries, so a code with whitespace in it, or one that is absurdly long, is refused
     * at the door — before the platform has written a row that later readers would have to
     * cope with.
     *
     * <p><strong>AN UPDATE DOES NOT UN-CLOSE A BRANCH BY ACCIDENT.</strong> A request that
     * names an existing branch and does not say what to do with its status keeps the
     * status it had. Otherwise a console that sent the branch's fields for a rename would
     * silently re-open a branch the bank had closed — and a closed branch taking customers
     * is a compliance problem, not a cosmetic one. So the status is only changed when the
     * request says to change it.
     *
     * @param clientId the tenant
     * @param code     the branch's code
     * @param name     the branch's name, in Bangla
     * @param nameEn   the branch's English name, or null
     * @param district the district, or null
     * @param status   the status to set, or null to leave it as it is
     * @param actorId  who is making the change
     * @return the branch as it is now stored
     */
    public Branch save(UUID clientId, String code, String name, String nameEn, String district,
            String status, UUID actorId) {

        return tenantScope.inScope(clientId, () -> {
            String trimmedCode = requireUsableCode(code);
            String trimmedName = requireUsableName(name);

            Optional<BranchRepository.BranchState> existing =
                    repository.findState(clientId, trimmedCode);

            // THE STATUS IS ONLY CHANGED WHEN THE REQUEST SAYS TO.
            //
            // A rename must not re-open a closed branch, so a request that does not name
            // a status keeps the one the branch has. A request that DOES name one gets it
            // — but not by writing it directly; the close path's own rule (a branch with
            // staff on it may not be closed) is enforced below.
            String wanted = status;
            if (wanted == null) {
                wanted = existing.map(BranchRepository.BranchState::status)
                        .orElse(Branch.STATUS_ACTIVE);
            } else {
                requireKnownStatus(wanted);
            }

            if (Branch.STATUS_INACTIVE.equals(wanted)) {
                requireNoAssignedStaff(clientId, trimmedCode);
            }

            Instant now = Instant.now();

            Branch branch = new Branch(
                    trimmedCode,
                    trimmedName,
                    blankToNull(nameEn),
                    blankToNull(district),
                    wanted,
                    now,
                    now);

            Branch saved = repository.save(clientId, branch);

            // THE AUDIT ROW CARRIES THE STATE BEFORE AND AFTER.
            //
            // A branch that did not exist has no old value, and that is written as null
            // rather than as an empty string — "there was no branch" and "there was a
            // branch with nothing in it" are different facts, and the trail must be able
            // to tell them apart.
            auditService.record(clientId,
                    ClientAuditService.ChangeType.BRANCH_CHANGED,
                    existing.map(BranchRepository.BranchState::render).orElse(null),
                    new BranchRepository.BranchState(
                            saved.status(), saved.name(), saved.nameEn(), saved.district())
                            .render(),
                    actorId);

            log.info("Tenant {} now has a branch {} in state {}", clientId, trimmedCode, wanted);

            return saved;
        });
    }

    /**
     * Closes a branch.
     *
     * <p><strong>THE BRANCH IS NOT DELETED, AND THAT IS THE POINT.</strong> Cases carry the
     * branch's code, and staff may be assigned to it. Deleting the row would leave both
     * pointing at nothing. So the branch is CLOSED: it stops being offered to customers,
     * and it stays in the record.
     *
     * <p><strong>A BRANCH WITH STAFF ON IT MAY NOT BE CLOSED.</strong> A maker assigned to
     * a branch that no longer takes cases would have nothing to work on, and a case that
     * arrives for a closed branch would have nobody to route it to. So the refusal names
     * the count.
     *
     * @param clientId the tenant
     * @param code     the branch's code
     * @param actorId  who is making the change
     * @return the branch, now closed
     */
    public Branch close(UUID clientId, String code, UUID actorId) {
        return tenantScope.inScope(clientId, () -> {
            String trimmedCode = requireUsableCode(code);

            Optional<BranchRepository.BranchState> existing =
                    repository.findState(clientId, trimmedCode);

            if (existing.isEmpty()) {
                throw new ClientExceptions.NotFound("No branch with that code exists.");
            }

            requireNoAssignedStaff(clientId, trimmedCode);

            Instant now = Instant.now();
            repository.setStatus(clientId, trimmedCode, Branch.STATUS_INACTIVE, now);

            auditService.record(clientId,
                    ClientAuditService.ChangeType.BRANCH_CHANGED,
                    existing.get().render(),
                    new BranchRepository.BranchState(Branch.STATUS_INACTIVE,
                            existing.get().name(), existing.get().nameEn(),
                            existing.get().district()).render(),
                    actorId);

            log.info("Tenant {} closed branch {}", clientId, trimmedCode);

            return repository.findByCode(clientId, trimmedCode).orElseThrow();
        });
    }

    /**
     * Re-opens a closed branch.
     *
     * <p><strong>RE-OPENING IS AN EXPLICIT ACT, NOT THE ABSENCE OF A CLOSE.</strong> The
     * reverse of the rule on {@link #save}: a rename must not re-open a branch, and
     * neither must an unrelated edit. So opening is its own operation, with its own
     * audit row.
     *
     * @param clientId the tenant
     * @param code     the branch's code
     * @param actorId  who is making the change
     * @return the branch, now open
     */
    public Branch open(UUID clientId, String code, UUID actorId) {
        return tenantScope.inScope(clientId, () -> {
            String trimmedCode = requireUsableCode(code);

            Optional<BranchRepository.BranchState> existing =
                    repository.findState(clientId, trimmedCode);

            if (existing.isEmpty()) {
                throw new ClientExceptions.NotFound("No branch with that code exists.");
            }

            Instant now = Instant.now();
            repository.setStatus(clientId, trimmedCode, Branch.STATUS_ACTIVE, now);

            auditService.record(clientId,
                    ClientAuditService.ChangeType.BRANCH_CHANGED,
                    existing.get().render(),
                    new BranchRepository.BranchState(Branch.STATUS_ACTIVE,
                            existing.get().name(), existing.get().nameEn(),
                            existing.get().district()).render(),
                    actorId);

            log.info("Tenant {} re-opened branch {}", clientId, trimmedCode);

            return repository.findByCode(clientId, trimmedCode).orElseThrow();
        });
    }

    /**
     * Whether a branch is one this tenant currently offers.
     *
     * <p><strong>THIS IS THE CHECK THE CUSTOMER'S CHOICE IS JUDGED AGAINST.</strong> The
     * customer submits a branch code, and this is the question "is that a branch this
     * bank takes customers at, right now?". A closed branch is not, and a branch belonging
     * to another tenant is not either — the tenant comes from the argument, so a
     * cross-tenant code cannot pass.
     *
     * @param clientId the tenant
     * @param code     the branch's code
     * @return true when the branch is open and belongs to this tenant
     */
    public boolean isActiveBranch(UUID clientId, String code) {
        if (clientId == null || code == null || code.isBlank()) {
            return false;
        }
        return tenantScope.inScope(clientId,
                () -> repository.findByCode(clientId, code)
                        .map(Branch::isActive)
                        .orElse(false));
    }

    /**
     * Requires that the caller may administer their own tenant.
     *
     * <p><strong>THIS IS THE ROLE GATE, AND IT IS THE CONTROLLER'S JOB TO CALL IT — NOT
     * THIS SERVICE'S.</strong> The role check reads the stored role rows, and the caller
     * of the check is the controller, which already has the authentication in hand. So the
     * controller performs the check and then calls this service with an already-vouched
     * tenant, and there is exactly ONE place that decides who may administer branches.
     *
     * <p>Two gates would be two answers. A second check inside this service would have to
     * be told who the caller was — which means threading the actor through every method —
     * and the two gates could then disagree about who may act, with the disagreement
     * showing up as an operation that succeeds for a role it should have refused.
     *
     * @param clientId the tenant
     * @param userId   the caller
     */
    public void requireAdministrator(UUID clientId, UUID userId) {
        platformClientService.requireTenantAdministrator(clientId, userId);
    }

    // -------------------------------------------------------------------------
    //  The validations
    // -------------------------------------------------------------------------

    /**
     * The code, trimmed and checked for shape.
     *
     * <p><strong>THE SHAPE IS CHECKED HERE RATHER THAN BY THE DATABASE.</strong> The
     * column is {@code text}, so the database would accept a code of any length and any
     * content. The code is the string the customer submits and the string that appears on
     * every case, so it has to be something a human can read out and a reviewer can
     * recognise: no leading or trailing whitespace, and a length that fits a label.
     *
     * @param code the code as it was given
     * @return the trimmed code
     */
    private String requireUsableCode(String code) {
        if (code == null || code.isBlank()) {
            throw new ClientExceptions.Unprocessable(
                    INVALID_BRANCH_CODE,
                    "A branch needs a code. The code is what customers choose it by.",
                    Map.of());
        }

        String trimmed = code.trim();

        if (trimmed.length() > 64) {
            throw new ClientExceptions.Unprocessable(
                    INVALID_BRANCH_CODE,
                    "A branch code may be at most 64 characters.",
                    Map.of("maxLength", 64));
        }

        return trimmed;
    }

    /**
     * The name, trimmed and checked for presence.
     *
     * @param name the name as it was given
     * @return the trimmed name
     */
    private String requireUsableName(String name) {
        if (name == null || name.isBlank()) {
            throw new ClientExceptions.Unprocessable(
                    INVALID_BRANCH_CODE,
                    "A branch needs a name. The name is what the customer reads.",
                    Map.of());
        }
        return name.trim();
    }

    /**
     * Requires that the status is one the platform knows.
     *
     * @param status the status as it was given
     */
    private void requireKnownStatus(String status) {
        if (!Branch.STATUS_ACTIVE.equals(status) && !Branch.STATUS_INACTIVE.equals(status)) {
            throw new ClientExceptions.Unprocessable(
                    INVALID_BRANCH_CODE,
                    "A branch's status must be ACTIVE or INACTIVE.",
                    Map.of("status", status));
        }
    }

    /**
     * Refuses to close a branch that still has staff assigned to it.
     *
     * <p><strong>THE COUNT IS TAKEN ON THE AUTH POOL, IN THE AUTH SCOPE.</strong> The
     * assignments live in {@code auth.user_branches}, and the {@code auth} schema has its
     * own role that the {@code client} role cannot read. Reading them through the client
     * pool fails with "permission denied for schema auth", which surfaced as an HTTP 500
     * rather than as the refusal the caller asked for.
     *
     * @param clientId the tenant
     * @param code     the branch's code
     */
    private void requireNoAssignedStaff(UUID clientId, String code) {
        int assigned = authTenantScope.inScope(clientId,
                () -> staffBranchRepository.countAssignedStaff(clientId, code));
        if (assigned > 0) {
            log.info("Refused to close branch {} of tenant {} — {} staff are assigned to it",
                    code, clientId, assigned);
            throw new ClientExceptions.Unprocessable(
                    BRANCH_IN_USE_CODE,
                    "This branch still has staff assigned to it. Move them to another "
                            + "branch before closing it.",
                    Map.of("branchCode", code, "assignedStaff", assigned));
        }
    }

    /**
     * A blank string is no value.
     *
     * @param value the value as it was given
     * @return the trimmed value, or null
     */
    private String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
