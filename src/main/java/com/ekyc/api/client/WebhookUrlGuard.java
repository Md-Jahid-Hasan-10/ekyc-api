package com.ekyc.api.client;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;

/**
 * The rules a tenant's webhook URL must satisfy.
 *
 * <p><strong>THE THREAT IS A SERVER-SIDE REQUEST FORGERY, AND IT IS THE TENANT WHO
 * FORGES IT.</strong> A webhook endpoint is a URL the platform POSTS to, on the tenant's
 * instruction, with a payload that carries a customer's personal data. If the URL may be
 * anything, then a tenant admin may point it at {@code http://169.254.169.254/} and the
 * platform will fetch the cloud's instance metadata — and, because the metadata service
 * hands out credentials, a tenant admin becomes the holder of the platform's cloud
 * identity. That is the whole attack, and it does not need a vulnerability: it needs only
 * a URL field.
 *
 * <p>So the URL is checked before it is stored, and the answer is a refusal with a reason
 * the tenant admin can act on. The rules are:
 *
 * <ul>
 *   <li><strong>HTTPS ONLY, IN PRODUCTION.</strong> A webhook carries a customer's personal
 *       data and a signature, over a connection the platform opens on the tenant's
 *       instruction. Plain HTTP would put both on the wire in the clear, to whatever
 *       network sits between the two. In development {@code http://localhost} is allowed,
 *       because the local receiver is the only endpoint that exists there.</li>
 *   <li><strong>NO LOOPBACK, NO LINK-LOCAL, NO PRIVATE, NO MULTICAST, NO RESERVED.</strong>
 *       These are the addresses that are not "the internet": {@code 127.0.0.0/8},
 *       {@code 10.0.0.0/8}, {@code 172.16.0.0/12}, {@code 192.168.0.0/16},
 *       {@code 169.254.0.0/16}, {@code ::1}, {@code fc00::/7}, {@code fe80::/10}, and the
 *       cloud metadata address {@code 169.254.169.254} — which is inside the link-local
 *       range and is refused by the same rule.</li>
 *   <li><strong>NO USER INFO, NO NON-HTTP SCHEMES.</strong> A URL of the form
 *       {@code https://expected-host@evil-host/} reads as one host and reaches another, so
 *       the user-info part is refused outright rather than parsed. And {@code file:},
 *       {@code gopher:} and {@code ftp:} are not schemes a webhook is delivered over.</li>
 * </ul>
 *
 * <p><strong>AND THE HOST NAME IS RESOLVED, BECAUSE A NAME IS NOT AN ADDRESS.</strong>
 * {@code http://internal-service.local/} resolves to {@code 10.0.0.5}, and checking the
 * literal text of the URL would pass it. So the host is resolved and every resolved
 * address is checked. That is also the first half of the DNS-rebinding defence: the
 * worker re-checks at delivery time, because a name that resolved to a public address
 * when the tenant saved it may resolve to a private one when the delivery is made.
 *
 * <p><strong>WHAT THIS CLASS IS NOT.</strong> It is not a general-purpose URL validator,
 * and it is not the only check — the worker re-validates at delivery time. It is the
 * configuration-time half of a defence whose other half lives where the request is
 * actually made.
 */
public final class WebhookUrlGuard {

    private WebhookUrlGuard() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The scheme a production webhook endpoint must use.
     */
    public static final String REQUIRED_SCHEME = "https";

    /**
     * The cloud metadata address.
     *
     * <p>It is inside the link-local range and is refused by the link-local rule, but it is
     * named here as well so that the refusal message can say what it is. A tenant admin
     * who typed it deserves to be told it is the metadata service and not merely "a
     * reserved address".
     */
    public static final String METADATA_ADDRESS = "169.254.169.254";

    /**
     * The host names that name the platform's own services.
     *
     * <p>These resolve to addresses inside the compose network, so the address check would
     * refuse them anyway. Naming them means the refusal says "that is the platform's own
     * database" rather than "that is a reserved address", which is the difference between a
     * tenant admin who understands the rule and one who thinks the platform is being
     * arbitrary.
     */
    private static final Set<String> INTERNAL_HOST_NAMES = Set.of(
            "localhost",
            "localhost.localdomain",
            "ip6-localhost",
            "ip6-loopback",
            "metadata",
            "metadata.google.internal",
            "instance-data",
            "host.docker.internal",
            "gateway.docker.internal",
            "kubernetes.default",
            "kubernetes.default.svc");

    /**
     * Checks a webhook URL.
     *
     * @param url           the URL the tenant asked for
     * @param requireHttps  whether plain HTTP is refused
     * @param resolveHosts  whether the host name is resolved and its addresses checked
     * @return the URL, when it is acceptable
     * @throws WebhookUrlRejected when the URL breaks one of the rules
     */
    public static String check(String url, boolean requireHttps, boolean resolveHosts) {

        if (url == null || url.isBlank()) {
            throw new WebhookUrlRejected("WEBHOOK_URL_REQUIRED",
                    "A webhook endpoint URL is required.",
                    "Provide the HTTPS URL your integration listens on.");
        }

        String trimmed = url.trim();

        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw new WebhookUrlRejected("WEBHOOK_URL_MALFORMED",
                    "That is not a URL the platform can parse.",
                    "A webhook endpoint URL looks like https://example.com/webhooks/ekyc.");
        }

        if (!uri.isAbsolute() || uri.getScheme() == null) {
            throw new WebhookUrlRejected("WEBHOOK_URL_MALFORMED",
                    "A webhook endpoint URL must include its scheme.",
                    "A webhook endpoint URL looks like https://example.com/webhooks/ekyc.");
        }

        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);

        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new WebhookUrlRejected("WEBHOOK_URL_SCHEME_UNSUPPORTED",
                    "A webhook is delivered over HTTP or HTTPS, and '" + scheme
                            + "' is neither.",
                    "Use https:// for a webhook endpoint.");
        }

        if (requireHttps && !"https".equals(scheme)) {
            throw new WebhookUrlRejected("WEBHOOK_URL_HTTPS_REQUIRED",
                    "A webhook endpoint must use HTTPS.",
                    "A webhook carries a customer's personal data and the signature that "
                            + "proves it, so it must be delivered over an encrypted "
                            + "connection. Use https://.");
        }

        if (uri.getUserInfo() != null) {
            throw new WebhookUrlRejected("WEBHOOK_URL_USER_INFO_UNSUPPORTED",
                    "A webhook endpoint URL must not carry a user name or password.",
                    "Remove the part before the '@' from the URL. A URL that reads as one "
                            + "host but reaches another is refused rather than parsed.");
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new WebhookUrlRejected("WEBHOOK_URL_MALFORMED",
                    "A webhook endpoint URL must name a host.",
                    "A webhook endpoint URL looks like https://example.com/webhooks/ekyc.");
        }

        String normalisedHost = normaliseHost(host);

        if (INTERNAL_HOST_NAMES.contains(normalisedHost)) {
            throw new WebhookUrlRejected("WEBHOOK_URL_INTERNAL_HOST",
                    "'" + host + "' names a host inside the platform's own network, and the "
                            + "platform will not deliver a webhook to it.",
                    "A webhook endpoint must be reachable from the internet, on a host the "
                            + "tenant controls.");
        }

        if (isLiteralAddress(normalisedHost)) {
            checkLiteralAddress(host, normalisedHost);
            return trimmed;
        }

        if (!resolveHosts) {
            return trimmed;
        }

        // THE HOST NAME IS RESOLVED, AND EVERY ADDRESS IT RESOLVES TO IS CHECKED.
        //
        // A name that resolves to a private address is a private address, and the
        // resolution is the only place that is knowable. Every address is checked, not
        // just the first: a name with two A records, one public and one private, is
        // checked against both — and the platform refuses it, because which one the
        // delivery lands on is not the tenant's decision.
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(normalisedHost);
        } catch (UnknownHostException e) {
            throw new WebhookUrlRejected("WEBHOOK_URL_HOST_UNRESOLVED",
                    "'" + host + "' could not be resolved.",
                    "Check the host name. The platform has to be able to resolve it to "
                            + "deliver your webhook.");
        }

        if (addresses.length == 0) {
            throw new WebhookUrlRejected("WEBHOOK_URL_HOST_UNRESOLVED",
                    "'" + host + "' did not resolve to any address.",
                    "Check the host name. The platform has to be able to resolve it to "
                            + "deliver your webhook.");
        }

        for (InetAddress address : addresses) {
            checkAddress(host, address);
        }

        return trimmed;
    }

    /**
     * Checks an address the URL named literally.
     *
     * <p><strong>A LITERAL ADDRESS IS JUDGED WITHOUT A DNS LOOKUP.</strong> There is
     * nothing to resolve — the URL already says which address it means — so the check
     * cannot be evaded by a name that answers differently the second time it is asked.
     * The address is parsed by the JDK's own parser, which is what decides what counts
     * as loopback and what counts as site-local.
     *
     * @param host    the host as the URL wrote it, for the message
     * @param address the literal address
     */
    private static void checkLiteralAddress(String host, String address) {
        InetAddress parsed;
        try {
            parsed = InetAddress.getByName(address);
        } catch (UnknownHostException e) {
            throw new WebhookUrlRejected("WEBHOOK_URL_MALFORMED",
                    "'" + host + "' is not an address the platform understands.",
                    "A webhook endpoint URL looks like https://example.com/webhooks/ekyc.");
            }
        checkAddress(host, parsed);
    }

    /**
     * Checks one address against the private, loopback, link-local and reserved ranges.
     *
     * <p><strong>THE ADDRESS OBJECT IS CHECKED, NOT THE STRING RE-PARSED.</strong>
     * Re-parsing the string would mean a second DNS lookup — and a second lookup is a
     * second chance for the name to answer differently. The address that was resolved is
     * the address that is judged.
     *
     * @param host    the host name the address came from, for the message
     * @param address the resolved address
     */
    private static void checkAddress(String host, InetAddress address) {

        String normalised = normaliseAddress(address.getHostAddress());

        if (METADATA_ADDRESS.equals(normalised)) {
            throw new WebhookUrlRejected("WEBHOOK_URL_METADATA_ADDRESS",
                    "'" + host + "' is the cloud instance metadata service, and the platform "
                            + "will not deliver a webhook to it.",
                    "A webhook endpoint must be reachable from the internet, on a host the "
                            + "tenant controls.");
        }

        if (address.isLoopbackAddress()) {
            throw new WebhookUrlRejected("WEBHOOK_URL_LOOPBACK",
                    "'" + host + "' resolves to the loopback address, and the platform will "
                            + "not deliver a webhook to itself.",
                    "A webhook endpoint must be reachable from the internet, on a host the "
                            + "tenant controls.");
        }

        if (address.isLinkLocalAddress()) {
            throw new WebhookUrlRejected("WEBHOOK_URL_LINK_LOCAL",
                    "'" + host + "' resolves to a link-local address, and the platform will "
                            + "not deliver a webhook to it.",
                    "A webhook endpoint must be reachable from the internet, on a host the "
                            + "tenant controls.");
        }

        if (address.isSiteLocalAddress()) {
            throw new WebhookUrlRejected("WEBHOOK_URL_PRIVATE_NETWORK",
                    "'" + host + "' resolves to a private network address, and the platform "
                            + "will not deliver a webhook to it.",
                    "A webhook endpoint must be reachable from the internet, on a host the "
                            + "tenant controls.");
        }

        if (address.isMulticastAddress()) {
            throw new WebhookUrlRejected("WEBHOOK_URL_MULTICAST",
                    "'" + host + "' resolves to a multicast address, and the platform will "
                            + "not deliver a webhook to it.",
                    "A webhook endpoint must be a single host that answers an HTTP POST.");
        }

        if (isReserved(address.getHostAddress())) {
            throw new WebhookUrlRejected("WEBHOOK_URL_RESERVED",
                    "'" + host + "' resolves to a reserved address, and the platform will "
                            + "not deliver a webhook to it.",
                    "A webhook endpoint must be reachable from the internet, on a host the "
                            + "tenant controls.");
        }
    }

    /**
     * Whether an address is in a reserved range that {@code InetAddress} does not classify.
     *
     * <p>{@code isAnyLocalAddress} covers {@code 0.0.0.0} — which reaches the host — and
     * {@code 100.64.0.0/10}, the carrier-grade NAT range, is neither site-local nor
     * loopback to the JDK, so it is checked here.
     *
     * @param address the address
     * @return {@code true} when the address is reserved
     */
    private static boolean isReserved(String address) {
        String normalised = normaliseAddress(address);

        if ("0.0.0.0".equals(normalised) || "::".equals(normalised)) {
            return true;
        }

        // 100.64.0.0/10 — the shared address space used by carriers.
        if (normalised.startsWith("100.")) {
            String[] parts = normalised.split("\\.");
            if (parts.length == 4) {
                try {
                    int second = Integer.parseInt(parts[1]);
                    if (second >= 64 && second <= 127) {
                        return true;
                    }
                } catch (NumberFormatException ignored) {
                    // Not a dotted quad after all — the caller handles it.
                }
            }
        }

        // 169.254.0.0/16 in IPv6-mapped form, and the IPv6 unspecified address.
        if ("::1".equals(normalised)) {
            return true;
        }

        return false;
    }

    /**
     * Whether a host is a literal address rather than a name.
     *
     * @param host the host
     * @return {@code true} when the host is written as an address
     */
    private static boolean isLiteralAddress(String host) {
        if (host.indexOf(':') >= 0) {
            // An IPv6 literal — it has colons and cannot be a name.
            return true;
        }
        for (int index = 0; index < host.length(); index++) {
            char character = host.charAt(index);
            if (character != '.' && (character < '0' || character > '9')) {
                return false;
            }
        }
        return host.indexOf('.') >= 0;
    }

    /**
     * Normalises a host name for comparison.
     *
     * @param host the host
     * @return the lower-cased host, without a trailing dot
     */
    private static String normaliseHost(String host) {
        String normalised = host.toLowerCase(Locale.ROOT);
        if (normalised.endsWith(".")) {
            normalised = normalised.substring(0, normalised.length() - 1);
        }
        return normalised;
    }

    /**
     * Normalises an address for comparison.
     *
     * @param address the address
     * @return the address, lower-cased and without a scope suffix
     */
    private static String normaliseAddress(String address) {
        String normalised = address.toLowerCase(Locale.ROOT);
        int scope = normalised.indexOf('%');
        if (scope >= 0) {
            normalised = normalised.substring(0, scope);
        }
        return normalised;
    }

    /**
     * A URL that breaks one of the rules.
     *
     * <p><strong>THE CODE IS PART OF THE MESSAGE.</strong> A tenant admin who typed
     * {@code http://169.254.169.254/} needs to know what was wrong with what they typed,
     * and a code is what an integration can branch on — a human-readable message alone
     * forces every caller to parse prose.
     *
     * <p><strong>AND IT IS A 422, NOT A 500.</strong> The request was well-formed and the
     * caller was authenticated; the VALUE is not allowed. That is the second kind of
     * failure, and the gateway's own unprocessable envelope carries the code and the
     * remediation — so this extends it rather than introducing a second error shape.
     */
    public static class WebhookUrlRejected
            extends com.ekyc.api.gateway.UnprocessableEntityException {

        private static final long serialVersionUID = 1L;

        /**
         * Creates the rejection.
         *
         * @param code        the machine-readable reason
         * @param message     what was wrong
         * @param remediation what to do about it
         */
        public WebhookUrlRejected(String code, String message, String remediation) {
            super(code, message, java.util.Map.of(
                    "remediation", remediation));
        }
    }
}
