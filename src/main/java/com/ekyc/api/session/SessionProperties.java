package com.ekyc.api.session;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The session module's configuration.
 *
 * <p><strong>THE TWO TTLs ARE SEPARATE, AND THEY MEASURE DIFFERENT THINGS.</strong>
 *
 * <ul>
 *   <li>The {@code handoffCodeTtl} is <strong>ten minutes</strong> — the window in which a
 *       code can be exchanged for a session token. It is short because the code travels by
 *       SMS, by email and through a link in a message the customer may not open for hours.
 *       A code valid for a day is a code sitting in someone's inbox for a day.</li>
 *   <li>The {@code sessionTtl} is <strong>twenty-four hours</strong> — the window in which
 *       the customer may resume and finish the journey. It is long because the journey
 *       includes a human reading a document, and because the resume flow (task 8.4) must
 *       work for a customer who comes back the next day.</li>
 * </ul>
 *
 * <p><strong>WHY THE SESSION TTL IS NOT "UNTIL THE CUSTOMER IS DONE".</strong> Because a
 * session that never ends is a session whose token never stops working, and the whole
 * point of the opaque-token design is that the session's state decides the token's
 * authority. A hard expiry is the backstop that keeps an abandoned session from leaving a
 * live credential behind indefinitely.
 */
@ConfigurationProperties(prefix = "ekyc.session")
public class SessionProperties {

    /**
     * How long a session may live before it expires.
     *
     * <p>Twenty-four hours. The journey must survive a night; it must not survive a week.
     */
    private Duration sessionTtl = Duration.ofHours(24);

    /**
     * How long a handoff code may be exchanged for a session token.
     *
     * <p>Ten minutes. This is the window in which the code is useful at all.
     */
    private Duration handoffCodeTtl = Duration.ofMinutes(10);

    /**
     * The base URL of the hosted flow.
     *
     * <p><strong>THE HANDOFF URL IS BUILT FROM THIS, SO IT IS A DEPLOYMENT SETTING AND NOT
     * A CONSTANT.</strong> A hardcoded host would send every customer to whichever
     * environment the build happened to be made in — the classic way a sandbox URL ends up
     * in a production message.
     *
     * <p>In the {@code prod} profile this is a bare {@code ${EKYC_WEB_BASE_URL}} with no
     * default, so a production deploy that forgot to set it fails the startup validator
     * rather than sending real customers to localhost.
     *
     * <p><strong>THE DEFAULT IS THE WEB APP'S PORT, AND IT WAS NOT ALWAYS.</strong> The
     * default was {@code http://localhost:3000}, which is GRAFANA's port in this stack —
     * the web app is on 5173. So a deploy that relied on the default handed the bank a
     * handoff URL pointing at a Grafana dashboard, and the customer clicked it and landed
     * somewhere that had nothing to do with eKYC. Nothing noticed, because the journey
     * scripts read the handoff CODE out of the response and never opened the URL.
     */
    private String webBaseUrl = "http://localhost:5173";

    public Duration getSessionTtl() {
        return sessionTtl;
    }

    public void setSessionTtl(Duration sessionTtl) {
        this.sessionTtl = sessionTtl;
    }

    public Duration getHandoffCodeTtl() {
        return handoffCodeTtl;
    }

    public void setHandoffCodeTtl(Duration handoffCodeTtl) {
        this.handoffCodeTtl = handoffCodeTtl;
    }

    public String getWebBaseUrl() {
        return webBaseUrl;
    }

    public void setWebBaseUrl(String webBaseUrl) {
        this.webBaseUrl = webBaseUrl;
    }
}
