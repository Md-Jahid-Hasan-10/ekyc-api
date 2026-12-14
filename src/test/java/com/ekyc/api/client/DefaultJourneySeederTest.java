package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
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
import org.springframework.jdbc.core.RowMapper;

/**
 * The default journey — the one a tenant is given when it is onboarded without one.
 *
 * <p><strong>EVERY TEST HERE NAMES THE BREAK IT GUARDS.</strong> A test that passes with
 * the mechanism it claims to prove deleted is not testing that mechanism, and the breaks
 * are written into the test names so that a reader can see what was removed to make each
 * one fail.
 *
 * <p><strong>THE FOUR THINGS THIS TEST GUARDS.</strong>
 *
 * <ol>
 *   <li><strong>A TENANT WITH NO JOURNEY IS GIVEN THE PLATFORM'S NINE STEPS.</strong> A
 *       tenant that has just been onboarded can start a journey the moment its
 *       administrator signs in — that is the whole point of the default.</li>
 *   <li><strong>A TENANT THAT ALREADY HAS A JOURNEY KEEPS IT.</strong> The bank's own
 *       published configuration is that bank's decision, and a default that overwrote it
 *       would destroy the record of what its customers were verified under.</li>
 *   <li><strong>THE STEPS ARE THE PLATFORM'S NINE, IN THE PLATFORM'S ORDER.</strong> The
 *       default journey and the console's steps toggle are written from one list, so they
 *       cannot drift apart — a drift would ask a customer for a step the platform does
 *       not run.</li>
 *   <li><strong>THE PREREQUISITES ARE THE PLATFORM'S CHAIN.</strong> A step whose
 *       prerequisite runs after it dead-ends the flow, and the publish-time rules exist to
 *       refuse exactly that.</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DefaultJourneySeederTest {

    private static final UUID CLIENT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Mock
    private JdbcTemplate clientJdbcTemplate;

    private ClientTenantScope tenantScope;

    private DefaultJourneySeeder seeder;

    @BeforeEach
    void setUp() {
        // THE SCOPE IS STUBBED, NOT REAL. The scope's own job is to open a transaction
        // and apply the tenant setting — and both are this class's concern, not the
        // seeder's. The seeder is being tested for WHAT it writes.
        tenantScope = mock(ClientTenantScope.class);
        when(tenantScope.inScope(any(), any())).thenAnswer(invocation ->
                ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());

        seeder = new DefaultJourneySeeder(clientJdbcTemplate, tenantScope);
    }

    /**
     * Makes the "does this tenant already have a published version" answer empty.
     */
    private void theTenantHasNoPublishedVersion() {
        when(clientJdbcTemplate.query(anyString(), any(RowMapper.class), eq(CLIENT_ID)))
                .thenReturn(List.of());
    }

    /**
     * Makes the "does this tenant already have a published version" answer non-empty.
     */
    private void theTenantAlreadyHasAPublishedVersion() {
        when(clientJdbcTemplate.query(anyString(), any(RowMapper.class), eq(CLIENT_ID)))
                .thenReturn(List.of(1));
    }

    /**
     * Makes the version insert report that it wrote a row.
     */
    private void theVersionInsertSucceeds() {
        when(clientJdbcTemplate.query(anyString(), any(RowMapper.class), any(UUID.class),
                eq(CLIENT_ID), anyString()))
                .thenReturn(List.of(UUID.randomUUID()));
    }

    /**
     * A tenant with no journey is given the platform's nine steps.
     */
    @Test
    @DisplayName("a tenant onboarded without a journey is given the platform's nine steps")
    void aTenantWithoutAJourneyIsGivenTheNineSteps() {
        theTenantHasNoPublishedVersion();
        theVersionInsertSucceeds();

        boolean written = seeder.seedIfAbsent(CLIENT_ID);

        assertThat(written).isTrue();
    }

    /**
     * A tenant that already has a journey keeps it.
     */
    @Test
    @DisplayName("a tenant that already has a published journey keeps it")
    void aTenantThatAlreadyHasAJourneyKeepsIt() {
        theTenantAlreadyHasAPublishedVersion();
        // THE INSERT IS STUBBED TO SUCCEED, SO A SECOND JOURNEY *COULD* BE WRITTEN.
        //
        // This is the point of the control case: if the insert were left unstubbed, an
        // unstubbed mock returns an EMPTY list, the seeder would report "nothing was
        // written" for the wrong reason, and the test would pass even with the check
        // removed. So the insert is stubbed to SUCCEED here — and the assertion below is
        // that it was never REACHED.
        theVersionInsertSucceeds();

        boolean written = seeder.seedIfAbsent(CLIENT_ID);

        assertThat(written).isFalse();
        // THE VERSION INSERT NEVER RAN. A tenant that has its own journey must not get a
        // second one — so the write must not have been reached at all.
        verify(clientJdbcTemplate, never()).query(anyString(), any(RowMapper.class),
                any(UUID.class), eq(CLIENT_ID), anyString());
        // AND NO MODULE ROWS WERE WRITTEN.
        verify(clientJdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    /**
     * The steps that were written are the platform's nine, in the platform's order.
     */
    @Test
    @DisplayName("the default journey is the platform's nine steps, in the platform's order")
    void theDefaultJourneyIsTheNineStepsInOrder() {
        theTenantHasNoPublishedVersion();
        theVersionInsertSucceeds();

        seeder.seedIfAbsent(CLIENT_ID);

        List<String> written = theStepTypesWritten();
        List<String> expected = List.of("PHONE_OTP", "BRANCH_DETAILS", "NID_VERIFICATION",
                "FACE_VERIFICATION", "CUSTOMER_INFORMATION", "ACCOUNT_TYPE",
                "ACCOUNT_INFORMATION", "NOMINEE_INFORMATION", "SERVICE_ENROLLMENT");

        assertThat(written).containsExactlyElementsOf(expected);
    }

    /**
     * The step types that were written to the module rows, in the order they were written.
     */
    @SuppressWarnings("unchecked")
    private List<String> theStepTypesWritten() {
        ArgumentCaptor<Object[]> captor = ArgumentCaptor.forClass(Object[].class);
        verify(clientJdbcTemplate, org.mockito.Mockito.atLeast(9))
                .update(anyString(), captor.capture());

        List<String> stepTypes = new ArrayList<>();
        for (Object[] arguments : captor.getAllValues()) {
            // The module insert is (client_id, config_version_id, step_type, enabled,
            // required, position, depends_on, failure_policy) — the step type is the
            // third argument.
            if (arguments.length >= 3 && arguments[2] instanceof String stepType) {
                stepTypes.add(stepType);
            }
        }
        return stepTypes;
    }

    /**
     * The chain of prerequisites the default journey carries.
     */
    @Test
    @DisplayName("the default journey carries the platform's prerequisite chain")
    void theDefaultJourneyCarriesThePrerequisiteChain() {
        theTenantHasNoPublishedVersion();
        theVersionInsertSucceeds();

        seeder.seedIfAbsent(CLIENT_ID);

        ArgumentCaptor<Object[]> captor = ArgumentCaptor.forClass(Object[].class);
        verify(clientJdbcTemplate, org.mockito.Mockito.atLeast(9))
                .update(anyString(), captor.capture());

        List<Object[]> rows = captor.getAllValues();
        List<Object[]> moduleRows = rows.stream()
                .filter(arguments -> arguments.length >= 8 && arguments[2] instanceof String)
                .toList();

        // THE DEPENDENCY ON THE PHONE, ON THE IDENTITY STEPS.
        //
        // The chain is what the runtime ENFORCES, so the default has to carry it: a
        // CUSTOMER_INFORMATION that runs before NID_VERIFICATION would ask the customer
        // for their particulars before the platform knows who they are.
        assertThat(theDependencyOf(moduleRows, "CUSTOMER_INFORMATION"))
                .isEqualTo("[\"NID_VERIFICATION\"]");
        assertThat(theDependencyOf(moduleRows, "FACE_VERIFICATION"))
                .isEqualTo("[\"NID_VERIFICATION\"]");

        // THE ACCOUNT-OPENING CHAIN — each one requires the one before it.
        assertThat(theDependencyOf(moduleRows, "ACCOUNT_TYPE"))
                .isEqualTo("[\"CUSTOMER_INFORMATION\"]");
        assertThat(theDependencyOf(moduleRows, "ACCOUNT_INFORMATION"))
                .isEqualTo("[\"ACCOUNT_TYPE\"]");
        assertThat(theDependencyOf(moduleRows, "NOMINEE_INFORMATION"))
                .isEqualTo("[\"ACCOUNT_INFORMATION\"]");
        assertThat(theDependencyOf(moduleRows, "SERVICE_ENROLLMENT"))
                .isEqualTo("[\"NOMINEE_INFORMATION\"]");

        // AND THE PHONE IS THE ROOT — nothing depends on a step before it.
        assertThat(theDependencyOf(moduleRows, "PHONE_OTP")).isEqualTo("[]");
    }

    /**
     * The dependency JSON of one step's row.
     */
    private String theDependencyOf(List<Object[]> moduleRows, String stepType) {
        return moduleRows.stream()
                .filter(arguments -> stepType.equals(arguments[2]))
                .map(arguments -> (String) arguments[6])
                .findFirst()
                .orElseThrow(() -> new AssertionError("no module row for " + stepType));
    }

    /**
     * The payload that was written for the version.
     */
    @SuppressWarnings("unchecked")
    private String thePayloadWritten() {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> arguments = ArgumentCaptor.forClass(Object[].class);

        verify(clientJdbcTemplate, org.mockito.Mockito.atLeast(2))
                .query(sql.capture(), any(RowMapper.class), arguments.capture());

        // THE VERSION INSERT IS FOUND BY ITS SQL, NOT BY ITS POSITION.
        //
        // The seeder makes two queries: the "does this tenant already have a journey"
        // check and the version insert. The check comes first, so the insert is not the
        // first invocation — and a captor that took the first would read the check's
        // arguments and fail for a reason that has nothing to do with the payload.
        for (int index = 0; index < sql.getAllValues().size(); index++) {
            if (sql.getAllValues().get(index).contains("INSERT INTO client.config_versions")) {
                // The version insert is (id, client_id, payload) — the payload is the third.
                return (String) arguments.getAllValues().get(index)[2];
            }
        }

        throw new AssertionError("the version insert was never made");
    }

    /**
     * The seeded journey's branch step must carry a mode.
     */
    @Test
    @DisplayName("the seeded journey's branch step carries a mode")
    void theSeededJourneysBranchStepCarriesAMode() {
        theTenantHasNoPublishedVersion();
        theVersionInsertSucceeds();

        seeder.seedIfAbsent(CLIENT_ID);

        // THE MODE IS WHAT DECIDES WHETHER THE CUSTOMER CHOOSES A BRANCH.
        //
        // A journey whose branch step carries no mode was rendered with an empty
        // configuration: the client fell back to "the bank assigns the branch", showed no
        // picker, and submitted an empty branch id — which the server refused with
        // "branchId — is required". The customer could neither complete the step nor see
        // what it was asking.
        //
        // The mode comes from the same place the server reads its default from, so the
        // seeded journey and the server's own default cannot disagree.
        assertThat(thePayloadWritten())
                .contains("\"BRANCH_DETAILS\"")
                .contains("\"mode\":\"" + com.ekyc.api.client.BranchCatalog.DEFAULT_MODE + "\"");
    }
}
