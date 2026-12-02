package com.ekyc.api.client;

import com.ekyc.api.client.model.ClientCompliancePolicies;
import com.ekyc.api.client.model.ClientRequests;
import com.ekyc.api.client.model.ClientResponses;
import com.ekyc.api.client.model.NotificationPreferences;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The compliance policies — the floors, and the two decision-notification switches.
 *
 * <p><strong>THE FLOORS ARE ENFORCED IN APPLICATION CODE, AND A VIOLATION IS REJECTED
 * RATHER THAN IGNORED.</strong> {@code consent_required}, {@code phone_otp_required} and
 * {@code four_eyes_required} may not be disabled, and the retention periods may not go below
 * 1825 days. The task is explicit: "a write that would disable one is REJECTED, not silently
 * ignored". The alternative — accepting the write and keeping the floor — would leave the
 * caller believing the change had been applied, and a caller who believes consent is no
 * longer required will build a flow on that belief.
 *
 * <p><strong>WHY THE FLOORS ARE NOT A DATABASE CHECK CONSTRAINT.</strong> A {@code CHECK} would
 * be a stronger guarantee, and it is deliberately absent for the same reason the publish's
 * immutability is enforced in two places rather than one: the check constraint could only say
 * "no", never "which field you broke and why". The task asks for a rejection a tenant admin
 * can act on, and a constraint violation is a 500 with a Postgres error name in it. So the
 * rule lives in the code, which can name the field and the rule, and the code's rejection is
 * a 422.
 *
 * <p><strong>WHY notify_customer_on_decision = false IS NOT A FLOOR VIOLATION.</strong> The
 * task says so directly: "notify_customer_on_decision = false is a normal supported
 * configuration and must NOT be rejected by the floors". A bank that has taken over its own
 * customer messaging turns this off — it is a legitimate operating decision, and it is
 * precisely the change most worth auditing.
 *
 * <p><strong>THE TWO SWITCHES ARE INDEPENDENT (DECISION D25).</strong> Turning the customer
 * one off must not silence the bank. The bank's webhook is how the bank learns to send its
 * own message; coupling the two would break the bank's integration the moment it takes over
 * customer messaging.
 *
 * <p><strong>THE EFFECTIVE DELIVERY RULE IS COMPUTED FROM TWO TABLES, AND COMPUTED HERE.</strong>
 * The switch is in {@code client_compliance_policies} and the channel selectors are in
 * {@code notification_preferences}, so the answer needs both. A reader that had to compute it
 * themselves would have to know the formula and get it right — and a reader that got it
 * wrong would tell a bank that its customers are being notified when they are not. The
 * platform knows the formula, so the platform computes it and the caller reads it.
 */
@Service
public class CompliancePolicyService {

    private static final Logger log = LoggerFactory.getLogger(CompliancePolicyService.class);

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    private final ClientAuditService auditService;

    public CompliancePolicyService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope,
            ClientAuditService auditService) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
        this.auditService = auditService;
    }

    // -------------------------------------------------------------------------
    //  Read
    // -------------------------------------------------------------------------

    /**
     * Reads the tenant's policies, the channel selectors, and the effective rule.
     *
     * @param clientId the tenant
     * @return the policies, the selectors and the effective delivery rule
     */
    public ClientResponses.CompliancePoliciesView read(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            ClientCompliancePolicies policies = readPolicies(clientId);
            NotificationPreferences preferences = readPreferences(clientId);

            boolean emailEnabled = preferences != null && preferences.decisionEmailEnabled();
            boolean smsEnabled = preferences != null && preferences.decisionSmsEnabled();

            return new ClientResponses.CompliancePoliciesView(policies, emailEnabled, smsEnabled,
                    ClientResponses.CompliancePoliciesView.effectiveCustomerDelivery(
                            policies, emailEnabled, smsEnabled));
        });
    }

    // -------------------------------------------------------------------------
    //  Patch
    // -------------------------------------------------------------------------

    /**
     * Changes the decision-notification switches.
     *
     * <p><strong>ONLY THE TWO SWITCHES ARE PATCHABLE, AND THE FLOORS ARE NOT FIELDS AT
     * ALL.</strong> The request record carries {@code notifyCustomerOnDecision} and
     * {@code notifyBankOnDecision} and nothing else — so there is no way to express "turn off
     * consent" even accidentally. The omission is the guarantee. A PATCH that carried
     * {@code consentRequired} would need a rejection path for it, and a rejection path is a
     * door that a future change might leave ajar.
     *
     * <p><strong>EVERY CHANGE IS AUDITED WITH ITS OLD AND NEW VALUE.</strong> The task asks
     * for "who, when, old value, new value", and the trail row carries all four plus the
     * correlation id of the request.
     *
     * <p><strong>A NULL FIELD MEANS "LEAVE IT ALONE".</strong> A PATCH that carried
     * {@code notifyBankOnDecision = false} must not switch the customer one off as a side
     * effect. Each field is applied only when it is present.
     *
     * @param clientId the tenant
     * @param request  the two switches
     * @param actorId  who is changing them
     * @return the policies, the selectors and the effective delivery rule
     */
    public ClientResponses.CompliancePoliciesView patch(UUID clientId,
            ClientRequests.PatchCompliancePolicies request, UUID actorId) {

        return tenantScope.inScope(clientId, () -> {
            ClientCompliancePolicies policies = readPolicies(clientId);

            Boolean customer = request.notifyCustomerOnDecision();
            Boolean bank = request.notifyBankOnDecision();

            if (customer == null && bank == null) {
                // Nothing to do. This is not an error — an empty PATCH is a well-formed
                // request that changes nothing, and answering it with the current state
                // is more useful than answering it with an error.
                log.debug("An empty compliance-policy patch was received for tenant {}", clientId);
                return read(clientId);
            }

            if (customer != null) {
                applySwitch(clientId, customer, true);

                // The audit row goes in even when the value did not actually change.
                //
                // "Old value" and "new value" being identical is still a fact about what
                // was asked for, and it is cheaper to record a no-op than to explain later
                // why one no-op is missing from the trail and another is not. The old value
                // is the value BEFORE this request — not the value before the last change.
                auditService.record(clientId,
                        ClientAuditService.ChangeType.NOTIFY_CUSTOMER_ON_DECISION_CHANGED,
                        String.valueOf(policies.notifyCustomerOnDecision()),
                        String.valueOf(customer),
                        actorId);
            }

            if (bank != null) {
                applySwitch(clientId, bank, false);

                auditService.record(clientId,
                        ClientAuditService.ChangeType.NOTIFY_BANK_ON_DECISION_CHANGED,
                        String.valueOf(policies.notifyBankOnDecision()),
                        String.valueOf(bank),
                        actorId);
            }

            log.info("Tenant {} decision-notification switches were changed by {} "
                    + "(customer={}, bank={})", clientId, actorId, customer, bank);

            return read(clientId);
        });
    }

    /**
     * Writes one of the two decision-notification switches, CREATING the tenant's policy
     * row if it does not have one.
     *
     * <p><strong>WHY THIS IS AN UPSERT AND NOT AN UPDATE. THE DEFECT THIS FIXES WAS FOUND
     * BY RUNNING THE LIVE API, NOT BY READING THE CODE.</strong>
     *
     * <p>The original statement was:
     *
     * <pre>
     *   UPDATE client.client_compliance_policies
     *   SET notify_customer_on_decision = ?, updated_at = ?
     *   WHERE client_id = ?
     * </pre>
     *
     * <p>And that UPDATE matches ZERO rows for a tenant that has no policy row — which is
     * every tenant that has been onboarded but has not yet written its policies. Postgres
     * reports an UPDATE that matches nothing as a SUCCESS: no error, no exception, an
     * update count of zero. The endpoint answered 200. The audit row was written saying
     * "true -&gt; false". And the switch did not change.
     *
     * <p><strong>AND THE RESPONSE DID NOT REVEAL IT, WHICH IS WHAT MADE IT DANGEROUS.</strong>
     * The read falls back to the schema defaults when the row is absent, and the defaults
     * are the RESTRICTIVE values — which happen to equal the OLD value. So the response
     * body said "notifyCustomerOnDecision: true" after a request that asked for false,
     * and it said it in the shape of a successful, correct response. A tenant admin
     * changing the switch would be told it was already off, and would never learn that
     * their change had been discarded.
     *
     * <p><strong>WHY THE INTEGRATION TEST DID NOT CATCH IT.</strong> Its
     * {@code seedTenant()} helper inserted a {@code client_compliance_policies} row, so
     * every test exercised the UPDATE-hits-a-row path and never the
     * UPDATE-hits-nothing path. The shape of the seeded fixture was the shape that
     * worked; the shape of a real new tenant was the shape that did not.
     *
     * <p><strong>THE CREATED ROW CARRIES THE RESTRICTIVE DEFAULTS.</strong> The INSERT
     * lists every column explicitly, so the row the upsert creates has the floors ON and
     * the retention AT the floor. A tenant that patches one switch and gets a row back
     * must not find that it has quietly lost its consent control — the defaults are the
     * restrictive ones precisely so that an absent row is not a permissive row, and a
     * created row must be no more permissive than an absent one.
     *
     * <p><strong>ONE STATEMENT, NOT TWO.</strong> A "UPDATE, and if it changed nothing then
     * INSERT" sequence would race: two concurrent patches could both see no row and both
     * insert, and one would fail on the primary key. The upsert is atomic, so the second
     * caller updates the row the first one created.
     *
     * @param clientId the tenant
     * @param value    the new value
     * @param customer whether this is the customer switch or the bank switch
     */
    private void applySwitch(UUID clientId, boolean value, boolean customer) {
        if (customer) {
            clientJdbcTemplate.update("""
                    INSERT INTO client.client_compliance_policies
                        (client_id, screening_mandatory, screening_on_risk_only,
                         document_retention_days, audit_retention_days,
                         consent_required, phone_otp_required, four_eyes_required,
                         notify_bank_on_decision, notify_customer_on_decision, updated_at)
                    VALUES (?, true, false, ?, ?, true, true, true, true, ?, ?)
                    ON CONFLICT (client_id) DO UPDATE SET
                        notify_customer_on_decision = EXCLUDED.notify_customer_on_decision,
                        updated_at = EXCLUDED.updated_at
                    """,
                    clientId,
                    ClientCompliancePolicies.RETENTION_FLOOR_DAYS,
                    ClientCompliancePolicies.RETENTION_FLOOR_DAYS,
                    value,
                    java.sql.Timestamp.from(Instant.now()));

            return;
        }

        clientJdbcTemplate.update("""
                INSERT INTO client.client_compliance_policies
                    (client_id, screening_mandatory, screening_on_risk_only,
                     document_retention_days, audit_retention_days,
                     consent_required, phone_otp_required, four_eyes_required,
                     notify_bank_on_decision, notify_customer_on_decision, updated_at)
                VALUES (?, true, false, ?, ?, true, true, true, ?, true, ?)
                ON CONFLICT (client_id) DO UPDATE SET
                    notify_bank_on_decision = EXCLUDED.notify_bank_on_decision,
                    updated_at = EXCLUDED.updated_at
                """,
                clientId,
                ClientCompliancePolicies.RETENTION_FLOOR_DAYS,
                ClientCompliancePolicies.RETENTION_FLOOR_DAYS,
                value,
                java.sql.Timestamp.from(Instant.now()));
    }

    // -------------------------------------------------------------------------
    //  The floors
    // -------------------------------------------------------------------------    // -------------------------------------------------------------------------
    //  The floors
    // -------------------------------------------------------------------------

    /**
     * Writes a policy, refusing anything that would break a floor.
     *
     * <p><strong>THIS IS THE PATH THE FLOORS ARE ENFORCED ON.</strong> The switch PATCH does
     * not carry the floors, so this method is where a floor could actually be broken — by a
     * settings write, an onboarding flow, or a future endpoint that exposes the whole
     * policy. It is here so that there is exactly ONE place that decides whether a floor
     * may be broken, and that place says no.
     *
     * @param clientId  the tenant
     * @param policies  the policies to write
     * @param actorId   who is writing them
     * @return the written policies
     */
    public ClientCompliancePolicies write(UUID clientId, ClientCompliancePolicies policies,
            UUID actorId) {

        enforceFloors(policies);

        return tenantScope.inScope(clientId, () -> {
            ClientCompliancePolicies existing = readPolicies(clientId);

            clientJdbcTemplate.update("""
                    INSERT INTO client.client_compliance_policies
                        (client_id, screening_mandatory, screening_on_risk_only,
                         document_retention_days, audit_retention_days,
                         consent_required, phone_otp_required, four_eyes_required,
                         notify_bank_on_decision, notify_customer_on_decision, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (client_id) DO UPDATE SET
                        screening_mandatory = EXCLUDED.screening_mandatory,
                        screening_on_risk_only = EXCLUDED.screening_on_risk_only,
                        document_retention_days = EXCLUDED.document_retention_days,
                        audit_retention_days = EXCLUDED.audit_retention_days,
                        consent_required = EXCLUDED.consent_required,
                        phone_otp_required = EXCLUDED.phone_otp_required,
                        four_eyes_required = EXCLUDED.four_eyes_required,
                        notify_bank_on_decision = EXCLUDED.notify_bank_on_decision,
                        notify_customer_on_decision = EXCLUDED.notify_customer_on_decision,
                        updated_at = EXCLUDED.updated_at
                    """,
                    clientId,
                    policies.screeningMandatory(),
                    policies.screeningOnRiskOnly(),
                    policies.documentRetentionDays(),
                    policies.auditRetentionDays(),
                    policies.consentRequired(),
                    policies.phoneOtpRequired(),
                    policies.fourEyesRequired(),
                    policies.notifyBankOnDecision(),
                    policies.notifyCustomerOnDecision(),
                    java.sql.Timestamp.from(Instant.now()));

            // The retention change is audited separately from the switches, because "how
            // long do we keep documents" is a different question from "do we tell the
            // customer" and a compliance reviewer asks them separately.
            if (existing != null
                    && existing.documentRetentionDays() != policies.documentRetentionDays()) {
                auditService.record(clientId, ClientAuditService.ChangeType.RETENTION_CHANGED,
                        String.valueOf(existing.documentRetentionDays()),
                        String.valueOf(policies.documentRetentionDays()),
                        actorId);
            }

            if (existing != null
                    && existing.notifyCustomerOnDecision()
                            != policies.notifyCustomerOnDecision()) {
                auditService.record(clientId,
                        ClientAuditService.ChangeType.NOTIFY_CUSTOMER_ON_DECISION_CHANGED,
                        String.valueOf(existing.notifyCustomerOnDecision()),
                        String.valueOf(policies.notifyCustomerOnDecision()),
                        actorId);
            }

            if (existing != null
                    && existing.notifyBankOnDecision() != policies.notifyBankOnDecision()) {
                auditService.record(clientId,
                        ClientAuditService.ChangeType.NOTIFY_BANK_ON_DECISION_CHANGED,
                        String.valueOf(existing.notifyBankOnDecision()),
                        String.valueOf(policies.notifyBankOnDecision()),
                        actorId);
            }

            return readPolicies(clientId);
        });
    }

    /**
     * Refuses a policy that breaks a floor.
     *
     * <p><strong>EVERY VIOLATION IS REPORTED, NOT JUST THE FIRST.</strong> The floors are
     * independent, so a caller turning off two of them should learn about both in one round
     * trip rather than discovering the second after fixing the first.
     *
     * @param policies the policies to check
     * @throws ClientExceptions.PolicyFloorViolation if a floor would be broken
     */
    private void enforceFloors(ClientCompliancePolicies policies) {

        List<String> violations = new java.util.ArrayList<>();

        if (!policies.consentRequired()) {
            violations.add("consent_required");
        }
        if (!policies.phoneOtpRequired()) {
            violations.add("phone_otp_required");
        }
        if (!policies.fourEyesRequired()) {
            violations.add("four_eyes_required");
        }
        if (policies.documentRetentionDays()
                < ClientCompliancePolicies.RETENTION_FLOOR_DAYS) {
            violations.add("document_retention_days");
        }
        if (policies.auditRetentionDays()
                < ClientCompliancePolicies.RETENTION_FLOOR_DAYS) {
            violations.add("audit_retention_days");
        }

        if (violations.isEmpty()) {
            return;
        }

        String fields = String.join(", ", violations);

        // The message says what the floor IS, not just which field broke it — because the
        // caller is a tenant admin who may not know that consent is a platform-wide
        // control rather than a preference of theirs.
        String detail = violations.stream().map(field -> switch (field) {
            case "consent_required" ->
                "the customer must give explicit consent, and this control is not disableable";
            case "phone_otp_required" ->
                "a phone OTP is required, and this control is not disableable";
            case "four_eyes_required" ->
                "a case must be approved by someone other than the person who submitted it, "
                        + "and this control is not disableable";
            case "document_retention_days" ->
                "documents must be kept for at least "
                        + ClientCompliancePolicies.RETENTION_FLOOR_DAYS + " days";
            case "audit_retention_days" ->
                "audit records must be kept for at least "
                        + ClientCompliancePolicies.RETENTION_FLOOR_DAYS + " days";
            default -> field;
        }).reduce((a, b) -> a + "; " + b).orElse(fields);

        throw new ClientExceptions.PolicyFloorViolation(fields, detail);
    }

    // -------------------------------------------------------------------------
    //  Internals
    // -------------------------------------------------------------------------

    /**
     * Reads the tenant's policies.
     *
     * <p><strong>A TENANT WITH NO POLICY ROW GETS THE DEFAULTS, NOT A NULL.</strong> The
     * columns are all {@code NOT NULL DEFAULT} to the restrictive value precisely so that
     * a missing row is not a permissive row. Returning null here would make every caller
     * handle a case the schema was designed to make impossible.
     *
     * @param clientId the tenant
     * @return the policies
     */
    private ClientCompliancePolicies readPolicies(UUID clientId) {
        List<ClientCompliancePolicies> rows = clientJdbcTemplate.query("""
                SELECT client_id, screening_mandatory, screening_on_risk_only,
                       document_retention_days, audit_retention_days,
                       consent_required, phone_otp_required, four_eyes_required,
                       notify_bank_on_decision, notify_customer_on_decision, updated_at
                FROM client.client_compliance_policies
                WHERE client_id = ?
                """, (resultSet, rowNum) -> new ClientCompliancePolicies(
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getBoolean("screening_mandatory"),
                        resultSet.getBoolean("screening_on_risk_only"),
                        resultSet.getInt("document_retention_days"),
                        resultSet.getInt("audit_retention_days"),
                        resultSet.getBoolean("consent_required"),
                        resultSet.getBoolean("phone_otp_required"),
                        resultSet.getBoolean("four_eyes_required"),
                        resultSet.getBoolean("notify_bank_on_decision"),
                        resultSet.getBoolean("notify_customer_on_decision"),
                        resultSet.getTimestamp("updated_at").toInstant()),
                clientId);

        if (!rows.isEmpty()) {
            return rows.get(0);
        }

        // The defaults, written out. These are the schema's defaults, restated here so
        // that a reader can see exactly what a tenant with no policy row is governed by.
        return new ClientCompliancePolicies(clientId, true, false,
                ClientCompliancePolicies.RETENTION_FLOOR_DAYS,
                ClientCompliancePolicies.RETENTION_FLOOR_DAYS,
                true, true, true, true, true, null);
    }

    /**
     * Reads the tenant's notification preferences, or null when it has none.
     *
     * <p>Null is a real answer here: the preferences row is optional (the settings row's
     * pointer to it is a soft link, and the migration says "NULL means use the defaults"),
     * and the caller of {@link #read} needs to distinguish "no preferences row" from "a
     * preferences row with both channels off" — because the first means the platform's
     * defaults apply and the second means the tenant turned them off.
     *
     * @param clientId the tenant
     * @return the preferences, or null
     */
    private NotificationPreferences readPreferences(UUID clientId) {
        List<NotificationPreferences> rows = clientJdbcTemplate.query("""
                SELECT id, client_id, email_enabled, sms_enabled, branch_alerts_enabled,
                       decision_email_enabled, decision_sms_enabled, templates::text, updated_at
                FROM client.notification_preferences
                WHERE client_id = ?
                """, (resultSet, rowNum) -> new NotificationPreferences(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getBoolean("email_enabled"),
                        resultSet.getBoolean("sms_enabled"),
                        resultSet.getBoolean("branch_alerts_enabled"),
                        resultSet.getBoolean("decision_email_enabled"),
                        resultSet.getBoolean("decision_sms_enabled"),
                        resultSet.getString("templates"),
                        resultSet.getTimestamp("updated_at").toInstant()),
                clientId);

        return rows.isEmpty() ? null : rows.get(0);
    }
}
