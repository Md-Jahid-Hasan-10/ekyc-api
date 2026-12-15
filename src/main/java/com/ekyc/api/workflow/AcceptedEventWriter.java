package com.ekyc.api.workflow;

import com.ekyc.contracts.ContractMapper;
import com.ekyc.contracts.envelope.Actor;
import com.ekyc.contracts.envelope.ActorType;
import com.ekyc.contracts.envelope.EventEnvelope;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Writes the {@code ekyc.accepted} event into the platform's outbox.
 *
 * <p><strong>THE EVENT ID IS DERIVED, NOT RANDOM, AND THAT IS THE WHOLE
 * IDEMPOTENCY STORY.</strong> A case can only be accepted once — the state machine has
 * no transition out of {@code ACCEPTED}, and the verdict's own uniqueness is on
 * {@code (application_id, round)}. So the event is about the case, and its id is derived
 * from the case's id. A re-run of the same acceptance produces the SAME id, the outbox's
 * uniqueness on {@code (event_id, topic)} refuses the second row, and the bank receives
 * one delivery rather than two.
 *
 * <p><strong>AND THE DERIVATION INCLUDES THE ROUND, SO A CORRECTED CASE GETS A SECOND
 * EVENT.</strong> A case that is corrected and then accepted again is a DIFFERENT fact
 * from the first acceptance — the bank's record of it is superseded. Deriving the id
 * from the case alone would make the second acceptance look like a duplicate of the
 * first and the bank would keep the wrong one. So the round is part of the key, and the
 * correction's own event stays a distinct event type.
 *
 * <p><strong>THE EVENT IS WRITTEN ON THE WORKFLOW POOL, INSIDE THE ACCEPTANCE'S OWN
 * TRANSACTION.</strong> The acceptance and the event commit together or not at all. A
 * delivery that failed, or a worker that was down, cannot lose the event — and an
 * acceptance that rolled back cannot leave a webhook telling the bank a customer was
 * accepted when the case was not.
 */
@Component
public class AcceptedEventWriter {

    /**
     * The event's name.
     *
     * <p><strong>IT IS THE BANK'S VOCABULARY, AND IT IS ONE NAME.</strong> The bank
     * subscribes to it by name, so the name is a contract: changing it would silently
     * stop every bank's subscription, and no failure would announce it — the platform
     * would simply publish to a topic nobody reads.
     */
    public static final String EVENT_TYPE = "ekyc.accepted";

    /**
     * The topic the event is published on.
     *
     * <p><strong>THE TOPIC AND THE EVENT TYPE ARE THE SAME STRING, AND THAT IS
     * DELIBERATE.</strong> The webhook consumer reads {@code ekyc.accepted} and nothing
     * else, so the topic names the event. A separate topic name would be a second thing
     * to keep in step with the first.
     */
    public static final String TOPIC_ACCEPTED = "ekyc.accepted";

    private final WorkflowOutboxWriter outboxWriter;

    private final com.ekyc.api.gateway.GatewayProperties gatewayProperties;

    public AcceptedEventWriter(WorkflowOutboxWriter outboxWriter,
            com.ekyc.api.gateway.GatewayProperties gatewayProperties) {
        this.outboxWriter = outboxWriter;
        this.gatewayProperties = gatewayProperties;
    }

    /**
     * The event id for an acceptance.
     *
     * <p><strong>IT IS DERIVED FROM THE CASE AND THE ROUND, SO IT IS STABLE ACROSS
     * RETRIES AND DISTINCT ACROSS CORRECTIONS.</strong> A random id would be new on
     * every attempt, and a retry would produce a second delivery of the same fact. A
     * derived id is the same id every time, and the outbox's uniqueness refuses the
     * second row.
     *
     * @param applicationId the case
     * @param round         the case's correction round
     * @return the event id
     */
    public static UUID eventIdFor(UUID applicationId, int round) {
        String discriminator = EVENT_TYPE + ":" + round;
        return UUID.nameUUIDFromBytes(
                (discriminator + ":" + applicationId)
                        .getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Writes the acceptance event.
     *
     * <p>MUST run inside the acceptance's transaction, and inside the tenant scope.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param sessionId     the customer's journey
     * @param round         the case's correction round
     * @param acceptedBy    the checker who accepted it
     * @param acceptedAt    when the acceptance happened
     * @param reasonCode    the reason code, or null
     * @param customerReference the bank's identifier for the customer, or null
     * @param branchCode    the branch, or null
     * @param branchDistrict the district the customer named, or null
     * @param branchThana   the thana the customer named, or null
     * @param completedSteps the steps that completed
     * @param stepData      the step map, with each step's status and data
     * @param correlationId the trace id
     */
    public void write(UUID clientId,
            UUID applicationId,
            UUID sessionId,
            int round,
            UUID acceptedBy,
            Instant acceptedAt,
            String reasonCode,
            String customerReference,
            String branchCode,
            String branchDistrict,
            String branchThana,
            java.util.List<String> completedSteps,
            Map<String, Object> stepData,
            UUID correlationId) {

        UUID eventId = eventIdFor(applicationId, round);

        Map<String, Object> payload = new LinkedHashMap<>();

        // THE SCHEMA VERSION, FIRST.
        //
        // <p><strong>IT IS IN THE PAYLOAD, AND IT IS A STRING.</strong> The bank stores
        // what it receives — a payload it cannot parse later is a payload it will silently
        // drop — so the shape carries its own version, and the version is a string so that
        // {@code "1.1"} is a legal next version. A number would make the second version
        // indistinguishable from the first in a bank that only ever saw integers.
        //
        // <p><strong>AND IT IS NOT THE ENVELOPE'S VERSION.</strong> The envelope's
        // {@code version} is the CONTRACTS library's version — the shape of the envelope
        // itself, which the bank does not parse. This is the version of the PAYLOAD, which
        // the bank does parse, and the two move independently: a payload can change while
        // the envelope stays as it is.
        payload.put("schema_version", AcceptedEventPayloadBuilder.SCHEMA_VERSION);

        // THE TENANT. THE BANK KNOWS ITS OWN IDENTIFIER, AND IT IS IN THE PAYLOAD SO
        // THAT A PAYLOAD RECEIVED OUT OF CONTEXT IS STILL ATTRIBUTABLE.
        payload.put("clientId", clientId.toString());

        // THE CASE AND THE JOURNEY. A bank that stores the payload needs both: the case
        // is the record it files, and the journey is the trail behind it.
        payload.put("applicationId", applicationId.toString());
        payload.put("sessionId", sessionId.toString());
        payload.put("round", round);

        // THE ACCEPTANCE. This is the fact the event is about, so it is at the top of
        // the payload rather than buried among the customer's data.
        payload.put("acceptanceStatus", "ACCEPTED");
        payload.put("acceptedBy", acceptedBy == null ? null : acceptedBy.toString());
        payload.put("acceptedAt", acceptedAt.toString());
        payload.put("reasonCode", reasonCode);

        // THE CUSTOMER'S IDENTIFIERS, AS THE BANK KNOWS THEM.
        payload.put("customerReference", customerReference);
        payload.put("branchCode", branchCode);
        payload.put("branchDistrict", branchDistrict);
        payload.put("branchThana", branchThana);

        // THE STEPS. The completed list is a summary; the map is the detail, and each
        // entry carries its own status so that a missing answer is distinguishable from
        // a step that was never asked for.
        payload.put("completedSteps", completedSteps);
        payload.put("steps", stepData);

        EventEnvelope envelope = EventEnvelope.of(
                eventId.toString(),
                EVENT_TYPE,
                acceptedAt,
                clientId.toString(),
                gatewayProperties.getEnvironment(),
                correlationId.toString(),
                new Actor(ActorType.USER, acceptedBy == null ? "system" : acceptedBy.toString()),
                ContractMapper.mapper().valueToTree(payload));

        outboxWriter.write(
                eventId,
                "kyc_application",
                applicationId,
                TOPIC_ACCEPTED,
                envelope,
                correlationId,
                clientId);
    }
}
