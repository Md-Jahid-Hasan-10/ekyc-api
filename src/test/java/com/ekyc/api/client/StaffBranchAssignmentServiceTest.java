package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ekyc.api.auth.AuthTenantScope;
import com.ekyc.api.auth.BranchAvailability;
import com.ekyc.api.auth.StaffBranchResolver;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Moving a maker or a checker to a branch.
 *
 * <p><strong>WHAT IS BEING PROVEN HERE.</strong>
 *
 * <ol>
 *   <li><strong>A MAKER OR A CHECKER MUST HAVE A BRANCH, AND AN ADMINISTRATOR MUST NOT.</strong>
 *       The rule is the same one the invitation path enforces, and it is enforced here too
 *       rather than assumed.</li>
 *   <li><strong>AND THE BRANCH MUST BE ONE THIS BANK OFFERS.</strong> A branch code is only
 *       unique WITHIN a tenant, so "MAIN" may exist at two banks.</li>
 *   <li><strong>AND THE MOVE IS AUDITED, WITH BOTH BRANCHES NAMED.</strong> A reviewer
 *       asking "who decided that this maker may work the Rangpur queue?" needs to find
 *       that ONE kind of act.</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StaffBranchAssignmentServiceTest {

    private static final UUID TENANT = UUID.fromString("55555555-5555-5555-5555-555555555555");

    private static final UUID USER = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID ACTOR = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Mock
    private JdbcTemplate authJdbcTemplate;

    @Mock
    private AuthTenantScope authTenantScope;

    @Mock
    private BranchAvailability branchAvailability;

    @Mock
    private StaffBranchResolver branchResolver;

    @Mock
    private ClientAuditService auditService;

    @Mock
    private ClientTenantScope clientTenantScope;

    private StaffBranchAssignmentService service;

    @BeforeEach
    void setUp() {
        service = new StaffBranchAssignmentService(
                authJdbcTemplate,
                authTenantScope,
                branchAvailability,
                branchResolver,
                auditService,
                clientTenantScope);

        when(authTenantScope.inScope(any(), any())).thenAnswer(call -> {
            java.util.function.Supplier<?> work = call.getArgument(1);
            return work.get();
        });

        // THE CLIENT SCOPE RUNS ITS WORK TOO. The audit row is written on the CLIENT pool,
        // and that pool's connection has no tenant set unless the scope is open — so the
        // scope is stubbed to do what it does in production.
        when(clientTenantScope.inScope(any(), any())).thenAnswer(call -> {
            java.util.function.Supplier<?> work = call.getArgument(1);
            return work.get();
        });
    }

    /**
     * Makes the person hold the given roles.
     */
    private void theRolesAre(String... roles) {
        when(authJdbcTemplate.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class),
                any(), any()))
                .thenReturn(List.of(roles));
    }

    /**
     * Makes the bank say the branch is one it offers.
     */
    private void theBranchIsOpen(boolean open) {
        when(branchAvailability.isOpenBranch(any(), anyString())).thenReturn(open);
    }

    /**
     * Makes the person's current branch the given one.
     */
    private void theyAreAt(String code) {
        when(branchResolver.assignedBranch(TENANT, USER)).thenReturn(Optional.ofNullable(code));
    }

    // -------------------------------------------------------------------------
    //  The move
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a maker is moved to an open branch")
    void aMakerIsMovedToAnOpenBranch() {
        theRolesAre("MAKER");
        theBranchIsOpen(true);
        theyAreAt("MAIN");

        String assigned = service.assign(TENANT, USER, "RANGPUR", ACTOR);

        assertThat(assigned).isEqualTo("RANGPUR");
    }

    @Test
    @DisplayName("the move is AUDITED, with the OLD and the NEW branch named")
    void theMoveIsAuditedWithTheOldAndTheNewBranchNamed() {
        theRolesAre("MAKER");
        theBranchIsOpen(true);
        theyAreAt("MAIN");

        service.assign(TENANT, USER, "RANGPUR", ACTOR);

        // THE TRAIL ANSWERS "who moved, when, from where to where". A reviewer asking that
        // question needs to find this ONE kind of act, so it has its own type.
        verify(auditService).record(
                TENANT,
                ClientAuditService.ChangeType.STAFF_BRANCH_CHANGED,
                "MAIN",
                "RANGPUR",
                ACTOR);
    }

    @Test
    @DisplayName("a person moved from NO branch is audited with an empty old value")
    void aPersonMovedFromNoBranchIsAuditedWithAnEmptyOldValue() {
        theRolesAre("MAKER");
        theBranchIsOpen(true);
        theyAreAt(null);

        service.assign(TENANT, USER, "RANGPUR", ACTOR);

        // THE OLD VALUE IS NOTHING, AND THE TRAIL SAYS SO. It does not claim they were
        // somewhere they never were.
        verify(auditService).record(
                TENANT,
                ClientAuditService.ChangeType.STAFF_BRANCH_CHANGED,
                null,
                "RANGPUR",
                ACTOR);
    }

    @Test
    @DisplayName("a checker is moved to an open branch")
    void aCheckerIsMovedToAnOpenBranch() {
        theRolesAre("CHECKER");
        theBranchIsOpen(true);
        theyAreAt(null);

        assertThat(service.assign(TENANT, USER, "RANGPUR", ACTOR)).isEqualTo("RANGPUR");
    }

    @Test
    @DisplayName("a CHECKER's move is AUDITED too, with the old and the new branch named")
    void aCheckersMoveIsAuditedToo() {
        theRolesAre("CHECKER");
        theBranchIsOpen(true);
        theyAreAt("MAIN");

        service.assign(TENANT, USER, "RANGPUR", ACTOR);

        // THE CHECKER IS NOT A SECOND KIND OF STAFF MEMBER. The move is the same move and
        // the trail is the same trail — so a reviewer asking "who decided that this
        // checker may work the Rangpur queue?" finds it under the same kind of act.
        verify(auditService).record(
                TENANT,
                ClientAuditService.ChangeType.STAFF_BRANCH_CHANGED,
                "MAIN",
                "RANGPUR",
                ACTOR);
    }

    // -------------------------------------------------------------------------
    //  The refusals
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a maker moved with NO branch named is refused")
    void aMakerMovedWithNoBranchNamedIsRefused() {
        theRolesAre("MAKER");
        theBranchIsOpen(true);
        theyAreAt("MAIN");

        assertThatThrownBy(() -> service.assign(TENANT, USER, null, ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(StaffBranchAssignmentService.BRANCH_REQUIRED_CODE));

        // AND NOTHING WAS WRITTEN. The refusal comes before the write.
        verify(auditService, never()).record(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("an administrator given a branch is refused")
    void anAdministratorGivenABranchIsRefused() {
        theRolesAre("TENANT_ADMIN");
        theBranchIsOpen(true);
        theyAreAt(null);

        assertThatThrownBy(() -> service.assign(TENANT, USER, "RANGPUR", ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(StaffBranchAssignmentService.BRANCH_NOT_ALLOWED_CODE));

        verify(auditService, never()).record(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a maker moved to a CLOSED branch is refused")
    void aMakerMovedToAClosedBranchIsRefused() {
        theRolesAre("MAKER");
        theBranchIsOpen(false);
        theyAreAt("MAIN");

        assertThatThrownBy(() -> service.assign(TENANT, USER, "CLOSED", ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(StaffBranchAssignmentService.BRANCH_NOT_OPEN_CODE));

        verify(auditService, never()).record(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a maker moved to ANOTHER bank's branch is refused")
    void aMakerMovedToAnotherBanksBranchIsRefused() {
        theRolesAre("MAKER");
        // A branch code is only unique WITHIN a tenant, so "MAIN" may exist at two banks —
        // and this bank does not have one.
        theBranchIsOpen(false);
        theyAreAt("MAIN");

        assertThatThrownBy(() -> service.assign(TENANT, USER, "NO-SUCH-BRANCH", ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(StaffBranchAssignmentService.BRANCH_NOT_OPEN_CODE));

        verify(auditService, never()).record(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("somebody who is NOT this bank's staff is refused")
    void somebodyWhoIsNotThisBanksStaffIsRefused() {
        // The read is tenant-scoped, so a user id from another bank resolves to no roles
        // at all — and a move for somebody who is not here is a REFUSAL, not a silent
        // no-op.
        theRolesAre();
        theBranchIsOpen(true);
        theyAreAt(null);

        assertThatThrownBy(() -> service.assign(TENANT, USER, "RANGPUR", ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(StaffBranchAssignmentService.STAFF_MEMBER_NOT_FOUND_CODE));

        verify(auditService, never()).record(any(), any(), any(), any(), any());
    }
}
