package com.ekyc.api.client;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Whether webhook URLs must be HTTPS, and whether their hosts are resolved.
 *
 * <p><strong>THE POLICY IS CONFIGURABLE, AND THE DEFAULT IS THE SAFE ONE.</strong> A
 * webhook carries a customer's personal data and the signature that proves it came from
 * the platform. Over plain HTTP both are on the wire in the clear, to whatever network
 * sits between the platform and the bank. So HTTPS is required wherever the platform is
 * running for real.
 *
 * <p><strong>AND THE DEVELOPMENT EXCEPTION IS EXPLICIT, NOT IMPLICIT.</strong> The local
 * receiver — the stand-in for a bank's endpoint — is a compose service on plain HTTP,
 * and a developer must be able to point the platform at it. That is what the development
 * profile is for. The exception is opt-IN and it is loud: the property has to be set
 * deliberately, and the default is "HTTPS required, hosts resolved".
 */
@Component
public class WebhookUrlPolicy {

    private final boolean requireHttps;

    private final boolean resolveHosts;

    public WebhookUrlPolicy(
            @Value("${ekyc.webhook.require-https:true}") boolean requireHttps,
            @Value("${ekyc.webhook.resolve-hosts:true}") boolean resolveHosts) {
        this.requireHttps = requireHttps;
        this.resolveHosts = resolveHosts;
    }

    /**
     * Whether a webhook URL must use HTTPS.
     *
     * @return {@code true} when plain HTTP is refused
     */
    public boolean requireHttps() {
        return requireHttps;
    }

    /**
     * Whether a webhook URL's host is resolved and its addresses checked.
     *
     * <p>Turning this off is only ever right when the platform cannot resolve names at
     * all — a build environment with no DNS, or a test that does not want to depend on
     * one. It removes the DNS-rebinding defence, so it is never the default.
     *
     * @return {@code true} when hosts are resolved
     */
    public boolean resolveHosts() {
        return resolveHosts;
    }
}
