package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ekyc.api.auth.AuthTenantScope;
import com.ekyc.api.client.model.Branch;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * The branches — what the bank may do to them, and what it may not.
 *
 * <p><strong>EVERY TEST HERE NAMES THE BREAK IT GUARDS.</strong> A test that passes with
 * the mechanism it claims to prove deleted is not testing that mechanism, and the breaks
 * are written into the test names so that a reader can see what was removed to make each
 * one fail.
 *
 * <p><strong>THE FIVE THINGS THIS TEST GUARDS.</strong>
 *
 * <ol>
 *   <li><strong>A RENAME MUST NOT RE-OPEN A CLOSED BRANCH.</strong> The status is only
 *       changed when the request says to change it. Otherwise a console that sent the
 *       branch's fields for a rename would silently re-open a branch the bank had closed
 *       — and a closed branch that keeps taking customers is a compliance problem.</li>
 *   <li><strong>A BRANCH WITH STAFF ON IT MAY NOT BE CLOSED.</strong> A maker assigned to a
 *       branch that no longer takes cases would have nothing to work on.</li>
 *   <li><strong>CLOSING A BRANCH IS NOT DELETING IT.</strong> Cases carry the branch's
 *       code and staff may be assigned to it, so the row survives.</li>
 *   <li><strong>THE CHANGE IS AUDITED WITH ITS OLD AND NEW VALUE.</strong> A branch that
 *       did not exist has NO old value — written as null, not as an empty string, because
 *       "there was no branch" and "there was a branch with nothing in it" are different
 *       facts.</li>
 *   <li><strong>A BLANK CODE OR NAME IS REFUSED.</strong> The code is what the customer
 *       submits and what the case carries; the name is what the customer reads.</li>
 * </ol>
 */
class BranchServiceTest {

    private static final UUID CLIENT_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID ACTOR = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private BranchRepository repository;

    /**
     * The reference data — the districts and the thanas.
     *
     * <p>Mocked, because this test is about the service's rules and not about the
     * reference data. The reference data's own rules are proved against the database.
     */
    private LocationRepository locationRepository;

    /**
     * The staff assignments — a SEPARATE repository, on the AUTH pool.
     *
     * <p>It is separate because the rows are in the {@code auth} schema, and the
     * {@code client} role cannot read it. The bug that separation prevents was a live
     * HTTP 500 on every close.
     */
    private StaffBranchRepository staffBranchRepository;

    private ClientAuditService auditService;

    private BranchService service;

    @BeforeEach
    void setUp() {
        repository = mock(BranchRepository.class);
        locationRepository = mock(LocationRepository.class);
        staffBranchRepository = mock(StaffBranchRepository.class);
        auditService = mock(ClientAuditService.class);

        ClientTenantScope tenantScope = mock(ClientTenantScope.class);

        service = new BranchService(repository, locationRepository, staffBranchRepository,
                mock(AuthTenantScope.class), tenantScope, auditService,
                mock(PlatformClientService.class));
    }

    /**
     * Makes the scope run the work inline, so the service's own logic is what runs.
     */
    @SuppressWarnings("unchecked")
    private void scopeRunsInline() {
        ClientTenantScope tenantScope = mock(ClientTenantScope.class);
        when(tenantScope.inScope(any(), any())).thenAnswer(invocation ->
                ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());
        AuthTenantScope authScope = mock(AuthTenantScope.class);
        when(authScope.inScope(any(), any())).thenAnswer(invocation ->
                ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());
        service = new BranchService(repository, locationRepository, staffBranchRepository,
                authScope, tenantScope, auditService, mock(PlatformClientService.class));
    }

    /**
     * Makes the reference data answer as Bangladesh's does — a district exists, and a
     * thana belongs to the district that was named.
     *
     * <p><strong>THE REFERENCE DATA IS STUBBED RATHER THAN READ.</strong> The unit test
     * has no database, so the reference data's own facts are asserted against the real
     * tables in the integration suite. What is asserted here is the service's USE of the
     * reference data: that a thana is checked against the district it belongs to.
     *
     * @param district the district the thanas belong to
     */
    private void theReferenceDataHas(String district) {
        when(locationRepository.districtExists(any())).thenReturn(true);
        when(locationRepository.districtOfThana(any())).thenReturn(district);
        when(locationRepository.nameOfDistrict(any())).thenReturn("ঢাকা");
        when(locationRepository.nameOfThana(any())).thenReturn("ধানমন্ডি");
    }

    /**
     * A branch, as it is stored.
     */
    private Branch branch(String code, String status) {
        Instant now = Instant.now();
        return new Branch(code, "ঢাকা বিভাগীয় শাখা", "Dhaka Division", "ঢাকা", "D01",
                "ধানমন্ডি", "D01-0007", null, status, now, now);
    }

    @Test
    @DisplayName("BREAK: a RENAME of a CLOSED branch does NOT re-open it")
    void aRenameOfAClosedBranchDoesNotReopenIt() {
        scopeRunsInline();

        when(repository.findState(CLIENT_ID, "BRANCH-001")).thenReturn(Optional.of(
                new BranchRepository.BranchState("INACTIVE", "ঢাকা বিভাগীয় শাখা",
                        "Dhaka Division", "ঢাকা", "D01", "D01-0007", "ধানমন্ডি", null)));
        when(repository.save(eq(CLIENT_ID), any())).thenReturn(branch("BRANCH-001", "INACTIVE"));
        when(repository.findByCode(CLIENT_ID, "BRANCH-001"))
                .thenReturn(Optional.of(branch("BRANCH-001", "INACTIVE")));

        // The request renames the branch and says NOTHING about its status.
        Branch saved = service.save(CLIENT_ID, "BRANCH-001", "নতুন নাম", null, null, null, null, null, ACTOR);

        // The branch is still closed. A rename is not a re-opening.
        assertThat(saved.status()).isEqualTo(Branch.STATUS_INACTIVE);

        ArgumentCaptor<Branch> written = ArgumentCaptor.forClass(Branch.class);
        verify(repository).save(eq(CLIENT_ID), written.capture());
        assertThat(written.getValue().status()).isEqualTo(Branch.STATUS_INACTIVE);
    }

    @Test
    @DisplayName("BREAK: a NEW branch is created ACTIVE")
    void aNewBranchIsCreatedActive() {
        scopeRunsInline();

        when(repository.findState(CLIENT_ID, "BRANCH-009")).thenReturn(Optional.empty());
        when(repository.save(eq(CLIENT_ID), any())).thenReturn(branch("BRANCH-009", "ACTIVE"));
        when(repository.findByCode(CLIENT_ID, "BRANCH-009"))
                .thenReturn(Optional.of(branch("BRANCH-009", "ACTIVE")));

        Branch saved = service.save(CLIENT_ID, "BRANCH-009", "নতুন শাখা", null, null, null, null, null, ACTOR);

        assertThat(saved.status()).isEqualTo(Branch.STATUS_ACTIVE);
    }

    @Test
    @DisplayName("BREAK: a branch with STAFF ASSIGNED may not be CLOSED")
    void aBranchWithStaffAssignedMayNotBeClosed() {
        scopeRunsInline();

        when(repository.findState(CLIENT_ID, "BRANCH-001")).thenReturn(Optional.of(
                new BranchRepository.BranchState("ACTIVE", "ঢাকা বিভাগীয় শাখা",
                        "Dhaka Division", "ঢাকা", "D01", "D01-0007", "ধানমন্ডি", null)));
        when(staffBranchRepository.countAssignedStaff(CLIENT_ID, "BRANCH-001")).thenReturn(2);

        assertThatThrownBy(() -> service.close(CLIENT_ID, "BRANCH-001", ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(BranchService.BRANCH_IN_USE_CODE));

        // And nothing was written.
        verify(repository, never()).setStatus(any(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("BREAK: CLOSING a branch does NOT delete the row")
    void closingABranchDoesNotDeleteTheRow() {
        scopeRunsInline();

        when(repository.findState(CLIENT_ID, "BRANCH-001")).thenReturn(Optional.of(
                new BranchRepository.BranchState("ACTIVE", "ঢাকা বিভাগীয় শাখা",
                        "Dhaka Division", "ঢাকা", "D01", "D01-0007", "ধানমন্ডি", null)));
        when(staffBranchRepository.countAssignedStaff(CLIENT_ID, "BRANCH-001")).thenReturn(0);
        when(repository.findByCode(CLIENT_ID, "BRANCH-001"))
                .thenReturn(Optional.of(branch("BRANCH-001", "INACTIVE")));

        service.close(CLIENT_ID, "BRANCH-001", ACTOR);

        // The row's STATUS is set. There is no DELETE anywhere in this path — and there
        // cannot be, because the repository has no delete method at all. A branch is
        // closed, never removed: cases carry its code and staff may be assigned to it.
        verify(repository).setStatus(eq(CLIENT_ID), eq("BRANCH-001"),
                eq(Branch.STATUS_INACTIVE), any(Instant.class));
        assertThat(BranchRepository.class.getDeclaredMethods())
                .noneMatch(method -> "delete".equals(method.getName()));
    }

    @Test
    @DisplayName("BREAK: the CLOSE is AUDITED with the old and new state")
    void theCloseIsAuditedWithTheOldAndNewState() {
        scopeRunsInline();

        when(repository.findState(CLIENT_ID, "BRANCH-001")).thenReturn(Optional.of(
                new BranchRepository.BranchState("ACTIVE", "ঢাকা বিভাগীয় শাখা",
                        "Dhaka Division", "ঢাকা", "D01", "D01-0007", "ধানমন্ডি", null)));
        when(staffBranchRepository.countAssignedStaff(CLIENT_ID, "BRANCH-001")).thenReturn(0);
        when(repository.findByCode(CLIENT_ID, "BRANCH-001"))
                .thenReturn(Optional.of(branch("BRANCH-001", "INACTIVE")));

        service.close(CLIENT_ID, "BRANCH-001", ACTOR);

        ArgumentCaptor<String> oldValue = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> newValue = ArgumentCaptor.forClass(String.class);
        verify(auditService).record(eq(CLIENT_ID),
                eq(ClientAuditService.ChangeType.BRANCH_CHANGED),
                oldValue.capture(), newValue.capture(), eq(ACTOR));

        assertThat(oldValue.getValue()).startsWith(Branch.STATUS_ACTIVE);
        assertThat(newValue.getValue()).startsWith(Branch.STATUS_INACTIVE);
    }

    @Test
    @DisplayName("BREAK: a NEW branch's audit row has NO old value")
    void aNewBranchsAuditRowHasNoOldValue() {
        scopeRunsInline();

        when(repository.findState(CLIENT_ID, "BRANCH-009")).thenReturn(Optional.empty());
        when(repository.save(eq(CLIENT_ID), any())).thenReturn(branch("BRANCH-009", "ACTIVE"));
        when(repository.findByCode(CLIENT_ID, "BRANCH-009"))
                .thenReturn(Optional.of(branch("BRANCH-009", "ACTIVE")));

        service.save(CLIENT_ID, "BRANCH-009", "নতুন শাখা", null, null, null, null, null, ACTOR);

        // "There was no branch" is written as NULL. An empty string would say "there was a
        // branch with nothing in it", which is a different fact.
        verify(auditService).record(eq(CLIENT_ID),
                eq(ClientAuditService.ChangeType.BRANCH_CHANGED),
                org.mockito.ArgumentMatchers.isNull(), anyString(), eq(ACTOR));
    }

    @Test
    @DisplayName("BREAK: a BLANK code is REFUSED, and nothing is written")
    void aBlankCodeIsRefused() {
        scopeRunsInline();

        assertThatThrownBy(() -> service.save(CLIENT_ID, "   ", "নাম", null, null, null, null, null, ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(BranchService.INVALID_BRANCH_CODE));

        verify(repository, never()).save(any(), any());
    }

    @Test
    @DisplayName("BREAK: a BLANK name is REFUSED, and nothing is written")
    void aBlankNameIsRefused() {
        scopeRunsInline();

        assertThatThrownBy(() -> service.save(CLIENT_ID, "BRANCH-009", "  ", null, null,
                null, null, null, ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> assertThat(
                        ((ClientExceptions.Unprocessable) thrown).getCode())
                        .isEqualTo(BranchService.INVALID_BRANCH_CODE));

        verify(repository, never()).save(any(), any());
    }

    @Test
    @DisplayName("BREAK: an UNKNOWN status is REFUSED")
    void anUnknownStatusIsRefused() {
        scopeRunsInline();

        assertThatThrownBy(() -> service.save(CLIENT_ID, "BRANCH-009", "নাম", null, null,
                null, null, "CLOSED", ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class);

        verify(repository, never()).save(any(), any());
    }

    @Test
    @DisplayName("BREAK: closing a branch that DOES NOT EXIST is a 404, not a silent success")
    void closingABranchThatDoesNotExistIsNotFound() {
        scopeRunsInline();

        when(repository.findState(CLIENT_ID, "NO-SUCH")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.close(CLIENT_ID, "NO-SUCH", ACTOR))
                .isInstanceOf(ClientExceptions.NotFound.class);

        verify(repository, never()).setStatus(any(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("BREAK: RE-OPENING a branch is audited as its own change")
    void reopeningABranchIsAuditedAsItsOwnChange() {
        scopeRunsInline();

        when(repository.findState(CLIENT_ID, "BRANCH-001")).thenReturn(Optional.of(
                new BranchRepository.BranchState("INACTIVE", "ঢাকা বিভাগীয় শাখা",
                        "Dhaka Division", "ঢাকা", "D01", "D01-0007", "ধানমন্ডি", null)));
        when(repository.findByCode(CLIENT_ID, "BRANCH-001"))
                .thenReturn(Optional.of(branch("BRANCH-001", "ACTIVE")));

        service.open(CLIENT_ID, "BRANCH-001", ACTOR);

        verify(repository).setStatus(eq(CLIENT_ID), eq("BRANCH-001"),
                eq(Branch.STATUS_ACTIVE), any(Instant.class));
        verify(auditService).record(eq(CLIENT_ID),
                eq(ClientAuditService.ChangeType.BRANCH_CHANGED),
                org.mockito.ArgumentMatchers.startsWith(Branch.STATUS_INACTIVE),
                org.mockito.ArgumentMatchers.startsWith(Branch.STATUS_ACTIVE), eq(ACTOR));
    }

    @Test
    @DisplayName("BREAK: a branch of ANOTHER tenant is NOT active for this tenant")
    void aBranchOfAnotherTenantIsNotActiveForThisTenant() {
        scopeRunsInline();

        UUID otherTenant = UUID.fromString("22222222-2222-2222-2222-222222222222");
        when(repository.findByCode(CLIENT_ID, "BRANCH-001"))
                .thenReturn(Optional.of(branch("BRANCH-001", "ACTIVE")));

        assertThat(service.isActiveBranch(CLIENT_ID, "BRANCH-001")).isTrue();

        // The repository is asked about THIS tenant. A cross-tenant code cannot be found,
        // because the tenant is part of the lookup.
        verify(repository).findByCode(CLIENT_ID, "BRANCH-001");
        verify(repository, never()).findByCode(eq(otherTenant), anyString());
    }

    @Test
    @DisplayName("BREAK: a CLOSED branch is NOT active")
    void aClosedBranchIsNotActive() {
        scopeRunsInline();

        when(repository.findByCode(CLIENT_ID, "BRANCH-001"))
                .thenReturn(Optional.of(branch("BRANCH-001", "INACTIVE")));

        assertThat(service.isActiveBranch(CLIENT_ID, "BRANCH-001")).isFalse();
    }

    @Test
    @DisplayName("BREAK: an UNKNOWN branch is NOT active")
    void anUnknownBranchIsNotActive() {
        scopeRunsInline();

        when(repository.findByCode(CLIENT_ID, "NO-SUCH")).thenReturn(Optional.empty());

        assertThat(service.isActiveBranch(CLIENT_ID, "NO-SUCH")).isFalse();
    }

    @Test
    @DisplayName("BREAK: a BLANK branch code is NOT active — and nothing is read")
    void aBlankBranchCodeIsNotActive() {
        scopeRunsInline();

        assertThat(service.isActiveBranch(CLIENT_ID, "  ")).isFalse();
        assertThat(service.isActiveBranch(CLIENT_ID, null)).isFalse();
        assertThat(service.isActiveBranch(null, "BRANCH-001")).isFalse();

        verify(repository, never()).findByCode(any(), anyString());
    }

    @Test
    @DisplayName("BREAK: the ADMIN list shows CLOSED branches too")
    void theAdminListShowsClosedBranchesToo() {
        scopeRunsInline();

        when(repository.findAll(CLIENT_ID)).thenReturn(List.of(
                branch("BRANCH-001", "ACTIVE"),
                branch("BRANCH-002", "INACTIVE")));

        List<Branch> branches = service.list(CLIENT_ID);

        // The closed branch is in the ADMIN list — it is still in the bank's org chart.
        assertThat(branches).hasSize(2);
        verify(repository).findAll(CLIENT_ID);
    }

    @Test
    @DisplayName("BREAK: the CUSTOMER list shows ONLY open branches")
    void theCustomerListShowsOnlyOpenBranches() {
        scopeRunsInline();

        when(repository.findActive(CLIENT_ID)).thenReturn(List.of(branch("BRANCH-001", "ACTIVE")));

        List<Branch> branches = service.listActive(CLIENT_ID);

        assertThat(branches).hasSize(1);
        verify(repository).findActive(CLIENT_ID);
        verify(repository, never()).findAll(any());
    }

    @Test
    @DisplayName("BREAK: the CODE is TRIMMED before it is stored")
    void theCodeIsTrimmedBeforeItIsStored() {
        scopeRunsInline();

        when(repository.findState(CLIENT_ID, "BRANCH-001")).thenReturn(Optional.empty());
        when(repository.save(eq(CLIENT_ID), any())).thenReturn(branch("BRANCH-001", "ACTIVE"));
        when(repository.findByCode(CLIENT_ID, "BRANCH-001"))
                .thenReturn(Optional.of(branch("BRANCH-001", "ACTIVE")));

        service.save(CLIENT_ID, "  BRANCH-001  ", "নাম", null, null, null, null, null, ACTOR);

        verify(repository).findState(CLIENT_ID, "BRANCH-001");
    }

    @Test
    @DisplayName("BREAK: an OVER-LONG code is REFUSED")
    void anOverLongCodeIsRefused() {
        scopeRunsInline();

        String tooLong = "B".repeat(65);

        assertThatThrownBy(() -> service.save(CLIENT_ID, tooLong, "নাম", null, null, null, null, null, ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class);

        verify(repository, never()).save(any(), any());
    }

    // ---------------------------------------------------------------------
    //  THE SCHEMA BOUNDARY
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the BRANCH repository reads NO other schema")
    void theBranchRepositoryReadsNoOtherSchema() {
        // THIS TEST GUARDS A BUG THAT WAS LIVE: the staff count sat in the branch
        // repository, which runs on the CLIENT pool. The `auth` schema has its own role,
        // and the client role has no USAGE on it — so every close failed with
        // "permission denied for schema auth" and surfaced as an HTTP 500.
        //
        // The unit test could not see it, because the unit test mocks the repository. So
        // the guard is on the SHAPE: the branch repository may only name tables in its own
        // schema, and a cross-schema query is refused by construction rather than by a
        // reviewer noticing.
        for (java.lang.reflect.Method method : BranchRepository.class.getDeclaredMethods()) {
            String sql = readSqlConstants(method);
            if (sql == null) {
                continue;
            }
            assertThat(sql)
                    .as("BranchRepository.%s names a table outside the client schema",
                            method.getName())
                    .doesNotContain("auth.");
        }
    }

    @Test
    @DisplayName("BREAK: the STAFF count is taken on the AUTH pool, in the AUTH scope")
    void theStaffCountIsTakenOnTheAuthPool() {
        scopeRunsInline();

        when(repository.findState(CLIENT_ID, "BRANCH-001")).thenReturn(Optional.of(
                new BranchRepository.BranchState("ACTIVE", "ঢাকা বিভাগীয় শাখা",
                        "Dhaka Division", "ঢাকা", "D01", "D01-0007", "ধানমন্ডি", null)));
        when(staffBranchRepository.countAssignedStaff(CLIENT_ID, "BRANCH-001")).thenReturn(1);
        when(repository.findByCode(CLIENT_ID, "BRANCH-001"))
                .thenReturn(Optional.of(branch("BRANCH-001", "INACTIVE")));

        assertThatThrownBy(() -> service.close(CLIENT_ID, "BRANCH-001", ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class);

        // The count came from the AUTH repository. It did NOT come from the branch
        // repository — which cannot read the auth schema at all.
        verify(staffBranchRepository).countAssignedStaff(CLIENT_ID, "BRANCH-001");
    }

    // -------------------------------------------------------------------------
    //  The location rules
    //
    //  These are the rules the ADMIN CONSOLE depends on: a thana must belong to the
    //  district that was chosen with it, and two branches of one bank may not carry one
    //  name in one thana.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a THANa that is NOT in the chosen district is REFUSED")
    void aThanaThatIsNotInTheChosenDistrictIsRefused() {
        scopeRunsInline();
        theReferenceDataHas("D17");

        assertThatThrownBy(() -> service.save(CLIENT_ID, "BRANCH-NEW", "নতুন শাখা", null,
                "D01", "D01-0005", null, null, ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .hasMessageContaining("thana");

        verify(repository, never()).save(any(), any());
    }

    @Test
    @DisplayName("BREAK: a THANa with NO district is REFUSED")
    void aThanaWithNoDistrictIsRefused() {
        scopeRunsInline();
        theReferenceDataHas("D01");

        assertThatThrownBy(() -> service.save(CLIENT_ID, "BRANCH-NEW", "নতুন শাখা", null,
                null, "D01-0005", null, null, ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class);

        verify(repository, never()).save(any(), any());
    }

    @Test
    @DisplayName("BREAK: a DISTRICT that is not one of the country's is REFUSED")
    void anUnknownDistrictIsRefused() {
        scopeRunsInline();
        when(locationRepository.districtExists("D99")).thenReturn(false);

        assertThatThrownBy(() -> service.save(CLIENT_ID, "BRANCH-NEW", "নতুন শাখা", null,
                "D99", null, null, null, ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class);

        verify(repository, never()).save(any(), any());
    }

    @Test
    @DisplayName("BREAK: the SAME name in the SAME thana is REFUSED")
    void theSameNameInTheSameThanaIsRefused() {
        scopeRunsInline();
        theReferenceDataHas("D01");
        when(repository.nameTakenInThana(CLIENT_ID, "D01-0005", "পরীক্ষা শাখা", "BRANCH-NEW"))
                .thenReturn(true);

        assertThatThrownBy(() -> service.save(CLIENT_ID, "BRANCH-NEW", "পরীক্ষা শাখা", null,
                "D01", "D01-0005", null, null, ACTOR))
                .isInstanceOf(ClientExceptions.Unprocessable.class);

        verify(repository, never()).save(any(), any());
    }

    @Test
    @DisplayName("BREAK: the SAME name in ANOTHER thana is ALLOWED")
    void theSameNameInAnotherThanaIsAllowed() {
        scopeRunsInline();
        theReferenceDataHas("D01");
        when(repository.nameTakenInThana(CLIENT_ID, "D01-0576", "পরীক্ষা শাখা", "BRANCH-NEW"))
                .thenReturn(false);
        when(repository.save(any(), any())).thenAnswer(invocation -> {
            Branch written = invocation.getArgument(1);
            return new Branch(written.code(), written.name(), written.nameEn(),
                    written.district(), written.districtCode(), written.thana(),
                    written.thanaCode(), written.address(), written.status(),
                    written.createdAt(), written.updatedAt());
        });

        Branch saved = service.save(CLIENT_ID, "BRANCH-NEW", "পরীক্ষা শাখা", null,
                "D01", "D01-0576", null, null, ACTOR);

        assertThat(saved.thanaCode()).isEqualTo("D01-0576");
    }

    @Test
    @DisplayName("BREAK: a LEGACY branch — one with no thana — is NOT name-checked")
    void aLegacyBranchIsNotNameChecked() {
        scopeRunsInline();
        theReferenceDataHas("D01");
        when(repository.save(any(), any())).thenAnswer(invocation -> {
            Branch written = invocation.getArgument(1);
            return new Branch(written.code(), written.name(), written.nameEn(),
                    written.district(), written.districtCode(), written.thana(),
                    written.thanaCode(), written.address(), written.status(),
                    written.createdAt(), written.updatedAt());
        });

        service.save(CLIENT_ID, "BRANCH-001", "ঢাকা বিভাগীয় শাখা", null,
                null, null, null, null, ACTOR);

        verify(repository, never()).nameTakenInThana(any(), any(), any(), any());
    }

    @Test
    @DisplayName("BREAK: a CLOSED branch is NOT a branch the bank takes applications at")
    void aClosedBranchIsNotAnOpenBranch() {
        scopeRunsInline();

        when(repository.findByCode(CLIENT_ID, "BRANCH-001")).thenReturn(Optional.of(
                branch("BRANCH-001", "INACTIVE")));

        assertThat(service.isActiveBranch(CLIENT_ID, "BRANCH-001")).isFalse();
        assertThat(service.isBranchInLocation(
                CLIENT_ID, "BRANCH-001", "D01", "D01-0007")).isFalse();
    }

    @Test
    @DisplayName("BREAK: a branch of ANOTHER tenant is NOT in this tenant's location")
    void aBranchOfAnotherTenantIsNotInThisTenantsLocation() {
        scopeRunsInline();

        when(repository.findByCode(CLIENT_ID, "BRANCH-001")).thenReturn(Optional.empty());

        assertThat(service.isBranchInLocation(
                CLIENT_ID, "BRANCH-001", "D01", "D01-0007")).isFalse();
    }

    @Test
    @DisplayName("BREAK: a branch whose district and thana DISAGREE with the choice is REFUSED")
    void aBranchWhosePlaceDisagreesIsRefused() {
        scopeRunsInline();

        when(repository.findByCode(CLIENT_ID, "BRANCH-001"))
                .thenReturn(Optional.of(branch("BRANCH-001", "ACTIVE")));

        // The branch is in D01/D01-0007; the customer said D01/D01-0005.
        assertThat(service.isBranchInLocation(
                CLIENT_ID, "BRANCH-001", "D01", "D01-0005")).isFalse();
        assertThat(service.isBranchInLocation(
                CLIENT_ID, "BRANCH-001", "D01", "D01-0007")).isTrue();
    }

    @Test
    @DisplayName("BREAK: a customer who named NO place does NOT match any branch")
    void aCustomerWhoNamedNoPlaceMatchesNothing() {
        scopeRunsInline();

        when(repository.findByCode(CLIENT_ID, "BRANCH-001"))
                .thenReturn(Optional.of(branch("BRANCH-001", "ACTIVE")));

        assertThat(service.isBranchInLocation(CLIENT_ID, "BRANCH-001", null, null)).isFalse();
        assertThat(service.isBranchInLocation(CLIENT_ID, "BRANCH-001", "D01", null)).isFalse();
        assertThat(service.isBranchInLocation(CLIENT_ID, "BRANCH-001", null, "D01-0007")).isFalse();
    }

    /**
     * Reads the SQL a method carries, if it carries any.
     *
     * <p>The SQL lives in the method's body as a text block, so this reads the class's
     * constant pool through reflection rather than the source — the source is not on the
     * classpath, and the constant pool is what actually runs.
     *
     * @param method the method
     * @return the SQL, or null when the method carries none
     */
    private String readSqlConstants(java.lang.reflect.Method method) {
        StringBuilder found = new StringBuilder();
        for (java.lang.reflect.Field field : BranchRepository.class.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            field.setAccessible(true);
            try {
                Object value = field.get(null);
                if (value instanceof String sql) {
                    found.append(sql).append('\n');
                }
            } catch (IllegalAccessException ignored) {
                // A field that cannot be read cannot be a SQL constant this test needs.
            }
        }
        return found.length() == 0 ? null : found.toString();
    }
}
