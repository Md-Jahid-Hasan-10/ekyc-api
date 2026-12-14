package com.ekyc.api.client;

import java.util.List;

/**
 * The platform's default account types — the kinds of account a bank may offer.
 *
 * <p><strong>WHY THE LIST LIVES HERE AND NOT IN THE VALIDATOR OR IN THE SEEDER.</strong>
 * Three things need this list and they must not be allowed to disagree:
 *
 * <ul>
 *   <li>the payload the platform writes for a tenant that was onboarded without a
 *       journey — {@link DefaultJourneySeeder};
 *   <li>the set the server ACCEPTS when a step's configuration names none —
 *       {@code StepPayloadValidator};
 *   <li>the set the customer is OFFERED — through the client's own fallback.
 * </ul>
 *
 * <p>Two of the three are the same list, and the third is the same list read by a
 * different process. A drift between them is a customer asked a question whose answers
 * the server would refuse, or a step whose options never appeared at all — which is
 * exactly the defect the ACCOUNT_TYPE step had: the seeded payload named no account
 * types, so the client rendered a legend and no options, while the server would have
 * accepted any of these five.
 *
 * <p><strong>AND THE ORDER IS THE ORDER THEY ARE OFFERED IN.</strong> A bank that
 * configures its own list decides its own order; a bank that names none gets the
 * platform's, in the platform's order.
 */
public final class AccountTypeCatalog {

    /**
     * The platform's default account types, in the order they are offered.
     */
    public static final List<String> DEFAULT_ACCOUNT_TYPES = List.of(
            "SAVINGS",
            "CURRENT",
            "STUDENT",
            "FIXED_DEPOSIT",
            "DPS");

    /**
     * The Bangla names of the platform's default account types.
     *
     * <p><strong>WHY THE PLATFORM CARRIES NAMES FOR ITS OWN DEFAULTS.</strong> A customer
     * reads a label, not an identifier. "SAVINGS" is the bank's plumbing; "সঞ্চয়" is
     * what the customer reads on the account. A tenant that configured no labels still
     * needs its customers to read a label.
     */
    public static final java.util.Map<String, String> DEFAULT_LABELS_BN =
            java.util.Map.of(
                    "SAVINGS", "সঞ্চয়",
                    "CURRENT", "চলতি",
                    "STUDENT", "শিক্ষার্থী",
                    "FIXED_DEPOSIT", "ফিক্সড ডিপোজিট",
                    "DPS", "ডিপিএস");

    /**
     * The English names of the platform's default account types.
     */
    public static final java.util.Map<String, String> DEFAULT_LABELS_EN =
            java.util.Map.of(
                    "SAVINGS", "Savings",
                    "CURRENT", "Current",
                    "STUDENT", "Student",
                    "FIXED_DEPOSIT", "Fixed deposit",
                    "DPS", "DPS");

    private AccountTypeCatalog() {
    }
}
