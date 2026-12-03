package com.ekyc.api.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Proves the Redis advisory lock behaves as a lock — and, more importantly, that it does
 * not become the reason two reviewers can both act.
 *
 * <p><strong>THE LOCK IS A FAST PATH, AND A FAST PATH THAT IS WRONG IS WORSE THAN NO FAST
 * PATH.</strong> The database lock is the authority; the Redis lock exists so that a
 * reviewer who cannot have the case finds out without a transaction. So the properties
 * that matter here are:
 *
 * <ul>
 *   <li>a second acquisition is refused — otherwise the fast path refuses nothing;</li>
 *   <li>the release is conditional on the holder's own token — otherwise one reviewer
 *       frees another's lock;</li>
 *   <li>the renewal is conditional too — otherwise a reviewer extends a lock it has
 *       lost;</li>
 *   <li>and a Redis failure DEGRADES rather than throwing — because the database lock
 *       is the authority and a Redis outage must not become a platform outage.</li>
 * </ul>
 *
 * <p><strong>AND EVERY TEST HERE HAS ITS CONTROL.</strong> The renewal test is paired with
 * a test that proves an unrenewed lease DOES expire — so the renewal test cannot pass for
 * the wrong reason. That is the house pattern from the worker's retention lock.
 */
@Testcontainers
class RedisAdvisoryLockIT {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379);

    private static StringRedisTemplate redisTemplate;

    private static synchronized StringRedisTemplate redisTemplate() {
        if (redisTemplate == null) {
            var factory = new LettuceConnectionFactory(
                    new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
            factory.afterPropertiesSet();
            redisTemplate = new StringRedisTemplate(factory);
            redisTemplate.afterPropertiesSet();
        }
        return redisTemplate;
    }

    @BeforeEach
    void clearTheLock() {
        // Every test uses its own case, so the keys cannot collide — but the keyspace is
        // cleared anyway so that a test cannot pass because of a key a previous test left
        // behind.
        redisTemplate().delete(redisTemplate().keys(RedisAdvisoryLock.LOCK_KEY_PREFIX + "*"));
    }

    /**
     * Sleeps, and fails the test if the wait is interrupted.
     *
     * <p>These tests are about TIME — a lease that is renewed, and a lease that is not.
     * That cannot be asserted without waiting for real time to pass. The waits are kept
     * short (seconds) and are the only slow part of this suite.
     */
    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for the lease to expire", e);
        }
    }

    @Test
    @DisplayName("the FIRST acquisition wins and the second is REFUSED")
    void theFirstAcquisitionWinsAndTheSecondIsRefused() {
        UUID caseId = UUID.randomUUID();

        var first = new RedisAdvisoryLock(redisTemplate(), Duration.ofMinutes(5));
        var second = new RedisAdvisoryLock(redisTemplate(), Duration.ofMinutes(5));

        var firstAcquisition = first.tryAcquire(caseId);
        var secondAcquisition = second.tryAcquire(caseId);

        assertThat(firstAcquisition.outcome())
                .as("the first reviewer must take the advisory lock")
                .isEqualTo(RedisAdvisoryLock.Outcome.ACQUIRED);
        assertThat(firstAcquisition.token())
                .as("an acquisition carries the token needed to release it")
                .isNotNull();

        assertThat(secondAcquisition.outcome())
                .as("a second reviewer must NOT be able to take a held advisory lock. If "
                        + "they could, the fast path would refuse nothing and two reviewers "
                        + "would both believe they had the case")
                .isEqualTo(RedisAdvisoryLock.Outcome.HELD_BY_OTHER);
        assertThat(secondAcquisition.token())
                .as("a refused acquisition carries no token — a caller must not be able to "
                        + "release a lock it does not hold")
                .isNull();
    }

    @Test
    @DisplayName("two DIFFERENT cases do not contend with each other")
    void twoDifferentCasesDoNotContend() {
        UUID firstCase = UUID.randomUUID();
        UUID secondCase = UUID.randomUUID();

        var lock = new RedisAdvisoryLock(redisTemplate(), Duration.ofMinutes(5));

        assertThat(lock.tryAcquire(firstCase).outcome())
                .isEqualTo(RedisAdvisoryLock.Outcome.ACQUIRED);
        assertThat(lock.tryAcquire(secondCase).outcome())
                .as("a lock on one case must not lock another case — otherwise one busy "
                        + "reviewer would stall the whole queue")
                .isEqualTo(RedisAdvisoryLock.Outcome.ACQUIRED);
    }

    @Test
    @DisplayName("the lock is RELEASED, and then another reviewer can take it")
    void theLockIsReleased() {
        UUID caseId = UUID.randomUUID();

        var holder = new RedisAdvisoryLock(redisTemplate(), Duration.ofMinutes(5));
        var other = new RedisAdvisoryLock(redisTemplate(), Duration.ofMinutes(5));

        var acquisition = holder.tryAcquire(caseId);
        assertThat(other.tryAcquire(caseId).outcome())
                .isEqualTo(RedisAdvisoryLock.Outcome.HELD_BY_OTHER);

        assertThat(holder.release(caseId, acquisition.token()))
                .as("the holder must be able to release its own lock")
                .isTrue();

        assertThat(other.tryAcquire(caseId).outcome())
                .as("after the holder releases the lock, another reviewer must be able to "
                        + "take it. A lock that is never released would stall the case until "
                        + "the lease expired")
                .isEqualTo(RedisAdvisoryLock.Outcome.ACQUIRED);
    }

    @Test
    @DisplayName("a lock is released ONLY by its holder — a blind delete would free another "
            + "reviewer's lock")
    void aLockIsReleasedOnlyByItsHolder() {
        UUID caseId = UUID.randomUUID();

        var holder = new RedisAdvisoryLock(redisTemplate(), Duration.ofMinutes(5));
        var other = new RedisAdvisoryLock(redisTemplate(), Duration.ofMinutes(5));

        var acquisition = holder.tryAcquire(caseId);
        assertThat(acquisition.outcome()).isEqualTo(RedisAdvisoryLock.Outcome.ACQUIRED);

        // `other` never acquired the lock, and it must not be able to free the holder's.
        assertThat(other.release(caseId, "a-token-that-was-never-issued"))
                .as("a release against a token the lock does not hold must do nothing")
                .isFalse();

        assertThat(new RedisAdvisoryLock(redisTemplate(), Duration.ofMinutes(5))
                .tryAcquire(caseId).outcome())
                .as("the holder's lock must still be held after a release by somebody who "
                        + "does not hold it. A blind delete would free another reviewer's "
                        + "lock and let both act")
                .isEqualTo(RedisAdvisoryLock.Outcome.HELD_BY_OTHER);
    }

    @Test
    @DisplayName("the lease is RENEWED, and the lock survives past its original expiry")
    void theLeaseIsRenewed() {
        UUID caseId = UUID.randomUUID();

        var holder = new RedisAdvisoryLock(redisTemplate(), Duration.ofSeconds(2));
        var other = new RedisAdvisoryLock(redisTemplate(), Duration.ofSeconds(2));

        var acquisition = holder.tryAcquire(caseId);
        assertThat(acquisition.outcome()).isEqualTo(RedisAdvisoryLock.Outcome.ACQUIRED);

        // Let a good part of the ORIGINAL lease elapse. The lock is now on its way to
        // expiring — and the renewal below is what keeps it alive.
        sleep(1500);

        assertThat(holder.renew(caseId, acquisition.token()))
                .as("the holder must be able to renew its own lock")
                .isTrue();

        // Now wait past the ORIGINAL expiry. The renewal reset the TTL to a full lease at
        // the moment of the renewal, so the lock is still held. Without the renewal it
        // would be gone.
        sleep(1000);

        assertThat(other.tryAcquire(caseId).outcome())
                .as("the renewed lease must keep the lock held past the original expiry. A "
                        + "lock that expires mid-review would let a second reviewer in while "
                        + "the first is still reading the case")
                .isEqualTo(RedisAdvisoryLock.Outcome.HELD_BY_OTHER);
    }

    @Test
    @DisplayName("WITHOUT a renewal the lock DOES expire — so the renewal test above is "
            + "not passing for the wrong reason")
    void withoutARenewalTheLockExpires() {
        UUID caseId = UUID.randomUUID();

        var holder = new RedisAdvisoryLock(redisTemplate(), Duration.ofSeconds(2));
        var other = new RedisAdvisoryLock(redisTemplate(), Duration.ofSeconds(2));

        assertThat(holder.tryAcquire(caseId).outcome())
                .isEqualTo(RedisAdvisoryLock.Outcome.ACQUIRED);

        // Wait past the lease. Nothing renews it, so it must be gone. This is the control
        // for `theLeaseIsRenewed`: if the lock did NOT expire here, that test would pass
        // even with the renewal broken, and would be proving nothing.
        sleep(2500);

        assertThat(other.tryAcquire(caseId).outcome())
                .as("an unrenewed lease must expire, so a crashed reviewer does not hold "
                        + "the case forever. This is the control case for the renewal test — "
                        + "if it failed, that test would pass for the wrong reason")
                .isEqualTo(RedisAdvisoryLock.Outcome.ACQUIRED);
    }

    @Test
    @DisplayName("a renewal on a lock this caller does NOT hold FAILS, rather than silently "
            + "taking it over")
    void renewingALockYouDoNotHoldFails() {
        UUID caseId = UUID.randomUUID();

        var holder = new RedisAdvisoryLock(redisTemplate(), Duration.ofMinutes(5));
        var other = new RedisAdvisoryLock(redisTemplate(), Duration.ofMinutes(5));

        var acquisition = holder.tryAcquire(caseId);
        assertThat(acquisition.outcome()).isEqualTo(RedisAdvisoryLock.Outcome.ACQUIRED);

        // `other` never acquired the lock, so it has no token. A renewal with no token
        // must fail rather than take the lock over — otherwise a caller that had lost the
        // lock would extend somebody else's.
        assertThat(other.renew(caseId, null))
                .as("a renewal with no token must fail — there is nothing to compare "
                        + "against, so there is nothing to renew")
                .isFalse();

        // AND A RENEWAL WITH A TOKEN THE LOCK DOES NOT HOLD MUST FAIL.
        //
        // The token is what the renewal is compared against, and a caller that does not
        // hold the lock does not hold the token.
        assertThat(other.renew(caseId, "a-token-that-was-never-issued"))
                .as("a renewal against a token the lock does not hold must fail. A renewal "
                        + "that succeeded here would extend a lock the caller does not own, "
                        + "and it would then believe it still holds the case")
                .isFalse();

        // AND THE HOLDER'S OWN RENEWAL STILL WORKS.
        assertThat(holder.renew(caseId, acquisition.token()))
                .as("the holder must still be able to renew its own lock — the failed "
                        + "renewals above must not have disturbed it")
                .isTrue();
    }

    @Test
    @DisplayName("a REDIS FAILURE DEGRADES rather than throwing — the database lock is the "
            + "authority")
    void aRedisFailureDegradesRatherThanFailing() {
        UUID caseId = UUID.randomUUID();

        // A template pointed at a port nothing is listening on. Every command fails.
        var factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration("127.0.0.1", 1));
        factory.afterPropertiesSet();
        var deadTemplate = new StringRedisTemplate(factory);
        deadTemplate.afterPropertiesSet();

        var lock = new RedisAdvisoryLock(deadTemplate, Duration.ofMinutes(5));

        var acquisition = lock.tryAcquire(caseId);

        assertThat(acquisition.outcome())
                .as("a Redis outage must DEGRADE the locking, not break it. The database "
                        + "lock is the authority and will still refuse a case that is "
                        + "genuinely held — so the fast path declining to answer is "
                        + "correct, and throwing would turn a Redis outage into a platform "
                        + "outage")
                .isEqualTo(RedisAdvisoryLock.Outcome.UNAVAILABLE);
        assertThat(acquisition.token())
                .as("an unavailable acquisition carries no token")
                .isNull();

        // AND THE RELEASE OF AN UNREACHABLE REDIS IS ALSO NOT FATAL.
        assertThat(lock.release(caseId, "any-token"))
                .as("a release that cannot reach Redis must not throw — the key expires on "
                        + "its own lease and the database lock is released independently")
                .isFalse();

        assertThat(lock.renew(caseId, "any-token"))
                .as("a renewal that cannot reach Redis must report that the lock was lost, "
                        + "rather than throwing")
                .isFalse();
    }
}
