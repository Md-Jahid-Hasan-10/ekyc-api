package com.ekyc.api.gateway;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The JWT signing configuration.
 *
 * <p><strong>WHY THE SECRET IS IN CONFIGURATION AND NOT IN THE REPOSITORY.</strong> A JWT
 * signing key is a credential: anyone holding it can mint a token that the platform accepts.
 * A hardcoded key in a repository is a key in every clone of the repository, forever, and it
 * cannot be rotated without a code change.
 *
 * <p><strong>WHY THE SECRET IS NOT GIVEN A DEFAULT.</strong> This is the difference between
 * task 4.1's profile split and the rest of the platform's configuration. A bare
 * {@code ${EKYC_JWT_SECRET}} with no default FAILS TO START under the prod profile — the
 * validator from task 4.1 names the missing variable. A default would mean a production
 * deploy that forgot to set the variable signs tokens with a key that is published in the
 * repository.
 *
 * <p>Under the sandbox profile the secret may be anything, because the sandbox tokens
 * protect nothing.
 */
@ConfigurationProperties(prefix = "ekyc.jwt")
public class JwtProperties {

    /**
     * The signing secret.
     *
     * <p>Null when it has not been set. The filters treat a null secret as "no token can be
     * verified", which is the fail-closed answer.
     */
    private String secret;

    /**
     * The issuer the platform's own tokens carry.
     *
     * <p>Checked on every verification, so a token minted by a different system — even one
     * that somehow obtained the signing key — is refused.
     */
    private String issuer = "ekyc-api";

    /**
     * How long a staff access token is valid.
     */
    private Duration accessTokenTtl = Duration.ofMinutes(15);

    /**
     * The header a staff JWT arrives in.
     */
    private String bearerHeader = "Authorization";

    /**
     * The prefix a staff JWT carries in its header.
     */
    private String bearerPrefix = "Bearer ";

    public String getSecret() {
        return secret;
    }

    public void setSecret(String secret) {
        this.secret = secret;
    }

    public String getIssuer() {
        return issuer;
    }

    public void setIssuer(String issuer) {
        this.issuer = issuer;
    }

    public Duration getAccessTokenTtl() {
        return accessTokenTtl;
    }

    public void setAccessTokenTtl(Duration accessTokenTtl) {
        this.accessTokenTtl = accessTokenTtl;
    }

    public String getBearerHeader() {
        return bearerHeader;
    }

    public void setBearerHeader(String bearerHeader) {
        this.bearerHeader = bearerHeader;
    }

    public String getBearerPrefix() {
        return bearerPrefix;
    }

    public void setBearerPrefix(String bearerPrefix) {
        this.bearerPrefix = bearerPrefix;
    }

    /**
     * Whether a signing secret is configured.
     *
     * <p>Used by the filters to fail closed when it is not.
     */
    public boolean hasSecret() {
        return secret != null && !secret.isBlank();
    }
}
