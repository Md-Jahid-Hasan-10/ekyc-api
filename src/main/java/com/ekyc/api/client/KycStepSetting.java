package com.ekyc.api.client;

import java.util.List;
import java.util.Optional;

/**
 * The nine KYC steps a tenant may ask its customers for, in the order they run.
 *
 * <p><strong>THE ORDER IS FIXED, AND IT IS FIXED HERE.</strong> The tenant chooses WHICH
 * steps run; the platform decides the order they run in. So the order is a property of the
 * step — a fact about the platform — and not a property of the tenant's choices. A tenant
 * that switches off {@code NID_VERIFICATION} does not move {@code CUSTOMER_INFORMATION} up
 * into its place; the customer goes straight from the branch to their particulars.
 *
 * <p><strong>AND THE SET IS CLOSED.</strong> These nine are the steps the tenant console
 * offers. The platform has other step types — the camera steps, the optional modules — and
 * a tenant configures those through its own configuration version, which carries their
 * content and their per-step configuration. This setting is about the nine steps of the
 * account-opening journey, and a step type outside them cannot be expressed here.
 *
 * <p><strong>WHY THIS IS AN ENUM AND NOT A LIST READ FROM THE DATABASE.</strong> The
 * database holds which steps a tenant has switched ON. It does not hold which steps EXIST:
 * the platform knows that, the same way it knows the dependency graph and the order. If the
 * platform read the set of possible steps from a table, then a row naming a step type
 * nothing else knows about would become a step the platform would have to render — and the
 * platform's step registry is what says which steps exist.
 *
 * <p><strong>WHY PHONE_OTP IS MANDATORY.</strong> It is how the platform knows it is
 * talking to a customer, and it is the anchor the resume path uses to find a journey
 * again. A journey without it is not a journey the platform can complete or resume, so it
 * is a floor — see {@link #isMandatory()}.
 */
public enum KycStepSetting {

    /** Verify the customer's mobile number by OTP. Always first, always on. */
    PHONE_OTP(0, true),

    /** The branch the application is filed under. */
    BRANCH_DETAILS(1, false),

    /** The customer photographs their national identity document. */
    NID_VERIFICATION(2, false),

    /** The customer takes a selfie, and it is compared with the face on their card. */
    FACE_VERIFICATION(3, false),

    /** The customer's own particulars — name, parents, date of birth, address. */
    CUSTOMER_INFORMATION(4, false),

    /** Which kind of account the customer is opening. */
    ACCOUNT_TYPE(5, false),

    /** The money side of the account — currency, opening deposit, operation, statements. */
    ACCOUNT_INFORMATION(6, false),

    /** The people the customer nominates to inherit the balance. */
    NOMINEE_INFORMATION(7, false),

    /** The services the customer wants on the account, and their acceptance of the terms. */
    SERVICE_ENROLLMENT(8, false);

    private final int position;

    private final boolean mandatory;

    KycStepSetting(int position, boolean mandatory) {
        this.position = position;
        this.mandatory = mandatory;
    }

    /**
     * The step's position in the fixed journey.
     *
     * @return the zero-based position
     */
    public int position() {
        return position;
    }

    /**
     * Whether the tenant may switch this step off.
     *
     * @return true if the step is mandatory
     */
    public boolean isMandatory() {
        return mandatory;
    }

    /**
     * Every step, in the fixed order.
     *
     * @return the nine steps
     */
    public static List<KycStepSetting> ordered() {
        return List.of(values());
    }

    /**
     * The step with this name.
     *
     * @param name the step's name
     * @return the step, or empty if the platform does not offer a step of that name
     */
    public static Optional<KycStepSetting> find(String name) {
        if (name == null) {
            return Optional.empty();
        }
        for (KycStepSetting step : values()) {
            if (step.name().equals(name)) {
                return Optional.of(step);
            }
        }
        return Optional.empty();
    }
}
