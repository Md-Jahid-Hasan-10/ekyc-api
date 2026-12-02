package com.ekyc.api.gateway;

import com.ekyc.contracts.envelope.Environment;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Records the platform's REFUSALS.
 *
 * <p><strong>WHY A REFUSAL IS WORTH RECORDING, AND WHY IT IS NOT THE CONFIGURATION
 * TRAIL.</strong>
 *
 * <p>Task 4.15 (scenario #2) requires it — *"the rejected attempt is audited"* — and the
 * requirement is not ceremonial. A credential from the sandbox presented to a production
 * service is either a misconfiguration or an attempt, and the two look identical from the
 * outside. The operator's only way to tell them apart is to see that it happened.
 *
 * <p><strong>WHY IT CANNOT GO IN {@code client.client_change_audit}.</strong> That table's
 * {@code client_id} is {@code NOT NULL} and REFERENCES {@code client.clients}, and its RLS
 * policy is {@code client_id = current_setting('app.client_id')}. A cross-environment
 * refusal has **no tenant** — that is the whole point of it, because the credential was
 * NOT resolved to a tenant. Writing the refusal under the credential's own tenant would
 * assert that tenant tried something, when what happened is that a credential *claiming* to
 * be that tenant's was stopped before it reached anything.
 *
 * <p>So the refusal is recorded in the {@code shared} schema, with no tenant, and it is
 * read by an **operator** rather than by a tenant. The table has no RLS policy because it is
 * not a tenant-scoped table; the GRANT is what separates the API, which writes, from the
 * worker, which only reads.
 *
 * <p><strong>WHY A FAILURE TO RECORD IS NEVER FATAL.</strong> The request is already being
 * refused — that decision has been made and it is correct. Whether the refusal was
 * <em>written down</em> is a separate question, and answering it with a 500 would turn an
 * audit failure into a service failure. So the write is attempted, and a failure is logged
 * at WARN and swallowed. The log is the fallback trail: an operator reading the API's logs
 * still sees that the key was refused, even if the row did not land.
 *
 * <p><strong>WHY THE WRITER RUNS ON THE SHARED POOL.</strong> The row belongs to the
 * {@code shared} schema, and the {@code shared} DataSource is the platform's own. Writing
 * it on the {@code client} pool would work — a role can write in a schema it has been
 * granted — but it would put the write on the client's tenant-scoped connection, where the
 * tenant setting may or may not be applied, and a write that inherits a tenant it does not
 * belong to is exactly the confusion this table exists to avoid.
 */
@Service
public class SecurityEventRecorder {

    private static final Logger log = LoggerFactory.getLogger(SecurityEventRecorder.class);

    private final JdbcTemplate sharedJdbcTemplate;

    private final GatewayProperties properties;

    public SecurityEventRecorder(
            @org.springframework.beans.factory.annotation.Qualifier("sharedJdbcTemplate")
            JdbcTemplate sharedJdbcTemplate,
            GatewayProperties properties) {
        this.sharedJdbcTemplate = sharedJdbcTemplate;
        this.properties = properties;
    }

    /**
     * What kind of refusal this is.
     *
     * <p>A closed set, matching the {@code event_type} CHECK constraint in the migration.
     * The names are the platform's own words for the refusals, so an operator reading the
     * table does not have to translate.
     */
    public enum EventType {

        /** The credential was issued for a different environment than this service serves. */
        ENVIRONMENT_MISMATCH,

        /** The credential was revoked. */
        KEY_REVOKED,

        /** The credential is past its hard expiry. */
        KEY_EXPIRED,

        /** The credential's rotation grace window has closed. */
        KEY_GRACE_WINDOW_CLOSED,

        /** No key has that hash. */
        KEY_UNKNOWN,

        /** The header was absent, blank, or not a credential at all. */
        KEY_MALFORMED
    }

    /**
     * Records one refusal.
     *
     * <p><strong>NEVER THROWS.</strong> The request is already being refused. The audit
     * write failing must not turn a correct 401 into a 500 — and a 500 would tell the
     * caller something the platform does not want to tell, and would hide the refusal
     * behind an error.
     *
     * @param eventType            what kind of refusal this is
     * @param keyId                the key's id, or null when it did not resolve to one
     * @param keyPrefix            the key's prefix, or null when there was none
     * @param credentialEnvironment the environment the credential was issued for, or null
     * @param claimedClientId      the tenant the credential claims to belong to, or null
     * @param correlationId        the request's correlation id
     * @param attemptedPath        the path the caller asked for
     */
    public void record(EventType eventType, UUID keyId, String keyPrefix,
            Environment credentialEnvironment, UUID claimedClientId, String correlationId,
            String attemptedPath) {

        try {
            sharedJdbcTemplate.update("""
                    INSERT INTO shared.security_events
                        (event_type, key_id, key_prefix, credential_environment,
                         service_environment, claimed_client_id, correlation_id,
                         attempted_path)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    eventType.name(),
                    keyId,
                    keyPrefix,
                    credentialEnvironment == null ? null : credentialEnvironment.name(),
                    properties.getEnvironment().name(),
                    claimedClientId,
                    correlationId,
                    attemptedPath);
        } catch (RuntimeException exception) {
            // THE FALLBACK TRAIL IS THE LOG. The row did not land, but the refusal did
            // happen, and an operator reading the API's logs must still be able to see it.
            log.warn("Security event {} could not be recorded (key={}, path={}): {}",
                    eventType, keyId, attemptedPath, exception.getMessage());
        }
    }
}
