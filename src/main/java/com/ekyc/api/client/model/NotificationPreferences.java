package com.ekyc.api.client.model;

import java.time.Instant;
import java.util.UUID;

/**
 * A tenant's notification preferences — the CHANNEL SELECTORS.
 *
 * <p><strong>THERE IS NO "DO WE NOTIFY AT ALL" SWITCH HERE, AND ADDING ONE WOULD BE THE
 * DEFECT.</strong> Whether the customer is told about a decision at all is
 * {@code notify_customer_on_decision} in {@link ClientCompliancePolicies}. The two
 * {@code decision_*_enabled} fields here say WHICH CHANNEL a notification uses — they do not
 * decide whether there is one.
 *
 * <p>Two switches that both said "do we notify" would be able to disagree with each other,
 * and a disagreement means we notify a customer the bank asked us not to notify. One source
 * of truth: the switch lives in the compliance table, the channel selectors live here.
 * Decision <strong>D65</strong>.
 *
 * @param id                     the row's identifier
 * @param clientId               the tenant
 * @param emailEnabled           whether the tenant wants email at all
 * @param smsEnabled             whether the tenant wants SMS at all
 * @param branchAlertsEnabled    always true — an operational alert, not a preference
 * @param decisionEmailEnabled   whether a decision notification uses EMAIL
 * @param decisionSmsEnabled     whether a decision notification uses SMS
 * @param templates              the tenant's template overrides, or null
 * @param updatedAt              when the row was last changed
 */
public record NotificationPreferences(
        UUID id,
        UUID clientId,
        boolean emailEnabled,
        boolean smsEnabled,
        boolean branchAlertsEnabled,
        boolean decisionEmailEnabled,
        boolean decisionSmsEnabled,
        String templates,
        Instant updatedAt) {
}
