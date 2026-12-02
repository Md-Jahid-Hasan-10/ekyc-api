package com.ekyc.api;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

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
 */
@SpringBootApplication(exclude = {
        org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration.class
})
public class EkycApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(EkycApiApplication.class, args);
    }
}
