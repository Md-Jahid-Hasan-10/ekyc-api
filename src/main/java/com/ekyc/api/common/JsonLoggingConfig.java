package com.ekyc.api.common;

import ch.qos.logback.classic.spi.ILoggingEvent;
import java.util.List;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;

/**
 * The platform's log format: one JSON object per line, with the correlation ID on every line.
 *
 * <p><strong>THE FORMAT IS BOOT'S OWN.</strong> Spring Boot 3.4+ ships structured logging
 * out of the box — {@code LogstashStructuredLogFormatter},
 * {@code ElasticCommonSchemaStructuredLogFormatter} and
 * {@code GraylogExtendedLogFormatStructuredLogFormatter} — and the {@code CONSOLE} appender
 * switches to JSON when {@code logging.structured.format.console} is set. So the platform
 * does not need a third-party JSON encoder, and does not get one: the reason to use the
 * framework's own facility rather than a library is that the format is then <em>the same</em>
 * format the worker uses, with no second dependency to keep in step across two deployables.
 *
 * <p>This class is the <strong>field contract</strong>, and it is where the platform's
 * additions live:
 *
 * <ul>
 *   <li>{@link #serviceField()} — the {@code service} member, so a log line can be
 *       attributed to a deployable without knowing which file it came from. Two deployables
 *       write to the same aggregator, and the line does not otherwise say which.</li>
 *   <li>{@link #CONTEXT_FIELDS} — the four request-scoped MDC keys
 *       ({@code correlationId}, {@code traceId}, {@code clientId}, {@code event}) that the
 *       platform puts on every line, and the value each carries when there is no request
 *       behind the line.</li>
 * </ul>
 *
 * <p><strong>WHY THE CORRELATION ID NEEDS A DEFAULT.</strong> Boot's formatter writes the
 * MDC as it finds it, so a key that is absent from the MDC is absent from the JSON. That is
 * the wrong shape for this field. The lines without a correlation ID are the lines written
 * outside a request — startup, shutdown, a scheduler, an actuator probe — and those are
 * precisely the lines where "there was no correlation ID" needs to be <em>visible</em>
 * rather than inferred from a missing key. A field that is sometimes present and sometimes
 * absent cannot be queried reliably; a field that is always present and sometimes says
 * {@code "none"} can.
 *
 * <p>So {@link CorrelationIdHolder} publishes the correlation ID into the MDC, and this
 * class supplies the default for the case where nothing published one.
 *
 * <p><strong>WHY THE CONTRACT IS JAVA AND NOT XML.</strong> The field names are read by the
 * worker, by the log aggregator and by whoever is on an incident at 3am. A contract that
 * lives in an XML file cannot be asserted by a test, and a rename would be a silent breaking
 * change for every log query written against it. Here the names are constants, and
 * {@code JsonLoggingConfigTest} asserts them.
 */
public final class JsonLoggingConfig implements StructuredLoggingJsonMembersCustomizer<ILoggingEvent> {

    /** The value of the {@code service} member on every line: which deployable logged it. */
    public static final String SERVICE_NAME = "ekyc-api";

    /** The JSON member and MDC key for the correlation ID. */
    public static final String CORRELATION_ID_FIELD = "correlationId";

    /** The JSON member and MDC key for the distributed trace ID. */
    public static final String TRACE_ID_FIELD = "traceId";

    /** The JSON member and MDC key for the tenant's client id. */
    public static final String CLIENT_ID_FIELD = "clientId";

    /** The JSON member and MDC key for the domain event name. */
    public static final String EVENT_FIELD = "event";

    /**
     * The value the correlation ID carries on a line written outside any request.
     *
     * <p>"none", not null and not "". It says the line had no request behind it, which is a
     * fact about the line — as opposed to an absent key, which is ambiguous.
     */
    public static final String NO_CORRELATION_ID = "none";

    /**
     * The request-scoped fields that appear on every log line.
     *
     * <p>Listed here so a test can assert the exact set. The set is a contract: a log
     * aggregation query over these names must work, and a field that quietly disappears
     * breaks every query that referenced it.
     */
    public static final List<String> CONTEXT_FIELDS =
            List.of(CORRELATION_ID_FIELD, TRACE_ID_FIELD, CLIENT_ID_FIELD, EVENT_FIELD);

    private JsonLoggingConfig() {
        // Not instantiable. This class is a contract and a customizer factory, not a service.
    }

    /**
     * Adds the platform's members to every structured log line.
     *
     * <p>Registered as the platform's {@link StructuredLoggingJsonMembersCustomizer}, which
     * Boot picks up from {@code META-INF/spring.factories}.
     *
     * <p><strong>WHY THE CONTEXT FIELDS ARE ADDED HERE RATHER THAN LEFT TO THE MDC.</strong>
     * Boot's formatter writes the MDC as it finds it, so a key that is absent from the MDC is
     * absent from the JSON. That is the wrong shape for the correlation ID. The lines
     * without a correlation ID are the lines written outside a request — a Kafka admin
     * thread, a scheduler, a shutdown hook, an actuator probe — and those are precisely the
     * lines where "there was no correlation ID" needs to be <em>visible</em> rather than
     * inferred from a missing key. A field that is sometimes present and sometimes absent
     * cannot be queried reliably; a field that is always present and sometimes says
     * {@code "none"} can.
     *
     * <p>So {@code logging.structured.json.context.include} is {@code false}: the formatter
     * does not write the MDC, and this class writes the four context fields itself, each
     * with a defined behaviour when the MDC has no value. If the formatter wrote them too,
     * every line would carry the field <em>twice</em> — and a JSON object with two
     * {@code correlationId} keys is not a thing a log aggregator should have to parse.
     *
     * <p><strong>THE THREE REQUEST-SCOPED FIELDS ARE OMITTED, NOT EMPTY.</strong>
     * {@code traceId}, {@code clientId} and {@code event} have no meaningful default — there
     * is no "no value" string for "which tenant". They are omitted when absent, so a query
     * for {@code clientId} matches the lines that have one and nothing else. Writing
     * {@code ""} would make a query for an empty tenant match every line outside a request.
     *
     * @param members the members to customise
     */
    @Override
    public void customize(JsonWriter.Members<ILoggingEvent> members) {
        members.add("service", SERVICE_NAME);

        members.add(CORRELATION_ID_FIELD, (ILoggingEvent event) ->
                mdcValue(event, CORRELATION_ID_FIELD, NO_CORRELATION_ID));
        members.add(TRACE_ID_FIELD, (ILoggingEvent event) -> mdcValue(event, TRACE_ID_FIELD, null))
                .whenNotNull();
        members.add(CLIENT_ID_FIELD, (ILoggingEvent event) -> mdcValue(event, CLIENT_ID_FIELD, null))
                .whenNotNull();
        members.add(EVENT_FIELD, (ILoggingEvent event) -> mdcValue(event, EVENT_FIELD, null))
                .whenNotNull();
    }

    /**
     * Reads a context field from the event's MDC, falling back to a default.
     *
     * @param event        the event being written
     * @param key          the MDC key
     * @param defaultValue the value to use when the MDC has no entry; {@code null} means the
     *                     field is omitted
     */
    private static String mdcValue(ILoggingEvent event, String key, String defaultValue) {
        String value = event.getMDCPropertyMap().get(key);
        if (value != null && !value.isBlank()) {
            return value;
        }
        return defaultValue;
    }
}
