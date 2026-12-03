package com.ekyc.api.session.uniqueness;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The uniqueness rule's configuration.
 *
 * <p><strong>THE ONE DURATION HERE IS THE RETRY WINDOW, AND IT IS A POLICY DECISION THE
 * PLATFORM HAS TO MAKE EXPLICITLY.</strong> MASTER.md's task 8.6 names it — an
 * {@code ABANDONED} session "still within the retry window" blocks a new one — and no other
 * document in the corpus defines it. A duration that is not written down is a duration that
 * gets invented by whoever writes the next feature, so it is written down here.
 *
 * <p><strong>WHAT THE WINDOW MEASURES.</strong> An {@code ABANDONED} session is one the
 * customer walked away from. The customer may come back — that is what separates
 * {@code ABANDONED} from {@code FAILED} in the status enum's own words: "the customer
 * stopped, or the session expired. Resumable — not a decision."
 *
 * <p>So the question the window answers is: <em>how long after the customer stopped does
 * the platform still treat the abandoned journey as THE journey?</em> Inside the window, a
 * new creation request is answered with the abandoned session's resume path — one journey,
 * one customer. Outside it, the abandoned session is history and a fresh journey may
 * begin.
 *
 * <p><strong>WHY IT IS MEASURED FROM {@code updated_at}.</strong> The session row has no
 * {@code abandoned_at} column, and adding one for a rule that is not yet reachable — nothing
 * in the codebase sets {@code ABANDONED} today — would be a column with no writer.
 * {@code updated_at} is the moment the session last changed, and the moment it was
 * abandoned is the last time it changed. It is the closest honest answer to "when did the
 * customer stop", and it is a column that already exists.
 *
 * <p><strong>WHY IT IS TWENTY-FOUR HOURS.</strong> Because that is the resume link's own
 * lifetime ({@code ekyc.resume.link-ttl}). The window and the link must agree: a link that
 * has expired is a link the customer cannot use, so an abandoned session whose link has
 * expired should not block a new journey — and the customer who comes back after two days
 * should not be told "you already have a session" about a link they cannot open.
 *
 * <p><strong>AND WHY IT IS CONFIGURATION AND NOT A CONSTANT.</strong> Same reasoning as
 * every other TTL in this platform: it is a tenant-facing operational fact, and a bank that
 * has been through a fraud incident needs to be able to tighten it without a rebuild.
 */
@ConfigurationProperties(prefix = "ekyc.uniqueness")
public class UniquenessProperties {

    /**
     * How long an {@code ABANDONED} session still blocks a new session.
     *
     * <p>Twenty-four hours — the resume link's own lifetime. See the class javadoc for why
     * the two must agree.
     */
    private Duration abandonedRetryWindow = Duration.ofHours(24);

    public Duration getAbandonedRetryWindow() {
        return abandonedRetryWindow;
    }

    public void setAbandonedRetryWindow(Duration abandonedRetryWindow) {
        this.abandonedRetryWindow = abandonedRetryWindow;
    }
}
