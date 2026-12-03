package com.ekyc.api.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The API's metrics, and their names.
 *
 * <p><strong>WHY THIS TEST EXISTS.</strong> The Prometheus recording rules live in
 * ANOTHER REPOSITORY — {@code ekyc-platform-infra/prometheus/rules/platform.yml} — and
 * the Grafana dashboards live in that repository too. They read these metric names.
 *
 * <p>That makes the metric names a CONTRACT across two repositories, and a contract with
 * no test on either side is a contract that decays. A rename in {@link ApiMetrics}
 * compiles, passes every test in this repository, and then silently empties a dashboard
 * panel in the other one. The panel shows "No data", which looks exactly like a system
 * with nothing happening — and the failure is discovered by a customer, not by a test.
 *
 * <p>So the names are asserted HERE, against the names the rules use. If the two ever
 * diverge, this test fails at the point of the rename rather than at the point of the
 * outage.
 *
 * <p><strong>ON WHY THE GAUGES MUST EXIST BEFORE ANYTHING HAPPENS.</strong> A gauge
 * registered lazily — on its first update — does not exist until something updates it.
 * A dashboard reading it then shows "No data" for a system that is working perfectly.
 * The first test below is about exactly that: the meters must be present, with their
 * zero values, from the moment the API starts.
 */
class ApiMetricsTest {

    /**
     * The PROMETHEUS registry, not the simple one.
     *
     * <p>The recording rules and the dashboards read PROMETHEUS metric names — the
     * dotted meter name with the dots turned into underscores, and the {@code _total}
     * suffix Micrometer adds to counters. The {@link io.micrometer.core.instrument.simple.SimpleMeterRegistry}
     * keeps the dotted name and adds no suffix, so a test written against it would
     * assert names that Prometheus never sees.
     *
     * <p>And the assertion is made against the SCRAPED text, not against the registry's
     * lookup API: the registry speaks meter names (the dotted form), and the Prometheus
     * form is what the scrape produces and the rules are written against. Asserting
     * against {@code registry.find("ekyc_kyc_sessions_active")} would pass nothing and
     * fail everything.
     *
     * <p>Using the real registry also means the test fails if the API is ever built
     * without {@code micrometer-registry-prometheus} — which would leave the dashboards
     * reading names that nothing publishes.
     */
    private PrometheusMeterRegistry registry;

    private ApiMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        metrics = new ApiMetrics(registry);
    }

    @Test
    @DisplayName("the gauges exist before anything is recorded")
    void gaugesExistFromTheStart() {
        assertThat(registry.find("ekyc.kyc.sessions.active").gauge())
                .as("the active-sessions gauge must be registered up front, not on first use")
                .isNotNull();
        assertThat(registry.get("ekyc.kyc.sessions.active").gauge().value()).isZero();
    }

    @Test
    @DisplayName("the active sessions are published under the name the rules read")
    void activeSessionsArePublished() {
        metrics.setActiveSessions(42);
        metrics.setActiveSessionsByStatus("IN_PROGRESS", 40);
        metrics.setActiveSessionsByStatus("PENDING_MAKER", 2);

        assertThat(registry.get("ekyc.kyc.sessions.active").gauge().value()).isEqualTo(42.0);
        assertThat(registry.get("ekyc.kyc.sessions.by.status")
                        .tag("status", "IN_PROGRESS")
                        .gauge()
                        .value())
                .isEqualTo(40.0);
        assertThat(registry.get("ekyc.kyc.sessions.by.status")
                        .tag("status", "PENDING_MAKER")
                        .gauge()
                        .value())
                .isEqualTo(2.0);
    }

    @Test
    @DisplayName("the step completion counter carries the step and the outcome")
    void stepCompletionCounterCarriesStepAndOutcome() {
        metrics.recordStepCompletion("FACE_MATCH", "SUCCESS");
        metrics.recordStepCompletion("FACE_MATCH", "SUCCESS");
        metrics.recordStepCompletion("FACE_MATCH", "FAILED");
        metrics.recordStepCompletion("LIVENESS", "SUCCESS");

        assertThat(registry.get("ekyc.journey.step.completions")
                        .tag("step", "FACE_MATCH")
                        .tag("outcome", "SUCCESS")
                        .counter()
                        .count())
                .isEqualTo(2.0);
        assertThat(registry.get("ekyc.journey.step.completions")
                        .tag("step", "FACE_MATCH")
                        .tag("outcome", "FAILED")
                        .counter()
                        .count())
                .isEqualTo(1.0);
        assertThat(registry.get("ekyc.journey.step.completions")
                        .tag("step", "LIVENESS")
                        .tag("outcome", "SUCCESS")
                        .counter()
                        .count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("a step's duration is a timer, because an average is not a histogram")
    void stepDurationIsATimer() {
        metrics.timeStep("FACE_MATCH", () -> "done");

        var timer = registry.get("ekyc.journey.step.duration").tag("step", "FACE_MATCH").timer();
        assertThat(timer.count()).isEqualTo(1);
    }

    /**
     * The bucket series the p95 recording rule reads.
     *
     * <p><strong>WHY THIS TEST IS NOT REDUNDANT WITH THE NAME TEST ABOVE.</strong> The
     * name test asserts that the metric family {@code ekyc_journey_step_duration_seconds}
     * exists. It does NOT assert that the {@code _bucket} series exist — and a summary
     * publishes {@code _count}, {@code _sum} and {@code _max} under exactly that family
     * name. A summary would pass the name test and still leave the p95 panel permanently
     * empty, because {@code histogram_quantile(0.95, ..._bucket)} would find no series
     * at all.
     *
     * <p>That is not hypothetical. It is what a plain {@code Timer.builder(...)} with no
     * distribution publishes, and it is what this API published before the buckets were
     * configured.
     *
     * <p><strong>WHY THIS ASSERTS A SERIES AND NOT A TYPE LINE.</strong> Because a
     * Prometheus histogram declares ONE type line, for the family, and then emits the
     * {@code _count}, {@code _sum} and {@code _bucket} series underneath it. There is no
     * {@code # TYPE ..._bucket} line — the {@code _bucket} series are samples of the
     * family's histogram type. Asserting a type line for the {@code _bucket} name would
     * fail against a perfectly correct histogram, which is a test that teaches the
     * reader to distrust it.
     */
    @Test
    @DisplayName("the step duration publishes the bucket series the p95 rule reads")
    void stepDurationPublishesBucketSeries() {
        metrics.timeStep("FACE_MATCH", () -> "done");

        assertThat(scrapeHasSeries("ekyc_journey_step_duration_seconds_bucket"))
                .as("the p95 recording rule reads ..._seconds_bucket; a summary has no such series")
                .isTrue();
    }

    /**
     * The bucket boundaries are the ones the dashboard's questions need.
     *
     * <p><strong>WHY THE BOUNDARIES ARE ASSERTED AND NOT JUST THE PRESENCE OF BUCKETS.</strong>
     * Because a histogram with the wrong boundaries is a histogram that answers the
     * wrong question. The step-latency panel asks "is the face match under two seconds
     * or over" — and a boundary set with nothing between one and two seconds cannot
     * answer that, however many buckets there are.
     *
     * <p>It also pins the cardinality. {@code publishPercentileHistogram()} would produce
     * seventy-three exponentially-spaced buckets here; the assertion below fails if that
     * ever creeps back in, because the extra boundaries are not in the expected set.
     */
    @Test
    @DisplayName("the step duration's buckets are the explicit boundaries, and only those")
    void stepDurationBucketsAreTheExplicitBoundaries() {
        metrics.timeStep("FACE_MATCH", () -> "done");

        assertThat(scrapeBucketBoundaries("ekyc_journey_step_duration_seconds_bucket"))
                .as("the bucket boundaries the step-latency panel reads")
                .containsExactly("0.1", "0.25", "0.5", "1.0", "2.0", "5.0", "10.0", "+Inf");
    }

    /**
     * The bucket boundaries published for a metric, in scrape order.
     *
     * <p>The {@code le} label is extracted with a pattern rather than by index, because
     * the scrape puts the labels in alphabetical order and {@code le} is not the only
     * one — {@code step} is there too. An index-based extraction would silently pick up
     * the wrong label, and a test that asserts the wrong thing is worse than no test.
     *
     * @param name the Prometheus metric name
     * @return the {@code le} label values, in the order the scrape declares them
     */
    private java.util.List<String> scrapeBucketBoundaries(String name) {
        java.util.regex.Pattern le = java.util.regex.Pattern.compile("le=\"([^\"]*)\"");
        return registry.scrape()
                .lines()
                .filter(line -> line.startsWith(name + "{"))
                .map(line -> le.matcher(line).results()
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("no le label in: " + line))
                        .group(1))
                .toList();
    }

    @Test
    @DisplayName("the tenant request counter carries the tenant")
    void tenantRequestCounterCarriesTheTenant() {
        metrics.recordTenantRequest("tenant-a");
        metrics.recordTenantRequest("tenant-a");
        metrics.recordTenantRequest("tenant-b");

        assertThat(registry.get("ekyc.requests").tag("tenant", "tenant-a").counter().count())
                .isEqualTo(2.0);
        assertThat(registry.get("ekyc.requests").tag("tenant", "tenant-b").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("the rate-limit rejection counter carries the limit's name")
    void rateLimitRejectionCounterCarriesTheLimit() {
        metrics.recordRateLimitRejection("ip");
        metrics.recordRateLimitRejection("ip");
        metrics.recordRateLimitRejection("resume-ip");

        assertThat(registry.get("ekyc.rate.limit.rejections").tag("limit", "ip").counter().count())
                .isEqualTo(2.0);
        assertThat(registry.get("ekyc.rate.limit.rejections")
                        .tag("limit", "resume-ip")
                        .counter()
                        .count())
                .isEqualTo(1.0);
    }

    /**
     * The names the recording rules and the dashboards read.
     *
     * <p><strong>THIS LIST IS THE CROSS-REPOSITORY CONTRACT.</strong> Every name here
     * appears in {@code ekyc-platform-infra/prometheus/rules/platform.yml} and in the
     * Grafana dashboards. If a name is changed here, it must be changed there — and
     * this test is what makes the second half impossible to forget.
     *
     * <p>The names are written in the METRIC form — dots replaced by underscores — which
     * is what Micrometer's Prometheus registry produces from the dotted meter name.
     */
    @Test
    @DisplayName("every meter the rules read is published under the name the rules use")
    void meterNamesMatchTheRecordingRules() {
        metrics.setActiveSessions(1);
        metrics.setActiveSessionsByStatus("IN_PROGRESS", 1);
        metrics.recordStepCompletion("FACE_MATCH", "SUCCESS");
        metrics.timeStep("FACE_MATCH", () -> "done");
        metrics.recordTenantRequest("tenant-a");
        metrics.recordRateLimitRejection("ip");

        // The names the recording rules in the platform infra repo read.
        assertThat(scrapeHasType("ekyc_kyc_sessions_active")).isTrue();
        assertThat(scrapeHasType("ekyc_kyc_sessions_by_status")).isTrue();
        assertThat(scrapeHasType("ekyc_journey_step_completions_total")).isTrue();
        assertThat(scrapeHasType("ekyc_journey_step_duration_seconds")).isTrue();
        assertThat(scrapeHasType("ekyc_requests_total")).isTrue();
        assertThat(scrapeHasType("ekyc_rate_limit_rejections_total")).isTrue();
    }

    /**
     * Whether the SCRAPED output declares the given Prometheus metric name.
     *
     * @param name the Prometheus metric name
     * @return true if the scrape declares a type for that name
     */
    private boolean scrapeHasType(String name) {
        return registry.scrape()
                .lines()
                .anyMatch(line -> line.startsWith("# TYPE " + name + " ")
                        && (line.endsWith(" gauge")
                                || line.endsWith(" counter")
                                || line.endsWith(" histogram")
                                || line.endsWith(" summary")));
    }

    /**
     * Whether the SCRAPED output publishes any sample under the given series name.
     *
     * <p>Distinct from {@link #scrapeHasType}, because the two answer different
     * questions. A type line says "this metric family exists and is a histogram". A
     * series says "there are actual samples here". The step-latency panel needs the
     * second: {@code histogram_quantile()} over a family with no {@code _bucket}
     * samples finds nothing, no matter what the family is declared to be.
     *
     * @param name the Prometheus series name
     * @return true if the scrape publishes at least one sample under that name
     */
    private boolean scrapeHasSeries(String name) {
        return registry.scrape().lines().anyMatch(line -> line.startsWith(name + "{") || line.startsWith(name + " "));
    }
}
