package com.ekyc.api.auth;

import java.util.UUID;

/**
 * Asks whether a branch is one a tenant currently offers.
 *
 * <p><strong>WHY THIS IS AN INTERFACE AND NOT A DIRECT DEPENDENCY ON THE BRANCH
 * REPOSITORY.</strong> The branches live in {@code client.tenant_branches}, on the CLIENT
 * pool; the invitations live in {@code auth}, on the AUTH pool. The two schemas have
 * different database roles and neither role can read the other's schema.
 *
 * <p><strong>AND THE PACKAGE DIRECTION MATTERS.</strong> The {@code client} package already
 * depends on the {@code auth} package — {@code PlatformClientService} uses
 * {@code InvitationService}. So if the auth module reached straight into
 * {@code com.ekyc.api.client.BranchRepository}, the two packages would depend on each other,
 * and a cycle between packages is a cycle between the beans that implement them.
 *
 * <p>So the question is asked THROUGH THIS INTERFACE, which is declared in the auth package
 * and implemented in the client package. The dependency still runs one way — client to auth
 * for the implementation, auth to nothing at all for the declaration — and the answer comes
 * back across the boundary as a boolean rather than as a row.
 *
 * <p><strong>WHY A BOOLEAN AND NOT THE BRANCH.</strong> The caller asks one question: "may
 * this person be assigned to this branch?" The answer is yes or no. Returning the row would
 * mean handing the auth module a row from a schema it is not allowed to read, and would put
 * a second decision (what to do with a closed branch) in two places.
 */
public interface BranchAvailability {

    /**
     * Whether a branch is one the tenant currently offers.
     *
     * <p><strong>THIS IS THE QUESTION THE CUSTOMER'S CHOICE IS JUDGED AGAINST TOO, AND IT
     * IS THE SAME QUESTION ON PURPOSE.</strong> A branch a customer may choose and a branch a
     * maker may work at are the same set of places. If they were two sets, the customer could
     * apply at a place that no maker could ever pick up the case.
     *
     * @param clientId the tenant
     * @param code     the branch's code
     * @return true when the branch exists, belongs to this tenant, and is open
     */
    boolean isOpenBranch(UUID clientId, String code);
}
