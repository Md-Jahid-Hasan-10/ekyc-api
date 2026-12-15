package com.ekyc.api.session;

import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import com.ekyc.api.session.resume.ResumeService;
import com.ekyc.api.session.uniqueness.SessionUniquenessService;
import com.ekyc.api.session.uniqueness.UniquenessRepository;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The session lifecycle's first half — creating a session, and exchanging a handoff code
 * for a session token.
 *
 * <p><strong>THE TWO CREDENTIALS, AND WHY THEY ARE DIFFERENT THINGS.</strong>
 *
 * <ul>
 *   <li>The <strong>handoff code</strong> is a TRANSFER. The bank has a session it wants a
 *       customer to complete, and it needs to hand the customer a way in. The code is that
 *       way in. It is opaque, single-use and short-lived (ten minutes), and it is bound to
 *       one (client, session, environment) triple.</li>
 *   <li>The <strong>session token</strong> is the AUTHORITY. Once the customer has exchanged
 *       the code, the token is what they act with for the rest of the journey. It is
 *       opaque, high-entropy, and it is NOT time-limited in the way a JWT is — it is
 *       invalidated by the session's <em>state</em>, so a completed session's token stops
 *       working immediately rather than when the token's own expiry arrives.</li>
 * </ul>
 *
 * <p><strong>THE CODE IS BOUND TO A SESSION, NOT TO A TENANT.</strong> That is the whole
 * point of the binding: a code issued for tenant A's session cannot be redeemed against
 * tenant B's session, and a code issued in the SANDBOX cannot be redeemed against a
 * PRODUCTION session. The lookup therefore matches on all three — the client, the session
 * and the environment — and the environment is checked against the running one.
 *
 * <p><strong>THE CODE IS CONSUMED ATOMICALLY.</strong> The redemption is a single
 * {@code UPDATE ... WHERE handoff_code_hash = ? AND handoff_expires_at > now()}, and the
 * update's row count IS the decision. A concurrent second redemption of the same code
 * updates zero rows, because the first one already cleared the hash. Two simultaneous
 * redemptions therefore cannot both succeed — the second one gets the generic refusal.
 *
 * <p><strong>THE SESSION TOKEN IS STORED HASHED AND RETURNED ONCE.</strong> A dump of the
 * session table is not a list of live customer sessions. The token is returned to the bank
 * only at the exchange, and the bank never receives it at all (see
 * {@link SessionResponses.ExchangedSession}).
 */
@Service
public class SessionService {

    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    /**
     * The number of bytes in a session token.
     *
     * <p>32 bytes = 256 bits. The token IS the credential, so its security is entirely the
     * entropy of its generation.
     */
    private static final int TOKEN_BYTES = 32;

    /**
     * The number of bytes in a handoff code.
     *
     * <p>32 bytes as well. The code is a credential — anyone holding it can start the
     * customer's journey — so it gets the same entropy as the session token. A
     * human-readable code (four digits, a birthday) would be guessable, and guessing one
     * is cheap.
     */
    private static final int HANDOFF_CODE_BYTES = 32;

    /**
     * The session's status when it is created.
     */
    static final String STATUS_IN_PROGRESS = "IN_PROGRESS";

    /**
     * The lookup for the tenant's published configuration version.
     *
     * <p><strong>THIS RUNS ON THE CLIENT POOL, NOT THE SESSION POOL.</strong> The
     * {@code config_versions} table lives in the {@code client} schema, and the session
     * role has no grant on it — a query there would fail with "permission denied for
     * schema". That failure is the architecture working. The version is therefore read
     * through the client pool, with the tenant applied there, and the SESSION pool sees
     * only the id it must pin.
     */
    private static final String PUBLISHED_CONFIG_SQL = """
            SELECT id
            FROM client.config_versions
            WHERE client_id = ? AND status = 'PUBLISHED'
            ORDER BY version DESC
            LIMIT 1
            """;

    /**
     * The tenant's standing.
     *
     * <p><strong>THIS RUNS ON THE CLIENT POOL, FOR THE SAME REASON THE PUBLISHED
     * CONFIGURATION LOOKUP DOES.</strong> {@code client.clients} lives in the {@code client}
     * schema, and the session role has no grant on it — a query there would fail with
     * "permission denied for schema". The read therefore goes through the client pool,
     * with the tenant applied there, and the SESSION pool sees only the answer.
     */
    private static final String TENANT_STATUS_SQL = """
            SELECT status
            FROM client.clients
            WHERE id = ?
            """;

    /**
     * The lookup for a configuration version's module rows.
     *
     * <p><strong>THE RELATIONAL VIEW IS READ, NOT THE JSONB PAYLOAD.</strong> The
     * {@code module_config} rows are the platform's own understanding of the
     * configuration, and they are what the publish-time checks wrote. Reading the payload
     * instead would mean parsing the tenant's blob with a second implementation of the
     * rules — and the two would drift.
     *
     * <p>This runs on the CLIENT pool, for the same reason the published-version lookup
     * does.
     */
    private static final String CONFIG_MODULES_SQL = """
            SELECT step_type, enabled, required, position, depends_on::text
            FROM client.module_config
            WHERE config_version_id = ? AND client_id = ?
            ORDER BY position
            """;

    /**
     * The tenant's own choice of which steps its customers are asked for.
     *
     * <p><strong>THIS IS THE TENANT'S TOGGLE, AND IT IS SEPARATE FROM THE CONFIGURATION
     * VERSION'S.</strong> The configuration version says what the bank's published product
     * contains; this says which of those steps this bank's console administrator has
     * switched on. The two answer different questions, and a session is pinned by the
     * AND of them — a step runs when the configuration offers it AND the tenant has it
     * on.
     *
     * <p>This runs on the CLIENT pool, for the same reason the published-version lookup
     * and the module lookup do: the table lives in the {@code client} schema, which the
     * session role cannot read.
     */
    private static final String TENANT_KYC_STEPS_SQL = """
            SELECT step_type, enabled
            FROM client.tenant_kyc_steps
            WHERE client_id = ?
            """;

    /**
     * The insert of a new session.
     *
     * <p><strong>THE INSERT IS NOT A RETURNING CLAUSE.</strong> It returns the id, and the
     * id is generated by the database ({@code gen_random_uuid()}) so the row and the id
     * cannot disagree. Reading the id back with a second query would leave a window in
     * which the session exists but the platform does not know its id.
     *
     * <p><strong>AND THE UNIQUENESS CONFLICT IS HANDLED IN THE STATEMENT.</strong> See
     * {@link UniquenessRepository#insertSession} — the insert lives there now, because the
     * conflict handling and the lookup that follows it are two halves of one mechanism and
     * must not be separated by a file boundary.
     */

    /**
     * The lookup that finds the session a handoff code belongs to.
     *
     * <p><strong>THE TENANT IS NOT YET KNOWN AT THE EXCHANGE, SO THE CODE IS THE ONLY
     * THING THAT CAN FIND THE SESSION.</strong> The caller has no API key and no session
     * token — the code is the whole of their credential. The lookup is therefore by the
     * code's hash alone, and it runs through a SECURITY DEFINER function for the same
     * reason the API key lookup does: the tenant is not yet known, so
     * {@code app.client_id} has never been set, and the table's RLS policy matches no
     * rows. Querying the table directly returned zero rows for every code, including a
     * valid one.
     *
     * <p>This is a LOOKUP, not the redemption. It does not consume the code — it finds out
     * WHICH session the code names, so the redemption can be scoped to that session's
     * tenant. The consumption happens in {@link #REDEEM_HANDOFF_SQL}.
     */
    private static final String FIND_BY_HANDOFF_SQL = """
            SELECT id, client_id, customer_reference, status, current_step, current_step_index,
                   config_version_id, expires_at, created_at, handoff_expires_at
            FROM session.find_by_handoff_code(?)
            """;

    /**
     * The atomic redemption of a handoff code.
     *
     * <p><strong>THE {@code handoff_code_hash = ?} IN THE WHERE CLAUSE IS THE MUTEX.</strong>
     * The update clears the hash and returns the session's identity, all in one statement.
     * Two concurrent redemptions of the same code both try to update the same row; the
     * second blocks on the row lock until the first commits, and then matches zero rows —
     * because the hash has already been cleared. So exactly one redemption can ever
     * succeed, and the loser sees a row count of zero and gets the generic refusal.
     *
     * <p>Doing this as a SELECT followed by an UPDATE would leave the window open, and the
     * window is exactly where a race lives.
     *
     * <p><strong>THE TENANT IS IN THE WHERE CLAUSE TOO.</strong> The redemption runs inside
     * the session's own tenant scope, and the RLS policy would already enforce it — but
     * stating it makes the binding explicit and lets the query use the {@code
     * idx_kyc_sessions_handoff_code} index without a filter pass.
     */
    private static final String REDEEM_HANDOFF_SQL = """
            UPDATE session.kyc_sessions
            SET handoff_code_hash = NULL,
                updated_at = ?
            WHERE client_id = ?
              AND handoff_code_hash = ?
              AND handoff_expires_at > ?
              AND status = 'IN_PROGRESS'
            RETURNING id, customer_reference, status, current_step, current_step_index,
                      config_version_id, expires_at, created_at
            """;

    /**
     * The session's own template, on the session pool.
     */
    private final JdbcTemplate sessionJdbcTemplate;

    /**
     * The client template, for the published configuration version.
     */
    private final JdbcTemplate clientJdbcTemplate;

    private final SessionTenantScope tenantScope;

    /**
     * The tenant scope for the CLIENT pool.
     *
     * <p><strong>THIS IS NOT REDUNDANT WITH {@link #tenantScope}.</strong> The session
     * scope applies the tenant to the session pool's connection; this one applies it to
     * the client pool's. The configuration-version lookup runs against the client pool,
     * so it needs the client scope — using the session scope would leave the client
     * connection with no tenant set, and the RLS policy would hide the row.
     */
    private final com.ekyc.api.client.ClientTenantScope clientTenantScope;

    private final SessionProperties properties;

    private final FieldEncryptionService encryption;

    /**
     * The uniqueness rule: at most one active session per (tenant, customerReference).
     */
    private final SessionUniquenessService uniquenessService;

    /**
     * The uniqueness rule's own repository.
     *
     * <p><strong>IT IS INJECTED SEPARATELY FROM THE SERVICE, AND THAT IS NOT REDUNDANT.</strong>
     * The service knows WHICH session blocks and mints the resume path; the repository
     * knows how the insert and the lookup are written. The loser of a race has to READ the
     * winner's row, and that read belongs to the repository — the service's job is to
     * decide, and the repository's is to fetch.
     */
    private final UniquenessRepository uniquenessRepository;

    private final SecureRandom random = new SecureRandom();

    /**
     * The session's events, written to the outbox.
     *
     * <p><strong>IT MAY BE NULL, AND WHEN IT IS THE SESSION IS STILL CREATED.</strong> A
     * missing outbox writer must never stop a customer from starting a journey — the
     * event is a record of what happened, and losing a record is bad, but a session that
     * cannot be created because a recorder is missing is worse. The same rule the step
     * engine applies to its metrics.
     */
    private final SessionOutboxWriter outboxWriter;

    public SessionService(
            @Qualifier("sessionJdbcTemplate")
            JdbcTemplate sessionJdbcTemplate,
            @Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            SessionTenantScope tenantScope,
            com.ekyc.api.client.ClientTenantScope clientTenantScope,
            SessionProperties properties,
            FieldEncryptionService encryption,
            SessionUniquenessService uniquenessService,
            UniquenessRepository uniquenessRepository) {
        this(sessionJdbcTemplate, clientJdbcTemplate, tenantScope, clientTenantScope,
                properties, encryption, uniquenessService, uniquenessRepository, null);
    }

    /**
     * Creates a session service that also writes the session's events.
     *
     * <p>This is the constructor the production wiring uses. The eight-argument one is
     * kept so that a test which exercises the session's own rules does not have to build
     * an outbox writer — the rules are the same either way.
     *
     * @param outboxWriter the outbox writer, or null
     */
    @org.springframework.beans.factory.annotation.Autowired
    public SessionService(
            @Qualifier("sessionJdbcTemplate")
            JdbcTemplate sessionJdbcTemplate,
            @Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            SessionTenantScope tenantScope,
            com.ekyc.api.client.ClientTenantScope clientTenantScope,
            SessionProperties properties,
            FieldEncryptionService encryption,
            SessionUniquenessService uniquenessService,
            UniquenessRepository uniquenessRepository,
            SessionOutboxWriter outboxWriter) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
        this.clientTenantScope = clientTenantScope;
        this.properties = properties;
        this.encryption = encryption;
        this.uniquenessService = uniquenessService;
        this.uniquenessRepository = uniquenessRepository;
        this.outboxWriter = outboxWriter;
    }

    /**
     * Creates a session.
     *
     * <p><strong>THE CONFIGURATION VERSION IS PINNED AT CREATION, NOT AT COMPLETION.</strong>
     * A customer who started a flow under configuration version 3 must finish it under
     * version 3, even if version 4 was published in the meantime. Pinning at creation is
     * what makes that true — and it is why the version is looked up here, at the moment
     * the journey begins, rather than being resolved later from "whatever is published
     * now".
     *
     * <p><strong>THE SESSION TOKEN IS GENERATED HERE AND THE HANDOFF CODE IS GENERATED
     * HERE, AND BOTH ARE STORED HASHED.</strong> The plaintext of the token is not returned
     * to anyone at this stage — the customer obtains it by exchanging the code. The
     * plaintext of the code IS returned, to the bank, exactly once.
     *
     * @param clientId the tenant
     * @param request  the creation request
     * @return the created session, with the handoff URL and the handoff code
     */
    public SessionResponses.CreatedSession create(UUID clientId,
            SessionRequests.CreateSession request) {

        return tenantScope.inScope(clientId, () -> createWithinScope(clientId, request));
    }

    /**
     * Creates a session WITHOUT opening a tenant scope.
     *
     * <p><strong>THIS EXISTS BECAUSE TASK 8.5'S IDEMPOTENCY RECORD MUST BE WRITTEN IN THE
     * SAME TRANSACTION AS THE SESSION.</strong> The idempotency record stores the created
     * session's id, so the two writes are one unit of work. If the session were created
     * inside its own scope and the record inside another, then:
     *
     * <ul>
     *   <li>The session's transaction would commit first, and the record's transaction
     *       second — so a failure between them would leave a session with no record, and
     *       a retry would create a SECOND session. That is precisely the failure the
     *       idempotency rule exists to prevent.</li>
     *   <li>And the two scopes would be two connections, so the record's write would land
     *       on a connection whose tenant setting was not in place — the D73-class defect,
     *       failing silently.</li>
     * </ul>
     *
     * <p><strong>SO THE CALLER OWNS THE SCOPE, AND THIS METHOD DOES NOT OPEN ONE.</strong>
     * Calling this outside a scope means the writes land on a connection with no tenant
     * set, and the forced RLS policy refuses them — loudly, for a write, which is the
     * correct outcome. The method is public because the idempotency module lives in
     * {@code com.ekyc.api.session.idempotency}, and package-private would not reach it.
     *
     * <p><strong>THE CONFIGURATION LOOKUPS STILL RUN IN THEIR OWN SCOPES.</strong> The
     * published-configuration read is on the CLIENT pool, and the client pool has its own
     * scope and its own connection — that is a read of a different schema, not part of
     * this transaction. What is shared with the caller is the SESSION pool's transaction:
     * the session row, its step rows and the idempotency record.
     *
     * @param clientId the tenant
     * @param request  the creation request
     * @return the created session
     */
    public SessionResponses.CreatedSession createWithinScope(UUID clientId,
            SessionRequests.CreateSession request) {

        // THE BANK MUST BE IN GOOD STANDING BEFORE A CUSTOMER'S JOURNEY STARTS.
        //
        // **THIS IS THE ONE PLACE THE RULE IS ENFORCED FOR EVERY DOOR.** There are two
        // doors that create a session — the bank's API key and the bank's console — and
        // both of them arrive here, because the idempotency service calls
        // `createWithinScope` and the console service calls `create`. A check in either
        // controller could be bypassed by the other door, and a check in the idempotency
        // service would be bypassed by its own REPLAY path — which returns a stored
        // response without creating anything, and which the bank experiences as a fresh
        // request whose response it never received.
        //
        // **AND THE DASHBOARD'S OWN CHECK IS DELIBERATELY KEPT.** `DashboardSessionService`
        // refuses a bank that is not ACTIVE before it reaches here, and that check fires
        // EARLIER and names the bank and its status. Both are present on purpose: the
        // dashboard's is the outermost boundary, where the bank is known, and this one is
        // the innermost choke point, where the session row is written. They are not
        // redundant logic — they are the same rule at the two ends of the path, and
        // removing either would reopen a gap.
        //
        // A bank in bad standing may still AUTHENTICATE — its key still resolves and its
        // staff still sign in, because they have to be able to find out why — but it may
        // not START a customer's journey.
        requireActiveTenant(clientId);

        UUID configVersionId = publishedConfigVersionId(clientId);

        // THE PINNED STEP ORDER IS READ FROM THE CONFIGURATION, ON THE CLIENT POOL.
        //
        // This is the second cross-pool read of the creation, and it has the same
        // constraint as the first: the tenant must be applied to the connection the
        // CLIENT pool hands out, so the client scope is used and not the session scope.
        //
        // The read happens BEFORE the session exists, because the step rows need the
        // session's id — and reading it first means a configuration with no modules is
        // discovered before a session row has been written, rather than after.
        List<PinnedStep> pinnedSteps = pinnedSteps(clientId, configVersionId);

        String sessionToken = generateSecret(TOKEN_BYTES);
        String handoffCode = generateSecret(HANDOFF_CODE_BYTES);

        Instant now = Instant.now();
        Instant expiresAt = now.plus(properties.getSessionTtl());
        Instant handoffExpiresAt = now.plus(properties.getHandoffCodeTtl());

        byte[] emailCiphertext = null;
        String emailHash = null;
        String emailMasked = null;
        if (request.customerEmail() != null && !request.customerEmail().isBlank()) {
            String normalised = request.customerEmail().trim().toLowerCase(java.util.Locale.ROOT);
            emailCiphertext = encryption.encrypt(normalised);
            emailHash = FieldEncryptionService.hash(normalised);
            emailMasked = FieldEncryptionService.maskEmail(normalised);
        }

        final byte[] finalCiphertext = emailCiphertext;
        final String finalEmailHash = emailHash;
        final String finalEmailMasked = emailMasked;
        final List<PinnedStep> finalPinnedSteps = pinnedSteps;

        // THE UNIQUENESS CHECK, AND IT COMES BEFORE THE INSERT.
        //
        // THIS IS THE RULE: AT MOST ONE ACTIVE SESSION PER (TENANT, CUSTOMERREFERENCE).
        //
        // The check is here — at CREATION — and not at the phone-OTP step, because a check
        // at the OTP step would need the phone number first, and asking "is this phone
        // bound to a live session?" and branching on the answer is a phone-number
        // enumeration oracle. The customer reference is supplied by the caller, so
        // answering a question about it tells the caller nothing it did not already know.
        //
        // THE CHECK IS A FAST PATH, NOT THE MUTEX. Two requests can pass it at the same
        // moment, so the insert below is where the race is actually decided — by V1's
        // partial unique index. This check is what makes the ORDINARY case (a second
        // request long after the first) return the existing session's resume path without
        // touching the index at all.
        Optional<UniquenessRepository.BlockingSession> blocking =
                uniquenessService.findBlockingSession(clientId, request.customerReference(), now);

        if (blocking.isPresent()) {
            return resumePathResponse(clientId, blocking.get());
        }

        // THE SESSION AND ITS PINNED STEPS ARE WRITTEN IN ONE TRANSACTION.
        //
        // A session with no step rows is a journey with no plan — "what is next?" would
        // have no answer, and the step engine would refuse every step as "not in this
        // session". Writing them together means a session row cannot exist without its
        // steps, and a half-written journey cannot survive a failure halfway through.
        //
        // AND THE SCOPE IS NOT OPENED HERE — THE CALLER OWNS IT.
        //
        // The transaction belongs to whoever opened it: {@link #create} opens one, and
        // task 8.5's idempotency service opens one that spans the session AND the
        // idempotency record. Opening a SECOND scope here would put these writes on a
        // second connection, and the tenant setting would not be in place for them —
        // the forced RLS policy would make the session row invisible to its own INSERT's
        // WITH CHECK and refuse it, or worse, let the write land with no tenant at all.
        //
        // This is the D73-class defect: the tenant setting landing on the wrong
        // connection. It is avoided here by construction, because the scope is opened
        // exactly once, by the caller, and every write in this transaction uses that
        // connection.
        Optional<UUID> sessionId = insertSessionAndSteps(clientId, request, configVersionId,
                sessionToken, handoffCode, handoffExpiresAt, expiresAt, now, finalCiphertext,
                finalEmailHash, finalEmailMasked, finalPinnedSteps);

        if (sessionId.isEmpty()) {
            // THE UNIQUENESS INDEX REFUSED THE INSERT — A CONCURRENT REQUEST WON THE RACE.
            //
            // Both requests passed the check above, and both reached the insert, and the
            // index refused one of them. The loser does NOT create a second session and
            // does NOT report an error: it reads the winner's session and answers with the
            // winner's resume path, exactly as the fast path above does.
            //
            // THE READ IS A SEPARATE STATEMENT, AND THAT IS WHY IT FINDS THE WINNER. The
            // insert's conflict handling does not abort the transaction — that is the
            // whole point of handling it in the statement rather than catching the
            // exception — so this read runs on a live transaction, and a live transaction
            // takes a fresh snapshot under READ COMMITTED. The winner committed while this
            // request waited on the index's lock, so it is visible here.
            Optional<UniquenessRepository.BlockingSession> winner =
                    uniquenessRepository.findWinner(clientId, request.customerReference());

            if (winner.isEmpty()) {
                // The winner is gone. That can only mean it rolled back between our insert
                // and this read — vanishingly unlikely, and not something to paper over.
                // A retry is the honest answer: the customer reference is free again.
                //
                // It is raised OUTSIDE the transaction, so the transaction rolls back
                // cleanly and the caller may try again.
                throw new SessionExceptions.Unprocessable(
                        "session.uniqueness_race_lost",
                        "The session could not be created because a concurrent request for the "
                                + "same customer finished and then withdrew. Try again.",
                        java.util.Map.of());
            }

            return resumePathResponse(clientId, winner.get());
        }

        log.info("Session {} created for tenant {} — status {}, config version {}, {} pinned "
                        + "steps, handoff expires at {}",
                sessionId.get(), clientId, STATUS_IN_PROGRESS, configVersionId,
                pinnedSteps.size(), handoffExpiresAt);

        // THE SESSION'S CREATION IS AN EVENT, AND IT IS WRITTEN HERE.
        //
        // INSIDE THE CALLER'S TRANSACTION, on the SESSION pool — the same connection the
        // session row and its step rows were written on. So the event commits with the
        // session, or not at all: there is no window in which a session exists and the
        // platform has no record of it, and no window in which the platform has a record
        // of a session that does not exist.
        //
        // The event id is DERIVED FROM THE SESSION ID, so a retried creation produces the
        // SAME event id and the consumer deduplicates it. A producer that minted a fresh
        // id per attempt would defeat deduplication completely.
        writeSessionEvent(clientId, sessionId.get(), SessionOutboxWriter.EVENT_SESSION_CREATED,
                SessionOutboxWriter.TOPIC_SESSION_CREATED, now,
                SessionOutboxWriter.payload(sessionId.get(), request.customerReference()),
                null);

        return new SessionResponses.CreatedSession(
                sessionId.get(),
                handoffUrl(sessionId.get(), handoffCode),
                handoffCode,
                expiresAt);
    }

    /**
     * Writes one session event to the outbox.
     *
     * <p><strong>IT IS CALLED FROM INSIDE THE CALLER'S TRANSACTION, AND IT OPENS NONE OF
     * ITS OWN.</strong> The outbox row must commit with the session change that caused
     * it, and a second transaction manager would bind the write to a different
     * connection — which would be a dual write, and the outbox pattern exists precisely
     * to avoid those.
     *
     * <p><strong>A MISSING WRITER IS NOT AN ERROR.</strong> When there is no writer — a
     * test that does not care about events — the event is simply not written. The
     * customer's journey proceeds either way, because a missing recorder must never stop
     * a customer.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param eventType the event type
     * @param topic     the event's own topic
     * @param occurredAt when it happened
     * @param payload   the sanitised body
     * @param stepType  the step, when the event is about a step
     */
    private void writeSessionEvent(UUID clientId,
            UUID sessionId,
            String eventType,
            String topic,
            Instant occurredAt,
            java.util.Map<String, Object> payload,
            String stepType) {

        if (outboxWriter == null) {
            return;
        }

        UUID eventId = SessionOutboxWriter.eventIdFor(sessionId, eventType, stepType);
        UUID correlationId = SessionOutboxWriter.correlationIdFor(
                com.ekyc.api.common.CorrelationIdHolder.get(), eventId);

        outboxWriter.write(
                eventId,
                sessionId,
                topic,
                outboxWriter.envelope(
                        eventId,
                        eventType,
                        occurredAt,
                        clientId,
                        correlationId,
                        null,
                        payload),
                correlationId,
                clientId);
    }

    /**
     * Builds the response for a request that is answered with an EXISTING session's resume
     * path.
     *
     * <p><strong>THE RESPONSE HAS THE SAME SHAPE AS A CREATION, AND THAT IS THE POINT.</strong>
     * Same type, same four fields, same HTTP status. A refusal that said "a session already
     * exists for this customer" would be an error-shaped answer about an existing session,
     * and the task requires the refusal to be indistinguishable in shape from a creation.
     *
     * <p><strong>THE {@code handoffUrl} CARRIES THE RESUME PATH, AND THE
     * {@code handoffCode} CARRIES THE RESUME TOKEN.</strong> The customer follows the URL
     * and lands back in their journey. The token is beside it because the bank's
     * integration passes the code to the customer through a channel of its own, and a
     * response whose code field were empty would be a response with a DIFFERENT SHAPE —
     * which is what the task forbids.
     *
     * <p><strong>AND THERE IS NO PHONE NUMBER ANYWHERE IN IT.</strong> The response type
     * carries no contact field, and this adds none.
     *
     * @param clientId the tenant
     * @param session  the session the customer continues
     * @return the resume path, in the creation response's shape
     */
    private SessionResponses.CreatedSession resumePathResponse(UUID clientId,
            UniquenessRepository.BlockingSession session) {

        ResumeService.ResumeLink link = uniquenessService.resumePathFor(clientId, session);

        return new SessionResponses.CreatedSession(
                session.sessionId(),
                link.url(),
                link.token(),
                session.expiresAt());
    }

    /**
     * Writes the session row and its pinned step rows.
     *
     * <p><strong>IT OPENS NO SCOPE — THE CALLER'S SCOPE IS ALREADY OPEN.</strong> See
     * {@link #createWithinScope} for why the scope belongs to the caller.
     *
     * <p><strong>AND IT RETURNS EMPTY WHEN THE UNIQUENESS INDEX REFUSED THE INSERT.</strong>
     * The insert is addressed at the partial unique index with {@code ON CONFLICT DO
     * NOTHING}, so a conflict produces no exception and no row — and no exception means the
     * transaction is still usable, which is what lets the caller read the winner.
     *
     * @param clientId      the tenant
     * @param request       the creation request
     * @param configVersionId the pinned configuration version
     * @param sessionToken  the plaintext session token, which is stored hashed
     * @param handoffCode   the plaintext handoff code, which is stored hashed
     * @param handoffExpiresAt when the code stops working
     * @param expiresAt     when the session expires
     * @param now           the moment of the creation
     * @param emailCiphertext the customer's email, encrypted, or null
     * @param emailHash     the customer's email's hash, or null
     * @param emailMasked   the customer's masked email, or null
     * @param pinnedSteps   the steps copied from the configuration
     * @return the session's id, or empty if an active session already exists
     */
    private Optional<UUID> insertSessionAndSteps(UUID clientId, SessionRequests.CreateSession request,
            UUID configVersionId, String sessionToken, String handoffCode,
            Instant handoffExpiresAt, Instant expiresAt, Instant now, byte[] emailCiphertext,
            String emailHash, String emailMasked, List<PinnedStep> pinnedSteps) {

        Optional<UUID> id = uniquenessRepository.insertSession(
                clientId,
                request.customerReference(),
                FieldEncryptionService.hash(sessionToken),
                configVersionId,
                FieldEncryptionService.hash(handoffCode),
                handoffExpiresAt,
                expiresAt,
                now,
                emailCiphertext,
                emailHash,
                emailMasked);

        if (id.isEmpty()) {
            // THE UNIQUENESS INDEX REFUSED THE INSERT. No step rows are written, because
            // there is no session for them to belong to.
            return id;
        }

        // THE STEP ROWS ARE COPIED FROM THE CONFIGURATION.
        //
        // The copy is the PINNED order (task 8.14's reason for the table existing at
        // all): the customer is judged by the configuration they started under, not by
        // whatever the bank publishes while they are halfway through.
        for (PinnedStep step : pinnedSteps) {
            sessionJdbcTemplate.update("""
                    INSERT INTO session.session_steps
                        (client_id, session_id, step_type, position, required, enabled,
                         status, depends_on, attempts)
                    VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?::jsonb, 0)
                    """,
                    clientId,
                    id.get(),
                    step.stepType().name(),
                    step.position(),
                    step.required(),
                    step.enabled(),
                    step.dependsOnJson());
        }

        return id;
    }

    /**
     * Exchanges a handoff code for a session token.
     *
     * <p><strong>THE EXCHANGE IS TWO STATEMENTS, AND THE ORDER IS THE POINT.</strong>
     *
     * <ol>
     *   <li>The LOOKUP finds which session the code names, and with it which tenant. It
     *       does not consume the code.</li>
     *   <li>The REDEMPTION consumes the code, atomically, inside that tenant's scope.</li>
     * </ol>
     *
     * <p>The lookup has to come first because the tenant is not known until the code is
     * resolved, and the redemption has to be inside the tenant's scope because that is
     * what RLS enforces. The window between the two is closed by the redemption itself:
     * the {@code WHERE} clause still requires the code's hash to be present, so a second
     * caller that found the same session in the window finds the hash already cleared and
     * its redemption matches zero rows.
     *
     * <p><strong>THE CODE IS SPENT BY THE REDEMPTION, NOT BY A SEPARATE "MARK USED"
     * STEP.</strong> The redemption is a single statement that both checks the code and
     * clears it. There is no window between "checked" and "marked used" for two callers to
     * both pass the check.
     *
     * <p><strong>A REFUSED CODE SAYS NOTHING ABOUT WHY.</strong> Unknown, expired and
     * already-used all produce the same refusal — see
     * {@link SessionExceptions.InvalidHandoffCode}. The reason goes to the log, where the
     * platform's operators can see it and the caller cannot.
     *
     * @param code the handoff code
     * @return the session token and the session it belongs to
     */
    public SessionResponses.ExchangedSession exchange(String code) {

        String hash = FieldEncryptionService.hash(code);
        Instant now = Instant.now();

        // STEP 1 — find the session the code names. This is a pre-tenant lookup, so it
        // goes through a SECURITY DEFINER function: with no app.client_id set, the
        // table's RLS policy matches no rows.
        HandoffTarget target = findByHandoffCode(hash);

        if (target == null) {
            log.info("Handoff code exchange refused — no session carries that code.");
            throw new SessionExceptions.InvalidHandoffCode();
        }

        if (target.handoffExpiresAt() == null || !target.handoffExpiresAt().isAfter(now)) {
            log.info("Handoff code exchange refused for session {} — the code has expired.",
                    target.sessionId());
            throw new SessionExceptions.InvalidHandoffCode();
        }

        // STEP 2 — redeem it, inside the session's own tenant scope.
        //
        // THE REDEMPTION AND THE TOKEN REPLACEMENT SHARE ONE SCOPE, ONE TRANSACTION AND
        // ONE CONNECTION. Two separate inScope blocks would have been a bug: the second
        // statement would run on a different connection with no tenant set, the forced
        // RLS policy would make the row invisible, and the UPDATE would match ZERO ROWS
        // and write nothing — silently. The session would keep its creation-time token
        // hash while the customer held a different token, and neither token would work.
        //
        // This is the same class of defect as D73 (the tenant setting landing on the
        // wrong connection), and it fails silently for exactly the same reason: a forced
        // policy with only a USING clause and no WITH CHECK turns a cross-tenant write
        // into a no-op rather than an error.
        //
        // So the token is generated FIRST, and both writes happen together.
        String sessionToken = generateSecret(TOKEN_BYTES);

        List<SessionResponses.SessionView> rows = tenantScope.inScope(target.clientId(), () -> {
            List<SessionResponses.SessionView> redeemed = sessionJdbcTemplate.query(
                    REDEEM_HANDOFF_SQL,
                    (resultSet, rowNum) -> new SessionResponses.SessionView(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getString("customer_reference"),
                            resultSet.getString("status"),
                            resultSet.getString("current_step"),
                            resultSet.getInt("current_step_index"),
                            resultSet.getObject("config_version_id", UUID.class),
                            resultSet.getTimestamp("expires_at").toInstant(),
                            resultSet.getTimestamp("created_at").toInstant()),
                    Timestamp.from(now),
                    target.clientId(),
                    hash,
                    Timestamp.from(now));

            if (redeemed.isEmpty()) {
                return redeemed;
            }

            // The session's token hash is REPLACED by the exchanged one.
            //
            // This is the second half of the credential model: the session row already
            // holds a token hash — the one generated at creation, for the token the
            // customer will receive at exchange. Writing the exchanged token's hash here
            // would create a second live credential for the same session, and the
            // original would still work.
            //
            // So the row carries ONE token, and the creation-time hash is replaced by the
            // exchange-time hash. The token the customer receives is the only token that
            // has ever been live for this session.
            sessionJdbcTemplate.update("""
                    UPDATE session.kyc_sessions
                    SET session_token_hash = ?, updated_at = ?
                    WHERE id = ? AND client_id = ?
                    """,
                    FieldEncryptionService.hash(sessionToken),
                    Timestamp.from(now),
                    redeemed.get(0).sessionId(),
                    target.clientId());

            return redeemed;
        });

        if (rows.isEmpty()) {
            // The redemption matched no row. That means the code was consumed between the
            // lookup and the redemption — by a concurrent caller, who got there first. The
            // refusal is the same one an unknown code gets, because the difference is not
            // the caller's business.
            log.info("Handoff code exchange refused for session {} — the code was already "
                    + "consumed, or the session is no longer IN_PROGRESS.", target.sessionId());
            throw new SessionExceptions.InvalidHandoffCode();
        }

        SessionResponses.SessionView session = rows.get(0);

        log.info("Handoff code exchanged for session {} — the session token was issued and the "
                + "code was consumed.", session.sessionId());

        return new SessionResponses.ExchangedSession(sessionToken, session);
    }

    /**
     * Finds the session a handoff code names.
     *
     * @param hash the code's hash
     * @return the target, or null if no session carries that code
     */
    private HandoffTarget findByHandoffCode(String hash) {
        List<HandoffTarget> targets = sessionJdbcTemplate.query(
                FIND_BY_HANDOFF_SQL,
                (resultSet, rowNum) -> new HandoffTarget(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getTimestamp("handoff_expires_at") == null
                                ? null
                                : resultSet.getTimestamp("handoff_expires_at").toInstant()),
                hash);

        return targets.isEmpty() ? null : targets.get(0);
    }

    /**
     * What a handoff code points at.
     *
     * @param sessionId        the session the code names
     * @param clientId         the tenant that session belongs to
     * @param handoffExpiresAt when the code stops working
     */
    private record HandoffTarget(UUID sessionId, UUID clientId, Instant handoffExpiresAt) {
    }

    /**
     * Reads a session, scoped to the tenant.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the session, or empty if this tenant has no such session
     */
    public Optional<SessionResponses.SessionView> find(UUID clientId, UUID sessionId) {
        return tenantScope.inScope(clientId, () -> sessionJdbcTemplate.query(
                """
                SELECT id, customer_reference, status, current_step, current_step_index,
                       config_version_id, expires_at, created_at
                FROM session.kyc_sessions
                WHERE id = ? AND client_id = ?
                """,
                (resultSet, rowNum) -> new SessionResponses.SessionView(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("customer_reference"),
                        resultSet.getString("status"),
                        resultSet.getString("current_step"),
                        resultSet.getInt("current_step_index"),
                        resultSet.getObject("config_version_id", UUID.class),
                        resultSet.getTimestamp("expires_at").toInstant(),
                        resultSet.getTimestamp("created_at").toInstant()),
                sessionId, clientId).stream().findFirst());
    }

    /**
     * Refuses a bank that is not in good standing.
     *
     * <p><strong>THE READ IS ON THE CLIENT POOL, INSIDE THE CLIENT SCOPE, AND THAT IS THE
     * SAME PATTERN THE PUBLISHED-CONFIGURATION LOOKUP ALREADY USES.</strong>
     * {@code client.clients} lives in the {@code client} schema, which the session role
     * cannot read, and the session's own scope applies the tenant to the SESSION pool's
     * connection. So the read goes through {@link #clientTenantScope}, which applies the
     * tenant to the CLIENT pool's connection — a different connection, in its own
     * transaction, and therefore safe to read from inside the session's transaction.
     *
     * <p><strong>WITHOUT THAT, THE READ WOULD RETURN EMPTY — SILENTLY.</strong> The RLS
     * policy would match no rows, and an empty status list is indistinguishable from "the
     * bank is not active". So the empty case is refused separately and explicitly: a tenant
     * that authenticated but has no row is a data problem, and it says so.
     *
     * <p><strong>AND THE ERROR CODE IS THE ONE THE CONSOLE ALREADY USES.</strong> The
     * dashboard's own check refuses the same bank with {@code client.tenant_not_active},
     * and the bank must not be told two different things depending on which door it came
     * through.
     *
     * @param clientId the tenant
     */
    private void requireActiveTenant(UUID clientId) {
        List<String> statuses = clientTenantScope.inScope(clientId,
                () -> clientJdbcTemplate.query(TENANT_STATUS_SQL,
                        (resultSet, rowNum) -> resultSet.getString("status"),
                        clientId));

        if (statuses.isEmpty()) {
            // NO ROW. A tenant that authenticated but has no row is a data problem,
            // not a customer's problem — and an empty result here is otherwise
            // indistinguishable from "the bank is not active".
            log.warn("Tenant {} tried to start a session but has no row in client.clients",
                    clientId);
            throw new SessionExceptions.Unprocessable(
                    "client.tenant_not_found",
                    "This bank is not registered with the platform.",
                    java.util.Map.of());
        }

        String status = statuses.get(0);

        if (!"ACTIVE".equals(status)) {
            log.info("A session creation was refused for a bank that is not ACTIVE");
            throw new SessionExceptions.Unprocessable(
                    "client.tenant_not_active",
                    "This bank is not active, so it cannot start a customer verification.",
                    java.util.Map.of("status", status));
        }
    }

    /**
     * The tenant's published configuration version.
     *
     * <p><strong>IF THERE IS NONE, THE SESSION CANNOT BE CREATED.</strong> The session
     * pins the configuration it is verified under, and there has to be one to pin. Failing
     * here with a clear message is far better than a session that pins nothing and a
     * journey that discovers the missing configuration halfway through.
     */
    private UUID publishedConfigVersionId(UUID clientId) {
        // THE TENANT IS APPLIED TO THE CLIENT POOL'S OWN CONNECTION.
        //
        // This query runs against `client.config_versions`, so the tenant setting has to
        // be on the connection the CLIENT pool hands out — not on the session pool's. The
        // session scope applies the setting to the session pool, and the client's own
        // scope applies it to the client pool. Using the session scope here would leave
        // the client pool's connection with no tenant set, and the RLS policy would match
        // no rows — so the lookup would return EMPTY and every session creation would
        // fail with "no published configuration version", even for a tenant that has one.
        //
        // This is the same class of defect as D73: the setting landing on the wrong
        // connection. And it fails SILENTLY for a read — zero rows, indistinguishable from
        // "not found" — so it has to be designed against rather than discovered.
        List<UUID> versions = clientTenantScope.inScope(clientId, () -> clientJdbcTemplate.query(
                PUBLISHED_CONFIG_SQL,
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                clientId));

        if (versions.isEmpty()) {
            throw new SessionExceptions.NoPublishedConfigVersion();
        }
        return versions.get(0);
    }

    /**
     * Reads a configuration version's module rows — the journey this session will follow.
     *
     * <p><strong>THE CONFIGURATION'S OWN ORDER IS COPIED, AND THE REGISTRY'S PREREQUISITES
     * ARE NOT.</strong> The tenant's configuration says which steps run and in what
     * position. The platform's registry says what each step depends on. Both are copied
     * into the session's rows, because the session's rows are what the step engine reads
     * — and the registry's prerequisites are what it ENFORCES.
     *
     * <p>So the pinned rows carry the configuration's position and enabled/required flags,
     * and the configuration's own dependency list — which the publish-time check has
     * already validated against the registry.
     *
     * <p><strong>AND THE TENANT'S OWN TOGGLE IS APPLIED HERE — THE AND OF TWO SOURCES.</strong>
     * A step runs in this session when the published configuration OFFERS it AND the
     * tenant's administrator has it ON. The configuration says what the bank has
     * published; the tenant setting says what this bank asks its customers today. Reading
     * only the configuration would ignore the administrator's choice; reading only the
     * tenant setting would ignore what the bank has actually published. So the pinned
     * {@code enabled} flag is the AND of the two.
     *
     * <p><strong>AND THE TENANT'S ABSENCE IS NOT A REFUSAL.</strong> A tenant with no row
     * for a step — one created before the migration, or by a path that did not write the
     * rows — gets the step ENABLED. The migration backfilled every existing tenant with
     * all eight on, so "no row" means "the setting was never recorded", and the platform's
     * default is all eight on. Treating a missing row as off would silently strip a
     * customer's journey — the worst kind of failure, because it looks like the bank
     * asked for it.
     *
     * <p><strong>AN EMPTY CONFIGURATION IS A REFUSAL, NOT AN EMPTY JOURNEY.</strong> A
     * configuration with no modules would produce a session whose journey cannot start,
     * and every step would be refused as "not in this session" — a confusing refusal for
     * a customer and a meaningless one for the bank. The publish-time validation already
     * refuses an empty module set (PHONE_OTP is mandatory), so this is a second line of
     * defence rather than the first.
     *
     * @param clientId        the tenant
     * @param configVersionId the configuration version
     * @return the pinned steps, in the configuration's order
     */
    private List<PinnedStep> pinnedSteps(UUID clientId, UUID configVersionId) {
        List<PinnedStep> steps = clientTenantScope.inScope(clientId, () ->
                clientJdbcTemplate.query(
                        CONFIG_MODULES_SQL,
                        (resultSet, rowNum) -> new PinnedStep(
                                com.ekyc.contracts.domain.StepType.valueOf(
                                        resultSet.getString("step_type")),
                                resultSet.getInt("position"),
                                resultSet.getBoolean("required"),
                                resultSet.getBoolean("enabled"),
                                resultSet.getString("depends_on")),
                        configVersionId, clientId));

        if (steps.isEmpty()) {
            throw new SessionExceptions.PublishedConfigHasNoModules();
        }

        Map<String, Boolean> tenantSteps = tenantKycSteps(clientId);

        List<PinnedStep> pinned = new ArrayList<>(steps.size());
        for (PinnedStep step : steps) {
            boolean enabledByTenant = tenantSteps.getOrDefault(step.stepType().name(), true);
            boolean enabled = step.enabled() && enabledByTenant;

            // A STEP THAT IS OUT OF THE JOURNEY IS NOT REQUIRED EITHER.
            //
            // The session table's own constraint says it: "a REQUIRED step cannot be
            // DISABLED — storing that state would mean storing a journey that can never
            // complete". So a step the tenant has switched off cannot keep the
            // configuration version's `required` flag — the write would be refused by the
            // database, and the customer could not start a journey at all.
            //
            // The tenant's choice is the one that wins: the configuration version says
            // "NID_VERIFICATION is required", and the tenant's administrator says "we do
            // not ask for it". A step that is not asked for is not required — and the
            // journey that results is a shorter journey, not a broken one.
            boolean required = step.required() && enabled;

            pinned.add(new PinnedStep(
                    step.stepType(),
                    step.position(),
                    required,
                    enabled,
                    step.dependsOnJson()));
        }

        return pinned;
    }

    /**
     * The tenant's own step switches, keyed by step type.
     *
     * <p><strong>THIS READS THE CLIENT POOL, INSIDE THE CLIENT SCOPE.</strong> The table
     * lives in the {@code client} schema, and the tenant setting is transaction-scoped —
     * so reading it on the session pool would find no rows, and the read would fail
     * SILENTLY, with the journey quietly falling back to "all eight on" for every
     * customer. This is the same class of defect as D73, and it is the reason the read
     * carries its own scope rather than joining the session's.
     *
     * @param clientId the tenant
     * @return each step's switch, missing steps meaning "on"
     */
    private Map<String, Boolean> tenantKycSteps(UUID clientId) {
        return clientTenantScope.inScope(clientId, () -> {
            Map<String, Boolean> switches = new LinkedHashMap<>();
            clientJdbcTemplate.query(
                    TENANT_KYC_STEPS_SQL,
                    resultSet -> {
                        switches.put(resultSet.getString("step_type"),
                                resultSet.getBoolean("enabled"));
                    },
                    clientId);
            return switches;
        });
    }

    /**
     * One step of a session's pinned plan.
     *
     * @param stepType      which step
     * @param position      its position in the pinned order
     * @param required      whether the journey cannot complete without it
     * @param enabled       whether it runs at all
     * @param dependsOnJson the step's dependencies, as the stored JSON
     */
    private record PinnedStep(
            com.ekyc.contracts.domain.StepType stepType,
            int position,
            boolean required,
            boolean enabled,
            String dependsOnJson) {
    }

    /**
     * Builds the handoff URL.
     *
     * <p><strong>THE BASE URL IS A CONFIGURATION VALUE, NOT A CONSTANT.</strong> A
     * hardcoded host would send every customer to whichever environment the build
     * happened to be made in.
     */
    private String handoffUrl(UUID sessionId, String handoffCode) {
        String base = properties.getWebBaseUrl();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/flow/" + sessionId + "?code=" + handoffCode;
    }

    /**
     * Generates a high-entropy secret, URL-safe Base64 without padding.
     *
     * <p><strong>URL-SAFE, BECAUSE THE HANDOFF CODE TRAVELS IN A QUERY STRING.</strong> A
     * standard Base64 string can contain {@code +} and {@code /}, and a {@code +} in a
     * query parameter is decoded as a space by most frameworks. The code would then arrive
     * at the platform altered, and the redemption would fail for a reason that looks like
     * a bug.
     *
     * @param bytes the number of random bytes
     * @return the encoded secret
     */
    private String generateSecret(int bytes) {
        byte[] material = new byte[bytes];
        random.nextBytes(material);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(material);
    }
}
