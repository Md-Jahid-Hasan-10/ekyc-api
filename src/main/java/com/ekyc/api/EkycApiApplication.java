package com.ekyc.api;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Deployable #1 of 3 — the HTTP API.
 *
 * <p>Serves three audiences from one process:
 * <ul>
 *   <li>the bank, over the bank-facing API (task 4.x);</li>
 *   <li>the end customer, over the hosted customer-journey API (task 8.x);</li>
 *   <li>the bank's own staff, over the admin console API (task 9.x).</li>
 * </ul>
 *
 * <p>Anything asynchronous — outbox publishing, projections, notifications, webhook delivery —
 * belongs to {@code ekyc-worker}, not here. If you find yourself wanting to add a background
 * thread to this class, it belongs in the worker instead.
 *
 * <p><strong>WHY {@code UserDetailsServiceAutoConfiguration} IS EXCLUDED.</strong> Boot's
 * default creates an in-memory user with a <em>generated password</em> and prints it in the
 * startup log:
 *
 * <pre>
 *   Using generated security password: bb6045e5-3f4d-444e-ba76-49c3e2084788
 * </pre>
 *
 * <p>Measured, not assumed: that password still authenticates against the API's
 * {@code AuthenticationManager}, even though no endpoint uses HTTP Basic and the chain
 * denies everything but the actuator paths. So the platform was accepting a credential it
 * did not intend to have — one that changes on every restart, and that is written to the
 * log aggregator, where it is durable, searchable, and readable by anyone with log access.
 *
 * <p>The API authenticates by API key (task 4.5) and by JWT (task 4.6). There is no user
 * record to look up, so there is nothing for a {@code UserDetailsService} to do. Excluding
 * the autoconfiguration removes the credential rather than merely hiding the message.
 *
 * <p><strong>WHY IT IS NOT A PROPERTY.</strong> {@code spring.autoconfigure.exclude} in
 * {@code application.yml} would be silently overridable by an environment variable, and the
 * credential would come back in a deployment that happened to set it. A compile-time
 * exclusion cannot be undone by configuration.
 *
 * <p><strong>WHY {@code @EnableScheduling} IS HERE, GIVEN "ANYTHING ASYNCHRONOUS BELONGS
 * TO THE WORKER".</strong> The rule above is about BUSINESS logic — the outbox publishing,
 * the projections, the notifications, the webhook delivery. Those are the platform's work,
 * and they belong in the process that owns the outbox.
 *
 * <p>What is here is MEASUREMENT, and measurement is different in kind. The samplers that
 * {@code @EnableScheduling} activates do not do any of the platform's work: they read a
 * count and push it into a gauge, so that a dashboard panel has a number in it. They are
 * not asynchronous because they are late — they are on a timer because reading a count is
 * a thing you do every minute rather than on every request.
 *
 * <p>The distinction matters because the alternative is worse. The alternative is a
 * Micrometer gauge whose value is a query that runs when Prometheus scrapes — which puts
 * a database query in the scrape path, where a slow query makes the scrape time out and
 * takes the whole target down rather than one series. A scheduled read keeps the
 * database work off the scrape path.
 *
 * <p>And the measurement must happen where the data is. The session count is a fact
 * about the session schema, and the session schema is the API's. Reading it from the
 * worker would mean the worker reaching across a schema boundary it does not own, for a
 * number the API already has.
 */
@EnableScheduling
@SpringBootApplication(exclude = {
        org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration.class
})
public class EkycApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(EkycApiApplication.class, args);
    }
}
