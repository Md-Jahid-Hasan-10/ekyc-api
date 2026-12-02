package com.ekyc.api.common;

import org.slf4j.MDC;

/**
 * The correlation ID for the current request, held in a {@link ThreadLocal} and in the SLF4J
 * {@link MDC}.
 *
 * <p>This is a COPY of the worker's holder in {@code ekyc-worker}, not a shared component.
 * The two deployables deliberately share no code except the contracts jar (decision D23):
 * {@code ekyc-common-security} and {@code ekyc-common-web} do not exist, so a ThreadLocal
 * holder in one deployable cannot be reached from the other. Each side keeps its own copy,
 * and the copies are kept behaviourally identical by hand.
 *
 * <p><strong>Why it exists.</strong> The correlation ID is the thread that ties the API's log
 * line, the worker's log line and the stored {@code audit_events} row together. If it does
 * not survive serialisation into Kafka, the trace breaks across the seam and the audit row
 * cannot be tied back to the request that caused it. That is hand-off **H6**, and it is the
 * one number a support engineer quotes when a customer reports a problem.
 *
 * <p><strong>Why the MDC as well as the ThreadLocal.</strong> The MDC copy is what puts
 * {@code correlationId} on <em>every</em> log line without every call site having to pass
 * it; the ThreadLocal copy is what code with no ambient logging context reads. Neither
 * replaces the other: a value only in the ThreadLocal would have to be threaded through
 * every method signature, and a value only in the MDC could not be read by the Kafka
 * producer interceptor without the MDC API.
 *
 * <p><strong>Thread discipline.</strong> {@link #clear()} MUST be called in a finally block.
 * A leaked value on a pooled thread attributes one request's events to another — and,
 * because the ID appears in the audit row, that is an attribution error in a compliance
 * record, not merely a confusing log line.
 *
 * <p><strong>Why the API's copy caps rather than rejects.</strong> An inbound
 * {@code X-Correlation-Id} is a tracing label, not a security boundary. It is not
 * credentials and it grants nothing, so a malformed value does not need to fail the
 * request — it needs to be bounded. The cap stops a hostile client pushing an unbounded
 * string into every log line and every Kafka header. The cap is applied in
 * {@code CorrelationIdFilter}, at the edge, before the value is ever stored.
 */
public final class CorrelationIdHolder {

    /**
     * The maximum length of a correlation ID. An inbound value longer than this is truncated
     * rather than rejected, because a correlation ID is not a security boundary — it is a
     * tracing label. The cap exists so a hostile client cannot push an unbounded string into
     * every log line and every Kafka header.
     */
    public static final int MAX_LENGTH = 64;

    /** The MDC key under which the correlation ID is published to the log pattern. */
    public static final String MDC_KEY = "correlationId";

    private static final ThreadLocal<String> CORRELATION_ID = new ThreadLocal<>();

    private CorrelationIdHolder() {
    }

    /**
     * Sets the correlation ID for the current thread and publishes it to the MDC so it appears
     * on every log line emitted from this thread.
     *
     * @param correlationId the correlation ID; blank or {@code null} clears it
     */
    public static void set(String correlationId) {
        if (correlationId == null || correlationId.isBlank()) {
            clear();
            return;
        }
        String capped = correlationId.length() > MAX_LENGTH ? correlationId.substring(0, MAX_LENGTH) : correlationId;
        CORRELATION_ID.set(capped);
        MDC.put(MDC_KEY, capped);
    }

    /**
     * Returns the correlation ID for the current thread, or {@code null} when none is set.
     *
     * <p>This does NOT throw when unset. Unlike the API's tenant context — where reading an
     * unset context must fail loudly — the API has threads that legitimately have no request
     * behind them: a scheduler, a startup listener, an actuator health check. Forcing a
     * failure there would make those paths impossible.
     */
    public static String get() {
        return CORRELATION_ID.get();
    }

    /**
     * Returns the correlation ID for the current thread, generating one if none is set.
     *
     * <p>Used by the Kafka producer interceptor so that <em>every</em> outbound message carries
     * a correlation ID, even one published outside a request context.
     */
    public static String getOrCreate() {
        String current = CORRELATION_ID.get();
        if (current != null && !current.isBlank()) {
            return current;
        }
        String generated = java.util.UUID.randomUUID().toString();
        set(generated);
        return generated;
    }

    /** Returns {@code true} when a correlation ID is set on the current thread. */
    public static boolean isSet() {
        String current = CORRELATION_ID.get();
        return current != null && !current.isBlank();
    }

    /**
     * Clears the correlation ID from the ThreadLocal and the MDC.
     *
     * <p>Call this in a finally block, always.
     *
     * <p><strong>WHY THE MDC ENTRY IS REMOVED RATHER THAN RESET.</strong> Leaving the
     * previous request's ID in the MDC would be the dangerous variant: an idle thread would
     * keep attributing its lines to a request that has already finished, and those lines
     * would reach the audit row under the wrong correlation ID. Removing it is the safe
     * direction.
     *
     * <p>The "every line has a correlationId" guarantee does not depend on this method. It
     * is provided by {@link JsonLoggingConfig}, which writes the field with a default of
     * {@code "none"} when the MDC has no value — so a line written on an idle thread says
     * so explicitly, rather than the field vanishing.
     */
    public static void clear() {
        CORRELATION_ID.remove();
        MDC.remove(MDC_KEY);
    }
}
