package com.ekyc.api.workflow.model;

import com.ekyc.contracts.domain.ReviewModel;

/**
 * The tenant's review model, and how the platform works out which one a tenant uses.
 *
 * <p><strong>WHY THE REVIEW MODEL IS DERIVED RATHER THAN STORED.</strong> MASTER.md task
 * 9.1 says the review models are "per the tenant's config", and MASTER.md's U2 records the
 * default as {@code MAKER_CHECKER_BANK}. But there is no review-model column anywhere in
 * the {@code client} schema — the tables carry {@code client_compliance_policies.
 * four_eyes_required} (a boolean) and {@code client_settings.branch_selection_mode} (a
 * mode), and nothing that names a review model.
 *
 * <p>So the model is derived from the two settings that DO exist, and the derivation is
 * total: every combination of those two settings maps to exactly one review model. That
 * matters, because a review model that could be absent would leave the application with no
 * rule about how many people must approve it, and "no rule" is not a safe default — it is
 * the rule that lets one person approve a case that needed two.
 *
 * <p><strong>THE DERIVATION, AND WHY EACH STEP IS THE ONLY SAFE ONE.</strong>
 *
 * <ul>
 *   <li>{@code four_eyes_required = false} → {@link ReviewModel#SINGLE_LEVEL}. One
 *       reviewer approves. The tenant has said one pair of eyes is enough.</li>
 *   <li>{@code four_eyes_required = true} and the branch mode is branch-scoped →
 *       {@link ReviewModel#MAKER_CHECKER_BRANCH}. The maker is branch staff; the checker is
 *       bank staff.</li>
 *   <li>{@code four_eyes_required = true} otherwise → {@link ReviewModel#MAKER_CHECKER_BANK}.
 *       The maker and the checker are both at the bank. This is MASTER.md's U2 default,
 *       and it is the default because it is the only model that requires nothing the
 *       platform does not already know — it does not need to know which branch the maker
 *       belongs to.</li>
 * </ul>
 *
 * <p><strong>WHY "OTHERWISE" IS NOT AN ERROR.</strong> The branch mode is an enum with
 * three values and this resolver reads two of them by name; a mode added later must not
 * make every case undeliverable. The fallback is the bank-wide model, which is the
 * strictest of the three in the sense that matters: it still requires two distinct people.
 * A tenant that has not configured branch routing gets the model that needs the fewest
 * assumptions, and it is still four-eyes.
 *
 * <p><strong>THE MODEL IS COPIED ONTO THE APPLICATION AT SUBMISSION.</strong> It is not
 * read live. The rule a case was admitted under must not change while it is being worked:
 * a case admitted under a two-person model must not become decidable by one person because
 * the bank changed its policy halfway through. This is the same reason the step order is
 * copied onto the session rather than read from the configuration on every step.
 */
public final class ReviewModelResolver {

    private ReviewModelResolver() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The branch-selection mode that means "the customer may choose a branch".
     *
     * <p><strong>THIS IS THE {@code client_settings.branch_selection_mode} VOCABULARY,
     * NOT THE CONTRACTS' {@code BranchSelectionMode}.</strong> The column's CHECK
     * constraint allows {@code CUSTOMER_SELECT | AUTO_ASSIGN | FIXED}, while the contracts'
     * enum is {@code BANK_FIXED | CUSTOMER_SELECT | CUSTOMER_SELECT_WITHIN_SHORTLIST} —
     * two vocabularies that overlap on exactly one value. The column's own vocabulary is
     * used here because this is the column's value being read; the two are reconciled in
     * MASTER.md's decision on the branch-selection mode, not here, where guessing at a
     * translation would silently change which cases need a branch-based maker.
     */
    public static final String BRANCH_SELECTION_CUSTOMER_CHOOSES = "CUSTOMER_SELECT";

    /**
     * The branch-selection mode that means "the bank assigns the branch".
     */
    public static final String BRANCH_SELECTION_AUTO_ASSIGN = "AUTO_ASSIGN";

    /**
     * The branch-selection mode that means "the branch is fixed for this tenant".
     */
    public static final String BRANCH_SELECTION_FIXED = "FIXED";

    /**
     * Works out the review model for a tenant.
     *
     * @param fourEyesRequired       whether the tenant requires two distinct reviewers
     * @param branchSelectionMode    the tenant's branch-selection mode
     * @return the review model the tenant's cases are admitted under
     */
    public static ReviewModel resolve(boolean fourEyesRequired, String branchSelectionMode) {
        if (!fourEyesRequired) {
            return ReviewModel.SINGLE_LEVEL;
        }

        if (isBranchScoped(branchSelectionMode)) {
            return ReviewModel.MAKER_CHECKER_BRANCH;
        }

        return ReviewModel.MAKER_CHECKER_BANK;
    }

    /**
     * Whether a branch-selection mode means the maker is BRANCH staff rather than bank
     * staff.
     *
     * <p>A mode the platform does not recognise is NOT treated as branch-scoped. The
     * fallback is the bank-wide model, which still requires two distinct people — so an
     * unrecognised mode cannot weaken the four-eyes rule, which is the one thing that must
     * never be weakened by a configuration change.
     *
     * @param branchSelectionMode the tenant's branch-selection mode
     * @return whether the mode routes the maker through a branch
     */
    private static boolean isBranchScoped(String branchSelectionMode) {
        if (branchSelectionMode == null) {
            return false;
        }

        return BRANCH_SELECTION_AUTO_ASSIGN.equals(branchSelectionMode)
                || BRANCH_SELECTION_FIXED.equals(branchSelectionMode);
    }

    /**
     * Whether the review model requires a maker and a checker to be DIFFERENT people.
     *
     * <p>The four-eyes rule, expressed against the contract's own vocabulary. It is asked
     * of the model rather than of the application, so that the rule lives in one place and
     * every caller — the submission path, the review path, the correction path — asks the
     * same question of the same thing.
     *
     * @param reviewModel the review model
     * @return whether two distinct people must decide
     */
    public static boolean requiresFourEyes(ReviewModel reviewModel) {
        return reviewModel == ReviewModel.MAKER_CHECKER_BANK
                || reviewModel == ReviewModel.MAKER_CHECKER_BRANCH;
    }
}
