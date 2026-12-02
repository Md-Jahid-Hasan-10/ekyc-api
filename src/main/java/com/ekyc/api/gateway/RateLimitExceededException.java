package com.ekyc.api.gateway;

/**
 * The caller exceeded a rate limit.
 *
 * <p>Carries the {@code Retry-After} value, because a client that does not know when to come
 * back will either hammer the endpoint or give up on the operation entirely.
 *
 * <p><strong>WHY THE LIMIT ITSELF IS NOT IN THE EXCEPTION.</strong> The exception is the
 * thing that becomes the response, and telling a caller their exact quota is free
 * reconnaissance — it tells an attacker precisely how fast they can scrape before being
 * noticed. The handler puts only {@code retryAfterSeconds} in the details.
 */
public class RateLimitExceededException extends RuntimeException {

    private final long retryAfterSeconds;

    /**
     * @param retryAfterSeconds how long the caller should wait, in seconds
     */
    public RateLimitExceededException(long retryAfterSeconds) {
        super("Rate limit exceeded");
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /** How long the caller should wait before retrying, in seconds. */
    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
