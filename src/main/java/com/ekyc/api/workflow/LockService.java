package com.ekyc.api.workflow;

import com.ekyc.api.workflow.model.CaseLock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The lock on a case — the thing that stops two reviewers acting on the same case at once.
 *
 * <p><strong>THE LOCK IS AN INSERT, AND THE UNIQUE CONSTRAINT IS THE MECHANISM.</strong>
 * Acquiring the lock is an INSERT, and a second INSERT for the same case is refused by the
 * database rather than won by whichever writer happened to be last. A lock service that
 * checked and then inserted would have a window between the check and the insert in which
 * two reviewers both decide they hold the lock — and that window is exactly the
 * simultaneous action the lock exists to prevent. There is no window here, because the
 * constraint IS the decision.
 *
 * <p><strong>THE LOCK ALWAYS HAS A DEADLINE.</strong> A lock without an expiry is a
 * deadlock: if the reviewer closes their laptop, the case is locked forever and nobody
 * can work it. Every lock carries one, and an expired lock is removed rather than
 * ignored — because the unique constraint refuses a second row whatever its expiry, so a
 * case whose lock has lapsed cannot be locked again until the lapsed row is gone.
 *
 * <p><strong>THE REFUSAL DOES NOT NAME THE HOLDER.</strong> The message says the case is
 * busy. A lock that named the reviewer holding it would let one reviewer learn who else
 * is working the queue.
 */
@Service
public class LockService {

    /**
     * How long a reviewer's lock lasts.
     *
     * <p><strong>THE DEFAULT IS A BUSINESS DECISION, AND IT IS WRITTEN DOWN HERE.</strong> A
     * lock that is too short lets a second reviewer start work on a case the first is still
     * reading; one that is too long holds a case hostage after the reviewer has gone. An
     * hour is long enough to read a case file and short enough that a case is not stuck
     * overnight.
     */
    public static final Duration DEFAULT_LOCK_TTL = Duration.ofHours(1);

    private final WorkflowRepository repository;

    private final WorkflowTenantScope tenantScope;

    /**
     * @param repository  the workflow repository
     * @param tenantScope the workflow tenant scope
     */
    public LockService(WorkflowRepository repository, WorkflowTenantScope tenantScope) {
        this.repository = repository;
        this.tenantScope = tenantScope;
    }

    /**
     * Acquires the lock on a case.
     *
     * <p><strong>THE SCOPE DECIDES AND COMMITS; THE REFUSAL IS RAISED AFTERWARDS.</strong> The
     * refusal is raised outside the transaction so that the transaction commits cleanly
     * and the caller is told the case is busy.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param reviewerId    who is taking it
     * @param ttl           how long the lock lasts
     * @return the lock
     */
    public CaseLock acquire(UUID clientId, UUID applicationId, UUID reviewerId, Duration ttl) {
        if (clientId == null) {
            throw new IllegalArgumentException("clientId must not be null");
        }
        if (applicationId == null) {
            throw new IllegalArgumentException("applicationId must not be null");
        }
        if (reviewerId == null) {
            throw new IllegalArgumentException("reviewerId must not be null");
        }

        Duration lifetime = ttl == null ? DEFAULT_LOCK_TTL : ttl;
        if (lifetime.isNegative() || lifetime.isZero()) {
            throw new IllegalArgumentException(
                    "The lock's lifetime must be positive, was: " + lifetime);
        }

        CaseLock[] acquired = tenantScope.inScope(clientId, () -> {
            Instant expiresAt = Instant.now().plus(lifetime);

            // THE EXPIRED LOCK IS REMOVED FIRST.
            //
            // The unique constraint refuses a second row whatever its expiry, so a lapsed
            // lock has to be DELETED before the case can be locked again. Ignoring it
            // instead would leave the case permanently unlocksable.
            repository.deleteExpiredLock(applicationId);

            Optional<UUID> lockId = repository.insertLock(clientId, applicationId, reviewerId,
                    expiresAt);

            if (lockId.isEmpty()) {
                // THE CASE IS LOCKED BY SOMEONE ELSE.
                //
                // The insert did not raise — the conflict was handled in the statement —
                // so the transaction is still usable, and the live lock can be read to
                // tell a LIVE lock from an expired one.
                return new CaseLock[] {null};
            }

            return new CaseLock[] {repository.findLiveLock(applicationId).orElse(null)};
        });

        if (acquired[0] == null) {
            throw new WorkflowExceptions.CaseLocked();
        }

        return acquired[0];
    }

    /**
     * Releases the lock on a case.
     *
     * <p><strong>ONLY THE HOLDER RELEASES IT.</strong> The {@code locked_by} predicate is
     * load-bearing: a reviewer whose lock expired cannot release a lock that a later
     * reviewer has taken.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param reviewerId    who is releasing it
     * @return whether the lock was released
     */
    public boolean release(UUID clientId, UUID applicationId, UUID reviewerId) {
        return tenantScope.inScope(clientId, () -> {
            int released = repository.releaseLock(applicationId, reviewerId);
            return released == 1;
        });
    }

    /**
     * Reads a case's live lock.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @return the lock, or empty if the case is not locked
     */
    public Optional<CaseLock> liveLock(UUID clientId, UUID applicationId) {
        return tenantScope.inScope(clientId, () -> repository.findLiveLock(applicationId));
    }
}
