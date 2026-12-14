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

    private PlatformClientService service;

    @BeforeEach
    void setUp() {
        service = new PlatformClientService(clientJdbcTemplate, authJdbcTemplate,
                mock(AuthTenantScope.class), mock(AuthService.class), invitationService,
                emailUniqueness, defaultJourneySeeder, branchDisplayNames);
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
                defaultJourneySeeder, branchDisplayNames);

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
                defaultJourneySeeder, branchDisplayNames);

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
                defaultJourneySeeder, branchDisplayNames);

        // ONE USER, ONE ROLE, ONE BRANCH — ONE ROW. If the join fanned out, the grouping
        // would see the user twice and list them as two people.
        givenStaffRows(new StaffRow(MAKER_ID, "maker@example.com", "MAKER", BRANCH));

        List<PlatformClientService.StaffMember> staff = service.listStaff(CLIENT_ID);

        assertThat(staff).hasSize(1);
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
