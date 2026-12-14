package com.ekyc.api.session.duplicate;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The one-number-one-KYC-per-bank rule's configuration.
 *
 * <p><strong>THE BLOCKING STATUSES ARE CONFIGURATION, AND NOT A CONSTANT IN THE
 * SERVICE.</strong> The set of statuses that stop a customer starting a second KYC at the
 * same bank is a POLICY — a bank may decide that a refused application still lets the
 * customer try again, or that an application awaiting a decision does not. Encoding it as
 * {@code PENDING_MAKER, ACCEPTED, REJECTED} in the service would make it a fact about the
 * platform rather than a fact about the tenant, and changing it would need a rebuild and
 * a redeploy of every bank at once.
 *
 * <p>So the set lives here, and the service reads it. The default is the strict set: an
 * application the bank is holding, one it has approved, and one it has refused all block
 * a new KYC — because a customer whose application is at the bank must be told what is
 * happening to it rather than quietly started again.
 */
@ConfigurationProperties(prefix = "ekyc.duplicate")
public class KycDuplicateProperties {

    /**
     * The statuses that stop a customer starting another KYC at the same bank.
     *
     * <p>The default is the strict set, and it is deliberately NOT the whole set of
     * decided statuses: {@code PENDING_CHECKER} is not in it, because a case at the
     * checker stage is still {@code PENDING_MAKER}'s sibling and a tenant that wants it
     * to block can say so.
     */
    private List<String> blockingStatuses =
            List.of("PENDING_MAKER", "ACCEPTED", "REJECTED");

    public List<String> getBlockingStatuses() {
        return blockingStatuses;
    }

    public void setBlockingStatuses(List<String> blockingStatuses) {
        this.blockingStatuses = blockingStatuses == null ? List.of() : List.copyOf(blockingStatuses);
    }

    /**
     * Whether a status blocks a new KYC.
     *
     * <p><strong>THE COMPARISON IS CASE-INSENSITIVE, AND THE SET IS NORMALISED WHEN IT IS
     * SET.</strong> A status is a status whatever case it was written in, and a
     * configuration value that said {@code pending_maker} would otherwise silently block
     * nothing at all — a rule that quietly does not apply is worse than no rule, because
     * the dashboard would show the duplicate as permitted.
     *
     * @param status the status to ask about
     * @return whether an application in that status blocks a new KYC
     */
    public boolean blocks(String status) {
        if (status == null) {
            return false;
        }
        for (String blocking : blockingStatuses) {
            if (blocking.equalsIgnoreCase(status)) {
                return true;
            }
        }
        return false;
    }
}
