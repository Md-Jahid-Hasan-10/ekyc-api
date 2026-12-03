package com.ekyc.api.workflow;

import com.ekyc.api.workflow.model.CaseLock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 *
 * <p><strong>AND THERE IS A REDIS LOCK IN FRONT OF THIS ONE, WHICH IS A FAST PATH AND NOT
 * A SECOND AUTHORITY.</strong> Task 9.3 asks for both, and workflow.md §6.2 is the
 * authority on the order:
 *
 * <pre>
 *      ├─ Redis advisory lock (TTL 10–15 min, renewed on activity)
 *      ├─ Write workflow.case_locks
 *      └─ Revalidate against durable DB state  ← the source of truth
 * </pre>
 *
 * <p>So Redis goes first, and it earns its place by REFUSING EARLY: a reviewer who cannot
 * take the Redis lock is told the case is busy without a transaction, without a row
 * written, and without contending for the lock row. That is a latency and contention
 * optimisation and nothing more — **the database lock below is still what prevents a double
 * decision**, because it is the thing that is written down and arbitrated by a constraint.
 *
 * <p><strong>AND IF REDIS IS DOWN, THE BEHAVIOUR DEGRADES AND CORRECTNESS DOES NOT.</strong>
 * The Redis lock returns {@link RedisAdvisoryLock.Outcome#UNAVAILABLE} rather than
 * throwing, and this service proceeds to the database lock, which still refuses a
 * genuinely-held case. workflow.md §9.4: *"Redis down | Advisory locks unavailable. The
 * database remains the source of truth | Degraded locking, still correct."*
 */
@Service
public class LockService {

    private static final Logger log = LoggerFactory.getLogger(LockService.class);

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
     * The Redis fast path. Optional — when it is absent the service goes straight to the
     * database lock, which is the authority and is sufficient on its own.
     *
     * <p>Optional because a test that exercises the database lock does not need a Redis,
     * and because "Redis is not the source of truth" has to mean that the service still
     * works when Redis is not there at all.
     */
    private final RedisAdvisoryLock advisoryLock;

    /**
     * The Redis tokens this service is holding, by the case they belong to.
     *
     * <p><strong>THE TOKEN IS KEPT BY CASE, NOT BY CALLER.</strong> The release is asked to
     * give a CASE back, and it is the case that names the token. So the map is keyed by the
     * case's identifier, and a lock with no entry in it — because Redis was down, or
     * because the advisory lock was never taken — simply has nothing to release.
     */
    private final Map<UUID, String> advisoryTokens = new ConcurrentHashMap<>();

    /**
     * @param repository   the workflow repository
     * @param tenantScope  the workflow tenant scope
     */
    public LockService(WorkflowRepository repository, WorkflowTenantScope tenantScope) {
        this(repository, tenantScope, null);
    }

    /**
     * The production constructor.
     *
     * <p><strong>THE REDIS FAST PATH IS INJECTED, NOT FOUND.</strong> It is a bean, so the
     * service that needs it is given it — and a test that wants the database lock on its own
     * uses the two-argument constructor, which is how the tests that do not need a Redis are
     * written without one.
     *
     * @param repository   the workflow repository
     * @param tenantScope  the workflow tenant scope
     * @param advisoryLock the Redis fast path
     */
    @org.springframework.beans.factory.annotation.Autowired
    public LockService(WorkflowRepository repository, WorkflowTenantScope tenantScope,
            RedisAdvisoryLock advisoryLock) {
        this.repository = repository;
        this.tenantScope = tenantScope;
        this.advisoryLock = advisoryLock;
    }

    /**
     * Acquires the lock on a case.
     *
     * <p><strong>THE SCOPE DECIDES AND COMMITS; THE REFUSAL IS RAISED AFTERWARDS.</strong> The
     * refusal is raised outside the transaction so that the transaction commits cleanly
     * and the caller is told the case is busy.
     *
     * <p><strong>AND THE REDIS FAST PATH REFUSES WITHOUT TOUCHING THE DATABASE.</strong> When
     * the advisory lock is held by somebody else, this method throws the refusal straight
     * away — no transaction, no row written, no contention. When Redis is unavailable, the
     * service proceeds to the database lock, which is the authority.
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

        // THE FAST PATH GOES FIRST.
        //
        // The Redis lock can only REFUSE. It never authorises — the database lock below is
        // what actually grants, and it is the thing that is written down.
        String advisoryToken = null;

        if (advisoryLock != null) {
            RedisAdvisoryLock.Acquisition acquisition = advisoryLock.tryAcquire(applicationId);

            if (acquisition.outcome() == RedisAdvisoryLock.Outcome.HELD_BY_OTHER) {
                // SOMEBODY ELSE HAS THE CASE.
                //
                // The refusal happens here, without a transaction and without touching the
                // database. The case's status is not read either — a reviewer who is
                // refused does not need to know what state the case is in.
                throw new WorkflowExceptions.CaseLocked();
            }

            if (acquisition.outcome() == RedisAdvisoryLock.Outcome.ACQUIRED) {
                advisoryToken = acquisition.token();
            }

            // UNAVAILABLE: Redis could not be reached. The fast path declines to answer,
            // so the database lock decides — which is exactly what it is for.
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
            // THE DATABASE LOCK REFUSED, SO THE CALLER NEVER GOT THE CASE.
            //
            // The Redis lock has to be given back, or the case would stay refused at the
            // fast path until its lease expired — while the caller holds no lock at all.
            // That is a deadlock the Redis lock would have caused, and the release is
            // compare-and-delete against this caller's own token, so it can only ever
            // release THIS acquisition.
            releaseAdvisory(applicationId, advisoryToken);

            throw new WorkflowExceptions.CaseLocked();
        }

        // THE CALLER HOLDS BOTH LOCKS.
        //
        // The advisory token is remembered against the case, so that the release can find
        // it — and so that a caller releasing a case it does not hold cannot release
        // somebody else's advisory lock either.
        if (advisoryToken != null) {
            advisoryTokens.put(applicationId, advisoryToken);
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
     * <p><strong>AND THE ADVISORY LOCK IS RELEASED TOO, WITH A COMPARE-AND-DELETE.</strong> A
     * blind delete would remove a lock a later reviewer had taken after this one's lease
     * expired. The release is best-effort: if Redis is unreachable, the key expires on its
     * own lease and the database lock is already gone.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param reviewerId    who is releasing it
     * @return whether the lock was released
     */
    public boolean release(UUID clientId, UUID applicationId, UUID reviewerId) {
        boolean released = tenantScope.inScope(clientId, () -> {
            int count = repository.releaseLock(applicationId, reviewerId);
            return count == 1;
        });

        if (released) {
            // THE ADVISORY TOKEN IS TAKEN OUT ONLY WHEN THE ROW WAS ACTUALLY RELEASED.
            //
            // If the database lock was not the caller's to release, then the caller did
            // not hold the case, and the advisory lock it took belongs to the holder —
            // not to this caller. Releasing it would hand the case to two reviewers at
            // once, which is the exact failure both locks exist to prevent.
            String advisoryToken = advisoryTokens.remove(applicationId);

            if (advisoryToken != null) {
                advisoryLock.release(applicationId, advisoryToken);
            }
        }

        return released;
    }

    /**
     * Gives the advisory lock back, if this service is holding it.
     *
     * <p><strong>THE RELEASE IS A COMPARE-AND-DELETE AGAINST THIS CALLER'S OWN TOKEN.</strong>
     * A blind delete would remove a lock that a later reviewer had taken after this one's
     * lease expired, and both reviewers would then believe they held the case.
     *
     * @param applicationId the case
     * @param token         the token the acquisition returned; may be null
     */
    private void releaseAdvisory(UUID applicationId, String token) {
        if (advisoryLock == null || token == null) {
            return;
        }

        advisoryLock.release(applicationId, token);
    }

    /**
     * Renews the advisory lock on a case.
     *
     * <p><strong>A RENEWAL THAT FAILS MEANS THE LOCK WAS LOST.</strong> Either the lease
     * expired and somebody else took it, or Redis is unreachable. Both mean the same thing
     * to the caller: it may no longer assume it holds the case. The caller must stop
     * rather than continue without it.
     *
     * <p><strong>AND A CASE WITH NO ADVISORY TOKEN IS NOT A FAILURE.</strong> It means
     * Redis was down when the case was taken, or the advisory lock was never taken. There
     * is no lease to renew, and the database lock is the authority regardless — so the
     * answer is true: nothing was lost.
     *
     * @param applicationId the case
     * @return whether the advisory lock is still held by this service
     */
    public boolean renewAdvisory(UUID applicationId) {
        if (advisoryLock == null) {
            return true;
        }

        String token = advisoryTokens.get(applicationId);

        if (token == null) {
            return true;
        }

        return advisoryLock.renew(applicationId, token);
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
