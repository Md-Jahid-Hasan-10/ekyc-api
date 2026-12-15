package com.ekyc.api.client;

import com.ekyc.api.auth.model.UserRole;
import java.util.List;
import java.util.UUID;

/**
 * WHO THE SIGNED-IN STAFF MEMBER IS — the one record the dashboard header is drawn from.
 *
 * <p><strong>THE HEADER ASKS "WHO AM I, AND WHERE DO I WORK?" AND THIS IS THE ANSWER.</strong>
 * The bank's name alone is not enough on a screen a maker is working from all day: two
 * people in the same bank, in two different branches, see the same console and must not
 * look as though they are looking at the same queue. So the answer carries the role — the
 * word the person recognises — and the branch the person works at.
 *
 * <p><strong>THE ROLE IS A CODE AND A LABEL, AND BOTH ARE SENT.</strong> The code is what
 * the console branches on — the navigation, the guards, the landing page after a sign-in —
 * and the label is what it prints. The console does not have to invent a name for a role
 * it was handed, and it does not have to keep that invention in step with the server's.
 *
 * <p><strong>AND THE BRANCH CARRIES ITS OWN DETAILS, NOT JUST ITS CODE.</strong> A code
 * is what the machine joins on; a name is what a person reads. The branch's name, its
 * code, the district and the thana it sits in are all here, so the console can print
 * "Rangpur Sadar Branch (BR002)" without a second round trip — and without the console
 * holding a privilege to read the bank's branch table, which it does not have.
 *
 * <p><strong>A DEACTIVATED BRANCH IS STILL THE BRANCH.</strong> A bank may close a
 * branch, and the maker who worked there still works there — the branch is where their
 * queue is. So the branch is returned with a flag saying it is no longer open, rather
 * than being hidden. A maker whose branch closed must still be able to log in and be
 * told which branch they are at; what they must not be told is that they are at no
 * branch at all.
 *
 * @param userId     the staff member's identifier
 * @param email      the address they sign in with
 * @param displayName the name to show, or null when only the email is known
 * @param roles      the roles they hold, as codes
 * @param roleLabels the roles they hold, as the words a person reads
 * @param tenantId   the bank they work for, or null for a platform administrator
 * @param tenantName the bank's display name, or null for a platform administrator
 * @param branch     the branch they are assigned to, or null
 */
public record CurrentStaffMember(
        UUID userId,
        String email,
        String displayName,
        List<String> roles,
        List<String> roleLabels,
        UUID tenantId,
        String tenantName,
        AssignedBranch branch) {

    /**
     * A staff member, with the lists guaranteed non-null.
     *
     * @param userId      the staff member's identifier
     * @param email       the address they sign in with
     * @param displayName the name to show, or null
     * @param roles       the roles they hold, as codes
     * @param roleLabels  the roles they hold, as labels
     * @param tenantId    the bank they work for, or null
     * @param tenantName  the bank's display name, or null
     * @param branch      the branch they are assigned to, or null
     */
    public CurrentStaffMember {
        roles = roles == null ? List.of() : List.copyOf(roles);
        roleLabels = roleLabels == null ? List.of() : List.copyOf(roleLabels);
    }

    /**
     * The one role the person holds, when they hold exactly one.
     *
     * <p><strong>THE HEADER SHOWS ONE ROLE, AND A PERSON WHO HOLDS TWO IS A REAL CASE.</strong>
     * A bank may make one person both a maker and a checker — the four-eyes rule is about
     * the CASE being decided by two people, not about a person holding one capability.
     * The header has room for one word, so the person's FIRST role is the one shown, and
     * the full list is sent so that the console can show more if it has somewhere to put
     * it.
     *
     * @return the primary role's code, or null when they hold none
     */
    public String primaryRole() {
        return roles.isEmpty() ? null : roles.get(0);
    }

    /**
     * The one role the person holds, when they hold exactly one.
     *
     * @return the primary role's label, or null when they hold none
     */
    public String primaryRoleLabel() {
        return roleLabels.isEmpty() ? null : roleLabels.get(0);
    }

    /**
     * THE BRANCH A STAFF MEMBER IS ASSIGNED TO — what a human reads.
     *
     * @param code         the branch's code
     * @param name         the branch's name
     * @param districtName the district the branch sits in, or null
     * @param thanaName    the thana the branch sits in, or null
     * @param active       whether the branch is still open
     */
    public record AssignedBranch(
            String code,
            String name,
            String districtName,
            String thanaName,
            boolean active) {

        /**
         * The branch's code as the database stores it, which is the tenant's own key.
         *
         * <p><strong>THERE IS NO BRANCH ID, BECAUSE THERE IS NO SINGLE ONE.</strong> A
         * branch is identified by its code WITHIN its bank, and two banks may both call
         * theirs "BR001". So the code is the identity and the bank is implied by the
         * tenant the answer was read in.
         *
         * @return the branch's code
         */
        public String id() {
            return code;
        }
    }

    /**
     * The label for a role code, when the code is one this platform knows.
     *
     * @param code the role code
     * @return the label, or the code itself when the platform does not know the role
     */
    public static String labelFor(String code) {
        try {
            return UserRole.valueOf(code).label();
        } catch (IllegalArgumentException unknown) {
            // A ROLE THIS BUILD DOES NOT KNOW IS STILL A ROLE, AND ITS CODE IS BETTER
            // THAN NOTHING. The console shows the code, and the person still sees that
            // they are somebody.
            return code;
        }
    }
}
