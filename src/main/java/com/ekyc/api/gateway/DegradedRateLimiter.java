package com.ekyc.api.gateway;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * A bounded, in-memory fallback for the rate limiter, used while Redis is unreachable.
 *
 * <p><strong>WHY THIS EXISTS — AND WHY IT IS NOT THE RATE LIMITER.</strong> The rate
 * limiter's counters live in Redis so that every instance of the API shares them: with three
 * replicas behind a load balancer, a per-instance counter would be one third of the limit
 * in total. That sharing is the whole reason the limiter is correct, and it is exactly what
 * is lost when Redis is unreachable. This class cannot restore it. Every instance counts its
 * own requests, so a ceiling of 3 per minute is really "3 per minute per instance", and with
 * {@code N} replicas the platform's effective ceiling is {@code 3 × N}.
 *
 * <p><strong>THAT IS WHY THE CEILING IS A FRACTION OF THE NORMAL LIMIT, AND WHY THE
 * ALARM IS NOT OPTIONAL.</strong> The fallback is deliberately far stricter than the limit
 * it replaces — a tenth of the general limits, and a fraction of the resume limit's — because
 * it under-counts by a factor of the replica count and an under-counting limiter is a
 * <em>looser</em> limiter than its number suggests. The alarm exists so that the window in
 * which the platform is running on a fallback is visible, rather than silent and
 * indefinite.
 *
 * <p><strong>IT IS A FIXED WINDOW, LIKE THE REAL LIMITER.</strong> One counter per key per
 * minute, keyed by the window so the old window's key expires on its own. It is not a
 * token bucket and it is not a sliding window, and for the same reason the real limiter is
 * not: the fallback must be cheap enough to sit on the request path during an outage, and
 * the failure mode being guarded against — an unbounded enumeration oracle — is bounded
 * well enough by a tenth of the limit.
 *
 * <p><strong>THE BOUND IS ON THE NUMBER OF KEYS, NOT ONLY ON THE RATE.</strong> An
 * in-memory map is a memory leak if it is never pruned. Every increment sweeps the expired
 * entries, so the map holds at most one window's worth of keys per distinct subject, and a
 * subject that stops making requests disappears on its own.
 *
 * <p><strong>IT COUNTS IN THIS PROCESS ONLY, AND THAT IS THE POINT.</strong> The fallback is
 * deliberately not shared and deliberately not durable. It is a circuit-breaker-shaped
 * guard: it bounds a single instance's contribution while the shared counter is missing,
 * and it disappears the moment Redis returns.
 *
 * <p>It is a Spring bean so that it is a single instance per application — the fallback's
 * counters are per-process state, and a second instance of it would double the ceiling it
 * is supposed to enforce.
 */
@Component
public class DegradedRateLimiter {

    /**
     * The fraction of the normal limit that the fallback enforces.
     *
     * <p><strong>WHY A TENTH, AND WHY IT IS NOT CONFIGURABLE.</strong> The fallback
     * under-counts by the replica count, so its effective ceiling is a tenth of the normal
     * limit <em>per instance</em>. With a handful of replicas that lands close to the real
     * limit; with many it does not, and no static fraction can be right for every deployment.
     * A tenth is the conservative choice: the fallback should make the platform
     * <em>stricter</em> than usual, never looser, because the alternative — a fallback
     * that is looser than the limit it replaces — would mean an outage <em>increases</em>
     * the attack surface.
     */
    static final double DEGRADED_FRACTION = 0.10d;

    /**
     * The floor for the fallback ceiling, in requests per minute.
     *
     * <p>The resume limit is 10 per minute, and a tenth of 10 is 1. A ceiling of one request
     * per minute is too tight to be useful: a legitimate customer who retries once after a
     network blip would be refused, which turns a dependency outage into a customer-visible
     failure. Three keeps the enumeration oracle expensive (three bits per minute per
     instance, not ten) while leaving room for a genuine retry.
     */
    static final int DEGRADED_MINIMUM = 3;

    private final Clock clock;

    private final Map<String, Window> counters = new ConcurrentHashMap<>();

    /**
     * Creates a fallback that reads the system clock.
     */
    public DegradedRateLimiter() {
        this(Clock.systemUTC());
    }

    /**
     * Creates a fallback that reads the given clock.
     *
     * <p>The clock is injected so the window rollover can be tested without waiting for a
     * real minute to pass.
     *
     * @param clock the clock the windows are measured against
     */
    public DegradedRateLimiter(Clock clock) {
        this.clock = clock;
    }

    /**
     * Counts one request against a subject and says whether it is still within the ceiling.
     *
     * @param dimension      which counter the limit counts against
     * @param subject        the identifier within that dimension
     * @param name           the limit's own name
     * @param normalLimit    the limit that would apply if Redis were reachable
     * @return true when the request is within the degraded ceiling, false when it is over
     */
    public boolean allows(String dimension, String subject, String name, int normalLimit) {
        int ceiling = ceilingFor(normalLimit);
        String key = keyFor(dimension, subject, name);
        long window = currentWindow();

        Window counter = counters.computeIfAbsent(key, k -> new Window(window));

        // The counter belongs to an earlier window. Reset it rather than replacing the
        // entry, so two threads crossing the boundary cannot each install their own
        // counter and double the ceiling.
        if (!counter.windowMatches(window)) {
            counter.reset(window);
        }

        int count = counter.increment();
        sweep(window);
        return count <= ceiling;
    }

    /**
     * The key a counter is held under.
     *
     * <p><strong>IT NAMES THE LIMIT, NOT JUST THE DIMENSION — AND THE REASON IS A DEFECT
     * THAT WAS ALREADY FOUND ONCE.</strong> The Redis counter is keyed
     * {@code dimension:subject:name}, and the {@code :name} part is not decoration. The
     * resume endpoint's per-IP limit (10/min) and the general per-IP limit (300/min) are
     * both {@code ip} for the same address, and when they shared one counter the measured
     * symptom was that fourteen requests to {@code /verify/v1/resume} produced a counter
     * value of nineteen — each request incremented the same key twice — so the tighter
     * limit was reached at half its intended rate.
     *
     * <p>The fallback had exactly that defect: it keyed on {@code dimension:subject} alone,
     * which would have made the resume limit's tighter ceiling (3) and the general IP
     * limit's ceiling (30) share one counter. The consequence would be the worst kind of
     * bug — a limit that cannot bind. If the general IP limit's 30 were consumed first, the
     * resume limit would have refused at 30 instead of 3, and the enumeration surface the
     * whole fallback exists to protect would have been ten times wider than the decision
     * said it was.
     *
     * @param dimension which counter the limit counts against
     * @param subject   the identifier within that dimension
     * @param name      the limit's own name
     * @return the key
     */
    static String keyFor(String dimension, String subject, String name) {
        return dimension + ":" + subject + ":" + name;
    }

    /**
     * The ceiling the fallback enforces for a limit that would normally be
     * {@code normalLimit} requests per minute.
     *
     * @param normalLimit the normal limit
     * @return the degraded ceiling
     */
    static int ceilingFor(int normalLimit) {
        int ceiling = (int) Math.floor(normalLimit * DEGRADED_FRACTION);
        return Math.max(DEGRADED_MINIMUM, ceiling);
    }

    /**
     * The number of keys the fallback is currently holding.
     *
     * <p>Exposed so the pruning can be asserted rather than assumed.
     *
     * @return the number of live counters
     */
    public int trackedSubjects() {
        return counters.size();
    }

    /**
     * The current window number — the number of whole minutes since the epoch.
     *
     * @return the window number
     */
    private long currentWindow() {
        return Instant.now(clock).getEpochSecond() / 60L;
    }

    /**
     * Removes the counters whose window has passed.
     *
     * <p>Pruning happens on every increment, so an idle subject's entry is removed by the
     * next request rather than lingering forever. A map that only grows is a leak, and a
     * leak in the fallback is a leak that exists precisely when the platform is already
     * under stress.
     *
     * @param window the current window
     */
    private void sweep(long window) {
        counters.entrySet().removeIf(entry -> !entry.getValue().windowMatches(window));
    }

    /**
     * One subject's counter for one window.
     */
    private static final class Window {

        private final AtomicInteger count = new AtomicInteger();

        /**
         * The window this counter belongs to.
         *
         * <p>Volatile because it is read and written by different threads without a lock —
         * a stale window number would let a request be counted against a counter that has
         * already been reset.
         */
        private volatile long window;

        private Window(long window) {
            this.window = window;
        }

        /**
         * Whether this counter still belongs to the given window.
         *
         * @param window the window to compare against
         * @return true when it matches
         */
        boolean windowMatches(long window) {
            return this.window == window;
        }

        /**
         * Resets the counter for a new window.
         *
         * @param window the new window
         */
        void reset(long window) {
            this.window = window;
            count.set(0);
        }

        /**
         * Counts one request.
         *
         * @return the new count
         */
        int increment() {
            return count.incrementAndGet();
        }
    }

    /**
     * The lifetime of a window, for documentation and for the pruning assertion.
     *
     * @return one minute
     */
    static Duration windowDuration() {
        return Duration.ofMinutes(1);
    }
}
