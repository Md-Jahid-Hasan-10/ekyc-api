package com.ekyc.api.workflow.model;

import java.time.Instant;
import java.util.UUID;
import com.ekyc.contracts.domain.ReasonCode;

/**
 * The outcome of a case's review — the verdict, and who was responsible for it.
 *
 * <p><strong>THE MAKER AND THE CHECKER ARE RECORDED HERE, AND THAT IS THE FOUR-EYES
 * EVIDENCE.</strong> The rule that the maker may not also be the checker is enforced in
 * code, because the rule is about the SEQUENCE of two acts on one case and a CHECK
 * constraint can only look at one row — a constraint could say "maker_id &lt;&gt;
 * checker_id" on a verdict row, but it could not stop the same person making two review
 * rows, which is the failure the rule exists to prevent. The database's half of the rule
 * is the constraint below; the code's half is the whole rule.
 *
 * <p><strong>ONE VERDICT PER CASE PER ROUND.</strong> A case that could hold two verdicts
 * in the same round would have two outcomes, and "the outcome" would depend on the query
 * plan. But a case that has been CORRECTED is decided more than once, and PRD §9.2 rule 6
 * says the previous verdict stays in history — so the uniqueness is per ROUND, not per case.
 *
 * <p><strong>THE ROUND IS WHICH REVIEW ROUND THE VERDICT BELONGS TO.</strong> Round 1 is
 * the original review; round 2 is the review after the first correction. A case with two
 * verdicts has one current verdict (the highest round) and one superseded one, and
 * {@link #round()} is what tells them apart.
 *
 * @param id             the verdict's identifier
 * @param clientId       the tenant
 * @param applicationId  the case
 * @param verdict        APPROVE or REJECT
 * @param decisionSource where the decision came from
 * @param makerId        who made it — null only for an automated decision
 * @param checkerId      who checked it — null for a single-reviewer or automated decision
 * @param reasonCode     the reason code, for the BANK
 * @param decidedAt      when the decision was made
 * @param round          which review round produced it — 1 for the first
 */
public record FinalVerdict(
        UUID id,
        UUID clientId,
        UUID applicationId,
        KycApplication.Verdict verdict,
        KycApplication.DecisionSource decisionSource,
        UUID makerId,
        UUID checkerId,
        ReasonCode reasonCode,
        Instant decidedAt,
        int round) {

    /**
     * Whether the verdict was produced by two distinct people.
     *
     * @return whether the verdict names both a maker and a checker
     */
    public boolean isFourEyes() {
        return decisionSource == KycApplication.DecisionSource.FOUR_EYES;
    }

    /**
     * Whether nobody decided this case by hand.
     *
     * @return whether the decision was automated
     */
    public boolean isAutomated() {
        return decisionSource == KycApplication.DecisionSource.AUTOMATED;
    }
}
