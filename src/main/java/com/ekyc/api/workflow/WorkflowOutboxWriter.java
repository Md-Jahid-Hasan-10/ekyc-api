package com.ekyc.api.workflow;

import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.ContractMapper;
import com.ekyc.contracts.envelope.Actor;
import com.ekyc.contracts.envelope.ActorType;
import com.ekyc.contracts.envelope.Environment;
import com.ekyc.contracts.envelope.EventEnvelope;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Writes the workflow module's events into the platform's outbox.
 *
 * <p><strong>THE OUTBOX IS THE PLATFORM'S ONLY EVENT PATH, AND THIS IS THE API'S HALF OF
 * IT.</strong> An event is a row in {@code shared.outbox}; the worker's poller (task 5.3)
 * publishes the rows to Kafka, and the webhook module (task 9.10) delivers them to the bank.
 * So an event that is not an outbox row is an event that never arrives — and the correction
 * event is the one the bank cares about most, because it is the one that tells the bank its
 * first verdict was wrong.
 *
 * <p><strong>THE WRITE GOES ON THE WORKFLOW POOL, INSIDE THE CALLER'S TRANSACTION.</strong>
 * That is the whole reason this class exists rather than a call to the shared pool. The
 * outbox pattern's guarantee is that the event row commits WITH the state change that caused
 * it, or not at all — and a write on a different connection cannot make that promise. So the
 * writer uses the same {@code JdbcTemplate} the correction wrote its rows with, and it opens
 * no transaction of its own: it inherits the caller's.
 *
 * <p><strong>AND THAT IS WHY THE WORKFLOW ROLE NEEDS A CROSS-SCHEMA GRANT.</strong> The
 * outbox lives in {@code shared} and the correction lives in {@code workflow}. The writer
 * cannot be on the shared pool without breaking atomicity, so the workflow role is granted
 * INSERT on {@code shared.outbox} and nothing else — the second sanctioned cross-schema
 * exception in the platform, after the worker's audit consumer. See
 * {@code workflow/V12__grant_workflow_outbox.sql}.
 *
 * <p><strong>THE PAYLOAD COLUMN HOLDS THE WHOLE ENVELOPE, NOT JUST THE ENVELOPE'S
 * {@code payload} FIELD.</strong> That is the platform's contract, and the worker's own
 * writer states it: the published Kafka message must be the envelope, because hand-off H6
 * says the trace is carried by the envelope. So the column holds nine fields — the
 * {@code EventEnvelope} — and the consumer reads the envelope's own {@code payload} field
 * out of it.
 *
 * <p><strong>THE EVENT ID IS MINTED ONCE AND NEVER REGENERATED.</strong> It is the
 * idempotency key: the consumer dedups on it, and a producer that mints a fresh id on every
 * retry defeats deduplication completely. So the id is a parameter — the caller mints it
 * once and hands it over — and the writer never invents one of its own.
 *
 * <p><strong>THE PAYLOAD IS THE SANITISED SHAPE, AND THIS CLASS DOES NOT DECIDE IT.</strong>
 * PRD §15: internal thresholds, scores and reviewer comments are never sent out. The writer
 * takes the payload it is given and writes it; deciding what may be in a payload is the
 * caller's job, and the caller's job is to be narrow about it. What the writer does do is
 * refuse a null payload — an event with no body is a row nobody can act on.
 */
@Component
public class WorkflowOutboxWriter {

    /**
     * The insert of an outbox row.
     *
     * <p><strong>THE ROW IS NOT MARKED AS PUBLISHED.</strong> That is the publisher's job,
     * and it is a different role: {@code shared.outbox}'s {@code published_at} is stamped by
     * the publisher, and the workflow role has no UPDATE on the table — so the workflow
     * module physically cannot mark its own events as published. That asymmetry is the point:
     * a role that could mark an event published without publishing it would lose events.
     */
    private static final String INSERT_OUTBOX_SQL = """
            INSERT INTO shared.outbox
                (event_id, aggregate_type, aggregate_id, topic, event_type, payload,
                 correlation_id, client_id, environment, created_at, published_at, attempts)
            VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, now(), NULL, 0)
            """;

    /**
     * The audit topic.
     *
     * <p><strong>THE AUDIT CONSUMER'S ONLY SUBSCRIPTION.</strong> It reads
     * {@code audit.event} and nothing else — so an event that is not on this topic does
     * not enter the audit trail, whatever else it is published on.
     */
    public static final String TOPIC_AUDIT = "audit.event";

    private final JdbcTemplate workflowJdbcTemplate;

    private final Environment environment;

    /**
     * @param workflowJdbcTemplate the workflow template — the SAME pool the caller's
     *                              transaction runs on, so the row commits with it
     * @param gatewayProperties    the gateway properties, for the running environment
     */
    @org.springframework.beans.factory.annotation.Autowired
    public WorkflowOutboxWriter(
            @Qualifier("workflowJdbcTemplate")
            JdbcTemplate workflowJdbcTemplate,
            com.ekyc.api.gateway.GatewayProperties gatewayProperties) {
        this.workflowJdbcTemplate = workflowJdbcTemplate;
        this.environment = gatewayProperties.getEnvironment();
    }

    /**
     * Writes one event, on its own topic AND on {@code audit.event}.
     *
     * <p><strong>IT IS CALLED FROM INSIDE THE CALLER'S TRANSACTION, AND IT OPENS NONE OF
     * ITS OWN.</strong> There is no {@code @Transactional} here on purpose: a second
     * transaction manager would bind the write to a different connection, and the outbox
     * row would no longer commit with the correction it belongs to.
     *
     * <p><strong>EACH EVENT IS WRITTEN TWICE — ONCE ON ITS OWN TOPIC, ONCE ON
     * {@code audit.event}.</strong> This is not duplication; it is two different consumers
     * with two different subscriptions. The audit consumer reads {@code audit.event} and
     * nothing else. The webhook consumer reads {@code session.submitted} and
     * {@code workflow.verdict_final} and nothing else. So an event written only on its own
     * topic would never reach the audit trail, and an event written only on
     * {@code audit.event} would never reach the bank. Publishing to the wrong topic looks
     * exactly like "the consumer is broken" when it is only misrouted — and the two
     * subscriptions are the reason one row is not enough.
     *
     * <p><strong>THE EVENT ID IS DELIBERATELY THE SAME ON BOTH ROWS.</strong> It is one
     * event, going to two consumers, and the audit consumer dedups on it. The two rows
     * differ only in their topic — and the outbox's uniqueness is on
     * {@code (event_id, topic)}, so the same event id on the same topic is still rejected
     * while the same event id on a different topic is a different publication of the same
     * fact. See {@code shared/V11__outbox_event_id_per_topic.sql}.
     *
     * @param eventId       the event's id — the idempotency key, minted by the caller
     * @param aggregateType what the event is about — {@code "kyc_application"}
     * @param aggregateId   the entity's id — the per-entity ordering key
     * @param topic         the topic the event is published on
     * @param envelope      the event — its own {@code eventType} is the row's
     *                      {@code event_type}, and it is serialised whole into the
     *                      {@code payload} column
     * @param correlationId the trace id — see {@link #correlationIdFor}
     * @param clientId      the tenant
     */
    public void write(UUID eventId,
            String aggregateType,
            UUID aggregateId,
            String topic,
            EventEnvelope envelope,
            UUID correlationId,
            UUID clientId) {

        if (eventId == null) {
            throw new IllegalArgumentException(
                    "eventId must not be null. It is the idempotency key, and an event "
                            + "without one cannot be deduplicated by its consumer.");
        }
        if (envelope == null) {
            throw new IllegalArgumentException(
                    "envelope must not be null. An event with no envelope is a row nobody "
                            + "can act on, and a row nobody can act on is a row nobody will.");
        }
        if (envelope.payload() == null) {
            throw new IllegalArgumentException(
                    "the envelope's payload must not be null. An event with no body is a row "
                            + "nobody can act on.");
        }

        JsonNode body = ContractMapper.mapper().valueToTree(envelope);

        workflowJdbcTemplate.update(INSERT_OUTBOX_SQL,
                eventId,
                aggregateType,
                aggregateId,
                topic,
                envelope.eventType(),
                body.toString(),
                correlationId,
                clientId,
                environment.name());

        // THE SAME EVENT, ON THE AUDIT TOPIC.
        //
        // The audit consumer subscribes to `audit.event` and NOTHING else, so this second
        // row is what puts the event into the audit trail. The event id is deliberately
        // THE SAME — it is one event, going to two consumers, and the audit consumer
        // dedups on it. The two rows differ only in their topic.
        if (!TOPIC_AUDIT.equals(topic)) {
            workflowJdbcTemplate.update(INSERT_OUTBOX_SQL,
                    eventId,
                    aggregateType,
                    aggregateId,
                    TOPIC_AUDIT,
                    envelope.eventType(),
                    body.toString(),
                    correlationId,
                    clientId,
                    environment.name());
        }
    }

    /**
     * The correlation ID for an outbox row, from the ambient one.
     *
     * <p><strong>THE AMBIENT CORRELATION ID IS NOT ALWAYS A UUID, AND THE COLUMN IS
     * {@code uuid NOT NULL}.</strong> The API's correlation id is a tracing label: a caller
     * may supply {@code X-Correlation-Id} with any value, and the filter sanitises it rather
     * than rejecting it — because a tracing label is not a security boundary and a
     * malformed one must not fail a request.
     *
     * <p>So a correction's event may be written under a correlation id that is not a UUID.
     * Two ways to deal with that, and one of them is wrong:
     *
     * <ul>
     *   <li>{@code UUID.fromString(...)} — which would throw. A correction whose request
     *       carried a non-UUID tracing label would fail, and the bank would never hear
     *       about the correction.</li>
     *   <li><strong>Fall back to the event id.</strong> The event id is a UUID, it is the
     *       idempotency key, and it is the one identifier that is guaranteed to exist and
     *       to be unique. A row whose correlation id is the event id still ties the event
     *       to itself, and the trace across the seam is lost rather than the correction.</li>
     * </ul>
     *
     * @param ambient the ambient correlation id, or null
     * @param eventId the event's id — the fallback
     * @return the correlation id to write
     */
    static UUID correlationIdFor(String ambient, UUID eventId) {
        if (ambient == null || ambient.isBlank()) {
            return eventId;
        }
        try {
            return UUID.fromString(ambient);
        } catch (IllegalArgumentException exception) {
            return eventId;
        }
    }

    /**
     * Builds the envelope of a correction event.
     *
     * <p><strong>THE EVENT TYPE IS {@code verdict.corrected}, AND IT IS NOT A VARIANT OF THE
     * VERDICT EVENT.</strong> PRD §9.2 rule 7: "A distinct VERDICT_CORRECTED webhook event
     * type is emitted, so the bank can distinguish a first verdict from a correction."
     *
     * <p>So the name is its own. A bank that has to look inside a payload to tell a first
     * verdict from a correction will eventually treat a correction as a first verdict — and
     * then a customer who was wrongly refused looks like a customer who was wrongly
     * approved.
     *
     * <p><strong>THE ENVELOPE'S ENVIRONMENT IS THE SAME VALUE THE ROW'S ENVIRONMENT COLUMN
     * CARRIES.</strong> The publisher uses that column to keep a sandbox event from ever
     * reaching a production consumer, so the two must not be able to disagree — and they
     * cannot, because both are read from the same bean.
     *
     * @param eventId           the event's id — the idempotency key
     * @param eventType         the event type
     * @param occurredAt        when the correction happened
     * @param clientId          the tenant
     * @param correlationId     the trace id
     * @param actorId           who performed the act
     * @param payload           the sanitised body
     * @return the envelope
     */
    public EventEnvelope correctionEnvelope(UUID eventId,
            String eventType,
            Instant occurredAt,
            UUID clientId,
            UUID correlationId,
            UUID actorId,
            Map<String, Object> payload) {

        return EventEnvelope.of(
                eventId.toString(),
                eventType,
                occurredAt,
                clientId.toString(),
                environment,
                correlationId.toString(),
                new Actor(ActorType.USER, actorId.toString()),
                ContractMapper.mapper().valueToTree(payload));
    }

    /**
     * Builds the payload of a correction event.
     *
     * <p><strong>THE PAYLOAD NAMES WHAT HAPPENED, AND IT DOES NOT CARRY THE COMMENT.</strong>
     * A reviewer's comment is an internal detail — PRD §15 puts reviewer comments on the list
     * of things that are never sent out, and the webhook payload is "the sanitized record".
     * The reason CODE is included, because the bank builds its compliance reporting on reason
     * codes; the free-text comment is not, because a comment is a note between colleagues.
     *
     * @param applicationId        the case
     * @param correctionId         the correction
     * @param correctedDecisionId  the review row that was corrected
     * @param actorId              who corrected
     * @param onBehalfOf           whose decision was corrected, when it was somebody else's
     * @param role                 the queue the corrector acted in
     * @param reasonCode           why the correction was made
     * @param fromStatus           the case's status before the correction
     * @param toStatus             the case's status after the correction
     * @return the payload
     */
    public static Map<String, Object> correctionPayload(UUID applicationId,
            UUID correctionId,
            UUID correctedDecisionId,
            UUID actorId,
            UUID onBehalfOf,
            KycApplication.ReviewerRole role,
            String reasonCode,
            KycApplication.Status fromStatus,
            KycApplication.Status toStatus) {

        Map<String, Object> payload = new LinkedHashMap<>();

        payload.put("applicationId", applicationId.toString());
        payload.put("correctionId", correctionId.toString());
        payload.put("correctedDecisionId", correctedDecisionId.toString());
        payload.put("actorId", actorId.toString());
        payload.put("onBehalfOf", onBehalfOf == null ? null : onBehalfOf.toString());
        payload.put("role", role.value());
        payload.put("reasonCode", reasonCode);
        payload.put("fromStatus", fromStatus.value());
        payload.put("toStatus", toStatus.value());

        return payload;
    }
}
