package com.ekyc.api.session.dashboard;

import com.ekyc.api.client.ClientAuditService;
import com.ekyc.api.client.ClientExceptions;
import com.ekyc.api.client.TenantInfoService;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import com.ekyc.api.session.SessionService;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The tenant administrator's session-creation door.
 *
 * <p><strong>THIS IS THE SAME SESSION, CREATED THE SAME WAY.</strong> The dashboard does
 * NOT call the API-key endpoint and does NOT hold an API key. It calls
 * {@link SessionService#create} directly — the very method the bank-side route calls — so
 * the tenant's step snapshot, the handoff code, the expiry rules and the uniqueness rule
 * are the SAME CODE PATH. There is no second implementation of "create a session", and
 * therefore no second implementation to drift.
 *
 * <p><strong>WHY THE BROWSER MUST NEVER SEE AN API KEY.</strong> An API key is the BANK's
 * server-to-server credential. A browser that held one would hold it for every user of the
 * console, in a place a single XSS could reach, and the key does not expire. The staff JWT
 * does expire, is scoped to one person, and is revocable — so the browser's credential is
 * the JWT and the JWT is all it ever has.
 *
 * <p><strong>THE TENANT IS THE CALLER'S, AND THE CALLER CANNOT NAME ANOTHER.</strong>
 * The tenant comes from the JWT, and the request body has no tenant field at all. There is
 * no parameter a caller could point at another bank — not in the path, not in the body.
 */
@Service
public class DashboardSessionService {

    private static final Logger log = LoggerFactory.getLogger(DashboardSessionService.class);

    /**
     * The prefix of a generated customer reference.
     *
     * <p><strong>THE PREFIX SAYS WHO CREATED IT, AND IT SAYS IT TO THE READER.</strong> A
     * bank administrator who asks for a link and does not have a customer reference gets
     * one that says where it came from — so a support question about a customer
     * reference can be answered by looking at the reference itself.
     */
    private static final String GENERATED_REFERENCE_PREFIX = "ADMIN-";

    /**
     * The number of random bytes in a generated customer reference.
     *
     * <p>12 bytes = 96 bits, encoded as 16 Base64 characters. The reference is not a
     * credential — it is the bank's own label for the customer — but two administrators
     * clicking "Create link" at the same moment must not get the same label, because the
     * uniqueness rule is per (tenant, customerReference) and a collision would silently
     * return the FIRST session's link instead of a new one.
     */
    private static final int GENERATED_REFERENCE_BYTES = 12;

    /**
     * The longest customer reference the platform stores.
     *
     * <p>The same bound the API-key route enforces, so the two doors accept the same
     * inputs and a reference that one accepts cannot be refused by the other.
     */
    static final int MAX_REFERENCE_LENGTH = 200;

    /**
     * The customer reference's permitted characters.
     *
     * <p><strong>THE REFERENCE IS STORED AND COMPARED, NOT EXECUTED.</strong> It is not
     * SQL, not a path segment and not a filename — it is an opaque label. The bound is
     * here so that a reference cannot carry a control character into a log line or an
     * operator's spreadsheet, and so that a reference which one door accepts is accepted
     * by every door.
     */
    private static final String REFERENCE_PATTERN = "^[A-Za-z0-9._:-]{1,200}$";

    private final SessionService sessionService;

    private final TenantInfoService tenantInfoService;

    private final ClientAuditService auditService;

    private final com.ekyc.api.client.ClientTenantScope clientTenantScope;

    private final SecureRandom random = new SecureRandom();

    public DashboardSessionService(
            SessionService sessionService,
            TenantInfoService tenantInfoService,
            ClientAuditService auditService,
            com.ekyc.api.client.ClientTenantScope clientTenantScope) {
        this.sessionService = sessionService;
        this.tenantInfoService = tenantInfoService;
        this.auditService = auditService;
        this.clientTenantScope = clientTenantScope;
    }

    /**
     * Creates a session for the calling tenant's bank.
     *
     * @param clientId           the tenant, from the JWT
     * @param actorId            the administrator, from the JWT
     * @param requestedReference the administrator's own reference, or null
     * @return what the administrator is shown — the link, the id, the reference, the expiry
     */
    public DashboardSessionResponses.CreatedSessionLink create(UUID clientId, UUID actorId,
            String requestedReference) {

        // THE BANK MUST BE IN GOOD STANDING BEFORE A CUSTOMER'S JOURNEY STARTS.
        //
        // A suspended bank can still AUTHENTICATE — its staff must be able to sign in to
        // find out why — but it must not be able to start a customer's KYC. The check is
        // here, in the service, rather than in the controller: the controller could be
        // bypassed by any other caller of the service, and the rule is about the BANK, not
        // about the route.
        TenantInfoService.TenantInfo tenant = tenantInfoService.requireOwnTenant(clientId);

        if (!tenant.isActive()) {
            log.info("A session creation was refused for a bank that is not ACTIVE");
            throw new ClientExceptions.Unprocessable(
                    "client.tenant_not_active",
                    "This bank is not active, so it cannot start a customer verification.",
                    java.util.Map.of("status", tenant.status()));
        }

        String reference = resolveReference(requestedReference);

        SessionResponses.CreatedSession created =
                sessionService.create(clientId, new SessionRequests.CreateSession(reference, null));

        // THE CREATION IS AUDITED, AND THE AUDIT ROW CARRIES NO LINK AND NO CODE.
        //
        // The trail answers "who started this customer's journey, and when" — and that is
        // what it answers. The handoffUrl carries the handoff code, and the code is a
        // credential: a trail that stored it would be a trail that stored a live secret,
        // readable by anyone who could read the trail.
        //
        // So the row names the session, the reference and the administrator, and nothing
        // else. The link itself is in the administrator's browser, where it belongs.
        //
        // THE AUDIT WRITE RUNS IN THE CLIENT POOL'S OWN TENANT SCOPE.
        //
        // This is the D73-class defect, and it fails LOUDLY for a write: the audit table
        // carries FORCE ROW LEVEL SECURITY keyed on `app.client_id`, and the session's
        // scope applies that setting to the SESSION pool. The audit row goes to the
        // CLIENT pool — a different connection, with no tenant set — so the policy matched
        // no tenant and the INSERT was refused:
        //
        //     ERROR: new row violates row-level security policy for table "client_change_audit"
        //
        // The scope is therefore opened here, around the audit write, on the pool the
        // write actually uses. The session and the trail cannot be in ONE transaction —
        // they live on two pools — and that is why the trail is written after the session
        // exists rather than before it: a trail that named a session that was never
        // created would be a false record, and the session that exists without a trail
        // row is a gap the compliance reviewer would have to know to ask about.
        clientTenantScope.inScope(clientId, () -> {
            auditService.record(
                    clientId,
                    ClientAuditService.ChangeType.SESSION_CREATED,
                    null,
                    "sessionId=" + created.sessionId() + "; customerReference=" + reference,
                    actorId);
            return null;
        });

        log.info("Session {} was created for tenant {} by the tenant administrator — "
                + "customer reference {}", created.sessionId(), clientId, reference);

        return DashboardSessionResponses.CreatedSessionLink.from(created, reference);
    }

    /**
     * The customer reference this creation will use.
     *
     * <p><strong>AN ABSENT REFERENCE IS GENERATED, AND A PRESENT ONE IS CHECKED.</strong>
     * The administrator may know their customer's own file reference and type it in; that
     * reference is what the bank will see in the case. When they do not have one, the
     * platform mints a readable one — because a session with no reference would break the
     * uniqueness rule, which is keyed on (tenant, customerReference).
     *
     * @param requestedReference what the administrator typed, or null
     * @return the reference to use
     */
    private String resolveReference(String requestedReference) {

        if (requestedReference == null || requestedReference.isBlank()) {
            byte[] material = new byte[GENERATED_REFERENCE_BYTES];
            random.nextBytes(material);
            return GENERATED_REFERENCE_PREFIX
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(material);
        }

        String trimmed = requestedReference.trim();

        if (!trimmed.matches(REFERENCE_PATTERN)) {
            throw new ClientExceptions.Unprocessable(
                    "session.invalid_customer_reference",
                    "The customer reference may contain only letters, digits, dots, "
                            + "underscores, colons and hyphens, and may be at most "
                            + MAX_REFERENCE_LENGTH + " characters.",
                    java.util.Map.of());
        }

        return trimmed;
    }
}
