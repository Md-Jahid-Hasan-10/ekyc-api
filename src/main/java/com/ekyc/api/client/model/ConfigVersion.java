package com.ekyc.api.client.model;

import com.ekyc.contracts.config.ConfigVersionPayload;
import java.time.Instant;
import java.util.UUID;

/**
 * One version of a tenant's configuration.
 *
 * <p><strong>THREE STATES, NOT TWO, AND THE THIRD IS THE COMMON ONE.</strong> A version
 * moves DRAFT → PUBLISHED, and later a NEW version is published and the old one becomes
 * ARCHIVED. ARCHIVED is not "not published": an archived version WAS published — customers
 * were verified under it — and it is no longer the one new flows start on. Collapsing that
 * into a boolean {@code published} would make an archived version indistinguishable from a
 * draft that was never published, and the audit question "was this customer verified under a
 * published configuration?" would become unanswerable.
 *
 * <p><strong>THE RULES DIFFER BY STATE, AND THAT IS WHY THE STATES EXIST.</strong> A DRAFT
 * is EDITABLE. A PUBLISHED version is IMMUTABLE — task 4.14 refuses an update to it. An
 * ARCHIVED version is immutable too, but it is also not the one new flows start on.
 *
 * @param id          the version's identifier
 * @param clientId    the tenant whose configuration this is
 * @param version     the version number, counting up from 1 within the tenant
 * @param status      DRAFT, PUBLISHED or ARCHIVED
 * @param payload     the configuration snapshot
 * @param publishedAt when it became the one new flows start on, or null
 * @param publishedBy who published it, or null
 * @param createdAt   when it was drafted
 * @param createdBy   who drafted it
 */
public record ConfigVersion(
        UUID id,
        UUID clientId,
        int version,
        String status,
        ConfigVersionPayload payload,
        Instant publishedAt,
        UUID publishedBy,
        Instant createdAt,
        UUID createdBy) {

    public static final String STATUS_DRAFT = "DRAFT";

    public static final String STATUS_PUBLISHED = "PUBLISHED";

    public static final String STATUS_ARCHIVED = "ARCHIVED";

    /**
     * Whether this version may still be edited.
     *
     * @return true only for a draft
     */
    public boolean isEditable() {
        return STATUS_DRAFT.equals(status);
    }

    /**
     * Whether this version is the one new flows start on.
     *
     * @return true only for the published version
     */
    public boolean isActive() {
        return STATUS_PUBLISHED.equals(status);
    }
}
