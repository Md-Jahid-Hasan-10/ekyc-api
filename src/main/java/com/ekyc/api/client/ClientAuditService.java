package com.ekyc.api.client;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The configuration trail — a synchronous, tenant-scoped record of every change to a
 * tenant's configuration.
 *
 * <p><strong>WHY THIS IS NOT {@code audit.audit_events}.</strong> Two reasons, and both
 * are structural rather than matters of taste:
 *
 * <ol>
 *   <li>The API has NO {@code audit} schema. The audit trail belongs to the worker, and
 *       giving {@code ekyc_client_app} a grant on it would break the one-role-per-schema
 *       boundary (D40) that the whole platform's isolation story rests on.</li>
 *   <li>The audit trail is written by a Kafka consumer, so it is ASYNCHRONOUS. An answer
 *       that takes the pipeline's latency to arrive is an answer that reads as "no, that
 *       never happened" for exactly as long as it takes — and the question "was this
 *       toggle changed, by whom, and when?" is asked DURING an incident.</li>
 * </ol>
 *
 * <p>So the configuration trail is written SYNCHRONOUSLY, into the tenant's own schema, in
 * the SAME transaction as the change it records. That is what makes it a trail rather than
 * a log: a log can disagree with the thing it describes, and a trail cannot.
 *
 * <p><strong>THE TRAIL IS APPEND-ONLY, AND THE DATABASE ENFORCES IT.</strong> The table
 * grants {@code SELECT} and {@code INSERT} and nothing else — no {@code UPDATE}, no
 * {@code DELETE}. A trail that can be edited is not a trail. A grant list is the cheapest
 * possible way to make that true, and unlike a convention it cannot be forgotten.
 *
 * <p><strong>WHY THE CALLER'S TRANSACTION IS THE CALLER'S BUSINESS.</strong> This service
 * does NOT open a transaction. It writes into whatever transaction is already running,
 * using the template it was given. That is deliberate: the publish's audit row must land
 * with the publish, or not at all. If this service opened its own transaction the row would
 * commit even if the publish rolled back — and the trail would then describe a change that
 * did not happen.
 */
@Service
public class ClientAuditService {

    private static final Logger log = LoggerFactory.getLogger(ClientAuditService.class);

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    public ClientAuditService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
    }

    /**
     * The kinds of change the trail records.
     *
     * <p><strong>THE LIST IS A CHECK CONSTRAINT, AND IT IS CLOSED.</strong> The database's
     * {@code CHECK} carries exactly these values, so a change type that is not here cannot
     * be written at all. An open-ended {@code change_type} column would let a future
     * caller write "SOMETHING_CHANGED" and discover a year later that nothing can filter
     * for it.
     *
     * <p>The two notification toggles have their OWN types rather than sharing one
     * {@code COMPLIANCE_POLICY_CHANGED}. The task requires that every change to either flag
     * is audited with its old value and its new value — and a caller asking "was the
     * customer-notification switch ever turned off?" needs to find that ONE switch, not
     * every compliance change and then read each one.
     */
    public enum ChangeType {

        /** A configuration version was published. */
        CONFIG_VERSION_PUBLISHED,

        /** {@code notify_customer_on_decision} was changed. */
        NOTIFY_CUSTOMER_ON_DECISION_CHANGED,

        /** {@code notify_bank_on_decision} was changed. */
        NOTIFY_BANK_ON_DECISION_CHANGED,

        /** The EMAIL decision channel selector was changed. */
        DECISION_EMAIL_ENABLED_CHANGED,

        /** The SMS decision channel selector was changed. */
        DECISION_SMS_ENABLED_CHANGED,

        /** Some other compliance policy was changed. */
        COMPLIANCE_POLICY_CHANGED,

        /** A retention window was changed. */
        RETENTION_CHANGED,

        /**
         * The set of KYC steps the tenant asks its customers for was changed.
         *
         * <p><strong>IT HAS ITS OWN TYPE, AND NOT A SHARE OF A GENERIC ONE.</strong> The
         * old and new values are the two LISTS of step types, and a caller asking "did
         * this bank ever stop asking for the nominee information?" needs to find that ONE
         * change — not every configuration change and then read each one.
         */
        KYC_STEPS_CHANGED,

        /**
         * The tenant's risk matrix was changed.
         *
         * <p><strong>IT HAS ITS OWN TYPE, AND NOT A SHARE OF A GENERIC ONE.</strong> The
         * old and new values are the two rendered matrices, and a caller asking "was this
         * bank's risk rules ever changed, and what were they before?" needs to find that
         * ONE change — not every configuration change and then read each one.
         */
        RISK_MATRIX_CHANGED,

        /**
         * One of the tenant's branches was created, changed, opened or closed.
         *
         * <p><strong>IT HAS ITS OWN TYPE, AND NOT A SHARE OF A GENERIC ONE.</strong> The old
         * and new values are the branch's rendered STATE — its status, name, English name
         * and district — and a caller asking "when did the Dhaka branch close, and who
         * closed it?" needs to find that ONE change, not every configuration change and
         * then read each one.
         *
         * <p>A branch change is a change to which customers the bank can take applications
         * at, so it belongs in the same trail as the KYC steps and the risk matrix: those
         * are the three things a bank's compliance reviewer asks about.
         */
        BRANCH_CHANGED,

        /**
         * A customer's verification was started from the bank's console.
         *
         * <p><strong>IT HAS ITS OWN TYPE, AND NOT A SHARE OF A GENERIC ONE.</strong> A
         * caller asking "who started this customer's journey, and when?" needs to find
         * that ONE kind of act — not every configuration change and then read each one.
         *
         * <p><strong>AND THE ROW CARRIES NO LINK AND NO HANDOFF CODE.</strong> The trail
         * answers "who, when, and for which customer reference" — and that is all it
         * answers. The handoff URL contains the handoff code, and the code is a live
         * credential: a trail that stored it would store a secret in the one place a
         * reader does not expect to find one.
         */
        SESSION_CREATED,

        /**
         * A staff member's branch assignment was changed.
         *
         * <p><strong>IT HAS ITS OWN TYPE, BECAUSE IT IS A CHANGE TO A PERSON AND NOT TO
         * THE BANK.</strong> Every other kind of change in this trail is a change to the
         * bank's own configuration — its steps, its risk rules, its branches. This one is
         * a change to WHO WORKS WHERE, and a compliance reviewer asking "who decided that
         * this maker may see the Rangpur queue?" needs to find that ONE kind of act and
         * not read through the bank's configuration history to find it.
         *
         * <p><strong>THE OLD AND NEW VALUES ARE THE TWO BRANCH CODES.</strong> The trail
         * answers "who moved, when, from where to where", and the codes are what the
         * assignment itself is written in. A person who was moved from no branch at all
         * has an old value of nothing, and the trail says so rather than claiming they
         * were somewhere they never were.
         */
        STAFF_BRANCH_CHANGED,

        /**
         * The bank was taken out of service by the platform.
         *
         * <p><strong>IT HAS ITS OWN TYPE, BECAUSE A BANK'S STANDING IS NOT A CHANGE TO
         * ITS CONFIGURATION.</strong> Every other kind of change in this trail changes
         * what the bank's customers are asked for. This one changes whether the bank may
         * start a customer's verification at all — and a compliance reviewer asking "was
         * this bank ever deactivated, and by whom?" needs to find that ONE kind of act.
         *
         * <p><strong>AND IT IS SEPARATE FROM {@link #TENANT_ACTIVATED}.</strong> The two
         * are one act in two directions, but a reader must be able to filter on one of
         * them — a question answered by reading every row of both kinds and comparing two
         * columns is a question that gets answered wrong.
         *
         * <p><strong>THE OLD AND NEW VALUES ARE THE TWO STATUSES.</strong> The trail
         * answers "who took this bank out of service, and when", and it answers it
         * without the trail having to hold any of the bank's data.
         */
        TENANT_DEACTIVATED,

        /**
         * The bank was put back into service by the platform.
         *
         * <p><strong>IT HAS ITS OWN TYPE, FOR THE SAME REASON {@link #TENANT_DEACTIVATED}
         * HAS ONE.</strong> A reviewer asking "when was this bank put back?" must be able
         * to filter on this act alone.
         *
         * <p><strong>AND ACTIVATION CREATES NOTHING.</strong> Nothing was deleted when the
         * bank was deactivated, so nothing was recreated when it was activated. The old
         * and new values are the two statuses, and that is the whole of it.
         */
        TENANT_ACTIVATED,

        /**
         * The bank was permanently ERASED by the platform.
         *
         * <p><strong>IT HAS ITS OWN TYPE, BECAUSE ERASURE IS NOT A CHANGE OF STANDING.</strong>
         * Deactivation and activation move a bank between two states and leave every byte
         * of the bank in place. Erasure removes the bank and everything it owned. A
         * reviewer asking "was this bank ever deleted, by whom?" must be able to filter on
         * that ONE act, and must not have to tell it apart from a deactivation by reading
         * two columns.
         *
         * <p><strong>THE OLD VALUE IS THE BANK'S LAST STANDING AND THE NEW VALUE IS
         * {@code DELETED}.</strong> The trail answers "who erased this bank, and what was
         * it doing when they did?" — and the old standing is the only trace of the bank
         * that survives the erasure, because the bank itself does not.
         *
         * <p><strong>AND THE ROW LIVES UNDER THE PLATFORM TENANT, NOT UNDER THE DELETED
         * ONE.</strong> {@code client.client_change_audit.client_id} references
         * {@code client.clients(id)} with ON DELETE CASCADE — so a row written under the
         * deleted bank's own id would be destroyed by the cascade that deleted it, and
         * the platform would be left with no trace of the act at all. The platform tenant
         * is a DIFFERENT tenant, so a row written under its id survives the erasure.
         */
        TENANT_DELETED,

        /**
         * The tenant's webhook configuration was changed.
         *
         * <p><strong>IT HAS ITS OWN TYPE, BECAUSE A WEBHOOK IS WHERE CUSTOMER DATA
         * GOES.</strong> Every other kind of change in this trail changes what the bank's
         * customers are ASKED. This one changes where the answers are SENT — and a
         * compliance reviewer asking "when did this bank start sending customer records
         * to a new endpoint, and who changed it?" needs to find that ONE kind of act.
         *
         * <p><strong>AND THE ROW NEVER CARRIES THE SECRET.</strong> The old and new
         * values are the endpoint's URL and whether the webhook was on. The signing secret
         * is not in the trail — a trail is read by people, and a secret in a trail is a
         * secret that reaches an audience the tenant did not choose.
         */
        WEBHOOK_CONFIG_CHANGED,

        /**
         * The tenant's webhook signing secret was rotated.
         *
         * <p><strong>IT IS SEPARATE FROM {@link #WEBHOOK_CONFIG_CHANGED}.</strong> The two
         * are one act in two directions — one changes where data goes, the other changes
         * the key that proves the data came from the platform — and a reader asking "was
         * the signing key ever rotated?" must be able to filter on that ONE kind of act.
         *
         * <p><strong>AND THE ROW CARRIES NO SECRET, NEITHER THE OLD ONE NOR THE NEW
         * ONE.</strong> A rotation is exactly the moment a secret would be most likely to
         * be written down somewhere, and the trail is exactly the somewhere it would end
         * up. So the row says only that a rotation happened.
         */
        WEBHOOK_SECRET_ROTATED
    }

    /**
     * Who made the change.
     *
     * <p><strong>THE ACTOR IS A TYPE AND NOT A ROLE, BECAUSE THE PLATFORM HAS THREE
     * IDENTITIES AND A ROLE IS NOT ONE OF THEM.</strong> A staff member with a JWT, the
     * bank's own server-to-server API key, and the platform itself are all actors, and
     * they mean different things when the trail is read back.
     */
    public enum ActorType {

        /** A staff member acting through the dashboard. */
        STAFF_USER,

        /** The bank's server-to-server API key. */
        API_KEY,

        /** The platform itself — a scheduled sweep, a migration. */
        SYSTEM;

        /**
         * The actor type for a credential, or null when the credential is not one this
         * trail has a kind for.
         *
         * <p><strong>WHY THIS MAPPING LIVES HERE AND NOT AT THE CALL SITE.</strong> The
         * question "what kind of actor made this change" is a question about the TRAIL's
         * vocabulary, and the trail's vocabulary is this enum. Every caller that needs the
         * answer would otherwise have to write the same switch — and the day one of them
         * wrote it slightly differently, the trail would carry two spellings of the same
         * fact.
         *
         * <p><strong>WHY A SESSION TOKEN MAPS TO NOTHING.</strong> A customer acting on their
         * own session is not an actor in the TENANT's configuration trail — the customer
         * does not configure the bank. There is no row for it, so the mapping returns null
         * rather than inventing a fourth actor type.
         *
         * @param kind the credential kind
         * @return the actor type, or null
         */
        public static ActorType forCredential(
                com.ekyc.api.common.CredentialKind kind) {
            if (kind == null) {
                return null;
            }
            return switch (kind) {
                case API_KEY -> API_KEY;
                case STAFF_USER -> STAFF_USER;
                case SYSTEM -> SYSTEM;
                case SESSION_TOKEN -> null;
            };
        }
    }

    /**
     * Records one change.
     *
     * <p><strong>THIS RUNS INSIDE THE CALLER'S TRANSACTION, AND THAT IS THE POINT.</strong>
     * The row commits with the change it describes, or it does not commit at all. The
     * caller has already established the tenant (see {@link ClientTenantScope}), so this
     * method does not establish it again — opening a second scope would open a second
     * transaction on a second connection, and the row would escape the caller's rollback.
     *
     * @param clientId  the tenant
     * @param changeType what changed
     * @param oldValue  the value before the change, or null when there was none
     * @param newValue  the value after the change
     * @param actorId   the actor, or null for a system change
     * @param actorType the kind of actor
     */
    public void record(UUID clientId, ChangeType changeType, String oldValue, String newValue,
            UUID actorId, ActorType actorType) {

        clientJdbcTemplate.update("""
                INSERT INTO client.client_change_audit
                    (id, client_id, change_type, old_value, new_value, actor_id,
                     actor_type, correlation_id, changed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(),
                clientId,
                changeType.name(),
                oldValue,
                newValue,
                actorId,
                actorType.name(),
                correlationIdOrRandom(),
                java.sql.Timestamp.from(Instant.now()));

        log.info("Change {} was recorded for tenant {} by {} ({})",
                changeType, clientId, actorId, actorType);
    }

    /**
     * Records one change, taking the KIND OF ACTOR FROM THE CREDENTIAL that made the call.
     *
     * <p><strong>THIS IS THE OVERLOAD THE MODULE SHOULD CALL, AND THE REASON IS A
     * DEFECT THAT WAS FOUND BY RUNNING THE LIVE API.</strong>
     *
     * <p>The publish audit row read:
     *
     * <pre>
     *   "changeType":"CONFIG_VERSION_PUBLISHED"
     *   "actorId":"2ff0e61b-2e42-4853-bd35-5abdd7f84ab0"   &lt;-- the API KEY's id
     *   "actorType":"STAFF_USER"                            &lt;-- a person's credential
     * </pre>
     *
     * <p>The actor id was the API key's, because the publish was made on the
     * {@code /api/v1/client/config-versions} route where the credential IS the bank's
     * server-to-server key. The actor type said {@code STAFF_USER} because the service
     * hard-coded it. The row therefore described a machine's act as a person's — and a
     * trail whose whole value is that it does not contain false records was carrying one.
     *
     * <p><strong>WHY THE KIND IS READ FROM THE SECURITY CONTEXT RATHER THAN PASSED
     * IN.</strong> The caller of this service is a service method, and the credential is
     * not something it holds — it is something the request carried. Threading an
     * {@code ActorType} down through {@code publish} and {@code patch} would put the
     * responsibility for answering the question in every caller, and the answer is
     * available in exactly one place: the credential that authenticated the request. So
     * it is read from there.
     *
     * <p><strong>WHY THE FALLBACK IS STAFF_USER AND NOT A GUESS FROM THE ID.</strong> When
     * there is no credential in the context — a scheduled sweep, a test calling the
     * service directly — the change is attributed to the platform, which is the truth
     * about a call that no person made. It is recorded as {@code SYSTEM} rather than
     * {@code STAFF_USER}, because the one thing the fallback must never do is assert
     * that a person did something when no person was on the request.
     *
     * @param clientId   the tenant
     * @param changeType what changed
     * @param oldValue   the value before the change, or null when there was none
     * @param newValue   the value after the change
     * @param actorId    the actor, or null when there was none
     */
    public void record(UUID clientId, ChangeType changeType, String oldValue, String newValue,
            UUID actorId) {

        record(clientId, changeType, oldValue, newValue, actorId, currentActorType());
    }

    /**
     * The kind of actor behind the credential on the current request.
     *
     * <p><strong>THE ANSWER COMES FROM THE CREDENTIAL, AND FROM NOWHERE ELSE.</strong> The
     * {@link com.ekyc.api.common.CredentialKind} authority is set by the filter that
     * verified the credential, so it is a fact about the credential rather than a claim by
     * the caller. A caller cannot influence it, because nothing in the request body or the
     * query string reaches this method.
     *
     * @return the actor type — {@code SYSTEM} when no credential made the call
     */
    private ActorType currentActorType() {
        org.springframework.security.core.Authentication authentication =
                org.springframework.security.core.context.SecurityContextHolder
                        .getContext().getAuthentication();

        com.ekyc.api.common.CredentialKind kind =
                com.ekyc.api.common.CredentialKind.of(authentication);

        ActorType actorType = ActorType.forCredential(kind);

        if (actorType == null) {
            // No credential made this call — a scheduled sweep, a migration, a test.
            // SYSTEM is the honest answer; STAFF_USER would be a claim about a person
            // that nobody made.
            return ActorType.SYSTEM;
        }

        return actorType;
    }

    /**
     * The tenant's trail, newest first.
     *
     * <p><strong>THE READ ESTABLISHES THE TENANT, AND THE WRITE DOES NOT.</strong> The
     * asymmetry is deliberate and it is the same asymmetry the rest of the module has:
     *
     * <ul>
     *   <li>{@link #record} writes INSIDE the caller's transaction, because the audit row
     *       must land with the change it describes or not at all. Opening a second
     *       transaction here would let the row commit even when the change rolled back —
     *       and the trail would then describe a change that did not happen.</li>
     *   <li>This read has no caller-supplied transaction to join, so it establishes its
     *       own scope. Without it the RLS policy matches no rows and the trail comes back
     *       EMPTY — a silent failure, and the worst kind: the platform would report "you
     *       have made no changes" to a tenant who had made several.</li>
     * </ul>
     *
     * @param clientId the tenant
     * @param limit    how many rows to return
     * @return the entries
     */
    public List<AuditEntry> trail(UUID clientId, int limit) {
        return tenantScope.inScope(clientId, () -> clientJdbcTemplate.query("""
                SELECT id, client_id, change_type, old_value, new_value, actor_id,
                       actor_type, correlation_id, changed_at
                FROM client.client_change_audit
                WHERE client_id = ?
                ORDER BY changed_at DESC
                LIMIT ?
                """, (resultSet, rowNum) -> new AuditEntry(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        ChangeType.valueOf(resultSet.getString("change_type")),
                        resultSet.getString("old_value"),
                        resultSet.getString("new_value"),
                        resultSet.getObject("actor_id", UUID.class),
                        ActorType.valueOf(resultSet.getString("actor_type")),
                        resultSet.getString("correlation_id"),
                        resultSet.getTimestamp("changed_at").toInstant()),
                clientId, limit));
    }

    /**
     * The correlation id of the request in flight, or a fresh one.
     *
     * <p><strong>WHY A FALLBACK RATHER THAN A NULL.</strong> The column is {@code NOT NULL},
     * because a trail entry that cannot be tied to the request that caused it is much
     * harder to follow. When there is no request in flight — a scheduled sweep, a
     * migration — a random id is the honest answer: it says "this happened outside any
     * request", which is TRUE, rather than pretending it belongs to something.
     *
     * <p><strong>WHY THIS IS A STRING AND NOT A UUID.</strong> The inbound
     * {@code X-Correlation-Id} is TRUSTED and sanitised rather than rejected — a tracing
     * label is not a security boundary — so its value is any printable string. Parsing it
     * as a UUID and failing when it is not one would turn a legitimate request into a 500
     * on the audit write: the trail breaking exactly when there is something worth
     * trailing. So the value is stored as it arrived, and the column is {@code text}.
     *
     * @return the correlation id
     */
    private String correlationIdOrRandom() {
        String correlationId = com.ekyc.api.common.CorrelationIdHolder.get();
        if (correlationId != null && !correlationId.isBlank()) {
            return correlationId;
        }
        return UUID.randomUUID().toString();
    }

    /**
     * One entry in the trail.
     *
     * @param id            the entry's id
     * @param clientId      the tenant
     * @param changeType    what changed
     * @param oldValue      the value before, or null
     * @param newValue      the value after
     * @param actorId       the actor, or null
     * @param actorType     the kind of actor
     * @param correlationId the request that caused it
     * @param changedAt     when
     */
    public record AuditEntry(
            UUID id,
            UUID clientId,
            ChangeType changeType,
            String oldValue,
            String newValue,
            UUID actorId,
            ActorType actorType,
            String correlationId,
            Instant changedAt) {
    }
}
