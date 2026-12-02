package com.ekyc.api.gateway;

import com.ekyc.contracts.envelope.Environment;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The gateway's tunables — the limits and the environment, all from configuration.
 *
 * <p><strong>WHY THE ENVIRONMENT IS CONFIGURATION AND NOT A CONSTANT.</strong> The running
 * environment decides two things that must never be wrong: which API keys are acceptable, and
 * which data the request may reach. A sandbox key must not work against production data
 * (scenario #2), and that can only be enforced if the service knows which environment it is
 * serving. It is read from {@code ekyc.gateway.environment}, defaulting to {@code SANDBOX},
 * because a default that pointed at production would be the worst possible default.
 *
 * <p><strong>WHY THE LIMITS ARE HERE AND NOT HARDCODED.</strong> The spec is explicit: a
 * tenant may have a different limit. A limit baked into a filter is a limit nobody can change
 * without a redeploy, and the whole point of the per-tenant model is that the bank's traffic
 * profile is not the platform's traffic profile.
 *
 * <p>The limits are GLOBAL defaults here. The per-tenant override arrives later, from the
 * {@code client_settings} table (task 4.13) — but the shape of the lookup is already the right
 * one: {@link #perClientRequestsPerMinute()} is what a tenant falls back to, and a tenant with
 * its own limit substitutes it.
 */
@ConfigurationProperties(prefix = "ekyc.gateway")
public class GatewayProperties {

    /**
     * The environment this service is serving.
     *
     * <p>{@code SANDBOX} by default. A default of {@code PRODUCTION} would mean a developer
     * who forgot to set the variable was talking to production — the wrong direction for the
     * default to fail in.
     */
    private Environment environment = Environment.SANDBOX;

    /**
     * The header the API key arrives in.
     */
    private String apiKeyHeader = "X-API-Key";

    /**
     * How long a resolved API key stays in the Redis cache.
     *
     * <p>Five minutes. Long enough that a busy tenant's requests hit the cache rather than
     * the database on every call; short enough that a revoked key stops working promptly
     * without waiting for a restart or a cache flush.
     *
     * <p><strong>THE TTL IS THE REVOCATION LATENCY, AND THAT IS A DELIBERATE TRADE-OFF.</strong>
     * A revoked key stays usable for up to this long, because the cache is consulted before
     * the database. That is the price of not hitting Postgres on every request. It is bounded
     * and it is small; the alternative — checking the database on every request — trades a
     * five-minute revocation window for a database round trip on every single call, which is
     * a worse trade for a platform whose whole point is throughput.
     */
    private Duration apiKeyCacheTtl = Duration.ofMinutes(5);

    /**
     * The number of requests one API key may make per minute.
     */
    private int perClientRequestsPerMinute = 600;

    /**
     * The number of requests one customer session may make per minute.
     */
    private int perSessionRequestsPerMinute = 120;

    /**
     * The number of requests one IP address may make per minute across the whole API.
     */
    private int perIpRequestsPerMinute = 300;

    /**
     * The number of requests one IP address may make per minute against the resume endpoint.
     *
     * <p>The tightest limit in the system, on purpose. The resume endpoint is the
     * enumeration surface: it takes an identifier and tells the caller whether a session
     * exists. An attacker with a list of identifiers gets one bit per attempt, and a loose
     * limit turns that into a bulk oracle. This limit is what makes the oracle expensive.
     */
    private int resumeRequestsPerMinute = 10;

    /**
     * The number of requests one session may make per minute against the resume endpoint.
     */
    private int resumeSessionRequestsPerMinute = 5;

    public Environment getEnvironment() {
        return environment;
    }

    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    public String getApiKeyHeader() {
        return apiKeyHeader;
    }

    public void setApiKeyHeader(String apiKeyHeader) {
        this.apiKeyHeader = apiKeyHeader;
    }

    public Duration getApiKeyCacheTtl() {
        return apiKeyCacheTtl;
    }

    public void setApiKeyCacheTtl(Duration apiKeyCacheTtl) {
        this.apiKeyCacheTtl = apiKeyCacheTtl;
    }

    public int getPerClientRequestsPerMinute() {
        return perClientRequestsPerMinute;
    }

    public void setPerClientRequestsPerMinute(int perClientRequestsPerMinute) {
        this.perClientRequestsPerMinute = perClientRequestsPerMinute;
    }

    public int getPerSessionRequestsPerMinute() {
        return perSessionRequestsPerMinute;
    }

    public void setPerSessionRequestsPerMinute(int perSessionRequestsPerMinute) {
        this.perSessionRequestsPerMinute = perSessionRequestsPerMinute;
    }

    public int getPerIpRequestsPerMinute() {
        return perIpRequestsPerMinute;
    }

    public void setPerIpRequestsPerMinute(int perIpRequestsPerMinute) {
        this.perIpRequestsPerMinute = perIpRequestsPerMinute;
    }

    public int getResumeRequestsPerMinute() {
        return resumeRequestsPerMinute;
    }

    public void setResumeRequestsPerMinute(int resumeRequestsPerMinute) {
        this.resumeRequestsPerMinute = resumeRequestsPerMinute;
    }

    public int getResumeSessionRequestsPerMinute() {
        return resumeSessionRequestsPerMinute;
    }

    public void setResumeSessionRequestsPerMinute(int resumeSessionRequestsPerMinute) {
        this.resumeSessionRequestsPerMinute = resumeSessionRequestsPerMinute;
    }
}
