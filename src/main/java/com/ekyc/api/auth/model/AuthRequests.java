package com.ekyc.api.auth.model;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

/**
 * The remaining request bodies, in one file.
 *
 * <p>They are grouped because they are all small, all credential-shaped, and all read
 * together when reviewing what the auth module accepts. Splitting five three-line records
 * across five files would be five files of navigation for no gain.
 *
 * <p><strong>WHY EVERY ONE OF THEM IS A DISTINCT TYPE.</strong> A single "AuthRequest" with
 * every field optional would accept a request with a new password and no token, and the
 * failure would be a null pointer somewhere in the service rather than a 400 at the edge.
 * Distinct types make the shape of each endpoint part of its signature.
 */
public final class AuthRequests {

    private AuthRequests() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The refresh request — the opaque refresh token as presented.
     *
     * @param refreshToken the token
     */
    public record Refresh(@NotBlank String refreshToken) {
    }

    /**
     * The logout request — the refresh token to revoke.
     *
     * @param refreshToken the token
     */
    public record Logout(@NotBlank String refreshToken) {
    }

    /**
     * The change-password request.
     *
     * <p><strong>WHY THE CURRENT PASSWORD IS REQUIRED AND NOT JUST THE NEW ONE.</strong>
     * The endpoint is authenticated by the access token, so the caller already holds a
     * credential. Requiring the current password as well is what makes a stolen access token
     * insufficient: with it, an attacker who steals a token still cannot change the
     * password and take the account over permanently.
     *
     * <p>The one case where it is not required is the FIRST password — a user accepting an
     * invitation has no password to present, because an invitation never carries one.
     * That case goes through {@link AcceptInvite}, not through this request.
     *
     * @param currentPassword the password as it is now
     * @param newPassword     the password to set
     */
    public record ChangePassword(
            @NotBlank String currentPassword,
            @NotBlank String newPassword) {
    }

    /**
     * The forgot-password request.
     *
     * <p>Carries the tenant for the same reason the login request does — the same address may
     * exist at two tenants, and a reset must not resolve to both.
     *
     * @param clientId the tenant
     * @param email    the address to reset
     */
    public record ForgotPassword(
            @NotNull UUID clientId,
            @NotBlank @Email String email) {
    }

    /**
     * The reset-password request — consume a reset token and set a new password.
     *
     * @param resetToken  the reset token as presented
     * @param newPassword the password to set
     */
    public record ResetPassword(
            @NotBlank String resetToken,
            @NotBlank String newPassword) {
    }

    /**
     * The accept-invitation request — set the FIRST password.
     *
     * <p><strong>THERE IS NO INVITER-SUPPLIED PASSWORD IN THIS REQUEST, AND THERE MUST NOT
     * BE.</strong> The invitation carries a token; the password here is one the INVITEE chose,
     * on a device they control. If this record had an "initialPassword" field that the bank
     * had generated, the whole forced-password-change design would be bypassed at the moment
     * of acceptance — and the password would be one the bank had to write down.
     *
     * @param invitationToken the invitation token as presented
     * @param password        the password the invitee has chosen
     */
    public record AcceptInvite(
            @NotBlank String invitationToken,
            @NotBlank String password) {
    }

    /**
     * The bank administrator's sign-up request.
     *
     * <p><strong>THERE IS NO INVITATION TOKEN HERE, AND THAT IS THE POINT.</strong> The
     * platform administrator typed this person's address when the bank was created, and that
     * is the whole proof — so the address identifies the bank and the person proves they
     * own it by choosing a password. A token field would put a second, unnecessary secret
     * between a bank administrator and their own bank.
     *
     * <p><strong>THE PASSWORD IS ONE THE ADMINISTRATOR CHOSE.</strong> Not one the platform
     * generated, and not one the platform had to write down and hand over — the same rule
     * that governs the invitation flow, and for the same reason.
     *
     * @param email    the address the bank registered for its administrator
     * @param password the password the administrator has chosen
     */
    public record TenantSignUp(
            @NotBlank @Email String email,
            @NotBlank String password) {
    }

    /**
     * The invitation request — invite a staff member to the calling tenant.
     *
     * <p><strong>THERE IS NO INVITER-SUPPLIED PASSWORD IN THIS REQUEST EITHER, AND THERE
     * MUST NOT BE.</strong> The invitation carries a token and the invitee sets their own
     * password through the accept-invite flow. A field here would mean the bank generated a
     * password, wrote it down, and sent it — and every one of those places is a place it can
     * leak from. The record is structurally incapable of carrying one.
     *
     * <p><strong>ONE ROLE PER INVITATION.</strong> {@code auth.user_roles} has
     * {@code UNIQUE (user_id, role)}, and a person who holds both MAKER and CHECKER defeats
     * the four-eyes rule on every case they touch. The staffing matrix assigns roles per
     * person, and this endpoint honours that by asking for one role — so the separation is
     * something the API cannot express away by accident.
     *
     * <p><strong>AND THE TENANT IS NOT IN THIS RECORD.</strong> The tenant comes from the
     * caller's token. A caller that could name its own tenant could invite staff into
     * another bank's tenant — and the invited staff would then be a reviewer there.
     *
     * <p><strong>AND THE BRANCH IS HERE, NULLABLE, BECAUSE THE RULE DEPENDS ON THE
     * ROLE.</strong> A MAKER or a CHECKER must be hired at a branch — a queue with no
     * branch is a queue nobody can be routed to. A TENANT_ADMIN must not have one: they
     * administer every branch, so a branch on them would be a lie. A field-level
     * annotation cannot see another field, so the rule is enforced where both values are
     * — in the service.
     *
     * @param email      the address to invite
     * @param role       the role the invitee will hold
     * @param branchCode the branch they are hired at, or null for an administrator
     */
    public record Invite(
            @NotBlank @Email String email,
            @NotBlank String role,
            String branchCode) {
    }
}
