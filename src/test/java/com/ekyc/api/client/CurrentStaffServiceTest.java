package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.ekyc.api.auth.AuthTenantScope;
import com.ekyc.api.auth.StaffBranchResolver;
import com.ekyc.api.client.model.Branch;
import java.time.Instant;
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
 * Who the signed-in staff member is.
 *
 * <p><strong>WHAT IS BEING PROVEN HERE.</strong>
 *
 * <ol>
 *   <li><strong>THE ROLE LABEL COMES FROM THE ROLE CODE.</strong> The console must not
 *       invent a name for a role it was handed — a client-side copy of the list would be
 *       right until a role was added, and then the header and the menu would disagree.</li>
 *   <li><strong>A PLATFORM ADMINISTRATOR IS AT NO BANK.</strong> They work for every bank,
 *       so there is no one name to give. The rule is held HERE, where the answer is
 *       produced, rather than only in the console.</li>
 *   <li><strong>AND A MAKER'S BRANCH IS ASSEMBLED FROM BOTH SCHEMAS.</strong> The
 *       assignment lives in {@code auth}, the branch's details in {@code client}, and the
 *       two cannot read each other.</li>
 *   <li><strong>AND A BRANCH THE BANK NO LONGER HAS STILL COMES BACK — WITH ITS CODE.</strong>
 *       The code is what the person's cases carry; a header showing no branch at all
 *       would be a lie.</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CurrentStaffServiceTest {

    private static final UUID TENANT = UUID.fromString("55555555-5555-5555-5555-555555555555");

    private static final UUID USER = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Mock
    private JdbcTemplate authJdbcTemplate;

    @Mock
    private AuthTenantScope authTenantScope;

    @Mock
    private StaffBranchResolver branchResolver;

    @Mock
    private BranchRepository branchRepository;

    @Mock
    private ClientTenantScope clientTenantScope;

    @Mock
    private TenantInfoService tenantInfoService;

    private CurrentStaffService service;

    @BeforeEach
    void setUp() {
        service = new CurrentStaffService(
                authJdbcTemplate,
                authTenantScope,
                branchResolver,
                branchRepository,
                clientTenantScope,
                tenantInfoService);

        // THE SCOPES RUN THEIR WORK. The point of these tests is the SERVICE's rules, and
        // the scope is the tenant's business — so the scope is stubbed to do what it does
        // in production, which is to run the work and hand back its result.
        when(authTenantScope.inScope(any(), any())).thenAnswer(call -> {
            java.util.function.Supplier<?> work = call.getArgument(1);
            @SuppressWarnings("unchecked")
            Object result = work.get();
            return result;
        });
        when(clientTenantScope.inScope(any(), any())).thenAnswer(call -> {
            java.util.function.Supplier<?> work = call.getArgument(1);
            @SuppressWarnings("unchecked")
            Object result = work.get();
            return result;
        });
    }

    /**
     * Makes the staff member's own row answer with an address.
     */
    private void theUserIs(String email) {
        when(authJdbcTemplate.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class),
                any(), any()))
                .thenReturn(List.of(email));
    }

    /**
     * Makes the bank answer with a name.
     */
    private void theBankIs(String name) {
        when(tenantInfoService.findOwnTenant(TENANT))
                .thenReturn(Optional.of(new TenantInfoService.TenantInfo(TENANT, name, "ACTIVE")));
    }

    /**
     * Makes the assignment answer with a branch code.
     */
    private void theAssignmentIs(String code) {
        when(branchResolver.assignedBranch(TENANT, USER)).thenReturn(Optional.ofNullable(code));
    }

    /**
     * Makes the bank answer with a branch.
     */
    private void theBranchIs(String code, String name, boolean active) {
        when(branchRepository.findByCode(eq(TENANT), eq(code)))
                .thenReturn(Optional.of(new Branch(
                        code,
                        name,
                        name,
                        "Dhaka",
                        "30",
                        "Ramna",
                        "30-1",
                        null,
                        active ? Branch.STATUS_ACTIVE : Branch.STATUS_INACTIVE,
                        Instant.parse("2026-12-01T10:00:00Z"),
                        Instant.parse("2026-12-01T10:00:00Z"))));
    }

    // -------------------------------------------------------------------------
    //  The role
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the role label comes from the role code")
    void theRoleLabelComesFromTheRoleCode() {
        theUserIs("maker@bank.test");
        theBankIs("Demo Bank");
        theAssignmentIs(null);

        CurrentStaffMember member = service.describe(TENANT, USER, List.of("MAKER"));

        // THE SERVER'S WORD, NOT THE CLIENT'S. The console's navigation names the role the
        // same way, so the header and the menu say the same thing.
        assertThat(member.roleLabels()).containsExactly("Maker");
        assertThat(member.roles()).containsExactly("MAKER");
    }

    @Test
    @DisplayName("a role this build does not know is still named, by its code")
    void aRoleThisBuildDoesNotKnowIsStillNamedByItsCode() {
        theUserIs("someone@bank.test");
        theBankIs("Demo Bank");
        theAssignmentIs(null);

        CurrentStaffMember member = service.describe(TENANT, USER, List.of("SOMETHING_NEW"));

        // THE BREAK: an exception. A role added on the server would then crash the
        // header, and the console would break for a person who did nothing wrong.
        assertThat(member.roleLabels()).containsExactly("SOMETHING_NEW");
    }

    // -------------------------------------------------------------------------
    //  The platform administrator
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a platform administrator is at NO bank")
    void aPlatformAdministratorIsAtNoBank() {
        theUserIs("platform@ekyc.local");
        theBankIs("The Platform's Own Tenant Row");
        theAssignmentIs("MAIN");

        CurrentStaffMember member =
                service.describe(TENANT, USER, List.of("PLATFORM_ADMIN"));

        // THE BREAK: the tenant's name being handed to a platform administrator. They
        // work for EVERY bank, so there is no one name to give — and a name painted
        // across their console would read as though it were a bank they run.
        assertThat(member.tenantName()).isNull();
        assertThat(member.tenantId()).isNull();
        // AND NO BRANCH. They work at no branch of no bank.
        assertThat(member.branch()).isNull();
        // BUT THE ROLE IS STILL THERE. It is the one fact the header can give them.
        assertThat(member.roleLabels()).containsExactly("Platform Admin");
    }

    // -------------------------------------------------------------------------
    //  The branch
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a maker's branch carries its name, its code, its district and its thana")
    void aMakersBranchCarriesItsNameItsCodeItsDistrictAndItsThana() {
        theUserIs("maker@bank.test");
        theBankIs("Demo Bank");
        theAssignmentIs("BR002");
        theBranchIs("BR002", "Rangpur Sadar Branch", true);

        CurrentStaffMember member = service.describe(TENANT, USER, List.of("MAKER"));

        assertThat(member.branch()).isNotNull();
        assertThat(member.branch().code()).isEqualTo("BR002");
        assertThat(member.branch().name()).isEqualTo("Rangpur Sadar Branch");
        assertThat(member.branch().districtName()).isEqualTo("Dhaka");
        assertThat(member.branch().thanaName()).isEqualTo("Ramna");
        assertThat(member.branch().active()).isTrue();
    }

    @Test
    @DisplayName("a CHECKER's branch is read exactly as a maker's is")
    void aCheckersBranchIsReadExactlyAsAMakersIs() {
        theUserIs("checker@bank.test");
        theBankIs("Demo Bank");
        theAssignmentIs("BR002");
        theBranchIs("BR002", "Rangpur Sadar Branch", true);

        CurrentStaffMember member = service.describe(TENANT, USER, List.of("CHECKER"));

        // A CHECKER IS NOT A SECOND KIND OF STAFF MEMBER as far as the header is
        // concerned: the same assignment, the same branch, the same facts. Only the
        // role label differs — and if the two were read differently, one of them would
        // be wrong, and it would not be visible until a checker logged in.
        assertThat(member.roleLabels()).containsExactly("Checker");
        assertThat(member.branch()).isNotNull();
        assertThat(member.branch().code()).isEqualTo("BR002");
        assertThat(member.branch().name()).isEqualTo("Rangpur Sadar Branch");
        assertThat(member.branch().districtName()).isEqualTo("Dhaka");
        assertThat(member.branch().thanaName()).isEqualTo("Ramna");
        assertThat(member.branch().active()).isTrue();
        assertThat(member.tenantName()).isEqualTo("Demo Bank");
    }

    @Test
    @DisplayName("a maker with NO branch has none, and that is not an error")
    void aMakerWithNoBranchHasNoneAndThatIsNotAnError() {
        theUserIs("maker@bank.test");
        theBankIs("Demo Bank");
        theAssignmentIs(null);

        CurrentStaffMember member = service.describe(TENANT, USER, List.of("MAKER"));

        // THE BREAK: an exception. A maker who has not been assigned to a branch yet is a
        // REAL state — the platform allows it, and the bank administrator can assign one
        // later. The console says "No branch assigned" rather than showing a broken page.
        assertThat(member.branch()).isNull();
        // AND THE BANK AND THE ROLE ARE STILL THERE.
        assertThat(member.tenantName()).isEqualTo("Demo Bank");
        assertThat(member.roleLabels()).containsExactly("Maker");
    }

    @Test
    @DisplayName("a CLOSED branch is still returned, and says it is closed")
    void aClosedBranchIsStillReturnedAndSaysItIsClosed() {
        theUserIs("maker@bank.test");
        theBankIs("Demo Bank");
        theAssignmentIs("BR002");
        theBranchIs("BR002", "Rangpur Sadar Branch", false);

        CurrentStaffMember member = service.describe(TENANT, USER, List.of("MAKER"));

        // THE BREAK: the branch being hidden. The maker still works at that branch — the
        // cases carry its code — so telling them they are at no branch would be a lie.
        assertThat(member.branch()).isNotNull();
        assertThat(member.branch().code()).isEqualTo("BR002");
        assertThat(member.branch().active()).isFalse();
    }

    @Test
    @DisplayName("a branch the bank has DELETED still comes back, with its code and no name")
    void aBranchTheBankHasDeletedStillComesBackWithItsCodeAndNoName() {
        theUserIs("maker@bank.test");
        theBankIs("Demo Bank");
        theAssignmentIs("BR002");
        when(branchRepository.findByCode(TENANT, "BR002")).thenReturn(Optional.empty());

        CurrentStaffMember member = service.describe(TENANT, USER, List.of("MAKER"));

        // THE BREAK: the whole branch being dropped. The assignment still says "BR002",
        // and the code is what the person's cases carry — so the code is the honest
        // answer, and the console shows the code alone.
        assertThat(member.branch()).isNotNull();
        assertThat(member.branch().code()).isEqualTo("BR002");
        assertThat(member.branch().name()).isNull();
        assertThat(member.branch().active()).isFalse();
    }

    @Test
    @DisplayName("the bank name is the CALLER's own bank")
    void theBankNameIsTheCallersOwnBank() {
        theUserIs("maker@bank.test");
        theBankIs("Demo Bank");
        theAssignmentIs(null);

        CurrentStaffMember member = service.describe(TENANT, USER, List.of("MAKER"));

        // THE TENANT IS NEVER A PARAMETER — it comes from the identity — and the name is
        // read inside that tenant's own scope. So the answer can only ever be the
        // caller's own bank.
        assertThat(member.tenantId()).isEqualTo(TENANT);
        assertThat(member.tenantName()).isEqualTo("Demo Bank");
    }

    @Test
    @DisplayName("the address is the staff member's own")
    void theAddressIsTheStaffMembersOwn() {
        theUserIs("maker@bank.test");
        theBankIs("Demo Bank");
        theAssignmentIs(null);

        CurrentStaffMember member = service.describe(TENANT, USER, List.of("MAKER"));

        assertThat(member.email()).isEqualTo("maker@bank.test");
        assertThat(member.userId()).isEqualTo(USER);
    }
}
