package com.ekyc.api.workflow.model;

import java.time.Instant;
import java.util.UUID;
import com.ekyc.contracts.domain.ReasonCode;

/**
 * A transition in a case's status history — where it came from, where it went, and who
 * moved it.
 *
 * <p><strong>EVERY STATUS CHANGE IS RECORDED, INCLUDING THE FIRST ONE.</strong> The first
 * transition's {@code fromStatus} is null, because the case had no status before it was
 * submitted. The history is what lets a reviewer answer "how did this case get here", and
 * a history that starts at the second transition cannot answer it.
 *
 * <p><strong>THE ROLE IS RECORDED ALONGSIDE THE ACTOR, FOR THE SAME REASON AS IN
 * {@code case_reviews}.</strong> A reviewer's role may change, and the trail must record
 * the role they held when they acted.
 *
 * <p><strong>THE ACTOR MAY BE NULL — AND THE ROLE MAY BE NULL WITH IT.</strong> A
 * transition with an actor must say in what role; the other direction is allowed, because
 * the SYSTEM role exists precisely to be an actor-less role. The submission itself is
 * system-driven.
 *
 * @param id            the transition's identifier
 * @param clientId      the tenant
 * @param applicationId the case that moved
 * @param fromStatus    where it came from — null for the first transition
 * @param toStatus      where it went
 * @param actorId       who moved it — null for a system-driven transition
 * @param actorRole     the role they acted in — null for a system-driven transition
 * @param reasonCode    the reason behind it — null for a transition with no reason
 * @param createdAt     when it happened
 */
public record CaseStatusTransition(
        UUID id,
        UUID clientId,
        UUID applicationId,
        KycApplication.Status fromStatus,
        KycApplication.Status toStatus,
        UUID actorId,
        KycApplication.ReviewerRole actorRole,
        ReasonCode reasonCode,
        Instant createdAt) {
}
