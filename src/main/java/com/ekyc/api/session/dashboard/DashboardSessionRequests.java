package com.ekyc.api.session.dashboard;

import jakarta.validation.constraints.Size;

/**
 * The session door's request body.
 *
 * <p><strong>THE BODY IS OPTIONAL AND EVERY FIELD IN IT IS OPTIONAL.</strong> An
 * administrator who wants a link now and does not have a customer reference clicks one
 * button; the platform mints a reference. An administrator who has their own bank's file
 * reference types it in, and the bank sees that reference on the case.
 *
 * <p><strong>THERE IS NO TENANT FIELD, AND THAT IS THE POINT.</strong> The tenant comes
 * from the JWT. A body that could name a tenant would be a body that could start a
 * customer's journey in another bank — so the field does not exist, rather than existing
 * and being ignored.
 */
public final class DashboardSessionRequests {

    private DashboardSessionRequests() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The administrator's request to start a customer's verification.
     *
     * @param customerReference the bank's own identifier for the customer, or null to have
     *                          one generated
     */
    public record CreateFromDashboard(
            @Size(max = 200, message = "customerReference must be at most 200 characters")
            String customerReference) {
    }
}
