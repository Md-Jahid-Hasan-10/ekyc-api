package com.ekyc.api.client.model;

import java.time.Instant;

/**
 * One of a bank's branches.
 *
 * <p><strong>THE CODE IS THE IDENTITY, AND THERE IS NO UUID.</strong> The branch's code is
 * the bank's own identifier for it — {@code BRANCH-001}, {@code DHAKA-01}, whatever the bank
 * chooses — and it is the same string that sits in {@code branch_code} on the case, on the
 * review queue and on the record view. The platform does not mint a second identity for the
 * same branch, because a second identity is a second thing that can disagree with the
 * first, and the disagreement would show up as a case whose branch cannot be resolved.
 *
 * <p>So there is no {@code id} field here, and the code is what every reference carries.
 *
 * <p><strong>THE TENANT IS NOT CARRIED EITHER, ON THE ADMIN LIST.</strong> The admin list
 * is the calling tenant's own branches, and the tenant comes from the JWT's claim — so
 * every row in it is the same tenant, and repeating the tenant on each row would be noise.
 *
 * <p><strong>AND THE DISTRICT AND THE THANa ARE THE TWO ANSWERS TO "WHERE IS IT?".</strong>
 * A customer finds a branch by asking which district they are in and which thana of that
 * district — and then picks the branch. So both are carried on the branch, and a branch
 * with no thana is one the platform cannot place: it is not in any thana, and so the
 * customer's cascade can never offer it. Such a branch is LEGACY — it was seeded before
 * the platform knew about thanas — and it is offered to nobody until the administrator
 * gives it a district and a thana.
 *
 * <p><strong>THE CODES AND THE NAMES ARE SEPARATE, AND BOTH ARE CARRIED.</strong> The
 * code is what the platform validates against and what the customer's answer carries; the
 * name is what a human reads. The bank's own free-text district name is kept beside the
 * platform's district code, because "which district" and "how does this bank spell it"
 * are different questions and a bank that spells it differently is not wrong.
 *
 * @param code         the bank's identifier for the branch
 * @param name         the branch's name, in Bangla
 * @param nameEn       the branch's name in English, or null
 * @param district     the district's name as the bank writes it, or null
 * @param districtCode the district's code, or null
 * @param thana        the thana's name, or null
 * @param thanaCode    the thana's code, or null for a legacy branch
 * @param address      the branch's street address, or null
 * @param status       ACTIVE or INACTIVE
 * @param createdAt    when the branch was created
 * @param updatedAt    when the branch was last changed
 */
public record Branch(
        String code,
        String name,
        String nameEn,
        String district,
        String districtCode,
        String thana,
        String thanaCode,
        String address,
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

    /**
     * Whether this branch is one the platform can place.
     *
     * <p><strong>THE BRANCH NEEDS A DISTRICT AND A THANA, AND A LEGACY BRANCH HAS
     * NEITHER.</strong> A branch with no thana is in no thana at all, so the customer's
     * cascade — which offers the bank's branches in the thana they chose — cannot offer it
     * under any answer. Offering it anyway would put a branch in the list of a district it
     * does not name, which is a branch the customer cannot reach.
     *
     * @return true when the branch names both a district and a thana
     */
    public boolean isPlaceable() {
        return districtCode != null && !districtCode.isBlank()
                && thanaCode != null && !thanaCode.isBlank();
    }
}
