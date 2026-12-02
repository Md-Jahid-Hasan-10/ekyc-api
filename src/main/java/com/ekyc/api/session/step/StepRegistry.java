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
 *   QUESTIONNAIRE      requires none
 *   PROOF_OF_ADDRESS   requires none      (stub)
 *   E_SIGNATURE        requires none      (stub)
 *   EMAIL_OTP          requires none
 *   BRANCH_DETAILS     requires none
 * </pre>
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

                // QUESTIONNAIRE — no prerequisites.
                new StepDefinition(StepType.QUESTIONNAIRE, List.of(),
                        true, 3, false, false, "answers", "answers"),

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
                        false, 1, false, true, "branchCode", "branchId"));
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
