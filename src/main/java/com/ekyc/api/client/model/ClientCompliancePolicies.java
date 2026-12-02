package com.ekyc.api.client.model;

import java.time.Instant;
import java.util.UUID;

/**
 * A tenant's compliance policies — the floors, and the two notification switches.
 *
 * <p><strong>THE FLOORS ARE NOT CONFIGURABLE, AND THAT IS ENFORCED IN APPLICATION CODE.</strong>
 * {@code consentRequired}, {@code phoneOtpRequired} and {@code fourEyesRequired} may not be
 * disabled. A write that would disable one is REJECTED — not silently ignored, which would
 * leave the caller believing the change had been applied. See
 * {@link com.ekyc.api.client.CompliancePolicyService}.
 *
 * <p><strong>THE TWO NOTIFICATION SWITCHES ARE INDEPENDENT.</strong> Turning the customer one
 * off must not affect the bank one: the bank still needs the webhook even when it takes over
 * customer messaging. Decision <strong>D25</strong>.
 *
 * @param clientId                  the tenant
 * @param screeningMandatory        whether screening is part of this tenant's flow
 * @param screeningOnRiskOnly       whether screening applies only when risk demands it
 * @param documentRetentionDays     how long documents are kept
 * @param auditRetentionDays        how long audit records are kept
 * @param consentRequired           whether the customer must give explicit consent
 * @param phoneOtpRequired          whether a phone OTP is required
 * @param fourEyesRequired          whether a case needs a second approver
 * @param notifyBankOnDecision      whether the BANK is told when a decision is made
 * @param notifyCustomerOnDecision  whether the CUSTOMER is told when a decision is made
 * @param updatedAt                 when the row was last changed
 */
public record ClientCompliancePolicies(
        UUID clientId,
        boolean screeningMandatory,
        boolean screeningOnRiskOnly,
        int documentRetentionDays,
        int auditRetentionDays,
        boolean consentRequired,
        boolean phoneOtpRequired,
        boolean fourEyesRequired,
        boolean notifyBankOnDecision,
        boolean notifyCustomerOnDecision,
        Instant updatedAt) {

    /**
     * The retention floor, in days — five years.
     *
     * <p>The regulatory floor for KYC records in most of the jurisdictions this platform
     * serves. A tenant may keep records for LONGER; a tenant may not keep them for less.
     */
    public static final int RETENTION_FLOOR_DAYS = 1825;
}
