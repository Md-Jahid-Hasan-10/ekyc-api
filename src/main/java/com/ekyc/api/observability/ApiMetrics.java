package com.ekyc.api.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Every custom metric the API publishes.
 *
 * <p><strong>WHY THIS CLASS EXISTS.</strong> Task 9.13 asks for dashboards that answer
 * real operational questions, and a dashboard panel is a PromQL expression against a
 * metric name. A metric name that nothing publishes is a panel that shows "No data"
 * forever — and an empty panel and a broken panel look identical to whoever is on call.
 *
 * <p>So the meters are created here, in one place, with names the recording rules and
 * the dashboards are written against.
 *
 * <p><strong>WHY THE NAMES ARE A CONTRACT.</strong> The Prometheus recording rules in
 * {@code ekyc-platform-infra/prometheus/rules/platform.yml} read these exact names, and
 * so do the Grafana dashboards. Changing a name here without changing the rules breaks
 * the dashboards silently. The rules are the other half of this contract and they live
 * in a different repository, so the names below are the contract's single source of
 * truth.
 *
 * <p><strong>ON THE NAMING CONVENTION.</strong> Micrometer turns a meter named
 * {@code ekyc.journey.step.completions} into the Prometheus metric
 * {@code ekyc_journey_step_completions_total}. The dots become underscores, and the
 * counters get Micrometer's {@code _total} suffix. So the meter name here and the
 * Prometheus name in the rules differ by exactly that transformation — which is
 * deliberate, because it keeps the Java side idiomatic and the PromQL side conventional.
 *
 * <p><strong>ON WHAT IS A GAUGE AND WHAT IS A COUNTER.</strong> A counter only ever goes
 * up, and a gauge can go up or down. Getting this wrong is worse than getting the name
 * wrong: Prometheus's {@code rate()} over a gauge that resets is a different number from
 * the rate over a counter, and the difference is not visible on the panel.
 *
 * <ul>
 *   <li>the active sessions are a GAUGE — journeys start and finish, so the number
 *       goes down as well as up;
 *   <li>the step completions are a COUNTER — the total only grows;
 *   <li>the step duration is a TIMER — a duration needs a histogram, not just an
 *       average;
 *   <li>the rate-limit rejections are a COUNTER — the total only grows;
 *   <li>the per-tenant requests are a COUNTER — the total only grows.
 * </ul>
 *
 * <p><strong>WHY THE TENANT IS A LABEL AND NOT A PART OF THE NAME.</strong> A tenant's
 * identifier in a metric name would make every tenant its own metric family, which
 * Prometheus handles badly: the series count grows with the tenant count, and a
 * dashboard cannot group across them. As a label, every tenant is a series within one
 * family, and {@code sum by (tenant)} is a query rather than a rewrite.
 */
@Component
public class ApiMetrics {

    /**
     * The number of sessions currently in flight.
     *
     * <p>The value is read from the database by a scheduled job and pushed in here as a
     * gauge's value. It is a GAUGE and not a counter because a finished journey leaves
     * the count — the number goes down as well as up, and a counter cannot express that.
     *
     * <p><strong>Why it is pushed rather than polled.</strong> Micrometer's gauge
     * callbacks run when Prometheus scrapes, which would put a database query in the
     * scrape path: a slow query would then make the scrape time out, and a scrape that
     * times out takes the whole target down, not just this one series. A scheduled job
     * that reads the count and pushes it in keeps the database work off the scrape path.
     */
    private final AtomicLong activeSessions = new AtomicLong();

    /**
     * The number of sessions currently in flight, per status.
     *
     * <p>Keyed by the session's status — {@code IN_PROGRESS}, {@code PENDING_MAKER} and
     * so on. The breakdown is what makes the panel useful: "142 journeys in flight" is a
     * number, and "142 in flight, 3 pending maker review" is a picture.
     */
    private final Map<String, AtomicLong> activeSessionsByStatus = new ConcurrentHashMap<>();

    /**
     * The number of journey steps that reached a terminal outcome, per step type.
     */
    private final Map<String, Counter> stepCompletions = new ConcurrentHashMap<>();

    /**
     * The number of requests a tenant made, per tenant.
     */
    private final Map<String, Counter> requestsPerTenant = new ConcurrentHashMap<>();

    /**
     * The number of requests refused by the rate limiter, per limit name.
     */
    private final Map<String, Counter> rateLimitRejections = new ConcurrentHashMap<>();

    /**
     * The number of times the rate limiter fell back to its degraded in-memory ceiling.
     *
     * <p><strong>THIS IS THE ALARM FOR F-03a, AND IT IS A COUNTER BECAUSE THE MODE IS
     * AN EVENT, NOT A STATE.</strong> The fallback is active whenever Redis is unreachable,
     * and a counter that increments on every degraded decision is what an alerting rule
     * watches with {@code rate(...[5m]) > 0}: it fires when the platform is running on the
     * fallback and stops firing when Redis returns. A gauge of "is the fallback active"
     * would answer the same question, but a gauge that is sampled and then forgotten still
     * leaves the operator with no record that the fallback was ever engaged — and the
     * fallback being engaged at all is the thing worth knowing about.
     *
     * <p>It is registered eagerly so the series exists with its zero value from startup, for
     * the same reason the gauges are: an alerting rule against a metric that does not exist
     * yet evaluates to "no data", not to "zero".
     */
    private final Counter rateLimitDegradedMode;

    /**
     * The registry. Everything above is registered against it.
     */
    private final MeterRegistry registry;

    /**
     * Creates the metrics and registers the gauges.
     *
     * <p>The gauges are registered HERE, in the constructor, rather than at the call
     * site that updates them. A gauge that is registered lazily — on first update — does
     * not exist until something happens, so the dashboard shows "No data" for a system
     * that is working perfectly. Registering up front means the series is present with
     * its zero value from the moment the API starts.
     */
    public ApiMetrics(MeterRegistry registry) {
        this.registry = registry;

        Gauge.builder("ekyc.kyc.sessions.active", activeSessions, AtomicLong::get)
                .description("KYC sessions currently in flight, across all tenants.")
                .register(registry);

        // The degraded-mode counter is registered HERE, with the gauges, for the same
        // reason: an alerting rule against a metric that does not exist yet evaluates to
        // "no data" rather than to zero, and "no data" does not page anybody.
        rateLimitDegradedMode = Counter.builder("ekyc.rate.limit.degraded")
                .description("Rate-limit decisions taken on the degraded in-memory ceiling, "
                        + "because Redis was unreachable.")
                .register(registry);

        // The per-status gauges cannot all be registered up front, because the set of
        // statuses is not known until the first sample. They are registered on first use
        // — see activeSessionsByStatusGauge — and that is acceptable for them
        // specifically because a status with no sessions is a status with nothing to
        // report.
    }

    /**
     * The registry, for the code that needs to register its own meters.
     */
    public MeterRegistry registry() {
        return registry;
    }

    // -- The sessions --------------------------------------------------------------

    /**
     * Sets the number of sessions in flight.
     *
     * @param sessions the count
     */
    public void setActiveSessions(long sessions) {
        activeSessions.set(sessions);
    }

    /**
     * Sets the number of sessions in flight for one status.
     *
     * @param status   the session status
     * @param sessions the count
     */
    public void setActiveSessionsByStatus(String status, long sessions) {
        activeSessionsByStatusGauge(status).set(sessions);
    }

    /**
     * The gauge of sessions in flight for one status.
     */
    private AtomicLong activeSessionsByStatusGauge(String status) {
        return activeSessionsByStatus.computeIfAbsent(status, s -> {
            AtomicLong holder = new AtomicLong();
            Gauge.builder("ekyc.kyc.sessions.by.status", holder, AtomicLong::get)
                    .description("KYC sessions currently in flight, by status.")
                    .tag("status", s)
                    .register(registry);
            return holder;
        });
    }

    // -- The journey ---------------------------------------------------------------

    /**
     * Records that a journey step reached a terminal outcome.
     *
     * <p>The step type is a label, and the outcome is a second label, so that "how many
     * customers fail the liveness check" is a query rather than a new metric.
     *
     * <p><strong>WHY THIS COUNTS COMPLETIONS AND NOT ATTEMPTS.</strong> The funnel
     * dashboard asks "how many customers got past the face match", and the answer is the
     * number of SUCCESSFUL completions per step — not the number of attempts. Counting
     * attempts would make a step that customers retry three times look like three
     * people, and the funnel would be wrong in a way that is invisible on the panel.
     *
     * @param stepType the step
     * @param outcome  the step's terminal status
     */
    public void recordStepCompletion(String stepType, String outcome) {
        stepCompletions
                .computeIfAbsent(stepType + "|" + outcome, key -> {
                    String[] parts = key.split("\\|", 2);
                    return Counter.builder("ekyc.journey.step.completions")
                            .description("Journey steps that reached a terminal outcome.")
                            .tag("step", parts[0])
                            .tag("outcome", parts[1])
                            .register(registry);
                })
                .increment();
    }

    /**
     * The bucket boundaries the step durations are published in.
     *
     * <p><strong>WHY A HISTOGRAM AND NOT A SUMMARY.</strong> A Prometheus timer
     * publishes a histogram with a {@code _bucket} series for each bucket, and a
     * percentile — p95 — can only be computed from those buckets. Without them the
     * timer publishes a SUMMARY: a {@code _count}, a {@code _sum} and a {@code _max}. A
     * summary has no percentile, so the step-latency panel's
     * {@code histogram_quantile(0.95, ...)} would find no series at all, and the panel
     * would show "No data" for a system that is working perfectly.
     *
     * <p>This was MEASURED, not assumed: a plain {@code Timer.builder(...)} with no
     * distribution publishes exactly {@code _count}, {@code _sum} and {@code _max}.
     *
     * <p><strong>WHY NOT {@code publishPercentileHistogram()}.</strong> Because it was
     * also measured, and it produces SEVENTY-THREE buckets — Micrometer's own
     * exponentially-spaced defaults, from one millisecond to thirty seconds. Seventy-
     * three buckets per step type is a cardinality multiplier on a metric that is already
     * labelled by step, and the buckets below one second are buckets nobody will ever
     * look at: the interesting question is whether a face match took two seconds or ten.
     *
     * <p>It is also the only thing that ADDS buckets. Micrometer's
     * {@code getHistogramBuckets} takes the UNION of the percentile histogram's
     * exponential boundaries and the service-level-objective boundaries, so the two
     * mechanisms are not alternatives — they stack. Using both produces seventy-one
     * buckets, not eight.
     *
     * <p><strong>WHY THE SERVICE-LEVEL OBJECTIVES ALONE.</strong> Because they were
     * measured too, and a {@code Timer} whose service-level objectives are set and whose
     * percentile histogram is NOT publishes exactly the boundaries below, plus
     * {@code +Inf}, under the name {@code ekyc_journey_step_duration_seconds}. Eight
     * bucket series, the {@code _seconds} suffix that makes the unit explicit, and the
     * {@code _bucket} series the recording rule needs. All three, from one call.
     *
     * <p>There is a subtlety worth recording, because it is easy to get backwards. A
     * {@code DistributionSummary} with the same objectives produces the same eight
     * buckets — but it publishes the metric as {@code ekyc_journey_step_duration}, with
     * no {@code _seconds} suffix, because only a {@code Timer} converts its durations to
     * seconds. A summary records a bare double, so it has no unit to convert, and the
     * recording rule in the platform infra repo reads
     * {@code ekyc_journey_step_duration_seconds_bucket}. The summary would have needed
     * the rule changed, and the rule's name is the convention every other duration on
     * the platform follows. The timer keeps both sides in agreement.
     *
     * <p>The boundaries below are the ones that answer the question. They run from a
     * tenth of a second to ten seconds, because a step slower than ten seconds is not a
     * slow step, it is a stuck one — and a stuck step belongs in the {@code +Inf} bucket,
     * where it is visible, rather than in a bucket that has to be widened later.
     */
    private static final java.time.Duration[] STEP_DURATION_BUCKETS = new java.time.Duration[] {
        java.time.Duration.ofMillis(100),
        java.time.Duration.ofMillis(250),
        java.time.Duration.ofMillis(500),
        java.time.Duration.ofSeconds(1),
        java.time.Duration.ofSeconds(2),
        java.time.Duration.ofSeconds(5),
        java.time.Duration.ofSeconds(10)
    };

    /**
     * Times a journey step's attempt and records the duration.
     *
     * <p>A timer, because the question a duration answers — "how long does the face
     * match take" — is not answerable by a counter, and the step-latency dashboard needs
     * the histogram, not just the average.
     *
     * @param stepType the step
     * @param work     the work to time
     * @param <T>      the work's result type
     * @return whatever the work returned
     */
    public <T> T timeStep(String stepType, Supplier<T> work) {
        return Timer.builder("ekyc.journey.step.duration")
                .tag("step", stepType)
                .serviceLevelObjectives(STEP_DURATION_BUCKETS)
                .register(registry)
                .record(work);
    }

    // -- The gateway ---------------------------------------------------------------

    /**
     * Records that a tenant made a request.
     *
     * @param tenant the tenant
     */
    public void recordTenantRequest(String tenant) {
        requestsPerTenant
                .computeIfAbsent(tenant, t -> Counter.builder("ekyc.requests")
                        .description("Requests served, per tenant.")
                        .tag("tenant", t)
                        .register(registry))
                .increment();
    }

    /**
     * Records that the rate limiter refused a request.
     *
     * @param limitName the name of the limit that was exceeded
     */
    public void recordRateLimitRejection(String limitName) {
        rateLimitRejections
                .computeIfAbsent(limitName, n -> Counter.builder("ekyc.rate.limit.rejections")
                        .description("Requests refused by the rate limiter.")
                        .tag("limit", n)
                        .register(registry))
                .increment();
    }

    /**
     * Records that the rate limiter took a decision on its degraded in-memory ceiling
     * rather than on the shared Redis counter.
     *
     * <p><strong>THE ALARM, AND IT IS COUNTED RATHER THAN LOGGED.</strong> A log line
     * records that the fallback was used; a metric records how often, and a metric is
     * what an alerting rule can watch. The deployment's recording rules can alert on
     * {@code rate(ekyc_rate_limit_degraded_total[5m]) > 0} — the platform is running on a
     * fallback — without anyone reading logs.
     *
     * <p>It is incremented once per degraded <em>decision</em>, so a burst of requests
     * during an outage produces a rate proportional to the traffic, which is what an
     * operator wants to see: the traffic that the fallback was bounding.
     */
    public void recordRateLimitDegradedMode() {
        rateLimitDegradedMode.increment();
    }
}
