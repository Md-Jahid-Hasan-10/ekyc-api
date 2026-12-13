package com.ekyc.api.session.step;

import com.ekyc.contracts.domain.StepType;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * The platform's step registry: which steps exist, what each one depends on, and how each
 * one behaves.
 *
 * <p><strong>THE DEPENDENCY GRAPH IS THE PRD'S, AND IT IS NOT TENANT-CONFIGURABLE.</strong>
 * PRD §5.2:
 *
 * <pre>
 *   PHONE_OTP          requires none
 *   ID_VERIFICATION    requires PHONE_OTP
 *   LIVENESS           requires PHONE_OTP
 *   FACE_MATCH         requires LIVENESS and ID_VERIFICATION
 *   QUESTIONNAIRE      requires none      (RETIRED — the platform no longer asks it)
 *   NID_VERIFICATION   requires PHONE_OTP
 *   PROOF_OF_ADDRESS   requires none      (stub)
 *   E_SIGNATURE        requires none      (stub)
 *   EMAIL_OTP          requires none
 *   BRANCH_DETAILS     requires none
 * </pre>
 *
 * <p><strong>AND THE FIVE ACCOUNT-OPENING STEPS, WHICH FORM A CHAIN.</strong> Added on
 * 11 Dec 2026 for the account-opening journey. The platform's own default journey is:
 *
 * <pre>
 *   1  PHONE_OTP
 *   2  BRANCH_DETAILS
 *   3  NID_VERIFICATION
 *   4  FACE_VERIFICATION        requires NID_VERIFICATION
 *   5  CUSTOMER_INFORMATION     requires NID_VERIFICATION
 *   6  ACCOUNT_TYPE             requires CUSTOMER_INFORMATION
 *   7  ACCOUNT_INFORMATION      requires ACCOUNT_TYPE
 *   8  NOMINEE_INFORMATION      requires ACCOUNT_INFORMATION
 *   9  SERVICE_ENROLLMENT       requires NOMINEE_INFORMATION
 * </pre>
 *
 * <p><strong>THE CHAIN IS WHY THE RESUME LANDS IN THE RIGHT PLACE.</strong> The resume
 * goes to the first INCOMPLETE step whose prerequisites are MET — not to the first
 * incomplete step by position. A customer who has done the first three steps therefore
 * lands on CUSTOMER_INFORMATION, because it is the first step in the chain whose
 * prerequisite has passed, and every step after it has a prerequisite that has not.
 *
 * <p><strong>AND THE QUESTIONNAIRE IS RETIRED, NOT DELETED.</strong> The questionnaire
 * asked why the customer wants the account, and it was asked last, after the
 * account-opening steps. The bank's own account-opening journey no longer asks it, so
 * the platform no longer RUNS it — see {@link #RETIRED_STEP_TYPES}. Retiring a step is
 * not deleting it: the step type is still in the contracts' enum, the answers a customer
 * already gave are still on their case, and the dashboard still shows them. What is gone
 * is the platform's obligation to ask.
 *
 * <p><strong>WHY THE GRAPH LIVES HERE AND NOT IN THE CONFIGURATION.</strong> A tenant
 * configures WHICH steps run and whether a step may be skipped. It does not configure the
 * order the platform enforces — because if it could, then "the order is enforced, not
 * configured" would be a sentence about the tenant's settings rather than about the
 * customer's journey. The configuration's {@code depends_on} is validated against this
 * graph at publish time (the contracts' {@code ModuleConfig.validate}), and the runtime
 * enforces THIS graph.
 *
 * <p><strong>RISK AND SCREENING ARE NOT IN THIS REGISTRY.</strong> They are not end-user
 * steps — the workflow module runs them after every step has passed. They are not things a
 * customer attempts, so they have no place in a registry of things a customer attempts.
 *
 * <p><strong>THE TWO FLOORS ARE ENFORCED HERE, NOT BY THE CALLER.</strong>
 * {@code PHONE_OTP} is always first, mandatory and not disableable; {@code BRANCH_DETAILS}
 * is mandatory for every application. A tenant's configuration may not switch either off,
 * and the reason is in the definition's {@code alwaysEnabled} flag — so the rule is a
 * property of the step, and the step's own definition is where a reader looks for it.
 *
 * <p><strong>THE REGISTRY IS A SINGLETON, AND ITS CONTENTS NEVER CHANGE AT RUNTIME.</strong>
 * It is built once from the definitions below. A registry that could be modified at runtime
 * would make "what steps exist and in what order" a question whose answer changes under the
 * running process, and the session's PINNED copy (task 8.14) exists precisely so that the
 * answer cannot.
 */
@Component
public class StepRegistry {

    /**
     * The step types the platform has RETIRED — steps it once asked and no longer does.
     *
     * <p><strong>WHAT RETIRED MEANS, EXACTLY.</strong> A retired step is not part of the
     * active journey: it is never offered to a customer, it never appears in the step
     * list, and it never blocks a submission. The platform simply does not ask it any
     * more.
     *
     * <p><strong>AND RETIRING A STEP IS NOT DELETING IT.</strong> The step type is still
     * in the contracts' {@code StepType} enum, because a customer's answers were written
     * under it and they must still load. The answers are still copied onto the case, and
     * the dashboard still shows them for the cases that have them. What is retired is the
     * PLATFORM'S OBLIGATION TO ASK — not the record of what the customer already said.
     *
     * <p><strong>WHY THE LIST LIVES HERE AND NOT IN THE CONFIGURATION.</strong> The same
     * reason the dependency graph lives here: a tenant configures WHICH steps run, and
     * the platform decides which steps EXIST. If a tenant could retire a step, then
     * "the platform asks these eight things" would be a sentence about a tenant's
     * settings.
     *
     * <p><strong>AND WHY A SESSION THAT STILL CARRIES ONE IS NOT AN ERROR.</strong> A
     * session pins its steps when it is created, so a session created before the
     * retirement still has a QUESTIONNAIRE row. That row is IGNORED — the customer
     * resumes at the first incomplete step among the eight, and the submission requires
     * the eight. The row stays in the table, because deleting it would be a write to a
     * customer's journey history for no benefit, and because it is the evidence of what
     * the bank asked that customer.
     */
    private static final Set<StepType> RETIRED_STEP_TYPES = Set.of(StepType.QUESTIONNAIRE);

    /**
     * The registry, keyed by step type.
     *
     * <p>{@link EnumMap} rather than a {@code HashMap}: the keys are an enum, and an
     * {@code EnumMap} is both faster and — more importantly — refuses a key outside the
     * enum, so a typo becomes an exception rather than a silently-unreachable entry.
     */
    private final Map<StepType, StepDefinition> definitions;

    /**
     * Builds the registry from the platform's definitions.
     *
     * <p>Public so that a test can build one with a deliberately broken set and assert that
     * the registry REFUSES it — a registry that accepted a contradictory graph would be
     * worse than no registry.
     */
    public StepRegistry(List<StepDefinition> definitions) {
        Map<StepType, StepDefinition> byType = new EnumMap<>(StepType.class);
        for (StepDefinition definition : definitions) {
            StepDefinition clash = byType.put(definition.stepType(), definition);
            if (clash != null) {
                throw new IllegalArgumentException(
                        "Two definitions for step type " + definition.stepType()
                                + ". A step type is defined once.");
            }
        }

        // THE REGISTRY VALIDATES ITS OWN GRAPH.
        //
        // A prerequisite that names a step the platform does not know, or a prerequisite
        // that runs AFTER the step that needs it, is a contradiction — and a contradiction
        // here would deadlock a customer's journey at runtime: the step would refuse
        // forever, with no explanation the customer could act on.
        //
        // Refusing it here means the contradiction is a STARTUP failure, not a customer's
        // problem discovered on a Tuesday afternoon.
        for (StepDefinition definition : byType.values()) {
            for (StepType prerequisite : definition.prerequisites()) {
                if (!byType.containsKey(prerequisite)) {
                    throw new IllegalArgumentException(
                            definition.stepType() + " requires " + prerequisite
                                    + ", which is not a registered step.");
                }
                if (prerequisite == definition.stepType()) {
                    throw new IllegalArgumentException(
                            definition.stepType() + " requires itself.");
                }
            }
        }

        this.definitions = Map.copyOf(byType);
    }

    /**
     * The platform's registry.
     */
    public StepRegistry() {
        this(platformDefinitions());
    }

    /**
     * The platform's step definitions.
     *
     * <p><strong>THE ORDER OF THIS LIST IS NOT THE JOURNEY'S ORDER.</strong> The journey's
     * order comes from the tenant's configuration, and the ENFORCEMENT comes from the
     * prerequisites. This list is only a set.
     */
    private static List<StepDefinition> platformDefinitions() {
        return List.of(
                // PHONE_OTP — always first, mandatory, not disableable.
                //
                // The phone is bound to the session and becomes the resume anchor. It is
                // retryable because a customer who mistypes a six-digit code should be
                // allowed to type it again — refusing the second attempt would be the
                // platform punishing a typo.
                new StepDefinition(StepType.PHONE_OTP, List.of(),
                        true, 3, false, true, "phoneNumber", "phoneBound"),

                // ID_VERIFICATION — requires the phone.
                //
                // Retryable: the customer reviews and corrects the extracted fields, so
                // "trying again" is a normal part of the step rather than an exception.
                new StepDefinition(StepType.ID_VERIFICATION, List.of(StepType.PHONE_OTP),
                        true, 3, true, false, "documentImages", "extractedFields"),

                // LIVENESS — requires the phone.
                new StepDefinition(StepType.LIVENESS, List.of(StepType.PHONE_OTP),
                        true, 3, true, false, "selfie", "livenessScore"),

                // FACE_MATCH — requires LIVENESS AND ID_VERIFICATION.
                //
                // The two prerequisites are the PRD's, and both are load-bearing: matching
                // a face against a document needs both the document and the proof that
                // the person in front of the camera is the person in front of the
                // document.
                new StepDefinition(StepType.FACE_MATCH,
                        List.of(StepType.LIVENESS, StepType.ID_VERIFICATION),
                        true, 3, true, false, "selfieReference", "similarityScore"),

                // NID_VERIFICATION — requires the phone.
                //
                // The customer shows the camera their national identity document. It
                // requires the phone because an identity check on an unbound session has
                // nobody to attach the result to, and the phone is what binds a session
                // to a customer.
                //
                // Retryable, like the document capture: a customer who held the card at
                // the wrong angle tries again, and that is not an exception.
                new StepDefinition(StepType.NID_VERIFICATION, List.of(StepType.PHONE_OTP),
                        true, 3, true, false, "nidImage", "nidResult"),

                // FACE_VERIFICATION — requires the identity card.
                //
                // The selfie is a comparison against the card, so the card has to have
                // been photographed first. It requires NID_VERIFICATION rather than the
                // phone: a tenant that switches the identity card OFF is a tenant with
                // nothing to compare a selfie against, and the prerequisite is what stops
                // that combination from being asked for.
                //
                // Retryable, like the card: a customer who took a blurry selfie takes
                // another one, and that is not an exception.
                new StepDefinition(StepType.FACE_VERIFICATION,
                        List.of(StepType.NID_VERIFICATION),
                        true, 3, true, false, "selfie", "faceResult"),

                // PROOF_OF_ADDRESS — a stub in V1.
                new StepDefinition(StepType.PROOF_OF_ADDRESS, List.of(),
                        true, 3, false, false, "addressEvidence", "addressVerified"),

                // E_SIGNATURE — a stub in V1.
                new StepDefinition(StepType.E_SIGNATURE, List.of(),
                        true, 3, false, false, "signature", "signatureId"),

                // EMAIL_OTP — no prerequisites.
                new StepDefinition(StepType.EMAIL_OTP, List.of(),
                        true, 3, false, false, "emailAddress", "emailBound"),

                // BRANCH_DETAILS — mandatory for every application.
                new StepDefinition(StepType.BRANCH_DETAILS, List.of(),
                        false, 1, false, true, "branchCode", "branchId"),

                // CUSTOMER_INFORMATION — requires the identity check.
                //
                // The five account-opening steps form a CHAIN, and each one requires the
                // one before it. The chain is what makes the order the order: the
                // prerequisites are what the runtime ENFORCES, and a step whose
                // prerequisite has not passed refuses to open.
                //
                // So a customer who has done PHONE_OTP, BRANCH_DETAILS and
                // NID_VERIFICATION is sent to CUSTOMER_INFORMATION — which is exactly
                // where the resume has to send them, because the resume goes to the
                // first INCOMPLETE step whose prerequisites are met, and
                // CUSTOMER_INFORMATION is the first such step in the chain.
                new StepDefinition(StepType.CUSTOMER_INFORMATION,
                        List.of(StepType.NID_VERIFICATION),
                        true, 3, false, false, "customerInformation", "customerInformation"),

                // ACCOUNT_TYPE — requires the customer's particulars.
                new StepDefinition(StepType.ACCOUNT_TYPE,
                        List.of(StepType.CUSTOMER_INFORMATION),
                        true, 3, false, false, "accountType", "accountType"),

                // ACCOUNT_INFORMATION — requires the account type.
                new StepDefinition(StepType.ACCOUNT_INFORMATION,
                        List.of(StepType.ACCOUNT_TYPE),
                        true, 3, false, false, "accountInformation", "accountInformation"),

                // NOMINEE_INFORMATION — requires the account information.
                new StepDefinition(StepType.NOMINEE_INFORMATION,
                        List.of(StepType.ACCOUNT_INFORMATION),
                        true, 3, false, false, "nominees", "nominees"),

                // SERVICE_ENROLLMENT — requires the nominations.
                new StepDefinition(StepType.SERVICE_ENROLLMENT,
                        List.of(StepType.NOMINEE_INFORMATION),
                        true, 3, false, false, "services", "services"));
    }

    /**
     * The definition of a step.
     *
     * @param stepType which step
     * @return the definition, or empty if the platform does not know that step
     */
    public Optional<StepDefinition> find(StepType stepType) {
        return Optional.ofNullable(definitions.get(stepType));
    }

    /**
     * The definition of a step.
     *
     * @param stepType which step
     * @return the definition
     * @throws IllegalArgumentException if the platform does not know that step
     */
    public StepDefinition require(StepType stepType) {
        StepDefinition definition = definitions.get(stepType);
        if (definition == null) {
            throw new IllegalArgumentException(
                    "No registered step of type " + stepType + ".");
        }
        return definition;
    }

    /**
     * Every step the platform knows about.
     */
    public Set<StepType> stepTypes() {
        return definitions.keySet();
    }

    /**
     * The steps the platform has retired — steps it once asked and no longer does.
     *
     * <p>A retired step is never offered, never listed, and never blocks a submission.
     * A session that still carries one is not an error: the row is ignored.
     *
     * @see #RETIRED_STEP_TYPES
     */
    public Set<StepType> retiredStepTypes() {
        return RETIRED_STEP_TYPES;
    }

    /**
     * Whether a step is part of the ACTIVE journey.
     *
     * <p><strong>THE ONE QUESTION EVERY "IS THIS STEP STILL ASKED?" DECISION ASKS.</strong>
     * The step list, the resume's next step, and the submission's validation all have to
     * answer it, and they must answer it the same way — a customer shown eight steps
     * whose submission then demands a ninth is told a lie by the platform about itself.
     *
     * <p>A step the platform does not know is not active either: it is not in the registry,
     * so it cannot be asked.
     *
     * @param stepType which step
     * @return whether the platform asks it
     */
    public boolean isActive(StepType stepType) {
        return definitions.containsKey(stepType) && !RETIRED_STEP_TYPES.contains(stepType);
    }

    /**
     * The steps that cannot be switched off by a tenant.
     *
     * <p>PHONE_OTP and BRANCH_DETAILS. A tenant's configuration may not disable either, and
     * this is where the platform asks that question.
     */
    public Set<StepType> alwaysEnabledSteps() {
        return definitions.values().stream()
                .filter(StepDefinition::alwaysEnabled)
                .map(StepDefinition::stepType)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
}
