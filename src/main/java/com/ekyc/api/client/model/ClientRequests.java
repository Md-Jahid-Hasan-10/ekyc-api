package com.ekyc.api.client.model;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import java.util.UUID;

/**
 * The client module's request bodies, in one file.
 *
 * <p>They are grouped for the same reason the auth module's are: they are all small, all
 * configuration-shaped, and they are read together when reviewing what the client module
 * accepts.
 */
public final class ClientRequests {

    private ClientRequests() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The API-key creation request — optionally with an expiry.
     *
     * @param name      a human-facing label for the key
     * @param expiresAt when the key stops being usable outright, or null for no expiry
     */
    public record CreateApiKey(
            @NotBlank String name,
            java.time.Instant expiresAt) {
    }

    /**
     * The API-key rotation request.
     *
     * @param keyId           the key being rotated
     * @param gracePeriodDays how long the OLD key keeps working
     */
    public record RotateApiKey(
            @NotNull UUID keyId,
            int gracePeriodDays) {
    }

    /**
     * The config-version draft request.
     *
     * @param payload the configuration snapshot
     */
    public record CreateConfigVersion(
            @NotNull com.ekyc.contracts.config.ConfigVersionPayload payload) {
    }

    /**
     * The config-version edit request — a DRAFT only.
     *
     * @param payload the replacement configuration snapshot
     */
    public record UpdateConfigVersion(
            @NotNull com.ekyc.contracts.config.ConfigVersionPayload payload) {
    }

    /**
     * The publish request.
     *
     * <p><strong>THERE IS NO PAYLOAD IN THIS REQUEST, AND THAT IS THE POINT.</strong> The
     * version to publish is identified by its id, and its content is whatever is already
     * stored. If a publish could carry a payload, then "publish" and "replace the
     * configuration" would be one operation, and the version that was audited would not be
     * the version the customers are verified under.
     *
     * @param configVersionId the version to publish
     */
    public record PublishConfigVersion(
            @NotNull UUID configVersionId) {
    }

    /**
     * The compliance-policy patch request.
     *
     * <p><strong>EVERY FIELD IS OPTIONAL, AND THE FLOORS ARE NOT IN IT.</strong> A PATCH that
     * carried {@code consentRequired} would let a caller try to turn it off, and the answer
     * would have to be a rejection. The floors are not patchable at all, so they are not
     * fields — the omission is the guarantee.
     *
     * @param notifyCustomerOnDecision whether the CUSTOMER is told about a decision
     * @param notifyBankOnDecision     whether the BANK is told about a decision
     */
    public record PatchCompliancePolicies(
            Boolean notifyCustomerOnDecision,
            Boolean notifyBankOnDecision) {
    }

    /**
     * The webhook-endpoint creation request.
     *
     * @param url    where to POST
     * @param events the event names to subscribe to
     */
    public record CreateWebhookEndpoint(
            @NotBlank
            @Pattern(regexp = "^https://.+", message = "must be an https:// URL")
            String url,
            @NotEmpty List<String> events) {
    }

    /**
     * The webhook-endpoint update request.
     *
     * @param url    the new URL, or null to leave it alone
     * @param events the new event list, or null to leave it alone
     * @param status ACTIVE or DISABLED, or null to leave it alone
     */
    public record UpdateWebhookEndpoint(
            String url,
            List<String> events,
            String status) {
    }

    /**
     * The tenant administrator's webhook configuration request.
     *
     * <p><strong>THE SECRET IS OPTIONAL, AND ITS ABSENCE MEANS "KEEP THE CURRENT
     * ONE".</strong> A tenant administrator who edits the URL and leaves the secret field
     * empty must not silently rotate the secret — that would break every delivery until
     * the bank swapped its verifier. So the secret is only changed when it is sent, and
     * an explicit rotation goes through its own route.
     *
     * <p><strong>AND THE URL IS OPTIONAL FOR THE SAME REASON.</strong> A request that
     * only switches the toggle on must not blank the URL.
     *
     * @param enabled whether the webhook is on
     * @param url     the endpoint URL, or null to keep the current one
     * @param secret  the signing secret, or null to keep the current one
     */
    public record SaveTenantWebhookConfig(
            Boolean enabled,
            String url,
            String secret) {
    }

    /**
     * The KYC-steps request — the list of steps the tenant asks its customers for.
     *
     * <p><strong>THE LIST IS THE WHOLE REQUEST, AND IT IS NOT A PARTIAL UPDATE.</strong>
     * A PUT replaces the setting, so the list names every step that is on. A partial
     * update would have to carry a second field saying which of the listed steps the caller
     * meant to switch off, and two ways of saying the same thing is two ways of saying it
     * wrongly.
     *
     * <p><strong>PHONE_OTP IS NOT A FIELD, BUT IT IS STILL REQUIRED.</strong> The
     * mandatory step cannot be expressed as something the caller turns off — there is no
     * flag for it — and a request that omits it is refused. The floor is stated twice on
     * purpose: the request record cannot disable it, and the service refuses a list that
     * does not contain it.
     *
     * @param enabledSteps the names of the steps that are on
     */
    public record UpdateKycSteps(
            @NotEmpty List<String> enabledSteps) {
    }
}
