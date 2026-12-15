package com.ekyc.api.client.model;

import com.ekyc.contracts.envelope.Environment;
import java.time.Instant;
import java.util.UUID;

/**
 * A tenant — the bank that uses the platform.
 *
 * <p><strong>THE ROW IS THE TENANT, NOT A ROW BELONGING TO IT.</strong> Every other table in
 * the {@code client} schema carries a {@code client_id} that POINTS AT a tenant, and their
 * RLS policy is {@code client_id = <tenant>}. This table's primary key IS the tenant's id,
 * so its policy is {@code id = <tenant>}. Getting the two the wrong way round is not
 * cosmetic: a policy of {@code id = <tenant>} on a table whose id is a generated uuid
 * matches NOTHING, and the tenant would never see its own row — an empty result rather than
 * an error. See decision <strong>D64</strong>.
 *
 * @param id            the tenant's identifier
 * @param name          the bank's name
 * @param environment   the environment the tenant lives in
 * @param status        ACTIVE or SUSPENDED
 * @param contactEmail  the bank's contact address, or null
 * @param createdAt     when the tenant was created
 * @param updatedAt     when the tenant was last changed
 * @param isPlatform    whether this tenant IS the platform tenant itself
 */
public record Client(
        UUID id,
        String name,
        Environment environment,
        String status,
        String contactEmail,
        Instant createdAt,
        Instant updatedAt,
        boolean isPlatform) {

    /** A suspended tenant can still AUTHENTICATE — every business operation is refused. */
    public static final String STATUS_ACTIVE = "ACTIVE";

    public static final String STATUS_SUSPENDED = "SUSPENDED";

    /**
     * Whether this tenant may perform business operations.
     *
     * @return true when the tenant is active
     */
    public boolean isActive() {
        return STATUS_ACTIVE.equals(status);
    }
}
