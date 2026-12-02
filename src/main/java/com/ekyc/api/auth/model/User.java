package com.ekyc.api.auth.model;

import java.time.Instant;
import java.util.UUID;

/**
 * A staff user — the bank's employee who signs in to the dashboard.
 *
 * <p><strong>THE PASSWORD HASH IS ON THIS RECORD, AND THIS RECORD IS NEVER SERIALISED.</strong>
 *
 * <p>The model carries the hash because the login path needs it: the presented password is
 * hashed with the user's salt and compared against it. But no response ever returns a
 * {@code User}. The login endpoint returns a dedicated {@link LoginResponse} that carries
 * exactly three fields, and the reason is not tidiness — a serialised {@code User} puts an
 * Argon2id hash on the wire, and a hash on the wire is a credential on the wire.
 *
 * <p>The record is a plain carrier and nothing more. It has no Jackson annotations, so if
 * somebody did return it, Jackson would serialise every accessor — including
 * {@code passwordHash}. The type system does not prevent that; the module's own tests do.
 *
 * @param id                 the user's identifier
 * @param clientId           the tenant the user belongs to
 * @param email              the login address
 * @param passwordHash       the Argon2id hash — NEVER returned to a caller
 * @param mustChangePassword true until the user has chosen their own password
 * @param status             ACTIVE or DEACTIVATED
 * @param failedLoginCount   consecutive failed logins
 * @param lockedUntil        when the lockout expires, or null
 * @param tokenVersion       the version every outstanding access token must match
 * @param lastLoginAt        the last successful login, or null
 */
public record User(
        UUID id,
        UUID clientId,
        String email,
        String passwordHash,
        boolean mustChangePassword,
        String status,
        int failedLoginCount,
        Instant lockedUntil,
        int tokenVersion,
        Instant lastLoginAt) {

    /**
     * Whether the account is locked right now.
     *
     * <p>The lockout is TIME-BASED, so this is a comparison against the clock rather than a
     * flag on the row. A lock that expires on its own needs no operator action and no sweep
     * job — and a lock that had to be cleared by a job would still be in force for as long as
     * the job was not running.
     *
     * @param now the current time
     * @return true if the account is locked
     */
    public boolean isLockedAt(Instant now) {
        return lockedUntil != null && lockedUntil.isAfter(now);
    }
}
