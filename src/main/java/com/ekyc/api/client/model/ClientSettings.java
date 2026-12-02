package com.ekyc.api.client.model;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A tenant's settings — the row that holds the operational knobs.
 *
 * <p><strong>ONE ROW PER TENANT, STRUCTURALLY.</strong> The primary key IS the tenant's id,
 * so the row cannot exist without its tenant and cannot exist twice. That is why the RLS
 * policy is {@code id = <tenant>} and not {@code client_id = <tenant>} — see decision
 * <strong>D64</strong>.
 *
 * @param clientId                the tenant
 * @param allowedFrameOrigins     the origins allowed to frame this tenant's pages
 * @param sessionExpiryDays       how long a customer session lives
 * @param reKycIntervalDays       how often a customer must re-verify
 * @param branchSelectionMode     CUSTOMER_SELECT, AUTO_ASSIGN or FIXED
 * @param enforcePhoneUniqueness  whether one phone may back more than one customer
 * @param notificationPreferencesId the preferences row, or null
 * @param createdAt               when the row was created
 * @param updatedAt               when the row was last changed
 */
public record ClientSettings(
        UUID clientId,
        List<String> allowedFrameOrigins,
        int sessionExpiryDays,
        int reKycIntervalDays,
        String branchSelectionMode,
        boolean enforcePhoneUniqueness,
        UUID notificationPreferencesId,
        Instant createdAt,
        Instant updatedAt) {

    public ClientSettings {
        allowedFrameOrigins = allowedFrameOrigins == null
                ? List.of()
                : List.copyOf(allowedFrameOrigins);
    }

    public static final String BRANCH_CUSTOMER_SELECT = "CUSTOMER_SELECT";

    public static final String BRANCH_AUTO_ASSIGN = "AUTO_ASSIGN";

    public static final String BRANCH_FIXED = "FIXED";
}
