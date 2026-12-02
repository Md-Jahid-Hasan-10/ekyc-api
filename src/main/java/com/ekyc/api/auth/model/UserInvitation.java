package com.ekyc.api.auth.model;

import java.time.Instant;
import java.util.UUID;

/**
 * An invitation to join a tenant.
 *
 * <p><strong>THERE IS NO PASSWORD ON THIS RECORD, AND THERE MUST NEVER BE ONE.</strong>
 *
 * <p>An invitation is a credential that travels by email. If it carried a password, then
 * whoever handled the email — the mail server, the provider, a backup of the mailbox, a
 * forward to a colleague — would hold a password. And the password would be one the INVITEE
 * never chose: a password the bank generated, so it would have to be written down somewhere,
 * and every place it was written down is a place it can leak from. A password the user chose
 * themselves, on a device they control, never exists anywhere but in that user's head.
 *
 * <p>So the invitation carries a TOKEN, and the password is set by the INVITEE through the
 * forced-password-change flow. The schema agrees — {@code auth.user_invitations} has no
 * {@code password_hash} column, and adding one would be the defect.
 *
 * @param id         the row's identifier
 * @param clientId   the tenant the invitation is for
 * @param email      the invited address
 * @param role       the role the invitee will hold once they accept
 * @param invitedBy  the staff user who sent it, or null if they have since been deleted
 * @param tokenHash  the SHA-256 of the invitation token — NEVER the token itself
 * @param expiresAt  when the invitation stops being acceptable
 * @param acceptedAt when it was accepted, or null if it is still open
 * @param createdAt  when it was issued
 */
public record UserInvitation(
        UUID id,
        UUID clientId,
        String email,
        String role,
        UUID invitedBy,
        String tokenHash,
        Instant expiresAt,
        Instant acceptedAt,
        Instant createdAt) {

    /**
     * Whether the invitation may still be accepted right now.
     *
     * @param now the current time
     * @return true if the invitation is open and unexpired
     */
    public boolean isOpenAt(Instant now) {
        return acceptedAt == null && expiresAt != null && expiresAt.isAfter(now);
    }
}
