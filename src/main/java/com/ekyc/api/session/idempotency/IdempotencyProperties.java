package com.ekyc.api.session.idempotency;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The idempotency module's configuration.
 *
 * <p><strong>THE TTL IS TWENTY-FOUR HOURS, AND IT IS A DEPLOYMENT SETTING.</strong> The
 * value decides how long a bank's key stays replayable, and it is a decision about the
 * bank's own retry behaviour — how long a bank holds a key before it is willing to reuse
 * it for a different request. Making it a constant in the code would mean changing the
 * code to change the policy.
 */
@ConfigurationProperties(prefix = "ekyc.idempotency")
public class IdempotencyProperties {

    /**
     * How long a record stays replayable.
     *
     * <p>Twenty-four hours: a retry is a near-term event.
     */
    private Duration ttl = Duration.ofHours(24);

    /**
     * The longest key the platform will accept.
     *
     * <p><strong>THE KEY IS CALLER-CHOSEN AND STORED, SO ITS LENGTH IS BOUNDED.</strong> An
     * unbounded key is an unbounded row, and the key becomes part of the table's index. 255
     * characters is far more than any real key needs — UUIDs are 36, and a common
     * ULID-shaped key is 26 — while still refusing anything that looks like a mistake.
     */
    private int maxKeyLength = 255;

    public Duration getTtl() {
        return ttl;
    }

    public void setTtl(Duration ttl) {
        this.ttl = ttl;
    }

    public int getMaxKeyLength() {
        return maxKeyLength;
    }

    public void setMaxKeyLength(int maxKeyLength) {
        this.maxKeyLength = maxKeyLength;
    }
}
