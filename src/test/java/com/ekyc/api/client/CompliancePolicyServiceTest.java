package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ekyc.api.client.model.ClientCompliancePolicies;
import com.ekyc.api.client.model.ClientRequests;
import com.ekyc.api.client.model.ClientResponses;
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
 * The compliance policies — the floors, and the effective delivery rule.
 *
 * <p><strong>THE FOUR THINGS THIS TEST GUARDS.</strong>
 *
 * <ol>
 *   <li><strong>The floors REJECT a write; they do not ignore it.</strong> The task is
 *       explicit: "a write that would disable one is REJECTED, not silently ignored". A
 *       silent no-op is worse than a refusal, because the caller would go on believing
 *       consent was no longer required.</li>
 *   <li><strong>notify_customer_on_decision = false is NOT a floor violation.</strong> The
 *       task says it is "a normal supported configuration". A validator that rejected it
 *       would be refusing a legitimate operating decision — and the decision most worth
 *       auditing.</li>
 *   <li><strong>The two switches are INDEPENDENT.</strong> Turning the customer one off
 *       must not silence the bank (decision D25).</li>
 *   <li><strong>The effective rule reads BOTH tables.</strong> The switch is in the
 *       compliance table and the channel selectors are in the preferences table, and a
 *       switch that is on with no enabled channel delivers nothing — so
 *       {@code customerWillBeNotified} must be false there, and saying true would be a
 *       lie the bank discovers as a support ticket.</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CompliancePolicyServiceTest {

    private static final UUID CLIENT_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Mock
    private JdbcTemplate clientJdbcTemplate;

    private CompliancePolicyService service;

    @BeforeEach
    void setUp() {
        ClientTenantScope tenantScope = new ClientTenantScope(clientJdbcTemplate,
                gatewayProperties(),
                new org.springframework.transaction.support.TransactionOperations() {
                    @Override
                    public <T> T execute(
                            org.springframework.transaction.support.TransactionCallback<T> callback) {
                        return callback.doInTransaction(null);
                    }
                });

        service = new CompliancePolicyService(clientJdbcTemplate, tenantScope,
                mock(ClientAuditService.class));
    }

    private com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        com.ekyc.api.gateway.GatewayProperties properties =
                new com.ekyc.api.gateway.GatewayProperties();
        properties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return properties;
    }

    // -------------------------------------------------------------------------
    //  The floors
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("consent_required = false is REJECTED, and the message names the field "
            + "and the rule")
    void consentCannotBeDisabled() {
        assertThatThrownBy(() -> service.write(CLIENT_ID, withConsentOff(), actorId()))
                .isInstanceOf(ClientExceptions.PolicyFloorViolation.class)
                .hasMessageContaining("consent_required")
                .hasMessageContaining("explicit consent");
    }

    @Test
    @DisplayName("phone_otp_required = false is REJECTED")
    void phoneOtpCannotBeDisabled() {
        assertThatThrownBy(() -> service.write(CLIENT_ID, withPhoneOtpOff(), actorId()))
                .isInstanceOf(ClientExceptions.PolicyFloorViolation.class)
                .hasMessageContaining("phone_otp_required");
    }

    @Test
    @DisplayName("four_eyes_required = false is REJECTED")
    void fourEyesCannotBeDisabled() {
        assertThatThrownBy(() -> service.write(CLIENT_ID, withFourEyesOff(), actorId()))
                .isInstanceOf(ClientExceptions.PolicyFloorViolation.class)
                .hasMessageContaining("four_eyes_required");
    }

    @Test
    @DisplayName("A retention period below 1825 days is REJECTED")
    void retentionCannotGoBelowTheFloor() {
        assertThatThrownBy(() -> service.write(CLIENT_ID, withShortDocumentRetention(), actorId()))
                .isInstanceOf(ClientExceptions.PolicyFloorViolation.class)
                .hasMessageContaining("document_retention_days")
                .hasMessageContaining("1825");
    }

    @Test
    @DisplayName("An audit retention below 1825 days is REJECTED")
    void auditRetentionCannotGoBelowTheFloor() {
        assertThatThrownBy(() -> service.write(CLIENT_ID, withShortAuditRetention(), actorId()))
                .isInstanceOf(ClientExceptions.PolicyFloorViolation.class)
                .hasMessageContaining("audit_retention_days");
    }

    @Test
    @DisplayName("A retention of exactly 1825 days is ACCEPTED — the floor is inclusive")
    void retentionAtTheFloorIsAccepted() {
        ClientCompliancePolicies policies = policies(p -> p);

        service.write(CLIENT_ID, policies, actorId());
    }

    @Test
    @DisplayName("A retention ABOVE the floor is accepted — a tenant may keep records "
            + "longer")
    void retentionAboveTheFloorIsAccepted() {
        ClientCompliancePolicies policies = policies(p -> p);
        ClientCompliancePolicies longer = new ClientCompliancePolicies(
                policies.clientId(), policies.screeningMandatory(),
                policies.screeningOnRiskOnly(), 3650, 3650, policies.consentRequired(),
                policies.phoneOtpRequired(), policies.fourEyesRequired(),
                policies.notifyBankOnDecision(), policies.notifyCustomerOnDecision(),
                policies.updatedAt());

        service.write(CLIENT_ID, longer, actorId());
    }

    @Test
    @DisplayName("EVERY broken floor is reported, not just the first")
    void everyBrokenFloorIsReported() {
        ClientCompliancePolicies policies = policies(p -> new ClientCompliancePolicies(
                p.clientId(), p.screeningMandatory(), p.screeningOnRiskOnly(),
                p.documentRetentionDays(), p.auditRetentionDays(),
                false, false, false, p.notifyBankOnDecision(),
                p.notifyCustomerOnDecision(), p.updatedAt()));

        assertThatThrownBy(() -> service.write(CLIENT_ID, policies, actorId()))
                .isInstanceOf(ClientExceptions.PolicyFloorViolation.class)
                .satisfies(thrown -> {
                    String field = ((ClientExceptions.PolicyFloorViolation) thrown).field();
                    assertThat(field)
                            .contains("consent_required")
                            .contains("phone_otp_required")
                            .contains("four_eyes_required");
                });
    }

    // -------------------------------------------------------------------------
    //  The notification switches
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("notify_customer_on_decision = false is NOT a floor violation — it is a "
            + "normal supported configuration")
    void customerNotificationMayBeTurnedOff() {
        // The PATCH request carries the switch and nothing else, so this cannot fail on
        // the floors even in principle. The assertion is that the write happens.
        stubPolicies(true, true);

        service.patch(CLIENT_ID,
                new ClientRequests.PatchCompliancePolicies(Boolean.FALSE, null), actorId());

        // The assertion is on the VALUE PASSED, not on the SQL text.
        //
        // The switch was originally written by an UPDATE that named one column, and the
        // test asserted the column name appeared in the SQL. That made the test a
        // statement about the STATEMENT rather than about the BEHAVIOUR, so a change to
        // the statement's shape — here, an UPDATE becoming an upsert so that it also
        // creates the row for a tenant that has none — broke a test that was asserting
        // nothing about the platform.
        //
        // What actually matters is which VALUE reaches the column. The customer patch
        // writes FALSE, and the write is an UPSERT so that it also creates the row for a
        // tenant that has none — the defect this shape fixes.
        org.mockito.ArgumentCaptor<Object[]> arguments = org.mockito.ArgumentCaptor
                .forClass(Object[].class);
        org.mockito.Mockito.verify(clientJdbcTemplate).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO client.client_compliance_policies"),
                arguments.capture());

        assertThat(arguments.getValue())
                .as("the customer switch must be written as the requested FALSE")
                .contains(Boolean.FALSE);
    }

    @Test
    @DisplayName("Turning the customer switch off does NOT turn the bank switch off")
    void theTwoSwitchesAreIndependent() {
        stubPolicies(true, true);

        service.patch(CLIENT_ID,
                new ClientRequests.PatchCompliancePolicies(Boolean.FALSE, null), actorId());

        // The bank switch must not be written by a CUSTOMER patch.
        //
        // The customer upsert's ON CONFLICT branch names only
        // notify_customer_on_decision, so a tenant that already has a row keeps its bank
        // switch exactly as it was. And the row it CREATES gets the schema default for
        // the bank switch — TRUE — which is the restrictive value.
        org.mockito.ArgumentCaptor<Object[]> arguments = org.mockito.ArgumentCaptor
                .forClass(Object[].class);
        org.mockito.Mockito.verify(clientJdbcTemplate).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO client.client_compliance_policies"),
                arguments.capture());

        Object[] parameters = arguments.getValue();
        assertThat(parameters[3])
                .as("the customer switch is the one being written, as FALSE")
                .isEqualTo(Boolean.FALSE);

        // The bank switch is NOT a parameter of the customer write at all — it is the
        // literal `true` in the VALUES clause, so the row the upsert CREATES carries the
        // restrictive default for it. And the ON CONFLICT branch names only the customer
        // column, so a tenant that already has a row keeps its bank switch untouched.
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor
                .forClass(String.class);
        org.mockito.Mockito.verify(clientJdbcTemplate).update(
                sql.capture(), any(Object[].class));

        assertThat(sql.getValue())
                .as("the ON CONFLICT branch must touch ONLY the customer column")
                .contains("notify_customer_on_decision = EXCLUDED.notify_customer_on_decision")
                .doesNotContain("notify_bank_on_decision = EXCLUDED");
    }

    @Test
    @DisplayName("A PATCH that names only the bank switch leaves the customer switch "
            + "alone")
    void aNullFieldMeansLeaveItAlone() {
        stubPolicies(true, true);

        service.patch(CLIENT_ID,
                new ClientRequests.PatchCompliancePolicies(null, Boolean.FALSE), actorId());

        // Only ONE write happens, and it is the BANK switch's. The customer switch is not
        // written at all — which is what "leave it alone" means.
        org.mockito.ArgumentCaptor<Object[]> arguments = org.mockito.ArgumentCaptor
                .forClass(Object[].class);
        org.mockito.Mockito.verify(clientJdbcTemplate).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO client.client_compliance_policies"),
                arguments.capture());

        Object[] parameters = arguments.getValue();
        assertThat(parameters[3])
                .as("the bank switch is the one being written")
                .isEqualTo(Boolean.FALSE);

        // The customer switch is NOT written by a bank-only patch: the ON CONFLICT
        // branch names only the bank column.
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor
                .forClass(String.class);
        org.mockito.Mockito.verify(clientJdbcTemplate).update(
                sql.capture(), any(Object[].class));

        assertThat(sql.getValue())
                .as("the ON CONFLICT branch must touch ONLY the bank column")
                .contains("notify_bank_on_decision = EXCLUDED.notify_bank_on_decision")
                .doesNotContain("notify_customer_on_decision = EXCLUDED");
    }

    // -------------------------------------------------------------------------
    //  The effective rule
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("The effective rule is the switch AND (email OR sms) — and it reads BOTH "
            + "tables")
    void effectiveRuleReadsBothTables() {
        // The switch is ON, and both channels are enabled.
        stubPolicies(true, true);
        stubPreferences(true, true);

        ClientResponses.CompliancePoliciesView view = service.read(CLIENT_ID);

        assertThat(view.policies().notifyCustomerOnDecision()).isTrue();
        assertThat(view.decisionEmailEnabled()).isTrue();
        assertThat(view.decisionSmsEnabled()).isTrue();
        assertThat(view.customerWillBeNotified()).isTrue();
    }

    @Test
    @DisplayName("The switch ON with NO enabled channel delivers nothing — the rule says "
            + "so")
    void aSwitchWithNoChannelDeliversNothing() {
        stubPolicies(true, true);
        stubPreferences(false, false);

        ClientResponses.CompliancePoliciesView view = service.read(CLIENT_ID);

        assertThat(view.policies().notifyCustomerOnDecision()).isTrue();
        assertThat(view.customerWillBeNotified()).isFalse();
    }

    @Test
    @DisplayName("The switch OFF delivers nothing, whatever the channels say")
    void aSwitchOffDeliversNothing() {
        stubPolicies(false, true);
        stubPreferences(true, true);

        ClientResponses.CompliancePoliciesView view = service.read(CLIENT_ID);

        assertThat(view.customerWillBeNotified()).isFalse();
    }

    @Test
    @DisplayName("The email channel ALONE is enough — the rule is OR, not AND")
    void oneChannelIsEnough() {
        stubPolicies(true, true);
        stubPreferences(true, false);

        ClientResponses.CompliancePoliciesView view = service.read(CLIENT_ID);

        assertThat(view.customerWillBeNotified()).isTrue();
    }

    @Test
    @DisplayName("The SMS channel ALONE is enough")
    void oneChannelIsEnoughTheOtherWay() {
        stubPolicies(true, true);
        stubPreferences(false, true);

        ClientResponses.CompliancePoliciesView view = service.read(CLIENT_ID);

        assertThat(view.customerWillBeNotified()).isTrue();
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Builds a policy, with one field changed from the sound default.
     *
     * @param change what to change
     * @return the policy
     */
    private ClientCompliancePolicies policies(java.util.function.Function<
            ClientCompliancePolicies, ClientCompliancePolicies> change) {

        ClientCompliancePolicies sound = new ClientCompliancePolicies(CLIENT_ID,
                true, false, 1825, 1825, true, true, true, true, true,
                java.time.Instant.now());

        return change.apply(sound);
    }

    /**
     * A policy with {@code consent_required} turned off.
     */
    private ClientCompliancePolicies withConsentOff() {
        return policies(p -> new ClientCompliancePolicies(p.clientId(),
                p.screeningMandatory(), p.screeningOnRiskOnly(),
                p.documentRetentionDays(), p.auditRetentionDays(),
                false, p.phoneOtpRequired(), p.fourEyesRequired(),
                p.notifyBankOnDecision(), p.notifyCustomerOnDecision(), p.updatedAt()));
    }

    /**
     * A policy with {@code phone_otp_required} turned off.
     */
    private ClientCompliancePolicies withPhoneOtpOff() {
        return policies(p -> new ClientCompliancePolicies(p.clientId(),
                p.screeningMandatory(), p.screeningOnRiskOnly(),
                p.documentRetentionDays(), p.auditRetentionDays(),
                p.consentRequired(), false, p.fourEyesRequired(),
                p.notifyBankOnDecision(), p.notifyCustomerOnDecision(), p.updatedAt()));
    }

    /**
     * A policy with {@code four_eyes_required} turned off.
     */
    private ClientCompliancePolicies withFourEyesOff() {
        return policies(p -> new ClientCompliancePolicies(p.clientId(),
                p.screeningMandatory(), p.screeningOnRiskOnly(),
                p.documentRetentionDays(), p.auditRetentionDays(),
                p.consentRequired(), p.phoneOtpRequired(), false,
                p.notifyBankOnDecision(), p.notifyCustomerOnDecision(), p.updatedAt()));
    }

    /**
     * A policy whose document retention is below the floor.
     */
    private ClientCompliancePolicies withShortDocumentRetention() {
        return policies(p -> new ClientCompliancePolicies(p.clientId(),
                p.screeningMandatory(), p.screeningOnRiskOnly(),
                90, p.auditRetentionDays(), p.consentRequired(), p.phoneOtpRequired(),
                p.fourEyesRequired(), p.notifyBankOnDecision(),
                p.notifyCustomerOnDecision(), p.updatedAt()));
    }

    /**
     * A policy whose audit retention is below the floor.
     */
    private ClientCompliancePolicies withShortAuditRetention() {
        return policies(p -> new ClientCompliancePolicies(p.clientId(),
                p.screeningMandatory(), p.screeningOnRiskOnly(),
                p.documentRetentionDays(), 90, p.consentRequired(), p.phoneOtpRequired(),
                p.fourEyesRequired(), p.notifyBankOnDecision(),
                p.notifyCustomerOnDecision(), p.updatedAt()));
    }

    private UUID actorId() {
        return UUID.fromString("22222222-2222-2222-2222-222222222222");
    }

    /**
     * Makes the policies query return a row with the two switches set.
     */
    private void stubPolicies(boolean notifyCustomer, boolean notifyBank) {
        when(clientJdbcTemplate.query(
                org.mockito.ArgumentMatchers.contains("FROM client.client_compliance_policies"),
                org.mockito.ArgumentMatchers.any(
                        org.springframework.jdbc.core.RowMapper.class),
                any(Object[].class)))
                .thenReturn(java.util.List.of(new ClientCompliancePolicies(CLIENT_ID,
                        true, false, 1825, 1825, true, true, true,
                        notifyBank, notifyCustomer, java.time.Instant.now())));
    }

    /**
     * Makes the preferences query return a row with the two channel selectors set.
     */
    private void stubPreferences(boolean emailEnabled, boolean smsEnabled) {
        when(clientJdbcTemplate.query(
                org.mockito.ArgumentMatchers.contains("FROM client.notification_preferences"),
                org.mockito.ArgumentMatchers.any(
                        org.springframework.jdbc.core.RowMapper.class),
                any(Object[].class)))
                .thenReturn(java.util.List.of(
                        new com.ekyc.api.client.model.NotificationPreferences(
                                UUID.randomUUID(), CLIENT_ID, true, true, true,
                                emailEnabled, smsEnabled, null, java.time.Instant.now())));
    }
}
