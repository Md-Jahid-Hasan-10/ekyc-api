package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the degraded fallback is BOUNDED, which is the whole point of the F-03a
 * decision.
 *
 * <p><strong>THE DECISION THIS EXISTS TO IMPLEMENT.</strong> Finding F-03a asked what the
 * rate limiter does when Redis is unreachable, and the product owner's answer — recorded in
 * writing on 2026-12-08 — was <em>fail open, with a bounded degraded ceiling and an
 * alarm</em>. Failing open is the half that keeps the API serving; the bounded ceiling is
 * the half that stops "fail open" from meaning "no limit at all". This class tests the
 * second half.
 *
 * <p><strong>WHY A SEPARATE CLASS AND NOT A FIELD ON THE FILTER.</strong> The fallback has
 * a window-rollover behaviour, a pruning behaviour and a ceiling-calculation rule, and all
 * three are arithmetic that can be asserted exactly. Testing them through a servlet filter
 * would mean asserting them indirectly, through HTTP statuses, which cannot distinguish
 * "the ceiling was computed as 3" from "the ceiling was computed as 30 and the request
 * happened to be the 4th".
 */
class DegradedRateLimiterTest {

    /**
     * A clock the tests move by hand, so a window rollover can be observed without
     * waiting for a real minute to pass.
     */
    private static final class MutableClock extends Clock {

        private Instant instant = Instant.parse("2026-12-08T00:00:00Z");

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }
    }

    @Test
    @DisplayName("the ceiling is a tenth of the normal limit")
    void theCeilingIsATenthOfTheNormalLimit() {
        // The real limits, from GatewayProperties.
        assertThat(DegradedRateLimiter.ceilingFor(600)).isEqualTo(60);
        assertThat(DegradedRateLimiter.ceilingFor(120)).isEqualTo(12);
        assertThat(DegradedRateLimiter.ceilingFor(300)).isEqualTo(30);
    }

    @Test
    @DisplayName("the ceiling never falls below three — a tenth of the resume limit is one")
    void theCeilingNeverFallsBelowThree() {
        // The resume limit is 10/min, and a tenth of 10 is 1. A ceiling of one request per
        // minute would refuse a legitimate customer who retried once, which turns a
        // dependency outage into a customer-visible failure.
        assertThat(DegradedRateLimiter.ceilingFor(10)).isEqualTo(3);
        assertThat(DegradedRateLimiter.ceilingFor(1)).isEqualTo(3);
        assertThat(DegradedRateLimiter.ceilingFor(0)).isEqualTo(3);
    }

    @Test
    @DisplayName("a subject is allowed up to the ceiling and refused after it")
    void aSubjectIsAllowedUpToTheCeilingAndRefusedAfterIt() {
        DegradedRateLimiter limiter = new DegradedRateLimiter();

        // 600/min normal -> 60/min degraded ceiling.
        for (int i = 0; i < 60; i++) {
            assertThat(limiter.allows("ip", "10.0.0.1", "ip", 600))
                    .as("request %d must be within the degraded ceiling", i + 1)
                    .isTrue();
        }

        assertThat(limiter.allows("ip", "10.0.0.1", "ip", 600))
                .as("the 61st request must be over the degraded ceiling of 60")
                .isFalse();
    }

    @Test
    @DisplayName("two subjects keep separate counters")
    void twoSubjectsKeepSeparateCounters() {
        DegradedRateLimiter limiter = new DegradedRateLimiter();

        for (int i = 0; i < 60; i++) {
            limiter.allows("ip", "10.0.0.1", "ip", 600);
        }

        assertThat(limiter.allows("ip", "10.0.0.1", "ip", 600)).isFalse();
        assertThat(limiter.allows("ip", "10.0.0.2", "ip", 600))
                .as("a different address must not inherit the first address's count")
                .isTrue();
    }

    @Test
    @DisplayName("two limits sharing a dimension keep SEPARATE counters")
    void twoLimitsSharingADimensionKeepSeparateCounters() {
        DegradedRateLimiter limiter = new DegradedRateLimiter();

        // The resume endpoint's per-IP limit (10/min -> ceiling 3) and the general per-IP
        // limit (300/min -> ceiling 30) are BOTH "ip" for the same address.
        //
        // The resume limit is the enumeration surface — it takes an identifier and says
        // whether a session exists, one bit per attempt. If the two limits shared a
        // counter, the general IP limit's 30 would be charged to the resume limit too,
        // and the enumeration surface would be as wide as the general limit rather than
        // three requests a minute.
        //
        // This is the same defect the Redis counter already had once: fourteen requests
        // to /verify/v1/resume produced a counter value of nineteen, because each
        // request incremented the same key twice.
        for (int i = 0; i < 30; i++) {
            assertThat(limiter.allows("ip", "10.0.0.1", "ip", 300))
                    .as("the general IP limit must allow its full ceiling of 30")
                    .isTrue();
        }

        assertThat(limiter.allows("ip", "10.0.0.1", "ip", 300))
                .as("the general IP limit's 31st request must be refused")
                .isFalse();

        assertThat(limiter.allows("ip", "10.0.0.1", "resume-ip", 10))
                .as("the resume limit must have its OWN count — the general IP limit's 30 "
                        + "must not have been charged to it, or the enumeration surface "
                        + "would be ten times wider than the decision allows")
                .isTrue();
    }

    @Test
    @DisplayName("the resume limit's ceiling binds at three, not at the general limit's thirty")
    void theResumeLimitsCeilingBindsAtThree() {
        DegradedRateLimiter limiter = new DegradedRateLimiter();

        for (int i = 0; i < 3; i++) {
            assertThat(limiter.allows("ip", "10.0.0.1", "resume-ip", 10)).isTrue();
        }

        assertThat(limiter.allows("ip", "10.0.0.1", "resume-ip", 10))
                .as("the fourth resume request must be refused — the ceiling for a "
                        + "10/min limit is the floor of 3, not the general limit's 30")
                .isFalse();
    }

    @Test
    @DisplayName("the window rolls over — the count does not carry across the minute")
    void theWindowRollsOver() {
        MutableClock clock = new MutableClock();
        DegradedRateLimiter limiter = new DegradedRateLimiter(clock);

        for (int i = 0; i < 60; i++) {
            limiter.allows("ip", "10.0.0.1", "ip", 600);
        }
        assertThat(limiter.allows("ip", "10.0.0.1", "ip", 600)).isFalse();

        clock.advance(Duration.ofMinutes(1));

        assertThat(limiter.allows("ip", "10.0.0.1", "ip", 600))
                .as("the new window must start a fresh count")
                .isTrue();
    }

    @Test
    @DisplayName("an idle subject's counter is pruned — the fallback is not a memory leak")
    void anIdleSubjectsCounterIsPruned() {
        MutableClock clock = new MutableClock();
        DegradedRateLimiter limiter = new DegradedRateLimiter(clock);

        limiter.allows("ip", "10.0.0.1", "ip", 600);
        limiter.allows("ip", "10.0.0.2", "ip", 600);
        assertThat(limiter.trackedSubjects()).isEqualTo(2);

        clock.advance(Duration.ofMinutes(1));

        // The next request sweeps the expired entries.
        limiter.allows("ip", "10.0.0.3", "ip", 600);

        assertThat(limiter.trackedSubjects())
                .as("the two expired subjects must be gone, and only the new one remain")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("concurrent requests cannot exceed the ceiling")
    void concurrentRequestsCannotExceedTheCeiling() throws Exception {
        DegradedRateLimiter limiter = new DegradedRateLimiter();

        int threads = 16;
        int perThread = 20;
        AtomicInteger allowed = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        if (limiter.allows("ip", "10.0.0.1", "ip", 600)) {
                            allowed.incrementAndGet();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        pool.shutdownNow();

        assertThat(allowed.get())
                .as("320 concurrent requests must not be allowed past the ceiling of 60 — "
                        + "the fallback is the thing that stops 'fail open' meaning 'no limit'")
                .isLessThanOrEqualTo(60);
    }
}
