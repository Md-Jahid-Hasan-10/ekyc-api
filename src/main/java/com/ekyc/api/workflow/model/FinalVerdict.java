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
 * <p><strong>ONE VERDICT PER CASE.</strong> A case that could hold two verdicts would have
 * two outcomes, and "the outcome" would depend on the query plan.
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
        Instant decidedAt) {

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
