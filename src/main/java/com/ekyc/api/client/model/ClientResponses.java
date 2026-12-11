package com.ekyc.api.client.model;

import java.util.List;
import java.util.UUID;

/**
 * The client module's response bodies, in one file.
 *
 * <p><strong>THE API-KEY CREATION RESPONSE IS THE ONLY PLACE A PLAINTEXT KEY APPEARS, AND
 * IT IS A DIFFERENT TYPE FROM THE LIST RESPONSE ON PURPOSE.</strong> The list response
 * cannot carry a plaintext — or a hash — because it is the response a caller can ask for
 * again and again, and a credential that can be re-read is a credential that leaks. So
 * creation and listing return different types, and the difference is in the TYPE SYSTEM
 * rather than in a convention somebody has to remember.
 */
public final class ClientResponses {

    private ClientResponses() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The API key, shown ONCE.
     *
     * <p><strong>THE PLAINTEXT IS IN THIS RECORD AND NOWHERE ELSE.</strong> The platform
     * stores only the SHA-256 hash, so it cannot show the key a second time even if asked:
     * SHA-256 is one-way, and no reversible variant is stored alongside. A caller that does
     * not save this value has to rotate.
     *
     * @param apiKey   the key's metadata — no hash
     * @param plaintextKey the key itself, shown exactly once
     */
    public record CreatedApiKey(ApiKey apiKey, String plaintextKey) {
    }

    /**
     * The rotation result — the new key, and what happened to the old one.
     *
     * @param apiKey           the new key's metadata
     * @param plaintextKey     the new key, shown exactly once
     * @param rotatedKeyId     the key that was rotated out
     * @param graceExpiresAt   when the old key stops working
     */
    public record RotatedApiKey(
            ApiKey apiKey,
            String plaintextKey,
            UUID rotatedKeyId,
            java.time.Instant graceExpiresAt) {
    }

    /**
     * The compliance policies, plus the EFFECTIVE customer-delivery rule.
     *
     * <p><strong>THE EFFECTIVE RULE IS COMPUTED, NOT STORED, AND IT IS COMPUTED HERE.</strong>
     * The task specifies the rule as:
     *
     * <pre>
     *   notify_customer_on_decision AND (decision_email_enabled OR decision_sms_enabled)
     * </pre>
     *
     * <p>and the two channel selectors live in a DIFFERENT table from the switch. So the
     * answer requires reading both — and a reader that had to compute it themselves would
     * have to know the formula and get it right. The platform knows the formula, so the
     * platform computes it and the caller reads it.
     *
     * @param policies                    the policies
     * @param decisionEmailEnabled        whether the EMAIL channel is selected
     * @param decisionSmsEnabled          whether the SMS channel is selected
     * @param customerWillBeNotified      the effective rule
     */
    public record CompliancePoliciesView(
            ClientCompliancePolicies policies,
            boolean decisionEmailEnabled,
            boolean decisionSmsEnabled,
            boolean customerWillBeNotified) {

        /**
         * The effective rule, from the two tables.
         *
         * <p><strong>THIS IS THE ONLY PLACE THE FORMULA APPEARS.</strong> One source of truth
         * for "will the customer be told" — the switch says whether there is a notification,
         * and the channel selectors say whether it can be delivered by either channel. A
         * switch that is on but has no enabled channel delivers nothing, and saying
         * "customerWillBeNotified = true" in that case would be a lie the bank would
         * discover as a support ticket.
         *
         * @param policies              the policies
         * @param decisionEmailEnabled  the email channel selector
         * @param decisionSmsEnabled    the SMS channel selector
         * @return the effective rule
         */
        public static boolean effectiveCustomerDelivery(
                ClientCompliancePolicies policies,
                boolean decisionEmailEnabled,
                boolean decisionSmsEnabled) {
            return policies.notifyCustomerOnDecision()
                    && (decisionEmailEnabled || decisionSmsEnabled);
        }
    }

    /**
     * The webhook endpoint, with the signing secret shown ONCE.
     *
     * @param endpoint     the endpoint's metadata — no hash
     * @param signingSecret the secret, shown exactly once at creation
     */
    public record CreatedWebhookEndpoint(WebhookEndpoint endpoint, String signingSecret) {
    }

    /**
     * The list of a tenant's API keys.
     *
     * @param apiKeys the keys — no hashes, no plaintexts
     */
    public record ApiKeyList(List<ApiKey> apiKeys) {

        public ApiKeyList {
            apiKeys = apiKeys == null ? List.of() : List.copyOf(apiKeys);
        }
    }

    /**
     * The list of a tenant's webhook endpoints.
     *
     * @param endpoints the endpoints — no hashes, no secrets
     */
    public record WebhookEndpointList(List<WebhookEndpoint> endpoints) {

        public WebhookEndpointList {
            endpoints = endpoints == null ? List.of() : List.copyOf(endpoints);
        }
    }

    /**
     * One step, as the tenant console sees it.
     *
     * <p><strong>THE DISPLAY NAME IS HERE AND NOT ONLY IN THE WEB APP.</strong> The
     * platform knows what each step is, and the name it shows is the platform's — the same
     * name the customer sees on their own screen. If the console had to look the name up
     * somewhere else, the two screens could disagree about what a step is called, and a
     * tenant administrator switching off "NID_VERIFICATION" would have to match a code
     * against a label by eye.
     *
     * @param id          the step's name — the platform's own vocabulary
     * @param displayName what the step is called
     * @param order       the step's position in the fixed journey, zero-based
     * @param enabled     whether the tenant asks its customers for this step
     * @param mandatory   whether the tenant may switch this step off
     */
    public record KycStepView(
            String id,
            String displayName,
            int order,
            boolean enabled,
            boolean mandatory) {
    }

    /**
     * The tenant's KYC-steps setting — all eight steps, in the fixed order.
     *
     * <p><strong>ALL EIGHT ARE ALWAYS IN THE RESPONSE, ENABLED OR NOT.</strong> The
     * console has to show every step so the tenant administrator can switch one back on,
     * and a response carrying only the enabled steps could not be rendered as a list of
     * switches. So the list is the complete set, and the {@code enabled} flag on each row
     * says whether it is on.
     *
     * @param steps the eight steps, in the fixed order
     */
    public record KycStepsView(List<KycStepView> steps) {

        public KycStepsView {
            steps = steps == null ? List.of() : List.copyOf(steps);
        }
    }
}
