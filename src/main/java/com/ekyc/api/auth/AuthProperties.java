package com.ekyc.api.auth;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The auth module's tunables.
 *
 * <p><strong>WHY THE LOCKOUT POLICY IS CONFIGURATION AND NOT A CONSTANT.</strong> The number
 * of failures that locks an account, and how long the lock lasts, are a policy decision a
 * bank may want to differ on — and a policy decision that is baked into a class is a policy
 * decision nobody can change without a redeploy. They are also the two numbers an operator
 * will ask about first ("why is my account locked? for how long?"), so they need to be
 * readable from configuration rather than from a source file.
 *
 * <p><strong>WHY THE TOKEN LIFETIMES ARE HERE AND NOT IN THE JWT PROPERTIES.</strong>
 * {@code ekyc.jwt.*} belongs to the GATEWAY — it configures how the platform VERIFIES a
 * token. {@code ekyc.auth.*} configures how the platform ISSUES one. They are different
 * questions, and the same TTL appearing in two places would be a number that could drift.
 */
@ConfigurationProperties(prefix = "ekyc.auth")
public class AuthProperties {

    /**
     * How long a refresh token is valid.
     *
     * <p>Seven days, per the spec. Long enough that a user does not sign in every day;
     * short enough that a stolen refresh token has a bounded life.
     */
    private Duration refreshTokenTtl = Duration.ofDays(7);

    /**
     * How long a password reset token is valid.
     *
     * <p><strong>MINUTES, NOT DAYS.</strong> A reset token is an opportunity, and the shorter
     * the window the less a token found in a mailbox or a log is worth. A reset token that
     * lives for a week is a week of exposure for a credential that can set a password.
     */
    private Duration passwordResetTokenTtl = Duration.ofMinutes(30);

    /**
     * How long an invitation is open.
     *
     * <p>Days, not weeks. An invitation is a welcome, not a standing offer — and an
     * invitation that sits open for a month is an invitation that has probably been
     * forwarded to somebody it was not meant for.
     */
    private Duration invitationTtl = Duration.ofDays(7);

    /**
     * The number of consecutive failed logins that locks an account.
     */
    private int maxFailedLogins = 5;

    /**
     * How long the lockout lasts.
     *
     * <p><strong>THE LOCKOUT EXPIRES ON ITS OWN.</strong> There is no sweep job and no
     * operator action: the row carries {@code locked_until}, and a lock that has passed is
     * simply not a lock any more. A lock that had to be cleared by a job would still be in
     * force for as long as the job was not running.
     */
    private Duration lockoutDuration = Duration.ofMinutes(15);

    /**
     * The shortest password the platform accepts.
     *
     * <p>Twelve characters. Length is the property that actually matters — a twelve-character
     * passphrase beats an eight-character string with a symbol in it, because it survives
     * the substitution attack that a symbol exists to frustrate.
     */
    private int minimumPasswordLength = 12;

    /**
     * Whether the sandbox profile returns the reset token in the forgot-password response.
     *
     * <p><strong>TRUE IN SANDBOX, FALSE IN PROD, AND THE DIFFERENCE IS THE POINT.</strong>
     *
     * <p>Without this, the sandbox cannot be exercised end to end: there is no email
     * provider wired up, so the token would go nowhere and the reset flow would be
     * untestable.
     *
     * <p>In production this MUST be false. A forgot-password endpoint that returns the reset
     * token to the caller is not a password reset — it is a password SETTER for anybody who
     * knows an email address, and it is the single most catastrophic thing this module
     * could do. The flag defaults to false, and the prod profile states it explicitly, so
     * the safe value is the one that happens if nobody thinks about it.
     */
    private boolean exposeResetToken = false;

    public Duration getRefreshTokenTtl() {
        return refreshTokenTtl;
    }

    public void setRefreshTokenTtl(Duration refreshTokenTtl) {
        this.refreshTokenTtl = refreshTokenTtl;
    }

    public Duration getPasswordResetTokenTtl() {
        return passwordResetTokenTtl;
    }

    public void setPasswordResetTokenTtl(Duration passwordResetTokenTtl) {
        this.passwordResetTokenTtl = passwordResetTokenTtl;
    }

    public Duration getInvitationTtl() {
        return invitationTtl;
    }

    public void setInvitationTtl(Duration invitationTtl) {
        this.invitationTtl = invitationTtl;
    }

    public int getMaxFailedLogins() {
        return maxFailedLogins;
    }

    public void setMaxFailedLogins(int maxFailedLogins) {
        this.maxFailedLogins = maxFailedLogins;
    }

    public Duration getLockoutDuration() {
        return lockoutDuration;
    }

    public void setLockoutDuration(Duration lockoutDuration) {
        this.lockoutDuration = lockoutDuration;
    }

    public int getMinimumPasswordLength() {
        return minimumPasswordLength;
    }

    public void setMinimumPasswordLength(int minimumPasswordLength) {
        this.minimumPasswordLength = minimumPasswordLength;
    }

    public boolean isExposeResetToken() {
        return exposeResetToken;
    }

    public void setExposeResetToken(boolean exposeResetToken) {
        this.exposeResetToken = exposeResetToken;
    }
}
