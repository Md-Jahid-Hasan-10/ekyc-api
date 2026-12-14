package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ekyc.api.auth.model.AuthRequests;
import com.ekyc.api.auth.model.UserInvitation;
import com.ekyc.api.auth.model.UserRole;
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

/**
 * The branch an invitation names, and the assignment it becomes.
 *
 * <p><strong>EVERY TEST HERE NAMES THE BREAK IT GUARDS.</strong> A test that passes with
 * the mechanism it claims to prove deleted is not testing that mechanism, and the breaks
 * are written into the test names so that a reader can see what was removed to make each
 * one fail.
 *
 * <p><strong>THE FIVE THINGS THIS TEST GUARDS.</strong>
 *
 * <ol>
 *   <li><strong>A MAKER'S ACCEPTANCE WRITES THE ASSIGNMENT.</strong> This is the whole
 *       point of the task: the branch the admin chose becomes the branch the maker works
 *       at.</li>
 *   <li><strong>AN ADMINISTRATOR'S ACCEPTANCE WRITES NO ASSIGNMENT.</strong> A
 *       TENANT_ADMIN administers every branch, so an assignment row would be a lie.</li>
 *   <li><strong>AN INVITATION WHOSE BRANCH HAS CLOSED IS REFUSED AT ACCEPTANCE.</strong>
 *       An invitation lives for days, and the branch may have closed in the meantime. This
 *       is the check that is easy to skip and expensive to skip.</li>
 *   <li><strong>THE INVITATION CARRIES THE BRANCH, AND A RE-INVITE CHANGES IT.</strong> The
 *       {@code ON CONFLICT DO UPDATE} list has to include the branch — an invitation that
 *       kept the OLD branch would assign somebody to the branch they were hired at the
 *       first time.</li>
 *   <li><strong>THE ROLE DECIDES WHETHER A BRANCH IS ALLOWED.</strong> A maker with no
 *       branch is refused; an administrator with one is refused.</li>
 * </ol>
 *
 * <p><strong>THE SCOPE RUNS FOR REAL, WITH ONLY THE DATABASE REPLACED.</strong> A mock of
 * the scope would be a mock that lets the test pass without the tenant ever being
 * established — which is exactly the defect the scope exists to fix. So the real scope
 * runs, with the transaction template injected: the work executes without opening a
 * connection, and the set_config still happens.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class InvitationServiceTest {

    private static final String PASSWORD = "a-long-enough-password";

    private static final UUID CLIENT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final String BRANCH = "BRANCH-001";

    @Mock
    private JdbcTemplate authJdbcTemplate;

    @Mock
    private BranchAvailability branchAvailability;

    @Mock
    private StaffEmailUniquenessService emailUniqueness;

    private PasswordService passwordService;

    private InvitationService service;

    @BeforeEach
    void setUp() {
        AuthProperties properties = new AuthProperties();
        properties.setInvitationTtl(java.time.Duration.ofDays(7));

        passwordService = new PasswordService(properties);

        service = new InvitationService(authJdbcTemplate, passwordService, properties,
                scope(), branchAvailability, emailUniqueness);
    }

    /**
     * The real scope, with the database and only the database replaced.
     */
    private AuthTenantScope scope() {
        return new AuthTenantScope(authJdbcTemplate, gatewayProperties(),
                new org.springframework.transaction.support.TransactionOperations() {
                    @Override
                    public <T> T execute(
                            org.springframework.transaction.support.TransactionCallback<T> callback) {
                        return callback.doInTransaction(null);
                    }
                });
    }

    /**
     * The gateway properties the scope needs for its environment label.
     */
    private com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        com.ekyc.api.gateway.GatewayProperties gatewayProperties =
                new com.ekyc.api.gateway.GatewayProperties();
        gatewayProperties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return gatewayProperties;
    }

    /**
     * An invitation, as the lookup would return it.
     *
     * @param role       the role it names
     * @param branchCode the branch it names, or null
     */
    private UserInvitation invitation(UserRole role, String branchCode) {
        Instant now = Instant.now();
        return new UserInvitation(
                UUID.fromString("33333333-3333-3333-3333-333333333333"),
                CLIENT_ID,
                "maker@example.com",
                role.code(),
                null,
                "a-hash",
                now.plusSeconds(3600),
                null,
                now,
                branchCode);
    }

    /**
     * Makes the invitation lookup return one invitation.
     */
    private void givenInvitation(UserInvitation invitation) {
        when(authJdbcTemplate.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class),
                any(Object.class)))
                .thenReturn(List.of(invitation));
    }

    /**
     * Makes the invitation's consumption SUCCEED.
     *
     * <p><strong>THE MOCK RETURNS ZERO BY DEFAULT, AND ZERO MEANS "ALREADY CONSUMED".</strong>
     * The acceptance path consumes the invitation with
     * {@code UPDATE ... WHERE id = ? AND accepted_at IS NULL} and treats a zero row count as
     * a concurrent acceptance. A mock that returned zero for every write would therefore
     * refuse every acceptance — and the test would be measuring the mock, not the service.
     *
     * <p><strong>THE STUB IS ON THE CONSUMPTION STATEMENT ALONE.</strong> The other writes
     * — the user, the role and the assignment — do not read a row count, so their return
     * value does not matter, and a blanket stub would hide a second consumption.
     */
    private void givenConsumableInvitation() {
        when(authJdbcTemplate.update(
                org.mockito.ArgumentMatchers.contains("UPDATE auth.user_invitations"),
                any(Object[].class)))
                .thenReturn(1);
    }

    /**
     * Makes the branch lookup say the branch is open.
     */
    private void givenOpenBranch() {
        when(branchAvailability.isOpenBranch(any(), anyString())).thenReturn(true);
    }

    /**
     * The SQL of every write the service made, in order.
     */
    private List<String> writtenSql() {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(authJdbcTemplate, org.mockito.Mockito.atLeast(0))
                .update(sql.capture(), any(Object[].class));
        return sql.getAllValues();
    }

    // -------------------------------------------------------------------------
    //  The acceptance writes the assignment
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a MAKER's acceptance writes the branch assignment")
    void aMakersAcceptanceWritesTheBranchAssignment() {
        givenInvitation(invitation(UserRole.MAKER, BRANCH));
        givenOpenBranch();
        givenConsumableInvitation();

        service.acceptInvitation(
                new AuthRequests.AcceptInvite("a-token", PASSWORD));

        // THE ASSIGNMENT IS WRITTEN. This is the whole task: the branch the admin chose
        // becomes the branch the maker works at.
        //
        // FOUR WRITES HAPPEN AT AN ACCEPTANCE — the invitation's consumption, the user,
        // the role and the assignment — so the verification is "at least once" over the
        // captured statements, not "exactly once" over the mock.
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> arguments = ArgumentCaptor.forClass(Object[].class);
        verify(authJdbcTemplate, org.mockito.Mockito.atLeast(1))
                .update(sql.capture(), arguments.capture());

        assertThat(sql.getAllValues())
                .as("the acceptance must write auth.user_branches")
                .anyMatch(statement -> statement.contains("INSERT INTO auth.user_branches"));

        // AND IT CARRIES THE BRANCH. The assignment names the branch the invitation
        // named — not some other one, and not none.
        boolean carriesTheBranch = false;
        for (Object[] row : arguments.getAllValues()) {
            for (Object value : row) {
                if (BRANCH.equals(value)) {
                    carriesTheBranch = true;
                }
            }
        }
        assertThat(carriesTheBranch)
                .as("the assignment must carry the branch the invitation named")
                .isTrue();
    }

    @Test
    @DisplayName("BREAK: a CHECKER's acceptance writes the branch assignment")
    void aCheckersAcceptanceWritesTheBranchAssignment() {
        givenInvitation(invitation(UserRole.CHECKER, BRANCH));
        givenOpenBranch();
        givenConsumableInvitation();

        service.acceptInvitation(
                new AuthRequests.AcceptInvite("a-token", PASSWORD));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(authJdbcTemplate, org.mockito.Mockito.atLeast(1))
                .update(sql.capture(), any(Object[].class));

        assertThat(sql.getAllValues())
                .anyMatch(statement -> statement.contains("INSERT INTO auth.user_branches"));
    }

    @Test
    @DisplayName("BREAK: a TENANT_ADMIN's acceptance writes NO branch assignment")
    void aTenantAdminsAcceptanceWritesNoBranchAssignment() {
        givenInvitation(invitation(UserRole.TENANT_ADMIN, null));
        givenOpenBranch();
        givenConsumableInvitation();

        service.acceptInvitation(
                new AuthRequests.AcceptInvite("a-token", PASSWORD));

        // NO ASSIGNMENT ROW. The administrator administers every branch; an assignment
        // row would say "this person works at Dhaka" when they work at all eight.
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(authJdbcTemplate, org.mockito.Mockito.atLeast(1))
                .update(sql.capture(), any(Object[].class));

        assertThat(sql.getAllValues())
                .as("an administrator must not be assigned to a branch")
                .noneMatch(statement -> statement.contains("INSERT INTO auth.user_branches"));
    }

    // -------------------------------------------------------------------------
    //  The acceptance-time branch check
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: an invitation whose branch has CLOSED is refused at acceptance")
    void anInvitationWhoseBranchHasClosedIsRefusedAtAcceptance() {
        givenInvitation(invitation(UserRole.MAKER, BRANCH));

        // THE BRANCH CLOSED AFTER THE INVITATION WAS SENT.
        when(branchAvailability.isOpenBranch(CLIENT_ID, BRANCH)).thenReturn(false);

        assertThatThrownBy(() -> service.acceptInvitation(
                new AuthRequests.AcceptInvite("a-token", PASSWORD)))
                .isInstanceOf(AuthExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(((AuthExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(InvitationService.BRANCH_NOT_OPEN_CODE));

        // AND NOTHING WAS WRITTEN. A refused acceptance must not leave a user behind.
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(authJdbcTemplate, org.mockito.Mockito.never())
                .update(sql.capture(), any(Object[].class));
    }

    @Test
    @DisplayName("BREAK: an ADMINISTRATOR's acceptance does NOT consult the branch")
    void anAdministratorsAcceptanceDoesNotConsultTheBranch() {
        givenInvitation(invitation(UserRole.TENANT_ADMIN, null));
        givenOpenBranch();
        givenConsumableInvitation();

        service.acceptInvitation(
                new AuthRequests.AcceptInvite("a-token", PASSWORD));

        // THE BRANCH IS NEVER ASKED ABOUT, because there is no branch to ask about.
        verify(branchAvailability, never()).isOpenBranch(any(), anyString());
    }

    // -------------------------------------------------------------------------
    //  The invitation carries the branch
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the invitation INSERT carries the branch")
    void theInvitationInsertCarriesTheBranch() {
        givenOpenBranch();

        service.invite(CLIENT_ID, "maker@example.com", UserRole.MAKER, null, BRANCH);

        ArgumentCaptor<Object[]> arguments = ArgumentCaptor.forClass(Object[].class);
        verify(authJdbcTemplate).update(anyString(), arguments.capture());

        assertThat(arguments.getValue())
                .as("the invitation must carry the branch")
                .contains(BRANCH);
    }

    @Test
    @DisplayName("BREAK: a RE-INVITE CHANGES the branch")
    void aReInviteChangesTheBranch() {
        givenOpenBranch();

        service.invite(CLIENT_ID, "maker@example.com", UserRole.MAKER, null, BRANCH);

        // THE ON CONFLICT DO UPDATE LIST MUST CARRY THE BRANCH.
        //
        // The invitation table is UNIQUE (client_id, email) and the upsert RESETS the
        // invitation — a re-invite reopens it. If the branch were left out of the update
        // list, a re-invite that MOVED somebody to another branch would keep the OLD
        // branch, and the maker would work at the place they were hired at the first time.
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(authJdbcTemplate).update(sql.capture(), any(Object[].class));

        assertThat(sql.getValue())
                .as("the upsert must update the branch, or a re-invite keeps the old one")
                .contains("branch_code = EXCLUDED.branch_code");
    }

    // -------------------------------------------------------------------------
    //  The role decides whether a branch is allowed
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a MAKER with NO branch is refused")
    void aMakerWithNoBranchIsRefused() {
        assertThatThrownBy(() -> service.invite(
                CLIENT_ID, "maker@example.com", UserRole.MAKER, null, null))
                .isInstanceOf(AuthExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(((AuthExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(InvitationService.BRANCH_REQUIRED_CODE));

        // AND NOTHING WAS WRITTEN.
        verify(authJdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @DisplayName("BREAK: a MAKER with a BLANK branch is refused")
    void aMakerWithABlankBranchIsRefused() {
        // A BLANK STRING IS NOT "NO BRANCH". It is a branch code that names nothing, and
        // a branch whose code is the empty string could never be found again.
        assertThatThrownBy(() -> service.invite(
                CLIENT_ID, "maker@example.com", UserRole.MAKER, null, "   "))
                .isInstanceOf(AuthExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(((AuthExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(InvitationService.BRANCH_REQUIRED_CODE));
    }

    @Test
    @DisplayName("BREAK: a MAKER with a branch that is NOT OPEN is refused")
    void aMakerWithABranchThatIsNotOpenIsRefused() {
        when(branchAvailability.isOpenBranch(CLIENT_ID, BRANCH)).thenReturn(false);

        assertThatThrownBy(() -> service.invite(
                CLIENT_ID, "maker@example.com", UserRole.MAKER, null, BRANCH))
                .isInstanceOf(AuthExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(((AuthExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(InvitationService.BRANCH_NOT_OPEN_CODE));

        verify(authJdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @DisplayName("BREAK: a TENANT_ADMIN WITH a branch is refused")
    void aTenantAdminWithABranchIsRefused() {
        givenOpenBranch();

        assertThatThrownBy(() -> service.invite(
                CLIENT_ID, "admin@example.com", UserRole.TENANT_ADMIN, null, BRANCH))
                .isInstanceOf(AuthExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(((AuthExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(InvitationService.BRANCH_NOT_ALLOWED_CODE));

        verify(authJdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @DisplayName("BREAK: a TENANT_ADMIN with NO branch is allowed")
    void aTenantAdminWithNoBranchIsAllowed() {
        givenOpenBranch();

        service.invite(CLIENT_ID, "admin@example.com", UserRole.TENANT_ADMIN, null, null);

        verify(authJdbcTemplate).update(anyString(), any(Object[].class));
    }

    @Test
    @DisplayName("BREAK: the branch is not consulted for an administrator")
    void theBranchIsNotConsultedForAnAdministrator() {
        givenOpenBranch();

        service.invite(CLIENT_ID, "admin@example.com", UserRole.TENANT_ADMIN, null, null);

        verify(branchAvailability, never()).isOpenBranch(any(), anyString());
    }

    // -------------------------------------------------------------------------
    //  The bulk path
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the bulk INSERT carries each row's own branch")
    void theBulkInsertCarriesEachRowsOwnBranch() {
        givenOpenBranch();

        service.inviteBulk(CLIENT_ID, List.of(
                new InvitationService.BulkInvitationRequest(
                        "one@example.com", UserRole.MAKER, "BRANCH-001"),
                new InvitationService.BulkInvitationRequest(
                        "two@example.com", UserRole.MAKER, "BRANCH-002")),
                null);

        ArgumentCaptor<Object[]> arguments = ArgumentCaptor.forClass(Object[].class);
        verify(authJdbcTemplate, org.mockito.Mockito.times(2))
                .update(anyString(), arguments.capture());

        // BOTH BRANCHES ARE CARRIED, EACH ON ITS OWN ROW. A department is not hired at
        // one place.
        List<Object[]> rows = arguments.getAllValues();
        assertThat(rows.get(0)).contains("BRANCH-001");
        assertThat(rows.get(1)).contains("BRANCH-002");
    }
}
