package com.ekyc.api.auth;

import java.util.UUID;

/**
 * Asks for the three facts the dashboard header draws.
 *
 * <p><strong>WHY THIS IS AN INTERFACE AND NOT A DIRECT DEPENDENCY.</strong> The same
 * boundary {@link BranchAvailability} draws, for the same reason. The bank's name and the
 * branch's name live in {@code client}, on the CLIENT pool; the login lives in
 * {@code auth}, on the AUTH pool, and neither database role may read the other's schema.
 *
 * <p>And the package direction matters: the {@code client} package already depends on the
 * {@code auth} package. So the question is asked THROUGH THIS INTERFACE — declared in the
 * auth package, implemented in the client package — and the dependency still runs one way.
 *
 * <p><strong>WHY THE ANSWER IS A SMALL RECORD AND NOT THE BRANCH ROW.</strong> The header
 * needs three things and no more: the bank's name, the branch's name, and the branch's
 * code. Handing the auth module a whole row from a schema it is not allowed to read would
 * put a second decision — what a person reads — in two places.
 */
public interface LoginProfile {

    /**
     * The facts the dashboard header draws.
     *
     * <p><strong>EVERY FIELD MAY BE ABSENT, AND EACH ABSENCE IS A FACT.</strong> A platform
     * administrator works for every bank, so they have no bank and no branch. An
     * administrator works for one bank but at no branch. A maker whose branch was closed
     * still works at that branch, so the branch is still named — and the answer says
     * whether it is open.
     *
     * @param bankName   the bank's display name, or null when there is no single bank
     * @param branchCode the branch's code, or null when the person is at no branch
     * @param branchName the branch's name, or null
     */
    record Profile(String bankName, String branchCode, String branchName) {
    }

    /**
     * The facts about the person who has just signed in.
     *
     * <p><strong>THE ROLES ARE PASSED IN, AND NOT READ HERE.</strong> The roles live in
     * {@code auth.user_roles}, on the AUTH pool, and the caller is the auth module — which
     * can read them and has already read them for the token. Reading them again on the
     * other side of the boundary would mean a second reader for the same table, and would
     * make the implementation depend on the very service that is asking it the question.
     *
     * <p><strong>AND THE TENANT IS PART OF THE LOOKUP, NOT JUST OF THE SCOPE.</strong> A
     * branch code is only unique within a bank — two banks may both have a
     * {@code BRANCH-001} — so a lookup that omitted the tenant would find another bank's
     * branch and call it this bank's.
     *
     * @param clientId the tenant
     * @param userId   the staff member
     * @param roles    the roles the person holds, read from the table
     * @return the facts, with whatever is absent left absent
     */
    Profile profileOf(UUID clientId, UUID userId, java.util.List<String> roles);
}
