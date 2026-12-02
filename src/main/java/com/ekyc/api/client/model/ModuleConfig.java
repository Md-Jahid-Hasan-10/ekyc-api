package com.ekyc.api.client.model;

import com.ekyc.contracts.domain.StepType;
import java.util.List;

/**
 * One step's configuration, in its RELATIONAL form.
 *
 * <p><strong>WHY THIS EXISTS ALONGSIDE THE PAYLOAD.</strong> The {@code payload} jsonb column
 * is the tenant's own configuration blob, and the platform does not have to understand all of
 * it. This record is the part the platform DOES understand, because it decides which steps
 * run and in what order — and because the publish-time checks ("a position that contradicts
 * a depends_on is rejected") can then be SQL questions over real columns rather than JSON
 * path expressions.
 *
 * <p>The split is deliberate and it is the same reason {@code module_config} exists as a
 * table at all: the platform's own understanding is relational so that it cannot drift.
 *
 * @param id             the row's identifier
 * @param clientId       the tenant
 * @param configVersionId the configuration version this step belongs to
 * @param stepType       which step
 * @param enabled        whether the step runs at all
 * @param required       whether the customer may skip it
 * @param position       where the step sits in the flow
 * @param dependsOn      the step types this step depends on
 * @param failurePolicy  HALT, CONTINUE or MANUAL_REVIEW, or null for the platform default
 */
public record ModuleConfig(
        java.util.UUID id,
        java.util.UUID clientId,
        java.util.UUID configVersionId,
        StepType stepType,
        boolean enabled,
        boolean required,
        int position,
        List<StepType> dependsOn,
        String failurePolicy) {

    public ModuleConfig {
        dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
    }
}
