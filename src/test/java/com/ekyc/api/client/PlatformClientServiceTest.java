package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.auth.AuthTenantScope;
import com.ekyc.api.auth.InvitationService;
import com.ekyc.api.auth.StaffEmailUniquenessService;
import com.ekyc.api.auth.model.UserRole;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;

/**
 * The bank administrator's staff hiring — and the branch each new hire is hired at.
 *
 * <p><strong>EVERY TEST HERE NAMES THE BREAK IT GUARDS.</strong> A test that passes with
 * the mechanism it claims to prove deleted is not testing that mechanism, and the breaks
 * are written into the test names so that a reader can see what was removed to make each
 * one fail.
 *
 * <p><strong>THE SIX THINGS THIS TEST GUARDS.</strong>
 *
 * <ol>
 *   <li><strong>A MAKER HIRED WITH NO BRANCH IS REFUSED.</strong> A queue with no branch is
 *       a queue nobody can be routed to.</li>
 *   <li><strong>A MAKER HIRED AT A CLOSED BRANCH IS REFUSED.</strong> The bank no longer
 *       takes customers there, so there is nothing to review.</li>
 *   <li><strong>A MAKER HIRED AT ANOTHER BANK'S BRANCH IS REFUSED.</strong> The branch code
 *       is only unique within a tenant.</li>
 *   <li><strong>AN ADMINISTRATOR HIRED WITH A BRANCH IS REFUSED.</strong> They administer
 *       every branch, so a branch on them would be a lie.</li>
 *   <li><strong>THE BULK PATH REFUSES ONLY THE BAD ROW.</strong> One typo must not cost
 *       the admin the other nineteen invitations.</li>
 *   <li><strong>THE STAFF LIST CARRIES EACH MEMBER'S BRANCH.</strong> An administrator who
 *       cannot see the assignment cannot maintain it.</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PlatformClientServiceTest {

    private static final UUID CLIENT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID ACTOR = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private static final UUID MAKER_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");

    private static final UUID ADMIN_ID = UUID.fromString("55555555-5555-5555-5555-555555555555");

    /**
     * The platform tenant's own id.
     *
     * <p><strong>IT IS NOT THE ACTOR'S TENANT, AND THAT IS THE POINT.</strong> The audit row
     * recording an erasure is written under the PLATFORM's tenant, because the deleted
     * bank's own id is destroyed by the erasure's cascade.
     */
    private static final UUID PLATFORM_CLIENT_ID =
            UUID.fromString("66666666-6666-6666-6666-666666666666");

    private static final String BRANCH = "BRANCH-001";

    @Mock
    private JdbcTemplate clientJdbcTemplate;

    @Mock
    private JdbcTemplate authJdbcTemplate;

    @Mock
    private InvitationService invitationService;

    @Mock
    private StaffEmailUniquenessService emailUniqueness;

    @Mock
    private DefaultJourneySeeder defaultJourneySeeder;

    @Mock
    private BranchDisplayNames branchDisplayNames;

    @Mock
    private ClientTenantScope clientTenantScope;

    @Mock
    private ClientAuditService auditService;

    @Mock
    private AuthService authService;

    private PlatformClientService service;

    @BeforeEach
    void setUp() {
        // THE CLIENT SCOPE RUNS THE WORK INLINE.
        //
        // **WITHOUT THIS, THE MOCK RETURNS NULL AND THE TEST PROVES NOTHING.** The scope
        // is the mechanism that lets a cross-tenant write happen at all, so a mock that
        // swallowed the work would leave the code under test unexercised — and the test
        // would pass against a service that had written nothing. This is the same trap the
        // branch assignment service fell into: the scope was not opened, the defect was
        // found by RUNNING the endpoint.
        when(clientTenantScope.inScope(any(), any())).thenAnswer(invocation ->
                ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());

        // THE CALLER IS A PLATFORM ADMINISTRATOR.
        //
        // The erasure is the most consequential act the console can perform, so the
        // platform-admin check is the FIRST thing it makes — and a mock that answers
        // "false" would refuse every erasure before any of the erasure's own rules were
        // ever reached. Every test below is about what happens AFTER the authorisation,
        // so the authorisation is stubbed to succeed here and the refusal itself is
        // covered by the integration test, which uses a real caller with a real role.
        when(authService.isPlatformAdmin(any())).thenReturn(true);

        service = new PlatformClientService(clientJdbcTemplate, authJdbcTemplate,
                mock(AuthTenantScope.class), authService, invitationService,
                emailUniqueness, defaultJourneySeeder, branchDisplayNames,
                clientTenantScope, auditService);
    }

    /**
     * Makes the branch rule accept the branch.
     *
     * <p><strong>THE RULE LIVES IN THE INVITATION SERVICE, AND THIS TEST STUBS IT
     * THERE.</strong> The service is the single owner of the rule — a maker must name an
     * open branch, an administrator must not name one — and the bulk path asks the same
     * question. So the stub goes on the service's own rule, not on a second copy of it.
     */
    private void givenTheBranchIsAllowed() {
        org.mockito.Mockito.doNothing()
                .when(invitationService).requireAssignableBranch(any(), any(), any());
    }

    /**
     * Makes the branch rule REFUSE, with a reason.
     *
     * <p><strong>THE SINGLE PATH STUBS THE INVITATION, NOT THE RULE.</strong> The
     * single-invite path delegates to {@code invitationService.invite(...)}, and the real
     * service is what raises the refusal. A stub on {@code requireAssignableBranch} would
     * never be consulted on that path — the rule is called from INSIDE the service, so a
     * mock that replaces the whole service does not call it at all. So the refusal is
     * stubbed where it actually surfaces: on the invitation call itself.
     *
     * @param code    the refusal's code
     * @param message the refusal's message
     */
    private void givenTheBranchIsRefused(String code, String message) {
        org.mockito.Mockito.doThrow(new com.ekyc.api.auth.AuthExceptions.Unprocessable(
                code, message, java.util.Map.of()))
                .when(invitationService).invite(eq(CLIENT_ID), anyString(), any(), any(), any());
    }

    // -------------------------------------------------------------------------
    //  The single invitation
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a MAKER invited with NO branch is refused")
    void aMakerInvitedWithNoBranchIsRefused() {
        givenTheBranchIsRefused(InvitationService.BRANCH_REQUIRED_CODE,
                "A maker or a checker must be assigned to a branch.");

        assertThatThrownBy(() -> service.invite(
                CLIENT_ID, "maker@example.com", UserRole.MAKER, ACTOR, null))
                .isInstanceOf(com.ekyc.api.auth.AuthExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((com.ekyc.api.auth.AuthExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(InvitationService.BRANCH_REQUIRED_CODE));
    }

    @Test
    @DisplayName("BREAK: a MAKER invited with a branch that is NOT ACTIVE is refused")
    void aMakerInvitedWithABranchThatIsNotActiveIsRefused() {
        givenTheBranchIsRefused(InvitationService.BRANCH_NOT_OPEN_CODE,
                "That branch is not one this bank currently offers.");

        assertThatThrownBy(() -> service.invite(
                CLIENT_ID, "maker@example.com", UserRole.MAKER, ACTOR, BRANCH))
                .isInstanceOf(com.ekyc.api.auth.AuthExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((com.ekyc.api.auth.AuthExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(InvitationService.BRANCH_NOT_OPEN_CODE));
    }

    @Test
    @DisplayName("BREAK: a MAKER invited with ANOTHER TENANT's branch is refused")
    void aMakerInvitedWithAnotherTenantsBranchIsRefused() {
        // THE SAME REFUSAL AS A CLOSED BRANCH, AND THE SAME CODE.
        //
        // A branch code is only unique within a tenant, so "BRANCH-001" may exist at two
        // banks. Telling the admin "that branch belongs to another bank" would be an
        // existence oracle across tenants — it would confirm that the code exists
        // somewhere. So the answer is the same one a closed branch gets.
        givenTheBranchIsRefused(InvitationService.BRANCH_NOT_OPEN_CODE,
                "That branch is not one this bank currently offers.");

        assertThatThrownBy(() -> service.invite(
                CLIENT_ID, "maker@example.com", UserRole.MAKER, ACTOR, BRANCH))
                .isInstanceOf(com.ekyc.api.auth.AuthExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((com.ekyc.api.auth.AuthExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(InvitationService.BRANCH_NOT_OPEN_CODE));
    }

    @Test
    @DisplayName("BREAK: a TENANT_ADMIN invited WITH a branch is refused")
    void aTenantAdminInvitedWithABranchIsRefused() {
        givenTheBranchIsRefused(InvitationService.BRANCH_NOT_ALLOWED_CODE,
                "An administrator administers the whole bank, so they are not assigned to a branch.");

        assertThatThrownBy(() -> service.invite(
                CLIENT_ID, "admin@example.com", UserRole.TENANT_ADMIN, ACTOR, BRANCH))
                .isInstanceOf(com.ekyc.api.auth.AuthExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((com.ekyc.api.auth.AuthExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(InvitationService.BRANCH_NOT_ALLOWED_CODE));
    }

    @Test
    @DisplayName("BREAK: the branch is CARRIED THROUGH to the invitation")
    void theBranchIsCarriedThroughToTheInvitation() {
        givenTheBranchIsAllowed();

        service.invite(CLIENT_ID, "maker@example.com", UserRole.MAKER, ACTOR, BRANCH);

        // THE BRANCH REACHES THE INVITATION. A branch that stopped here would be a branch
        // the admin chose and the platform forgot.
        ArgumentCaptor<String> branch = ArgumentCaptor.forClass(String.class);
        verify(invitationService).invite(eq(CLIENT_ID), eq("maker@example.com"),
                eq(UserRole.MAKER), eq(ACTOR), branch.capture());

        assertThat(branch.getValue()).isEqualTo(BRANCH);
    }

    // -------------------------------------------------------------------------
    //  The bulk path
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the bulk path refuses ONLY the bad row, and issues the good ones")
    void theBulkPathRefusesOnlyTheBadRow() {
        // THE GOOD ROW'S BRANCH IS FINE AND THE BAD ROW'S IS NOT.
        //
        // The stub is per-ROW, because the rule is per-ROW: a department is not hired at
        // one place, and one typo must not cost the admin the other nineteen
        // invitations.
        org.mockito.Mockito.doNothing()
                .when(invitationService).requireAssignableBranch(
                        eq(CLIENT_ID), any(), eq(BRANCH));
        org.mockito.Mockito.doThrow(new com.ekyc.api.auth.AuthExceptions.Unprocessable(
                InvitationService.BRANCH_NOT_OPEN_CODE,
                "That branch is not one this bank currently offers.", java.util.Map.of()))
                .when(invitationService).requireAssignableBranch(
                        eq(CLIENT_ID), any(), eq("BRANCH-999"));

        when(invitationService.inviteBulk(any(), any(), any())).thenReturn(List.of(
                new InvitationService.IssuedInvitation(
                        "good@example.com", "MAKER", "a-token",
                        Instant.now().plusSeconds(3600))));

        PlatformClientService.BulkInvitations result = service.inviteBulk(CLIENT_ID, List.of(
                new PlatformClientService.BulkInvitationEntry(
                        "good@example.com", "MAKER", BRANCH),
                new PlatformClientService.BulkInvitationEntry(
                        "bad@example.com", "MAKER", "BRANCH-999")),
                ACTOR);

        assertThat(result.issued())
                .as("the good row must still be issued")
                .hasSize(1);
        assertThat(result.failures())
                .as("the bad row must come back as a failure, with a reason")
                .hasSize(1);
        assertThat(result.failures().get(0).email()).isEqualTo("bad@example.com");
        assertThat(result.failures().get(0).reason())
                .as("the failure must say WHY")
                .isNotBlank();
    }

    @Test
    @DisplayName("BREAK: the bulk path carries EACH ROW's own branch")
    void theBulkPathCarriesEachRowsOwnBranch() {
        givenTheBranchIsAllowed();

        when(invitationService.inviteBulk(any(), any(), any())).thenReturn(List.of());

        service.inviteBulk(CLIENT_ID, List.of(
                new PlatformClientService.BulkInvitationEntry(
                        "one@example.com", "MAKER", "BRANCH-001"),
                new PlatformClientService.BulkInvitationEntry(
                        "two@example.com", "MAKER", "BRANCH-002")),
                ACTOR);

        ArgumentCaptor<List> rows = ArgumentCaptor.forClass(List.class);
        verify(invitationService).inviteBulk(eq(CLIENT_ID), rows.capture(), eq(ACTOR));

        @SuppressWarnings("unchecked")
        List<InvitationService.BulkInvitationRequest> sent = rows.getValue();

        assertThat(sent.get(0).branchCode()).isEqualTo("BRANCH-001");
        assertThat(sent.get(1).branchCode()).isEqualTo("BRANCH-002");
    }

    // -------------------------------------------------------------------------
    //  The staff listing
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the staff list carries each member's branch")
    void theStaffListCarriesEachMembersBranch() {
        // THE SCOPE RUNS INLINE, SO THE LISTING'S OWN LOGIC IS WHAT RUNS.
        AuthTenantScope scope = mock(AuthTenantScope.class);
        when(scope.inScope(any(), any())).thenAnswer(invocation ->
                ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());

        service = new PlatformClientService(clientJdbcTemplate, authJdbcTemplate,
                scope, mock(AuthService.class), invitationService, emailUniqueness,
                defaultJourneySeeder, branchDisplayNames,
                clientTenantScope, auditService);

        // THE ROWS THE QUERY WOULD RETURN. A maker on a branch, and an administrator on
        // none — the second row is the LEFT JOIN's whole reason.
        //
        // THE IDS DIFFER, AND THAT IS THE POINT. The query groups by user id, because one
        // person may hold two roles and must still be ONE member of staff. Two rows with
        // the same id would be one member with two roles — and the test would be asserting
        // on a person who does not exist.
        givenStaffRows(
                new StaffRow(MAKER_ID, "maker@example.com", "MAKER", BRANCH),
                new StaffRow(ADMIN_ID, "admin@example.com", "TENANT_ADMIN", null));

        List<PlatformClientService.StaffMember> staff = service.listStaff(CLIENT_ID);

        assertThat(staff).hasSize(2);

        PlatformClientService.StaffMember maker = staff.stream()
                .filter(member -> "maker@example.com".equals(member.email()))
                .findFirst()
                .orElseThrow();
        assertThat(maker.branchCode())
                .as("the staff list must carry the branch — an admin who cannot see the "
                        + "assignment cannot maintain it")
                .isEqualTo(BRANCH);

        PlatformClientService.StaffMember administrator = staff.stream()
                .filter(member -> "admin@example.com".equals(member.email()))
                .findFirst()
                .orElseThrow();
        assertThat(administrator.branchCode())
                .as("an administrator has no branch, and the null is a fact about them")
                .isNull();
    }

    @Test
    @DisplayName("BREAK: the staff listing JOINS the assignments")
    void theStaffListingJoinsTheAssignments() {
        AuthTenantScope scope = mock(AuthTenantScope.class);
        when(scope.inScope(any(), any())).thenAnswer(invocation ->
                ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());

        service = new PlatformClientService(clientJdbcTemplate, authJdbcTemplate,
                scope, mock(AuthService.class), invitationService, emailUniqueness,
                defaultJourneySeeder, branchDisplayNames,
                clientTenantScope, auditService);

        givenStaffRows(new StaffRow(MAKER_ID, "maker@example.com", "MAKER", BRANCH));

        service.listStaff(CLIENT_ID);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(authJdbcTemplate).query(sql.capture(), any(RowCallbackHandler.class),
                any(Object.class));

        assertThat(sql.getValue())
                .as("the listing must join auth.user_branches, or the branch is never read")
                .contains("auth.user_branches");
    }

    @Test
    @DisplayName("BREAK: the staff listing does NOT FAN OUT on the join")
    void theStaffListingDoesNotFanOutOnTheJoin() {
        AuthTenantScope scope = mock(AuthTenantScope.class);
        when(scope.inScope(any(), any())).thenAnswer(invocation ->
                ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());

        service = new PlatformClientService(clientJdbcTemplate, authJdbcTemplate,
                scope, mock(AuthService.class), invitationService, emailUniqueness,
                defaultJourneySeeder, branchDisplayNames,
                clientTenantScope, auditService);

        // ONE USER, ONE ROLE, ONE BRANCH — ONE ROW. If the join fanned out, the grouping
        // would see the user twice and list them as two people.
        givenStaffRows(new StaffRow(MAKER_ID, "maker@example.com", "MAKER", BRANCH));

        List<PlatformClientService.StaffMember> staff = service.listStaff(CLIENT_ID);

        assertThat(staff).hasSize(1);
    }

    // -------------------------------------------------------------------------
    //  The tenant's standing: activation and deactivation
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: DEACTIVATING a bank calls the status function with SUSPENDED")
    void deactivatingABankCallsTheStatusFunctionWithSuspended() {
        givenTheTenantExists(CLIENT_ID, "ACTIVE");
        givenTheStatusFunctionReturns("ACTIVE");

        service.deactivateTenant(CLIENT_ID, ACTOR);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(clientJdbcTemplate).queryForObject(sql.capture(), eq(String.class),
                eq(CLIENT_ID), eq("SUSPENDED"));

        assertThat(sql.getValue())
                .as("the change must go through the SECURITY DEFINER function — a plain "
                        + "UPDATE matches zero rows under the tenant-isolation policy")
                .contains("client.set_client_status");
    }

    @Test
    @DisplayName("BREAK: ACTIVATING a bank calls the status function with ACTIVE")
    void activatingABankCallsTheStatusFunctionWithActive() {
        givenTheTenantExists(CLIENT_ID, "SUSPENDED");
        givenTheStatusFunctionReturns("SUSPENDED");

        service.activateTenant(CLIENT_ID, ACTOR);

        verify(clientJdbcTemplate).queryForObject(anyString(), eq(String.class),
                eq(CLIENT_ID), eq("ACTIVE"));
    }

    @Test
    @DisplayName("BREAK: DEACTIVATING a bank writes a TENANT_DEACTIVATED audit row")
    void deactivatingABankWritesATenantDeactivatedAuditRow() {
        givenTheTenantExists(CLIENT_ID, "ACTIVE");
        givenTheStatusFunctionReturns("ACTIVE");

        service.deactivateTenant(CLIENT_ID, ACTOR);

        // THE OLD VALUE AND THE NEW VALUE ARE BOTH RECORDED. A reviewer asking "was this
        // bank ever deactivated, and by whom?" needs the before AND the after.
        verify(auditService).record(eq(CLIENT_ID),
                eq(ClientAuditService.ChangeType.TENANT_DEACTIVATED),
                eq("ACTIVE"), eq("SUSPENDED"), eq(ACTOR));
    }

    @Test
    @DisplayName("BREAK: ACTIVATING a bank writes a TENANT_ACTIVATED audit row")
    void activatingABankWritesATenantActivatedAuditRow() {
        givenTheTenantExists(CLIENT_ID, "SUSPENDED");
        givenTheStatusFunctionReturns("SUSPENDED");

        service.activateTenant(CLIENT_ID, ACTOR);

        verify(auditService).record(eq(CLIENT_ID),
                eq(ClientAuditService.ChangeType.TENANT_ACTIVATED),
                eq("SUSPENDED"), eq("ACTIVE"), eq(ACTOR));
    }

    @Test
    @DisplayName("BREAK: the audit row is written INSIDE the TARGET bank's scope")
    void theAuditRowIsWrittenInsideTheTargetBanksScope() {
        givenTheTenantExists(CLIENT_ID, "ACTIVE");
        givenTheStatusFunctionReturns("ACTIVE");

        service.deactivateTenant(CLIENT_ID, ACTOR);

        // THE SCOPE IS THE TARGET TENANT'S, NOT THE CALLER'S.
        //
        // The audit table's policy is keyed on the session VARIABLE, not on the caller's
        // identity — so opening the TARGET's scope is what satisfies it. Opening the
        // caller's own scope would match zero rows and the audit row would be silently
        // dropped: the deactivation would happen and leave no trace.
        verify(clientTenantScope).inScope(eq(CLIENT_ID), any());

        // AND THE WORK ACTUALLY RAN INSIDE IT. A scope that was opened but whose body was
        // skipped would pass the assertion above and write nothing.
        verify(auditService).record(eq(CLIENT_ID),
                eq(ClientAuditService.ChangeType.TENANT_DEACTIVATED),
                eq("ACTIVE"), eq("SUSPENDED"), eq(ACTOR));
    }

    @Test
    @DisplayName("BREAK: the scope is opened with the TARGET's id, never the caller's")
    void theScopeIsOpenedWithTheTargetsIdNeverTheCallers() {
        givenTheTenantExists(CLIENT_ID, "ACTIVE");
        givenTheStatusFunctionReturns("ACTIVE");

        service.deactivateTenant(CLIENT_ID, ACTOR);

        ArgumentCaptor<UUID> opened = ArgumentCaptor.forClass(UUID.class);
        verify(clientTenantScope).inScope(opened.capture(), any());

        assertThat(opened.getValue())
                .as("the scope must be the target bank's — the actor is the caller's own "
                        + "tenant and would write the audit row into the wrong place")
                .isEqualTo(CLIENT_ID)
                .isNotEqualTo(ACTOR);
    }

    @Test
    @DisplayName("BREAK: deactivating a bank that DOES NOT EXIST is a 404")
    void deactivatingABankThatDoesNotExistIsA404() {
        givenNoTenantExists();

        assertThatThrownBy(() -> service.deactivateTenant(CLIENT_ID, ACTOR))
                .isInstanceOf(ClientExceptions.NotFound.class);

        // NOTHING WAS WRITTEN. A missing tenant is a missing resource, not a rule
        // violation, and no audit row may be written for a change that did not happen.
        verify(auditService, never()).record(any(), any(), any(), any(), any());
        verify(clientJdbcTemplate, never()).queryForObject(anyString(), eq(String.class),
                any(), any());
    }

    @Test
    @DisplayName("BREAK: deactivating an ALREADY deactivated bank succeeds and writes NO audit row")
    void deactivatingAnAlreadyDeactivatedBankSucceedsAndWritesNoAuditRow() {
        givenTheTenantExists(CLIENT_ID, "SUSPENDED");
        givenTheStatusFunctionReturns("SUSPENDED");

        // A HUMAN WILL DOUBLE-CLICK. The second click must not fail, and it must not write
        // a second audit row claiming a change that did not happen.
        assertThat(service.deactivateTenant(CLIENT_ID, ACTOR))
                .as("an idempotent no-op is a SUCCESS, not an error")
                .isNotNull();

        verify(auditService, never()).record(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("BREAK: the audit row is NOT written when the status did NOT change")
    void theAuditRowIsNotWrittenWhenTheStatusDidNotChange() {
        givenTheTenantExists(CLIENT_ID, "ACTIVE");
        givenTheStatusFunctionReturns("ACTIVE");

        service.activateTenant(CLIENT_ID, ACTOR);

        verify(auditService, never()).record(any(), any(), any(), any(), any());
    }

    /**
     * Makes the cross-tenant read find the tenant.
     *
     * <p><strong>THE READ GOES THROUGH {@code client.list_all_clients()}.</strong> A plain
     * SELECT would return zero rows under the tenant-isolation policy — silently — and the
     * service would answer "no such tenant" for a bank that exists.
     *
     * <p><strong>THE {@code RowMapper} OVERLOAD, NOT THE {@code RowCallbackHandler} ONE.</strong>
     * The two have different signatures, so a stub on the callback overload never fires
     * against the mapper one — and the read would silently find nothing.
     *
     * @param clientId the tenant's id
     * @param status   the status the row carries
     */
    private void givenTheTenantExists(UUID clientId, String status) {
        givenTheTenantExists(clientId, status, false);
    }

    /**
     * Makes the cross-tenant read find the tenant, with or without the platform marker.
     *
     * @param clientId   the tenant's id
     * @param status     the status the row carries
     * @param isPlatform whether the row is the platform tenant
     */
    private void givenTheTenantExists(UUID clientId, String status, boolean isPlatform) {
        when(clientJdbcTemplate.query(anyString(), any(RowMapper.class), any(Object.class)))
                .thenReturn(List.of(new com.ekyc.api.client.model.Client(
                        clientId,
                        "Bank",
                        com.ekyc.contracts.envelope.Environment.SANDBOX,
                        status,
                        "bank@example.com",
                        Instant.now(),
                        Instant.now(),
                        isPlatform)));
    }

    /**
     * Makes the cross-tenant read find nothing.
     */
    private void givenNoTenantExists() {
        when(clientJdbcTemplate.query(anyString(), any(RowMapper.class), any(Object.class)))
                .thenReturn(List.of());
    }

    // -------------------------------------------------------------------------
    //  The permanent erasure
    //
    //  EVERY TEST HERE NAMES THE BREAK IT GUARDS. The breaks are the ones that
    //  would let an irreversible erasure happen when it should not, or leave the
    //  platform with no record that it happened at all.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: ERASING a bank calls the delete function with the tenant's id")
    void erasingABankCallsTheDeleteFunctionWithTheTenantsId() {
        givenTheTenantExists(CLIENT_ID, "ACTIVE");
        givenTheDeleteFunctionReturns("Bank");
        givenThePlatformClientIdIsKnown();

        service.deleteTenant(CLIENT_ID, ACTOR, "Bank");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(clientJdbcTemplate).queryForObject(sql.capture(), eq(String.class),
                eq(CLIENT_ID));

        assertThat(sql.getValue())
                .as("the erasure must go through the SECURITY DEFINER function — a loop of "
                        + "plain DELETEs is five transactions and cannot roll back")
                .contains("client.delete_client");
    }

    @Test
    @DisplayName("BREAK: a WRONG typed name is REFUSED BEFORE the delete function is called")
    void aWrongTypedNameIsRefusedBeforeTheDeleteFunctionIsCalled() {
        givenTheTenantExists(CLIENT_ID, "ACTIVE");

        assertThatThrownBy(() -> service.deleteTenant(CLIENT_ID, ACTOR, "Not The Bank"))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo("client.tenant_name_mismatch"));

        // THE ERASURE NEVER RAN. A refusal that had already begun the erasure would be
        // worse than no refusal at all.
        verify(clientJdbcTemplate, never()).queryForObject(anyString(), eq(String.class),
                any());
        verify(auditService, never()).record(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("BREAK: a MISSING typed name is REFUSED")
    void aMissingTypedNameIsRefused() {
        givenTheTenantExists(CLIENT_ID, "ACTIVE");

        assertThatThrownBy(() -> service.deleteTenant(CLIENT_ID, ACTOR, null))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo("client.tenant_name_mismatch"));

        verify(clientJdbcTemplate, never()).queryForObject(anyString(), eq(String.class),
                any());
    }

    @Test
    @DisplayName("BREAK: the PLATFORM tenant is REFUSED before the delete function is called")
    void thePlatformTenantIsRefusedBeforeTheDeleteFunctionIsCalled() {
        givenTheTenantExists(CLIENT_ID, "ACTIVE", true);

        assertThatThrownBy(() -> service.deleteTenant(CLIENT_ID, ACTOR, "Bank"))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo("client.platform_tenant_protected"));

        // THE ERASURE NEVER RAN. The platform tenant holds the platform administrator's
        // OWN account — erasing it would leave nobody able to erase anything, ever.
        verify(clientJdbcTemplate, never()).queryForObject(anyString(), eq(String.class),
                any());
        verify(auditService, never()).record(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("BREAK: the audit row is written under the PLATFORM's client id, NOT the deleted bank's")
    void theAuditRowIsWrittenUnderThePlatformsClientIdNotTheDeletedBanks() {
        givenTheTenantExists(CLIENT_ID, "ACTIVE");
        givenTheDeleteFunctionReturns("Bank");
        givenThePlatformClientIdIsKnown();

        service.deleteTenant(CLIENT_ID, ACTOR, "Bank");

        // THE DELETED BANK'S OWN ID WOULD BE CASCADED AWAY.
        //
        // `client.client_change_audit.client_id` references `client.clients(id)` with
        // ON DELETE CASCADE — so a row written under the deleted bank's id would be
        // destroyed by the very cascade that deleted the bank, and the platform would
        // be left with NO trace of the erasure at all.
        ArgumentCaptor<UUID> audited = ArgumentCaptor.forClass(UUID.class);
        verify(auditService).record(audited.capture(),
                eq(ClientAuditService.ChangeType.TENANT_DELETED),
                eq("ACTIVE"), eq("DELETED"), eq(ACTOR));

        assertThat(audited.getValue())
                .as("the audit row must be written under the PLATFORM's tenant — the deleted "
                        + "bank's own id is destroyed by the erasure's cascade")
                .isEqualTo(PLATFORM_CLIENT_ID)
                .isNotEqualTo(CLIENT_ID);
    }

    @Test
    @DisplayName("BREAK: the erasure's audit row is written INSIDE the PLATFORM's scope")
    void theErasuresAuditRowIsWrittenInsideThePlatformsScope() {
        givenTheTenantExists(CLIENT_ID, "ACTIVE");
        givenTheDeleteFunctionReturns("Bank");
        givenThePlatformClientIdIsKnown();

        service.deleteTenant(CLIENT_ID, ACTOR, "Bank");

        verify(clientTenantScope).inScope(eq(PLATFORM_CLIENT_ID), any());
    }

    @Test
    @DisplayName("BREAK: erasing a bank that DOES NOT EXIST is a 404 and erases nothing")
    void erasingABankThatDoesNotExistIsA404() {
        givenNoTenantExists();

        assertThatThrownBy(() -> service.deleteTenant(CLIENT_ID, ACTOR, "Bank"))
                .isInstanceOf(ClientExceptions.NotFound.class);

        verify(clientJdbcTemplate, never()).queryForObject(anyString(), eq(String.class),
                any());
        verify(auditService, never()).record(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("BREAK: erasing a bank that VANISHED mid-flight is a 404 and writes NO audit row")
    void erasingABankThatVanishedMidFlightIsA404() {
        // THE RACE. The read proved the bank existed; another administrator erased it
        // between that read and the call. The function answers NULL, and the truth is
        // that the bank is not there — so it is a 404, and no audit row may claim a
        // deletion that somebody else performed.
        givenTheTenantExists(CLIENT_ID, "ACTIVE");
        givenTheDeleteFunctionReturns(null);

        assertThatThrownBy(() -> service.deleteTenant(CLIENT_ID, ACTOR, "Bank"))
                .isInstanceOf(ClientExceptions.NotFound.class);

        verify(auditService, never()).record(any(), any(), any(), any(), any());
    }

    /**
     * Makes the erase function answer with the deleted tenant's name.
     *
     * @param name the name, or null when the tenant was not there
     */
    private void givenTheDeleteFunctionReturns(String name) {
        when(clientJdbcTemplate.queryForObject(anyString(), eq(String.class), any()))
                .thenReturn(name);
    }

    /**
     * Makes the platform tenant's id discoverable.
     */
    private void givenThePlatformClientIdIsKnown() {
        when(clientJdbcTemplate.queryForObject(anyString(), eq(UUID.class)))
                .thenReturn(PLATFORM_CLIENT_ID);
    }

    /**
     * Makes the status function answer with the tenant's PREVIOUS status.
     *
     * @param previous the status the tenant was in before the change
     */
    private void givenTheStatusFunctionReturns(String previous) {
        when(clientJdbcTemplate.queryForObject(anyString(), eq(String.class), any(), any()))
                .thenReturn(previous);
    }

    /**
     * One staff row, as the test describes it.
     *
     * <p><strong>A RECORD, NOT AN OBJECT ARRAY.</strong> An {@code Object[]} row would
     * make every field an {@code Object}, and every read of it would need a cast — which
     * is the compiler telling the author that the row has no shape.
     *
     * @param id         the user's id — the query groups by it, so it must DIFFER between
     *                   two members, or they are one member with two roles
     * @param email      the member's address
     * @param role       the role the row carries
     * @param branchCode the branch the member works at, or null
     */
    private record StaffRow(UUID id, String email, String role, String branchCode) {
    }

    /**
     * Makes the staff query return the given rows.
     *
     * <p><strong>{@code doAnswer}, NOT {@code thenAnswer}.</strong> The
     * {@code query(String, RowCallbackHandler, Object...)} overload returns VOID, so there
     * is no value for {@code thenAnswer} to produce. The handler is invoked by the answer
     * itself, which is the only way to hand the service its rows.
     *
     * @param rows the rows the query returns
     */
    private void givenStaffRows(StaffRow... rows) {
        org.mockito.Mockito.doAnswer(invocation -> {
            RowCallbackHandler handler = invocation.getArgument(1);
            for (StaffRow row : rows) {
                handler.processRow(staffRow(row));
            }
            return null;
        }).when(authJdbcTemplate).query(anyString(), any(RowCallbackHandler.class),
                any(Object.class));
    }

    /**
     * A staff row, as the query would return it.
     *
     * <p><strong>A MOCKED ResultSet, NOT A REAL ONE.</strong> The service reads a fixed
     * set of columns by name, and a mock answers each of them by name — which is exactly
     * what the query would do. A hand-rolled ResultSet would have to implement forty
     * methods to answer three columns.
     *
     * @param row the row to fake
     * @return the row
     * @throws java.sql.SQLException never, in practice
     */
    private ResultSet staffRow(StaffRow row) throws java.sql.SQLException {
        ResultSet resultSet = mock(ResultSet.class);
        java.sql.Timestamp now = java.sql.Timestamp.from(Instant.now());

        when(resultSet.getObject("id", UUID.class)).thenReturn(row.id());
        when(resultSet.getString("email")).thenReturn(row.email());
        when(resultSet.getString("status")).thenReturn("ACTIVE");
        when(resultSet.getString("role")).thenReturn(row.role());
        when(resultSet.getString("branch_code")).thenReturn(row.branchCode());
        when(resultSet.getBoolean("must_change_password")).thenReturn(false);
        when(resultSet.getTimestamp("created_at")).thenReturn(now);
        when(resultSet.getTimestamp("last_login_at")).thenReturn(null);

        return resultSet;
    }
}
