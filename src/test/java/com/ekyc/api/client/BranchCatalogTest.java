package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ekyc.api.client.model.Branch;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The branch step's configuration — the mode and the list the customer's page is rendered
 * from.
 *
 * <p><strong>THE DEFECT THIS GUARDS.</strong> A tenant whose published configuration named
 * no branch mode was rendered with an EMPTY branch-step configuration. The client read no
 * mode, fell back to "the bank assigns the branch", showed the customer "Your branch has
 * already been assigned" and NO branch list, and submitted an empty branch id — which the
 * server refused with "branchId — is required". The customer was stuck on a step they
 * could neither complete nor see.
 *
 * <p><strong>EVERY TEST HERE NAMES THE BREAK IT GUARDS.</strong> A test that passes with
 * the mechanism it claims to prove deleted is not testing that mechanism, and the breaks
 * are written into the test names so that a reader can see what was removed to make each
 * one fail.
 */
class BranchCatalogTest {

    private static final UUID CLIENT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private BranchRepository repository;

    private BranchCatalog catalog;

    @BeforeEach
    void setUp() {
        repository = mock(BranchRepository.class);

        // THE SCOPE IS STUBBED, NOT REAL. The scope's own job is to open a transaction and
        // apply the tenant setting — and both are this class's concern, not the catalog's.
        // The catalog is being tested for WHAT it puts in the configuration.
        ClientTenantScope tenantScope = mock(ClientTenantScope.class);
        when(tenantScope.inScope(any(), any())).thenAnswer(invocation ->
                ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());

        catalog = new BranchCatalog(repository, tenantScope);
    }

    /**
     * Makes the tenant's open branches be the ones given.
     *
     * @param branches the branches
     */
    private void theTenantHasBranches(Branch... branches) {
        when(repository.findActive(CLIENT_ID)).thenReturn(List.of(branches));
    }

    /**
     * A branch.
     */
    private static Branch branch(String code, String name, String district) {
        Instant now = Instant.parse("2026-12-14T00:00:00Z");
        return new Branch(code, name, null, district, null, null, null, null,
                Branch.STATUS_ACTIVE, now, now);
    }

    // ---------------------------------------------------------------------
    //  THE MODE
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the mode the customer is given")
    class TheMode {

        @Test
        @DisplayName("BREAK: a tenant that named no mode is given CUSTOMER_SELECT")
        void aTenantThatNamedNoModeIsGivenCustomerSelect() {
            theTenantHasBranches(branch("BR-001", "ঢাকা", "ঢাকা"));

            Map<String, Object> config = catalog.branchStepConfig(CLIENT_ID, null);

            // THE TENANT SAID NOTHING, SO THE CUSTOMER CHOOSES.
            //
            // This is the default that was wrong before: it was BANK_FIXED, which hid the
            // picker and submitted an empty branch id.
            assertThat(config.get(BranchCatalog.MODE_KEY)).isEqualTo("CUSTOMER_SELECT");
        }

        @Test
        @DisplayName("BREAK: a tenant that named no mode AND has no branches is still CUSTOMER_SELECT")
        void aTenantWithNoBranchesAndNoModeIsStillCustomerSelect() {
            theTenantHasBranches();

            Map<String, Object> config = catalog.branchStepConfig(CLIENT_ID, Map.of());

            // THE MODE IS ABOUT THE BANK'S POLICY, NOT ABOUT ITS BRANCH COUNT.
            //
            // A bank with no branches today may open one tomorrow, and the mode is the
            // bank's standing policy. Deciding it from the branch count would make the
            // mode change under the customer as the bank's branch list changes.
            assertThat(config.get(BranchCatalog.MODE_KEY)).isEqualTo("CUSTOMER_SELECT");
        }

        @Test
        @DisplayName("BREAK: a tenant that published BANK_FIXED keeps it")
        void aTenantThatPublishedBankFixedKeepsIt() {
            theTenantHasBranches(branch("BR-001", "ঢাকা", "ঢাকা"));

            Map<String, Object> config = catalog.branchStepConfig(CLIENT_ID,
                    Map.of(BranchCatalog.MODE_KEY, "BANK_FIXED"));

            // THE BANK'S OWN DECISION IS OBeyed — the server sends the branch list for
            // every mode, so the presence of a list must NOT override what the bank said.
            assertThat(config.get(BranchCatalog.MODE_KEY)).isEqualTo("BANK_FIXED");
        }

        @Test
        @DisplayName("BREAK: a tenant that published FIXED keeps it")
        void aTenantThatPublishedFixedKeepsIt() {
            theTenantHasBranches(branch("BR-001", "ঢাকা", "ঢাকা"));

            Map<String, Object> config = catalog.branchStepConfig(CLIENT_ID,
                    Map.of(BranchCatalog.MODE_KEY, "FIXED"));

            assertThat(String.valueOf(config.get(BranchCatalog.MODE_KEY)))
                    .isIn("FIXED", "BANK_FIXED");
        }

        @Test
        @DisplayName("BREAK: a tenant's published mode is KEPT, not overwritten by the default")
        void aTenantsPublishedModeIsKept() {
            theTenantHasBranches(branch("BR-001", "ঢাকা", "ঢাকা"));

            Map<String, Object> config = catalog.branchStepConfig(CLIENT_ID,
                    Map.of(BranchCatalog.MODE_KEY, "CUSTOMER_SELECT_WITHIN_SHORTLIST"));

            assertThat(config.get(BranchCatalog.MODE_KEY))
                    .isEqualTo("CUSTOMER_SELECT_WITHIN_SHORTLIST");
        }
    }

    // ---------------------------------------------------------------------
    //  THE BRANCH LIST
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the branch list")
    class TheBranchList {

        @Test
        @DisplayName("BREAK: the step is built even when the tenant published NO branch step")
        void theStepIsBuiltEvenWithoutAPublishedBranchStep() {
            theTenantHasBranches(branch("BR-001", "ঢাকা", "ঢাকা"));

            Map<String, Object> config = catalog.branchStepConfig(CLIENT_ID, null);

            // THE STEP MUST EXIST, WITH A LIST IN IT.
            //
            // The engine used to skip the step entirely when the payload had no
            // BRANCH_DETAILS entry, which left the customer with a step that had no
            // options and could not be completed.
            assertThat(config).containsKey(BranchCatalog.BRANCHES_KEY);
            assertThat(config.get(BranchCatalog.BRANCHES_KEY)).asInstanceOf(
                    org.assertj.core.api.InstanceOfAssertFactories.LIST).hasSize(1);
        }

        @Test
        @DisplayName("BREAK: the list holds the tenant's OPEN branches, with id and name")
        void theListHoldsTheOpenBranches() {
            theTenantHasBranches(
                    branch("BR-001", "ঢাকা বিভাগীয় শাখা", "ঢাকা"),
                    branch("BR-002", "চট্টগ্রাম বিভাগীয় শাখা", "চট্টগ্রাম"));

            Map<String, Object> config = catalog.branchStepConfig(CLIENT_ID, null);

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> branches =
                    (List<Map<String, Object>>) config.get(BranchCatalog.BRANCHES_KEY);

            assertThat(branches).hasSize(2);
            assertThat(branches.get(0)).containsEntry("id", "BR-001")
                    .containsEntry("name", "ঢাকা বিভাগীয় শাখা")
                    .containsEntry("district", "ঢাকা");
            assertThat(branches.get(1)).containsEntry("id", "BR-002");
        }

        @Test
        @DisplayName("BREAK: the tenant's OWN published keys survive alongside the list")
        void theTenantsOwnPublishedKeysSurvive() {
            theTenantHasBranches(branch("BR-001", "ঢাকা", "ঢাকা"));

            Map<String, Object> config = catalog.branchStepConfig(CLIENT_ID,
                    Map.of("shortlist", List.of("BR-001")));

            // THE SHORTLIST IS THE TENANT'S OWN CONFIGURATION AND MUST NOT BE DROPPED.
            //
            // The bank that published a shortlist would find its customers offered every
            // branch instead — the exact thing the shortlist was there to prevent.
            assertThat(config).containsKey("shortlist");
            assertThat(config.get("shortlist")).isEqualTo(List.of("BR-001"));
        }
    }

    // ---------------------------------------------------------------------
    //  WHICH MODES MEAN THE BANK ASSIGNS
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the modes that mean the bank assigns the branch")
    class BankAssignedModes {

        @Test
        @DisplayName("BREAK: BANK_FIXED, FIXED and AUTO_ASSIGN all mean the bank assigns")
        void allThreeSpellingsMeanTheBankAssigns() {
            // THE TWO VALUE SETS, AND WHY ALL THREE ARE ACCEPTED.
            //
            // The shared contracts name the mode BANK_FIXED; the API's own
            // client_settings column carries a CHECK constraint of
            // CUSTOMER_SELECT | AUTO_ASSIGN | FIXED. All three mean the same thing, and a
            // tenant whose spelling this platform does not know is a tenant whose
            // configuration would be misread.
            assertThat(BranchCatalog.isBankAssigned("BANK_FIXED")).isTrue();
            assertThat(BranchCatalog.isBankAssigned("FIXED")).isTrue();
            assertThat(BranchCatalog.isBankAssigned("AUTO_ASSIGN")).isTrue();
            assertThat(BranchCatalog.isBankAssigned("fixed")).isTrue();
            assertThat(BranchCatalog.isBankAssigned("  AUTO_ASSIGN  ")).isTrue();
        }

        @Test
        @DisplayName("BREAK: CUSTOMER_SELECT and the shortlist mode do NOT mean the bank assigns")
        void theCustomerChoosingModesDoNotMeanTheBankAssigns() {
            assertThat(BranchCatalog.isBankAssigned("CUSTOMER_SELECT")).isFalse();
            assertThat(BranchCatalog.isBankAssigned("CUSTOMER_SELECT_WITHIN_SHORTLIST")).isFalse();
            assertThat(BranchCatalog.isBankAssigned(null)).isFalse();
        }
    }
}
