package com.ekyc.api.workflow.model;

import java.time.Instant;
import java.util.UUID;

/**
 * An advisory lock on a case — the thing that stops two reviewers acting on the same case
 * at once.
 *
 * <p><strong>THE LOCK IS AN INSERT, AND THE UNIQUE CONSTRAINT IS THE MECHANISM.</strong>
 * Acquiring the lock is an INSERT, and a second INSERT for the same case is refused by
 * the database rather than won by whichever writer happened to be last. A lock table with
 * a "check then insert" would have a window between the check and the insert in which two
 * reviewers both decide they hold the lock; the constraint closes that window because
 * there is no window — the constraint is the decision.
 *
 * <p><strong>THE LOCK ALWAYS HAS A DEADLINE.</strong> A lock without an expiry is a
 * deadlock: if the reviewer closes their laptop, the case is locked forever and nobody
 * can work it. The expiry is not defaulted by the database, because a default would be a
 * default nobody chose, and the lifetime of a reviewer's lock is a business decision
 * (MASTER.md task 9.3 sets it).
 *
 * <p><strong>THE LOCK IS NOT A LOCK ON THE VERDICT — IT IS A LOCK ON THE CASE.</strong> It
 * says "this case is being worked right now", so a second reviewer is told the case is
 * busy rather than being allowed to act and then discovering the case was already
 * decided.
 *
 * @param id            the lock's identifier
 * @param clientId      the tenant
 * @param applicationId the case that is locked
 * @param lockedBy      who holds it
 * @param lockedAt      when it was taken
 * @param expiresAt     when it lapses
 */
public record CaseLock(
        UUID id,
        UUID clientId,
        UUID applicationId,
        UUID lockedBy,
        Instant lockedAt,
        Instant expiresAt) {

    /**
     * Whether the lock has lapsed.
     *
     * @param now the current time
     * @return whether the lock has expired
     */
    public boolean isExpired(Instant now) {
        return !now.isBefore(expiresAt);
    }
}
