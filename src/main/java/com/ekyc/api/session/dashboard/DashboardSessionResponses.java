package com.ekyc.api.session.dashboard;

import com.ekyc.api.session.model.SessionResponses;
import java.time.Instant;
import java.util.UUID;

/**
 * The session door's response body.
 *
 * <p><strong>THE HANDOFF CODE IS NOT A FIELD OF THIS RESPONSE.</strong> The code is
 * inside the link, and the link is the thing the administrator sends to the customer. A
 * separate {@code handoffCode} field would be a second copy of a live credential in a
 * JSON body — a body that might be logged, pasted into a chat, or read over a shoulder —
 * and it would buy the administrator nothing they do not already have in the link.
 *
 * <p><strong>THE CUSTOMER REFERENCE IS IN THE RESPONSE, BECAUSE THE ADMINISTRATOR MAY
 * HAVE GENERATED IT.</strong> When the platform mints the reference, the administrator
 * needs to see it: it is what the bank will see on the case, and it is what a support
 * question will quote.
 */
public final class DashboardSessionResponses {

    private DashboardSessionResponses() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The created session, as the administrator sees it.
     *
     * @param sessionId          the session's identifier
     * @param handoffUrl         the link to send to the customer
     * @param customerReference  the reference the session carries
     * @param expiresAt          when the session expires
     */
    public record CreatedSessionLink(
            UUID sessionId,
            String handoffUrl,
            String customerReference,
            Instant expiresAt) {

        /**
         * The dashboard's view of a created session.
         *
         * @param created           the session the service created
         * @param customerReference the reference the session carries
         * @return the dashboard's view
         */
        public static CreatedSessionLink from(SessionResponses.CreatedSession created,
                String customerReference) {
            return new CreatedSessionLink(
                    created.sessionId(),
                    created.handoffUrl(),
                    customerReference,
                    created.expiresAt());
        }
    }
}
