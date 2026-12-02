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
}
