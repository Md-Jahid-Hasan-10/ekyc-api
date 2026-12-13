package com.ekyc.api.client.model;

import java.time.Instant;

/**
 * One of a bank's branches.
 *
 * <p><strong>THE CODE IS THE IDENTITY, AND THERE IS NO UUID.</strong> The branch's code is
 * the bank's own identifier for it — {@code BRANCH-001}, {@code DHAKA-01}, whatever the bank
 * chooses — and it is the same string that sits in {@code branch_code} on the case, on the
 * review queue and on the record view. The platform does not mint a second identity for
 * the same branch, because a second identity is a second thing that can disagree with the
 * first, and the disagreement would show up as a case whose branch cannot be resolved.
 *
 * <p>So there is no {@code id} field here, and the code is what every reference carries.
 *
 * <p><strong>THE TENANT IS NOT CARRIED EITHER, ON THE ADMIN LIST.</strong> The admin list
 * is the calling tenant's own branches, and the tenant comes from the JWT's claim — so
 * every row in it is the same tenant, and repeating the tenant on each row would be noise.
 *
 * @param code      the bank's identifier for the branch
 * @param name      the branch's name, in Bangla
 * @param nameEn    the branch's name in English, or null
 * @param district  the district the branch is in, or null
 * @param status    ACTIVE or INACTIVE
 * @param createdAt when the branch was created
 * @param updatedAt when the branch was last changed
 */
public record Branch(
        String code,
        String name,
        String nameEn,
        String district,
        String status,
        Instant createdAt,
        Instant updatedAt) {

    /** The branch is offered to customers and can be worked on. */
    public static final String STATUS_ACTIVE = "ACTIVE";

    /**
     * The branch is closed.
     *
     * <p>It is not offered to customers, and it is not deleted either — historical cases
     * still carry its code, and staff may still be assigned to it.
     */
    public static final String STATUS_INACTIVE = "INACTIVE";

    /** Whether this branch is offered to customers right now. */
    public boolean isActive() {
        return STATUS_ACTIVE.equals(status);
    }
}
