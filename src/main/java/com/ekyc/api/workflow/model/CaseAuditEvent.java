package com.ekyc.api.workflow.model;

import java.time.Instant;
import java.util.UUID;

/**
 * One event in a case's decision trail.
 *
 * <p><strong>THIS IS THE PROJECTION'S EVENT, NOT THE AUDIT ROW.</strong> It comes from
 * {@code workflow.case_audit_view} (task 5.13), which is a COPY of the {@code audit}
 * schema's row, written by the same worker in the same transaction. The API has no
 * privilege on the {@code audit} schema at all — this is its only path to the trail.
 *
 * <p><strong>THE PAYLOAD IS NOT CARRIED, AND THE HASHES ARE NOT CARRIED.</strong> The
 * payload can hold the provider's raw answer, the thresholds that were applied and the
 * scores that were computed — all of which the bank-facing record must not contain. The
 * hashes are the tamper-evidence chain, and they belong to the compliance artefact rather
 * than to the bank's operational view. What is carried is the FACT of each event: what
 * happened, who did it, and when.
 *
 * @param eventId        the event's identifier
 * @param sequenceNumber the tenant's chain position
 * @param eventType      what happened
 * @param action         the domain verb
 * @param resourceType   what it was about
 * @param resourceId     which one
 * @param actorType      who did it — a person, a system or the customer
 * @param actorId        which one
 * @param occurredAt     when it happened
 * @param recordedAt     when it was written down
 * @param correlationId  the trace id
 */
public record CaseAuditEvent(
        UUID eventId,
        long sequenceNumber,
        String eventType,
        String action,
        String resourceType,
        String resourceId,
        String actorType,
        String actorId,
        Instant occurredAt,
        Instant recordedAt,
        String correlationId) {
}
