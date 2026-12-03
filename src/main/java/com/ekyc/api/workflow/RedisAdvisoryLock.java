package com.ekyc.api.workflow;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * The Redis advisory lock on a case — the fast path in front of the database lock.
 *
 * <p><strong>THIS LOCK IS NOT THE SOURCE OF TRUTH, AND IT IS NOT EVEN THE LOCK THAT
 * PREVENTS DOUBLE DECISIONS.</strong> The database lock ({@code workflow.case_locks}, whose
 * unique constraint IS the arbitration) is the authority, and workflow.md §6.2 says so in as
 * many words: *"Redis is not the source of truth. A Redis lock stops two people clicking at
 * the same moment. The database revalidation … is what guarantees correctness. If Redis is
 * down, locking degrades — correctness does not."*
 *
 * <p>So this lock has exactly one job: **refuse early**. A reviewer who cannot take the
 * Redis lock is told the case is busy without a database round trip, without a transaction,
 * and without a row written. That is a latency and contention optimisation, and it is worth
 * having — the common case is two reviewers clicking at the same moment, and refusing the
 * second one in Redis is a single command.
 *
 * <p><strong>WHAT THIS LOCK MUST NEVER DO IS GRANT SOMETHING THE DATABASE WOULD REFUSE.</strong>
 * A Redis lock that said "you hold it" while the database said "somebody else does" would be
 * worse than no Redis lock at all, because the caller would believe it had the case. This
 * lock therefore only ever refuses; it never authorises. The authority is always downstream.
 *
 * <p><strong>WHY THE RESULT IS THREE-VALUED AND NOT A BOOLEAN.</strong> A boolean would
 * collapse two different situations into one: "somebody else holds this lock" and "Redis
 * could not be reached". They need different answers. The first is a refusal — stop, do not
 * touch the database. The second is the fast path declining to answer — go to the database,
 * which is the authority anyway and will refuse if the case is genuinely taken. Treating a
 * Redis outage as "the lock is free" would be wrong; treating it as "the lock is held" would
 * make a Redis outage look like a busy queue. Neither is true.
 *
 * <p><strong>WHY THE TOKEN EXISTS, AND WHY THE RELEASE IS A COMPARE-AND-DELETE.</strong> The
 * token is a UUID minted per acquisition, and the release deletes the key only if the key
 * still holds that token. A blind delete would remove a lock that a LATER reviewer had taken
 * after this one's lease expired — and both reviewers would then believe they held the case.
 * The token is what makes the release safe.
 *
 * <p><strong>AND THE RENEWAL IS A COMPARE-AND-SET, IN ONE SCRIPT.</strong> The renewal has
 * to read the key and write it back atomically. Between a read and a write, another client
 * could take the lock, and this caller would then extend a lock it no longer owns. So the
 * renewal is one Lua script, and a renewal that returns zero means the lock was LOST — the
 * caller must stop, not continue without it.
 *
 * <p><strong>AND THE LEASE IS TEN MINUTES, NOT THIRTY SECONDS.</strong> MASTER.md task 9.3's
 * prompt says "PX 30000" and "a TTL of ~30 seconds", but workflow.md §6.2 says *"TTL 10–15
 * min, renewed on activity"* and §9.4 says *"Their lock expires (10–15 min)"*. A 30-second
 * lease is shorter than a review takes: it would expire while the reviewer was still reading
 * the case file, and a second reviewer would be let in — which is the exact failure the lock
 * exists to prevent. Ten minutes is the bottom of workflow.md's range, and it is renewed on
 * activity, so a long review keeps its lease.
 */
@Component
public class RedisAdvisoryLock {

    private static final Logger log = LoggerFactory.getLogger(RedisAdvisoryLock.class);

    /**
     * The prefix of the key a case's advisory lock lives under.
     *
     * <p>One lock per case, and the key names the case — so two cases never contend, and a
     * key can be found by looking at a case's id alone.
     */
    public static final String LOCK_KEY_PREFIX = "ekyc:lock:case:";

    /**
     * How long an advisory lock lives before it must be renewed.
     *
     * <p>Ten minutes is the bottom of workflow.md §6.2's "10–15 min" range. The lease is
     * renewed on activity, so it is a ceiling on how long a lock survives without being
     * touched rather than a limit on how long a review may take.
     */
    public static final Duration DEFAULT_LEASE = Duration.ofMinutes(10);

    /**
     * Deletes the lock only if it is still held by this caller.
     *
     * <pre>
     *   if redis.call('GET', KEYS[1]) == ARGV[1] then
     *     redis.call('DEL', KEYS[1])
     *     return 1
     *   end
     *   return 0
     * </pre>
     */
    private static final RedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then "
                    + "redis.call('DEL', KEYS[1]) "
                    + "return 1 "
                    + "end "
                    + "return 0",
            Long.class);

    /**
     * Extends the lock only if it is still held by this caller.
     *
     * <pre>
     *   if redis.call('GET', KEYS[1]) == ARGV[1] then
     *     redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
     *     return 1
     *   end
     *   return 0
     * </pre>
     */
    private static final RedisScript<Long> RENEW_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then "
                    + "redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2]) "
                    + "return 1 "
                    + "end "
                    + "return 0",
            Long.class);

    private final StringRedisTemplate redis;

    private final Duration lease;

    /**
     * The production constructor.
     *
     * <p><strong>THE LEASE IS CONFIGURATION, NOT A CONSTRUCTOR ARGUMENT.</strong> A
     * constructor argument of type {@link Duration} would need a {@code Duration} bean to
     * satisfy it, and there is no such bean in this service — so the context would fail to
     * start. And a class with more than one constructor and no annotation leaves Spring to
     * guess, and Spring's guess is a no-argument constructor, which this class does not
     * have: the context fails with "No default constructor found", and every IT that boots
     * the whole application fails with it.
     *
     * <p>So there is exactly ONE constructor for Spring — the one taking the template —
     * and the lease comes from configuration with the standard lease as its default.
     *
     * @param redis the lock store
     */
    @org.springframework.beans.factory.annotation.Autowired
    public RedisAdvisoryLock(StringRedisTemplate redis) {
        this.redis = redis;
        this.lease = DEFAULT_LEASE;
    }

    /**
     * The constructor for the tests, which want a lease of their own.
     *
     * <p><strong>NOT THE CONSTRUCTOR SPRING PICKS.</strong> The one above is the only one
     * Spring sees, because Spring is told to use it explicitly.
     *
     * @param redis  the lock store
     * @param lease  how long a lock lives; null means {@link #DEFAULT_LEASE}
     */
    RedisAdvisoryLock(StringRedisTemplate redis, Duration lease) {
        this.redis = redis;
        this.lease = lease == null ? DEFAULT_LEASE : lease;
    }

    /**
     * What an attempt to take the lock found.
     */
    public enum Outcome {

        /**
         * The lock is held by this caller. The token must be carried to the release.
         */
        ACQUIRED,

        /**
         * Somebody else holds the lock. Refuse immediately — the database is not the
         * arbiter here, because the database's answer would be the same and cost more.
         */
        HELD_BY_OTHER,

        /**
         * Redis could not be reached. The fast path is unavailable; proceed to the
         * database lock, which is the authority.
         */
        UNAVAILABLE
    }

    /**
     * An acquisition that carries the token needed to release it.
     *
     * @param outcome what the attempt found
     * @param token   the token, when the lock was acquired
     */
    public record Acquisition(Outcome outcome, String token) {

        /**
         * Whether the lock was taken by this caller.
         *
         * @return whether the lock was acquired
         */
        public boolean isAcquired() {
            return outcome == Outcome.ACQUIRED;
        }
    }

    /**
     * Tries to take the advisory lock on a case.
     *
     * <p><strong>THE ACQUISITION IS ONE COMMAND: {@code SET key token NX PX ms}.</strong> The
     * {@code NX} is what makes it an acquisition rather than an overwrite, and it is what
     * makes the operation atomic — there is no window between the check and the write, which
     * is the window a check-then-set implementation would have and the window two reviewers
     * would both act in.
     *
     * <p><strong>AND A REDIS FAILURE IS NOT FATAL.</strong> The house's
     * {@code RateLimitFilter.increment()} is the precedent: catch the failure, log a warning,
     * degrade. Here the degradation is to decline to answer, so the caller goes to the
     * database — which is the authority and will refuse a genuinely-held case regardless.
     *
     * @param applicationId the case
     * @return what the attempt found
     */
    public Acquisition tryAcquire(UUID applicationId) {
        String key = key(applicationId);
        String token = UUID.randomUUID().toString();

        try {
            Boolean acquired = redis.opsForValue().setIfAbsent(key, token, lease);

            if (Boolean.TRUE.equals(acquired)) {
                return new Acquisition(Outcome.ACQUIRED, token);
            }

            return new Acquisition(Outcome.HELD_BY_OTHER, null);
        } catch (RuntimeException exception) {
            // REDIS IS UNREACHABLE.
            //
            // The fast path cannot answer, so the caller goes to the database — which is
            // the authority. workflow.md §9.4: "Redis down | Advisory locks unavailable.
            // The database remains the source of truth | Degraded locking, still correct."
            log.warn("The Redis advisory lock is unavailable; falling through to the database "
                    + "lock: {}", exception.getMessage());
            return new Acquisition(Outcome.UNAVAILABLE, null);
        }
    }

    /**
     * Renews the lease on a lock this caller holds.
     *
     * <p><strong>A RENEWAL THAT FAILS MEANS THE LOCK WAS LOST.</strong> Either the lease
     * expired and somebody else took it, or Redis is unreachable. Both mean the same thing
     * to the caller: it may no longer assume it holds the lock. The renewal returns false,
     * and the caller stops.
     *
     * @param applicationId the case
     * @param token         the token the acquisition returned
     * @return whether the lock is still held by this caller
     */
    public boolean renew(UUID applicationId, String token) {
        if (token == null) {
            return false;
        }

        try {
            Long renewed = redis.execute(RENEW_SCRIPT, List.of(key(applicationId)), token,
                    Long.toString(lease.toMillis()));
            return Long.valueOf(1L).equals(renewed);
        } catch (RuntimeException exception) {
            log.warn("The Redis advisory lock could not be renewed — it was lost or Redis is "
                    + "unreachable: {}", exception.getMessage());
            return false;
        }
    }

    /**
     * Releases the lock, if this caller still holds it.
     *
     * <p><strong>THE RELEASE IS BEST-EFFORT.</strong> A failure here is not fatal: the key
     * expires on its own lease, and the database lock is released independently. A release
     * that throws would turn a cleanup into a failure — and the caller has already done the
     * work.
     *
     * @param applicationId the case
     * @param token         the token the acquisition returned
     * @return whether the lock was released by this call
     */
    public boolean release(UUID applicationId, String token) {
        if (token == null) {
            return false;
        }

        try {
            Long released = redis.execute(RELEASE_SCRIPT, List.of(key(applicationId)), token);
            return Long.valueOf(1L).equals(released);
        } catch (RuntimeException exception) {
            log.warn("The Redis advisory lock could not be released — it will expire on its "
                    + "own lease: {}", exception.getMessage());
            return false;
        }
    }

    /**
     * The key a case's advisory lock lives under.
     *
     * @param applicationId the case
     * @return the key
     */
    public static String key(UUID applicationId) {
        return LOCK_KEY_PREFIX + applicationId;
    }
}
