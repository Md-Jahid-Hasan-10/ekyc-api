package com.ekyc.api.common;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The latch that says "the schema is there".
 *
 * <p><strong>THE RACE THIS EXISTS TO CLOSE, AND IT WAS MEASURED.</strong> The API
 * applies its migrations in an {@link org.springframework.boot.ApplicationRunner}
 * ({@code FlywayFactory.ApiMigrationRunner}), and an {@code ApplicationRunner} fires
 * <em>after</em> the context has refreshed. But {@code @EnableScheduling} activates the
 * scheduled tasks as part of the context refresh — so a scheduled task can run
 * <strong>before</strong> the migrations that create the functions it calls.
 *
 * <p>The measured timeline, from a test run against a FRESH database:
 *
 * <pre>
 *   14:16:47.232  Tomcat started on port 43527
 *   14:16:47.331  The abandonment sweep failed and will run again at the next interval.
 *   14:16:47.594  Migrating schema "auth" to version "1 - create users"
 *   ...
 *   14:16:48.430  Migrating schema "session" to version "20 - create abandonment sweep function"
 * </pre>
 *
 * <p>The sweep fired <strong>99 milliseconds</strong> after startup. The migration that
 * creates {@code session.abandon_expired_sessions} ran <strong>1.2 seconds</strong> after
 * startup. The sweep therefore asked for a function that did not exist yet, and got:
 *
 * <pre>
 *   ERROR: function session.abandon_expired_sessions(timestamp with time zone, integer)
 *          does not exist
 * </pre>
 *
 * <p><strong>WHY IT WAS NOT SEEN IN THE DEPLOYED SERVICE.</strong> The deployed
 * database had been migrated by an earlier start, so the function was already there when
 * the sweep fired. The race only bites when the function does not yet exist — which is
 * exactly a <strong>fresh database</strong>: every new environment, every CI run, every
 * disaster recovery, every restored backup. Those are the environments where a silently
 * broken sweep would be hardest to notice, because the database is the thing you most
 * expect to work.
 *
 * <p>And the sweep is not the only task with the problem.
 * {@link com.ekyc.api.observability.SessionActivitySampler} calls
 * {@code session.active_session_counts()}, created by V14 — the same race, the same
 * failure, but logged at {@code warn} with no stack trace, so it is even quieter.
 *
 * <p><strong>WHY A GATE AND NOT A DELAY.</strong> The obvious fix is to make the first
 * sweep happen a minute later. That is a guess about how long the migrations take, and it
 * is wrong in the direction that matters: on a slow or loaded database, a one-minute delay
 * is not enough, and the failure returns — silently, and only under load, which is the
 * hardest condition to reproduce. A gate is not a guess. It is a fact: the migration
 * runner has finished.
 *
 * <p><strong>WHY THE MIGRATION RUNNER OPENS IT RATHER THAN A LISTENER.</strong> The
 * runner is the one component that knows the migrations are done, because it is the one
 * that ran them. A listener would have to infer it, and inferring is what produced this
 * defect in the first place.
 *
 * <p><strong>WHY THE WAIT IS BOUNDED.</strong> A latch that is never opened would hang a
 * scheduled task forever, and a hung task is a scheduler that stops running it. So
 * {@link #awaitSchemaReady(Duration)} gives up after a bounded wait and the caller
 * proceeds — degraded, but running, and the next pass will succeed. The same reasoning
 * as the sweep's own "a failed sweep is logged and swallowed": a housekeeping job must not
 * be able to break the API.
 */
@Component
public class SchemaReadyGate {

    private static final Logger log = LoggerFactory.getLogger(SchemaReadyGate.class);

    private final CountDownLatch migrated = new CountDownLatch(1);

    /**
     * Opens the gate.
     *
     * <p>Called by the migration runner, immediately after every schema has migrated.
     */
    public void open() {
        if (migrated.getCount() > 0) {
            log.info("The schema is ready; the scheduled tasks may run.");
            migrated.countDown();
        }
    }

    /**
     * Whether the migrations have finished.
     *
     * @return true if the schema is ready
     */
    public boolean isReady() {
        return migrated.getCount() == 0;
    }

    /**
     * Waits for the migrations to finish, up to a bound.
     *
     * <p><strong>A BOUND, NOT AN INDEFINITE WAIT.</strong> A scheduled task that waits
     * forever is a task the scheduler has stopped running — Spring's
     * {@code ScheduledTaskRegistrar} does not interrupt a running task, so one blocked
     * task ties up its thread and the sweep never runs again. The bound turns a hang into
     * a degraded pass, and the next pass tries again.
     *
     * @param timeout how long to wait
     * @return true if the schema became ready within the timeout
     */
    public boolean awaitSchemaReady(Duration timeout) {
        if (isReady()) {
            return true;
        }

        try {
            boolean ready = migrated.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!ready) {
                log.warn("The schema was still not ready after {} ms; running anyway and "
                        + "trying again on the next pass.", timeout.toMillis());
            }
            return ready;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while waiting for the schema to become ready; running anyway.");
            return false;
        }
    }
}
