package com.ekyc.api.session;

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
 * Writes the session module's events into the platform's outbox.
 *
 * <p><strong>THE SESSION MODULE'S HALF OF THE PLATFORM'S ONLY EVENT PATH.</strong> The
 * workflow module already writes one event this way — {@code verdict.corrected}, from
 * {@code CorrectionService}. Before this class existed, that was the <em>only</em> event
 * the API ever produced, so a real customer journey wrote nothing at all: no
 * {@code session.created}, no {@code session.step_completed}, no
 * {@code session.submitted}, no {@code session.abandoned}. The outbox stayed empty, so
 * nothing reached Kafka, so the worker's consumers saw nothing, so the audit trail
 * recorded nothing and the bank's webhook never fired.
 *
 * <p>The topics already existed. The plumbing was already proven — {@code audit.event}
 * and {@code session.submitted} both carried records all the way through outbox →
 * publisher → Kafka → worker → audit row → webhook delivery. The gap was only ever at
 * the API's write side. This class is that write side.
 *
 * <p><strong>THE WRITE GOES ON THE SESSION POOL, INSIDE THE CALLER'S TRANSACTION.</strong>
 * The outbox pattern's guarantee is that the event row commits WITH the state change
 * that caused it, or not at all — and a write on a different connection cannot make
 * that promise. So the writer uses the same {@code JdbcTemplate} the session wrote its
 * rows with, and it opens no transaction of its own: it inherits the caller's.
 *
 * <p><strong>AND THAT IS WHY THE SESSION ROLE NEEDS A CROSS-SCHEMA GRANT.</strong> The
 * outbox lives in {@code shared} and the session lives in {@code session}. The writer
 * cannot be on the shared pool without breaking atomicity, so the session role is
 * granted INSERT on {@code shared.outbox} and nothing else — the third sanctioned
 * cross-schema exception in the platform, after the workflow role and the worker's
 * audit consumer. See {@code shared/V10__grant_session_outbox.sql}.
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
 * <p><strong>THE PAYLOAD COLUMN HOLDS THE WHOLE ENVELOPE, NOT JUST THE ENVELOPE'S
 * {@code payload} FIELD.</strong> That is the platform's contract: the published Kafka
 * message must be the envelope, because the trace is carried by the envelope. The
 * consumer reads the envelope's own {@code payload} field out of it.
 *
 * <p><strong>THE EVENT ID IS MINTED ONCE AND NEVER REGENERATED.</strong> It is the
 * idempotency key: the consumer dedups on it, and a producer that mints a fresh id on
 * every retry defeats deduplication completely. So the id is derived from the thing the
 * event is about — the session id and the event type — which means the same session
 * step can only ever produce one event, however many times it is retried.
 */
@Component
public class SessionOutboxWriter {

    /**
     * The event types the session module publishes.
     *
     * <p><strong>THESE FOUR NAMES ARE THE PLATFORM'S, NOT THE WEBHOOK MODULE'S.</strong>
     * They are the ones MASTER.md task 1.4 names for the session domain, and the ones the
     * API's own webhook-endpoint validation accepts in a bank's subscription
     * ({@code WebhookService.KNOWN_EVENTS}).
     *
     * <p>The bank-facing names are different — {@code case.submitted} and friends — and
     * the webhook module maps one onto the other. The platform's names describe what
     * happened inside the platform; the webhook module's names describe what the BANK is
     * being told.
     */
    public static final String EVENT_SESSION_CREATED = "session.created";
    public static final String EVENT_SESSION_STEP_COMPLETED = "session.step_completed";
    public static final String EVENT_SESSION_SUBMITTED = "session.submitted";
    public static final String EVENT_SESSION_ABANDONED = "session.abandoned";

    /**
     * The topics those events are published on.
     *
     * <p>Each event's own topic, which exists because task 1.4 creates one topic per
     * domain event. The webhook consumer subscribes to {@code session.submitted}, which
     * is what turns that one into a bank callback.
     */
    public static final String TOPIC_SESSION_CREATED = "session.created";
    public static final String TOPIC_SESSION_STEP_COMPLETED = "session.step_completed";
    public static final String TOPIC_SESSION_SUBMITTED = "session.submitted";
    public static final String TOPIC_SESSION_ABANDONED = "session.abandoned";

    /**
     * The audit topic.
     *
     * <p>The audit consumer's ONLY subscription. An event that is not on this topic does
     * not enter the audit trail, whatever else it is published on.
     */
    public static final String TOPIC_AUDIT = "audit.event";

    /**
     * The aggregate type — what a session event is about.
     *
     * <p>It is the per-entity ordering key's companion: the aggregate id is the session
     * id, so every event about one session shares an aggregate, and a consumer that
     * orders by aggregate sees that session's events in the order they happened.
     */
    public static final String AGGREGATE_TYPE_SESSION = "kyc_session";

    /**
     * The insert of an outbox row.
     *
     * <p><strong>THE ROW IS NOT MARKED AS PUBLISHED.</strong> That is the publisher's
     * job, and it is a different role: {@code shared.outbox}'s {@code published_at} is
     * stamped by the publisher, and the session role has no UPDATE on the table — so the
     * session module physically cannot mark its own events as published. That asymmetry
     * is the point: a role that could mark an event published without publishing it would
     * lose events.
     */
    private static final String INSERT_OUTBOX_SQL = """
            INSERT INTO shared.outbox
                (event_id, aggregate_type, aggregate_id, topic, event_type, payload,
                 correlation_id, client_id, environment, created_at, published_at, attempts)
            VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, now(), NULL, 0)
            """;

    private final JdbcTemplate sessionJdbcTemplate;

    private final Environment environment;

    /**
     * @param sessionJdbcTemplate the session template — the SAME pool the session's own
     *                             transaction runs on, so the row commits with it
     * @param gatewayProperties   the gateway properties, for the running environment
     */
    @org.springframework.beans.factory.annotation.Autowired
    public SessionOutboxWriter(
            @Qualifier("sessionJdbcTemplate")
            JdbcTemplate sessionJdbcTemplate,
            com.ekyc.api.gateway.GatewayProperties gatewayProperties) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
        this.environment = gatewayProperties.getEnvironment();
    }

    /**
     * Writes one event, on its own topic AND on the audit topic.
     *
     * <p><strong>IT IS CALLED FROM INSIDE THE CALLER'S TRANSACTION, AND IT OPENS NONE OF
     * ITS OWN.</strong> There is no {@code @Transactional} here on purpose: a second
     * transaction manager would bind the write to a different connection, and the outbox
     * row would no longer commit with the session change it belongs to.
     *
     * @param eventId       the event's id — the idempotency key, minted by the caller
     * @param aggregateId   the session's id
     * @param topic         the event's own topic
     * @param envelope      the event — its own {@code eventType} is the row's
     *                      {@code event_type}, and it is serialised whole into the
     *                      {@code payload} column
     * @param correlationId the trace id
     * @param clientId      the tenant
     */
    public void write(UUID eventId,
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

        insert(eventId, aggregateId, topic, envelope.eventType(), body.toString(),
                correlationId, clientId);

        // THE SAME EVENT, ON THE AUDIT TOPIC.
        //
        // The audit consumer subscribes to `audit.event` and NOTHING else, so this second
        // row is what puts the event into the audit trail. The event id is deliberately
        // THE SAME — it is one event, going to two consumers, and the audit consumer
        // dedups on it. The two rows differ only in their topic.
        if (!TOPIC_AUDIT.equals(topic)) {
            insert(eventId, aggregateId, TOPIC_AUDIT, envelope.eventType(), body.toString(),
                    correlationId, clientId);
        }
    }

    /**
     * The one insert.
     *
     * @param eventId       the event's id
     * @param aggregateId   the session's id
     * @param topic         the topic
     * @param eventType     the event type
     * @param payload       the whole envelope, serialised
     * @param correlationId the trace id
     * @param clientId      the tenant
     */
    private void insert(UUID eventId,
            UUID aggregateId,
            String topic,
            String eventType,
            String payload,
            UUID correlationId,
            UUID clientId) {

        sessionJdbcTemplate.update(INSERT_OUTBOX_SQL,
                eventId,
                AGGREGATE_TYPE_SESSION,
                aggregateId,
                topic,
                eventType,
                payload,
                correlationId,
                clientId,
                environment.name());
    }

    /**
     * The event id for a session event.
     *
     * <p><strong>IT IS DERIVED FROM THE SESSION AND THE EVENT TYPE, SO IT IS STABLE
     * ACROSS RETRIES.</strong> A producer that mints a fresh id on every attempt defeats
     * deduplication completely — a retried request would produce a second event, and the
     * consumer would treat it as a distinct fact.
     *
     * <p><strong>THE STEP IS PART OF THE KEY, BECAUSE A STEP COMPLETES ONCE.</strong> The
     * step engine's replay guard refuses a second attempt at a step that has passed, so
     * there is exactly one completion per (session, step) — and the key says so. A
     * session event that is not about a step (created, submitted, abandoned) uses a
     * literal discriminator instead, so it can never collide with a step's event.
     *
     * @param sessionId the session
     * @param eventType the event type
     * @param stepType  the step, or null when the event is not about a step
     * @return the event id
     */
    public static UUID eventIdFor(UUID sessionId, String eventType, String stepType) {
        String discriminator = stepType == null ? eventType : eventType + ":" + stepType;
        return UUID.nameUUIDFromBytes(
                (discriminator + ":" + sessionId)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * The correlation id for an outbox row, from the ambient one.
     *
     * <p><strong>THE AMBIENT CORRELATION ID IS NOT ALWAYS A UUID, AND THE COLUMN IS
     * {@code uuid NOT NULL}.</strong> The API's correlation id is a tracing label: a
     * caller may supply {@code X-Correlation-Id} with any value, and the filter
     * sanitises it rather than rejecting it — because a tracing label is not a security
     * boundary and a malformed one must not fail a request.
     *
     * <p>So a session's event may be written under a correlation id that is not a UUID.
     * Two ways to deal with that, and one of them is wrong:
     *
     * <ul>
     *   <li>{@code UUID.fromString(...)} — which would throw. A session whose request
     *       carried a non-UUID tracing label would fail, and the bank would never hear
     *       about the submission.</li>
     *   <li><strong>Fall back to the event id.</strong> The event id is a UUID, it is the
     *       idempotency key, and it is the one identifier that is guaranteed to exist and
     *       to be unique. A row whose correlation id is the event id still ties the event
     *       to itself, and the trace across the seam is lost rather than the submission.</li>
     * </ul>
     *
     * @param ambient the ambient correlation id, or null
     * @param eventId the event's id — the fallback
     * @return the correlation id to write
     */
    public static UUID correlationIdFor(String ambient, UUID eventId) {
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
     * Builds the envelope of a session event.
     *
     * <p><strong>THE ENVELOPE'S ENVIRONMENT IS THE SAME VALUE THE ROW'S ENVIRONMENT COLUMN
     * CARRIES.</strong> The publisher uses that column to keep a sandbox event from ever
     * reaching a production consumer, so the two must not be able to disagree — and they
     * cannot, because both are read from the same bean.
     *
     * @param eventId       the event's id — the idempotency key
     * @param eventType     the event type
     * @param occurredAt    when the thing happened
     * @param clientId      the tenant
     * @param correlationId the trace id
     * @param actorId       who performed the act, or null for the platform itself
     * @param payload       the sanitised body
     * @return the envelope
     */
    public EventEnvelope envelope(UUID eventId,
            String eventType,
            Instant occurredAt,
            UUID clientId,
            UUID correlationId,
            UUID actorId,
            Map<String, Object> payload) {

        Actor actor = actorId == null
                ? new Actor(ActorType.SYSTEM, null)
                : new Actor(ActorType.USER, actorId.toString());

        return EventEnvelope.of(
                eventId.toString(),
                eventType,
                occurredAt,
                clientId.toString(),
                environment,
                correlationId.toString(),
                actor,
                ContractMapper.mapper().valueToTree(payload));
    }

    /**
     * The payload of a session event.
     *
     * <p><strong>IT NAMES THE SESSION AND THE CUSTOMER'S REFERENCE, AND NOTHING ELSE.</strong>
     * PRD §15 puts internal thresholds, scores and reviewer comments on the list of things
     * that are never sent out; the customer reference is the bank's own identifier for the
     * customer, so the bank can match the event to its own record. The session id is
     * there so the bank's webhook can be correlated back to the platform.
     *
     * <p><strong>THE CUSTOMER REFERENCE IS THE BANK'S, NOT THE CUSTOMER'S PII.</strong> It
     * is whatever identifier the bank chose, which is why it is safe to publish and the
     * customer's email is not.
     *
     * @param sessionId         the session
     * @param customerReference the bank's identifier for the customer
     * @return the payload
     */
    public static Map<String, Object> payload(UUID sessionId, String customerReference) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessionId", sessionId.toString());
        payload.put("customerReference", customerReference);
        return payload;
    }

    /**
     * The payload of a step-completion event.
     *
     * <p><strong>IT CARRIES THE STEP AND ITS OUTCOME, AND NOT THE PROVIDER'S RAW
     * RESULT.</strong> The step type and the status are what the bank needs to know the
     * journey advanced. The provider's raw result — the OCR text, the face-match score,
     * the document's extracted fields — is not, and PRD §15 puts scores on the list of
     * things that are never sent out.
     *
     * @param sessionId  the session
     * @param stepType   the step
     * @param status     the step's outcome
     * @param attempts   how many attempts it took
     * @param reasonCode the reason code, when the step failed
     * @return the payload
     */
    public static Map<String, Object> stepPayload(UUID sessionId,
            String stepType,
            String status,
            int attempts,
            String reasonCode) {

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessionId", sessionId.toString());
        payload.put("stepType", stepType);
        payload.put("status", status);
        payload.put("attempts", attempts);
        payload.put("reasonCode", reasonCode);
        return payload;
    }
}
