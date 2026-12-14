package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.ekyc.api.auth.StaffBranchResolver;
import java.util.List;
import java.util.Map;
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

/**
 * The facts the sign-in hands back about the person who signed in.
 *
 * <p><strong>WHAT IS BEING PROVEN HERE.</strong>
 *
 * <ol>
 *   <li><strong>A PLATFORM ADMINISTRATOR IS AT NO BANK.</strong> They work for every bank,
 *       so there is no one name to give — and the rule is held HERE, where the answer is
 *       produced, rather than only in the console.</li>
 *   <li><strong>AND A MAKER'S ANSWER CARRIES THE BRANCH'S CODE AND NAME.</strong> The
 *       assignment names a code; the names turn that code into something a person
 *       reads.</li>
 *   <li><strong>AND A BRANCH WITH NO NAME IS NOT AN ERROR.</strong> A branch the bank has
 *       since deleted leaves the code with no name — and the code alone is truer than
 *       showing no branch at all.</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ClientLoginProfileTest {

    private static final UUID TENANT = UUID.fromString("55555555-5555-5555-5555-555555555555");

    private static final UUID USER = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Mock
    private StaffBranchResolver branchResolver;

    @Mock
    private BranchDisplayNames branchDisplayNames;

    @Mock
    private TenantInfoService tenantInfoService;

    private ClientLoginProfile profile;

    @BeforeEach
    void setUp() {
        profile = new ClientLoginProfile(branchResolver, branchDisplayNames, tenantInfoService);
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

    @Test
    @DisplayName("a maker's sign-in carries the bank, the branch code and the branch name")
    void aMakersSignInCarriesTheBankTheBranchCodeAndTheBranchName() {
        theBankIs("Demo Bank");
        theAssignmentIs("BR002");
        when(branchDisplayNames.namesOf(any(), any()))
                .thenReturn(Map.of("BR002", "Rangpur Sadar Branch"));

        var answer = profile.profileOf(TENANT, USER, List.of("MAKER"));

        assertThat(answer.bankName()).isEqualTo("Demo Bank");
        assertThat(answer.branchCode()).isEqualTo("BR002");
        assertThat(answer.branchName()).isEqualTo("Rangpur Sadar Branch");
    }

    @Test
    @DisplayName("a CHECKER's sign-in carries the bank, the branch code and the branch name")
    void aCheckersSignInCarriesTheBankTheBranchCodeAndTheBranchName() {
        theBankIs("Demo Bank");
        theAssignmentIs("BR002");
        when(branchDisplayNames.namesOf(any(), any()))
                .thenReturn(Map.of("BR002", "Rangpur Sadar Branch"));

        var answer = profile.profileOf(TENANT, USER, List.of("CHECKER"));

        // A CHECKER SIGNS IN EXACTLY AS A MAKER DOES. Only the role label differs, and it
        // is not part of this answer — so if the two were read differently, a checker
        // would land in the console without the branch their cases are filed under.
        assertThat(answer.bankName()).isEqualTo("Demo Bank");
        assertThat(answer.branchCode()).isEqualTo("BR002");
        assertThat(answer.branchName()).isEqualTo("Rangpur Sadar Branch");
    }

    @Test
    @DisplayName("a platform administrator's sign-in carries NO bank and NO branch")
    void aPlatformAdministratorsSignInCarriesNoBankAndNoBranch() {
        theBankIs("The Platform's Own Tenant Row");
        theAssignmentIs("MAIN");

        var answer = profile.profileOf(TENANT, USER, List.of("PLATFORM_ADMIN"));

        // THE BREAK: the tenant's name being handed to a platform administrator. They
        // work for EVERY bank — so the answer is no bank, and the console draws no name.
        assertThat(answer.bankName()).isNull();
        assertThat(answer.branchCode()).isNull();
        assertThat(answer.branchName()).isNull();
    }

    @Test
    @DisplayName("a maker with NO branch still gets the bank's name")
    void aMakerWithNoBranchStillGetsTheBanksName() {
        theBankIs("Demo Bank");
        theAssignmentIs(null);

        var answer = profile.profileOf(TENANT, USER, List.of("MAKER"));

        // THE BREAK: an exception. A maker who has not been assigned to a branch yet is a
        // REAL state — the bank administrator can assign one later, and the person must
        // still be able to sign in.
        assertThat(answer.bankName()).isEqualTo("Demo Bank");
        assertThat(answer.branchCode()).isNull();
    }

    @Test
    @DisplayName("a branch the bank has DELETED still comes back, with its code")
    void aBranchTheBankHasDeletedStillComesBackWithItsCode() {
        theBankIs("Demo Bank");
        theAssignmentIs("BR002");
        // THE NAME IS NOT THERE. The bank deleted the branch; the assignment still says
        // BR002, and the code is what the person's cases carry.
        when(branchDisplayNames.namesOf(any(), any())).thenReturn(Map.of());

        var answer = profile.profileOf(TENANT, USER, List.of("MAKER"));

        assertThat(answer.branchCode()).isEqualTo("BR002");
        assertThat(answer.branchName()).isNull();
    }

    @Test
    @DisplayName("a bank with no row of its own has no name, and that is not an error")
    void aBankWithNoRowOfItsOwnHasNoNameAndThatIsNotAnError() {
        when(tenantInfoService.findOwnTenant(TENANT)).thenReturn(Optional.empty());
        theAssignmentIs(null);

        var answer = profile.profileOf(TENANT, USER, List.of("MAKER"));

        assertThat(answer.bankName()).isNull();
        assertThat(answer.branchCode()).isNull();
    }
}
