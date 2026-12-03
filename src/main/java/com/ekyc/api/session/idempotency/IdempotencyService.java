package com.ekyc.api.session.idempotency;

import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionProperties;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.idempotency.IdempotencyRepository.IdempotencyRecord;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * The idempotency rule for session creation.
 *
 * <p><strong>THE PROBLEM IS A TIMED-OUT REQUEST.</strong> A bank calls
 * {@code POST /api/v1/kyc-sessions}. The response does not arrive — the network dropped, or
 * the bank's timeout fired, or the load balancer ate it. The bank does not know whether the
 * platform created the session. So it retries. And a retry that creates a SECOND session
 * gives the customer two handoff codes and no way to tell which journey is theirs.
 *
 * <p><strong>THE RULE IS: A REPEATED KEY RETURNS THE ORIGINAL SESSION, UNCHANGED.</strong>
 * The same sessionId, the same handoff code, the same response. Not a new session, and not
 * a reset of the original's progress.
 *
 * <p><strong>THE KEY IS SCOPED TO (TENANT, KEY).</strong> Two tenants may both use the key
 * "abc-123" — those are two different requests, and the database's uniqueness constraint
 * says so.
 *
 * <p><strong>THE ATOMICITY IS THE DATABASE'S, AND THE SHAPE OF IT IS THE WHOLE
 * DESIGN.</strong>
 *
 * <p><strong>THE KEY IS CLAIMED FIRST, AND THE SESSION IS CREATED SECOND.</strong> The
 * claim is an INSERT into {@code session.idempotency_keys}, and the unique constraint on
 * {@code (client_id, idempotency_key)} is the mutex. Only the winner of that insert ever
 * reaches the session insert; the losers are refused by the constraint and replay the
 * winner's response.
 *
 * <p><strong>THE ORDER IS NOT A TASTE DECISION, AND IT WAS FOUND BY RUNNING.</strong> The
 * first version created the SESSION first and the record second. Every test passed —
 * including the concurrency test that is supposed to prove five simultaneous requests
 * with one key produce one session. But the test passed for the WRONG REASON: all five
 * requests carried the same customer reference, so the session inserts collided with V1's
 * partial unique index {@code idx_kyc_sessions_active_customer} ("one active session per
 * (tenant, customerReference)"). The idempotency constraint was never even reached.
 *
 * <p>The proof was to DELETE the idempotency constraint and re-run: the test still passed.
 * A test that passes with the mechanism it claims to prove deleted is not testing that
 * mechanism. So the order was inverted — the claim goes first, and the idempotency
 * constraint becomes the FIRST thing a racing request meets.
 *
 * <p><strong>AND THE MANDATED TEST ALONE STILL CANNOT PROVE IT.</strong> The five
 * retries share a customer reference, so they also collide with V1's partial unique index
 * {@code idx_kyc_sessions_active_customer}. Deleting the idempotency constraint does not
 * make the mandated test fail: the customer index refuses the four losers instead, this
 * service catches that violation and replays the winner's record, and the outcome is the
 * same. So the test suite carries a second concurrency test that removes the confound —
 * five simultaneous requests with the same key and five DIFFERENT customer references,
 * which nothing but the idempotency constraint can collapse into one session.
 *
 * <p><strong>THE RECORD IS WRITTEN TWICE, IN ONE TRANSACTION.</strong> The claim is
 * written with a NULL session id, because the session does not exist yet — the claim is
 * what decides that this request gets to create it. The winner then UPDATEs the same row
 * with the session id, the encrypted handoff code, the captured base URL, and the
 * session's expiry. Both writes commit together, so no other transaction ever sees the
 * intermediate state, and a failed session insert rolls the claim back with it.
 *
 * <p><strong>THE LOSER BLOCKS RATHER THAN RACES.</strong> A racing request's claim hits
 * the unique constraint and Postgres makes it WAIT on the winner's row lock until the
 * winner commits. Only then does the violation fire — which is exactly why the loser can
 * read the winner's response. The violation is not an error to propagate; it is the signal
 * that this request LOST.
 *
 * <p><strong>AND EVERYTHING HAPPENS INSIDE THE TENANT SCOPE, ON ONE CONNECTION.</strong> A
 * second scope would open a second transaction on a second connection, and the tenant
 * setting would not be in place for the statement's transaction — the forced RLS policy
 * would make the row invisible and the write would match ZERO ROWS, silently. That is the
 * D73-class defect, and it fails silently for exactly the same reason.
 *
 * <p><strong>AND THE FINGERPRINT IS COMPARED, SO A KEY REUSED FOR A DIFFERENT REQUEST IS
 * A 409.</strong> The fingerprint is a hash of the request's meaningful fields. A repeat
 * with a different body is a client error, and returning the original session to it would
 * be worse than failing — the bank would think its second request had created a journey
 * for a customer who was never asked anything.
 */
@Service
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    /**
     * The header the key arrives in.
     *
     * <p><strong>THE HEADER NAME IS A CONTRACT, AND IT IS THE ONE THE SPEC NAMES.</strong>
     * {@code Idempotency-Key} is what MASTER.md §8 and HLD.md both use, and the bank's
     * integration is written against it.
     */
    public static final String HEADER = "Idempotency-Key";

    private final IdempotencyRepository repository;

    private final SessionTenantScope tenantScope;

    private final FieldEncryptionService encryption;

    private final IdempotencyProperties properties;

    /**
     * The session module's configuration, for the hosted flow's base URL.
     *
     * <p><strong>IT IS A CONSTRUCTOR ARGUMENT, NOT A SETTER.</strong> A setter-injected
     * dependency that nothing calls is null at runtime, and the failure lands on the first
     * customer whose response has to be replayed.
     */
    private final SessionProperties sessionProperties;

    /**
     * The session-creation operation this service guards.
     *
     * <p><strong>IT IS A FUNCTION, NOT A BEAN, AND THAT IS THE POINT.</strong> The
     * idempotency rule wraps the creation, and the creation is a multi-statement write
     * that must share ONE transaction with the idempotency record. Wrapping it as a
     * function lets both run inside the same scope; wrapping it as a separate bean's
     * method would open its own scope — a second transaction, a second connection, and a
     * tenant setting that was not in place for the write.
     */
    private final SessionCreator creator;

    public IdempotencyService(
            IdempotencyRepository repository,
            SessionTenantScope tenantScope,
            FieldEncryptionService encryption,
            IdempotencyProperties properties,
            SessionProperties sessionProperties,
            SessionCreator creator) {
        this.repository = repository;
        this.tenantScope = tenantScope;
        this.encryption = encryption;
        this.properties = properties;
        this.sessionProperties = sessionProperties;
        this.creator = creator;
    }

    /**
     * Creates a session, idempotently.
     *
     * @param clientId the tenant
     * @param key      the caller's Idempotency-Key, or null if the caller sent none
     * @param request  the creation request
     * @return the created session, or the original one if this key was already used
     */
    public CreatedSession create(UUID clientId, String key, SessionRequests.CreateSession request) {

        if (key == null) {
            // NO KEY, NO IDEMPOTENCY. The header is optional, and a request without one
            // behaves exactly as it did before this rule existed.
            //
            // AND THE SCOPE IS OPENED HERE, BECAUSE THERE IS NO IDEMPOTENCY RECORD TO
            // SHARE A TRANSACTION WITH.
            //
            // The keyed path below opens a scope that spans the claim, the session AND the
            // completion, so that the three are one unit of work. The unkeyed path has only
            // the session, so it opens a scope for the session alone.
            //
            // This was a real defect, found by RUNNING the test: the unkeyed path called
            // the creator with NO scope open at all, so the session's INSERT ran on a
            // connection whose tenant setting was never applied — and the forced RLS
            // policy refused it with "new row violates row-level security policy for
            // table kyc_sessions". The D73-class defect, in a third costume.
            return CreatedSession.fresh(tenantScope.inScope(clientId,
                    () -> creator.create(clientId, request)));
        }

        String normalisedKey = normaliseKey(key);
        String fingerprint = fingerprint(request);
        Instant now = Instant.now();

        // STEP 1 — IS THIS KEY ALREADY IN USE?
        //
        // The lookup is tenant-scoped, so it runs inside the scope. It is a READ and it
        // cannot be a SELECT-then-INSERT race on its own — the race is closed by step 2's
        // claim insert, and this read is only the fast path.
        //
        // THE LOOKUP IGNORES EXPIRED RECORDS. An expired record is not a live claim on
        // the key: the TTL has passed, so the key is free to be used again, and the next
        // request with it is a NEW request rather than a replay.
        //
        // But the row is still there, and it still occupies the unique constraint. So the
        // expiry is a two-part rule: the READ ignores an expired record, and the WRITE
        // REPLACES it. Step 2 does the replacing.
        Optional<IdempotencyRecord> existing = tenantScope.inScope(clientId,
                () -> repository.find(clientId, normalisedKey, now));

        if (existing.isPresent()) {
            return replay(clientId, existing.get(), fingerprint);
        }

        // STEP 2 — CLAIM THE KEY, CREATE THE SESSION, COMPLETE THE RECORD. ONE
        // TRANSACTION.
        //
        // THE CLAIM COMES FIRST. Its insert is where the race is decided: the unique
        // constraint refuses the second claim, and only the winner goes on to create a
        // session. If the session were created first, the wrong constraint — the
        // customer-reference index — would be deciding the race.
        //
        // A concurrent request with the same key either loses here (a unique violation) or
        // loses in step 1 (it finds the winner's record). Both paths end at the same
        // place: the original response.
        try {
            return tenantScope.inScope(clientId, () -> {
                Instant expiresAt = now.plus(properties.getTtl());

                // THE CLAIM. The response columns are NULL because the session has not
                // been created yet — the claim is what decides that this request is the
                // one that gets to create it.
                repository.claim(clientId, normalisedKey, fingerprint, expiresAt);

                SessionResponses.CreatedSession created = creator.create(clientId, request);

                // THE COMPLETION. The same row, updated with the response. The WHERE
                // clause requires the record to still be incomplete, so a second
                // completion cannot overwrite the first.
                repository.complete(clientId,
                        normalisedKey,
                        created.sessionId(),
                        encryption.encrypt(created.handoffCode()),
                        baseUrl(),
                        created.handoffUrl(),
                        created.expiresAt());

                return CreatedSession.fresh(created);
            });
        } catch (DuplicateKeyException violation) {
            // THIS REQUEST LOST THE RACE. A concurrent request with the same key committed
            // first, and this request's claim hit the unique constraint.
            //
            // THE LOSER READS THE WINNER'S STORED RESPONSE AND RETURNS IT. That is the
            // task's "handle the violation by reading the stored response", and it is why
            // the claim and the completion share the winner's transaction: by the time the
            // violation fires, the winner has committed and the response is there.
            log.info("A concurrent request with the same Idempotency-Key won the race — the "
                    + "original response will be replayed for tenant {}.", clientId);

            // THE LOOKUP IGNORES THE TTL HERE, because the row that is blocking the
            // constraint may be an EXPIRED one — and an expired row is not a winner, it is
            // a stale record that has to be reclaimed.
            Optional<IdempotencyRecord> occupant = tenantScope.inScope(clientId,
                    () -> repository.findAny(clientId, normalisedKey));

            if (occupant.isEmpty()) {
                // The row is gone. That can only be its TTL expiring in the microseconds
                // between the violation and this read — vanishingly unlikely, and not
                // something to paper over. A 409 is the honest answer: this key has been
                // used, and the original response is no longer available.
                log.warn("The Idempotency-Key for tenant {} was taken by a concurrent request, "
                        + "but its record could not be read back.", clientId);
                throw new IdempotencyExceptions.KeyReused(normalisedKey);
            }

            IdempotencyRecord record = occupant.get();

            if (record.expiresAt().isAfter(now)) {
                // THE OCCUPANT IS LIVE. It is a concurrent request's record, and its
                // response is the answer to this request too.
                return replay(clientId, record, fingerprint);
            }

            // THE OCCUPANT IS EXPIRED. The key is free — the TTL has passed — but the
            // row still holds the unique constraint, so this request's claim was refused.
            //
            // SO THE KEY IS RECLAIMED: the expired row is deleted and this request's
            // claim, session and completion take its place. The delete and the claim
            // share one transaction, and the delete's WHERE clause requires the row to
            // still be expired — so a request that raced a concurrent reclaimer cannot
            // delete a LIVE record out from under it.
            log.info("The Idempotency-Key for tenant {} had expired — the key is being "
                    + "reclaimed for a new request.", clientId);

            return reclaim(clientId, normalisedKey, fingerprint, request, now);
        }
    }

    /**
     * Reclaims an expired key: deletes the expired record and claims the key again, with a
     * new session and a new completed record, all in one transaction.
     *
     * <p><strong>THE DELETE AND THE CLAIM SHARE ONE TRANSACTION.</strong> If they did
     * not, a failure between them would leave the key with NO record — and the next
     * request would find nothing, claim the key, and hit the same violation again.
     *
     * <p><strong>AND THE DELETE IS CONDITIONAL ON THE RECORD STILL BEING EXPIRED.</strong>
     * Between the violation and this delete, a concurrent request may have reclaimed the
     * key itself. The delete's WHERE clause requires {@code expires_at <= now}, so it
     * matches no row in that case — and this request falls back to replaying whatever is
     * there.
     *
     * @param clientId    the tenant
     * @param key         the caller's key
     * @param fingerprint the hash of this request's meaningful fields
     * @param request     the creation request
     * @param now         the moment of the reclaim
     * @return the new session
     */
    private CreatedSession reclaim(UUID clientId, String key, String fingerprint,
            SessionRequests.CreateSession request, Instant now) {

        try {
            return tenantScope.inScope(clientId, () -> {
                boolean removed = repository.deleteExpired(clientId, key, now);

                if (!removed) {
                    // A CONCURRENT RECLAIMER GOT THERE FIRST. The record is live now, and
                    // this request's session — which was created and rolled back with
                    // this transaction — is discarded.
                    //
                    // Returning the live record's response is the correct outcome: the
                    // key names ONE request's response, whoever ended up claiming it.
                    Optional<IdempotencyRecord> current = repository.findAny(clientId, key);

                    if (current.isEmpty()) {
                        throw new IdempotencyExceptions.KeyReused(key);
                    }

                    return replay(clientId, current.get(), fingerprint);
                }

                repository.claim(clientId, key, fingerprint, now.plus(properties.getTtl()));

                SessionResponses.CreatedSession created = creator.create(clientId, request);

                repository.complete(clientId,
                        key,
                        created.sessionId(),
                        encryption.encrypt(created.handoffCode()),
                        baseUrl(),
                        created.handoffUrl(),
                        created.expiresAt());

                return CreatedSession.fresh(created);
            });
        } catch (DuplicateKeyException violation) {
            // A CONCURRENT RECLAIMER COMMITTED ITS REPLACEMENT BETWEEN THIS REQUEST'S
            // DELETE AND ITS CLAIM. The same two-transaction problem, one level deeper.
            // The live record is the answer.
            log.info("A concurrent request reclaimed the expired Idempotency-Key for tenant "
                    + "{} — the original response will be replayed.", clientId);

            Optional<IdempotencyRecord> current = tenantScope.inScope(clientId,
                    () -> repository.find(clientId, key, Instant.now()));

            if (current.isEmpty()) {
                throw new IdempotencyExceptions.KeyReused(key);
            }

            return replay(clientId, current.get(), fingerprint);
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Replays a stored response.
     *
     * <p><strong>THE FINGERPRINT IS COMPARED FIRST, AND A MISMATCH IS A 409.</strong> A
     * repeat with the same body is a retry and gets the original response; a repeat with a
     * different body is a client error and gets a refusal. Returning the original for a
     * different request would tell the bank that its second request succeeded when it
     * created nothing.
     *
     * @param clientId   the tenant
     * @param record     the stored record
     * @param fingerprint the hash of this request's meaningful fields
     * @return the original response
     */
    private CreatedSession replay(UUID clientId, IdempotencyRecord record, String fingerprint) {
        if (!record.fingerprint().equals(fingerprint)) {
            log.info("The Idempotency-Key for tenant {} was reused for a different request — "
                    + "refused with a conflict.", clientId);
            throw new IdempotencyExceptions.KeyReused(record.key());
        }

        String handoffCode = encryption.decrypt(record.codeCiphertext());

        log.info("A repeated Idempotency-Key for tenant {} was replayed — session {} was "
                + "returned unchanged, and no second session was created.",
                clientId, record.sessionId());

        return new CreatedSession(
                new SessionResponses.CreatedSession(
                        record.sessionId(),
                        replayUrl(record, handoffCode),
                        handoffCode,
                        record.sessionExpiresAt()),
                true);
    }

    /**
     * The URL a replay hands back.
     *
     * <p><strong>THE STORED URL IS USED VERBATIM, AND IT IS NOT REBUILT.</strong> A replay
     * must return the response the bank was given the FIRST time. Rebuilding the URL from
     * the base URL and the session id was correct while every response was a handoff
     * response — but task 8.6's uniqueness refusal answers with the existing session's
     * RESUME PATH, which is a different route and a different parameter. Rebuilding that
     * one from the handoff shape would produce a URL naming the flow route and carrying a
     * resume token in the handoff code's place — a link that does not work, and a failure
     * that looks like a broken hosted flow rather than a wrong replay.
     *
     * <p><strong>AND THE FALLBACK IS THE OLD RECONSTRUCTION, FOR RECORDS WRITTEN BEFORE
     * V17.</strong> A record written before the column existed has no stored URL, and its
     * response was a handoff response — so the old reconstruction is exactly right for it.
     *
     * @param record      the stored record
     * @param handoffCode the code, in the clear
     * @return the URL to hand back
     */
    private String replayUrl(IdempotencyRecord record, String handoffCode) {
        if (record.responseUrl() != null && !record.responseUrl().isBlank()) {
            return record.responseUrl();
        }

        return handoffUrl(record.sessionId(), handoffCode, record.handoffBaseUrl());
    }

    /**
     * Normalises the key.
     *
     * <p><strong>THE KEY IS TRIMMED, AND THE TRIMMED KEY IS THE KEY.</strong> A bank that
     * sends the key with a trailing space — through a shell, a YAML file, a spreadsheet —
     * means the same request, and a whitespace-sensitive comparison would refuse a
     * legitimate retry. Trimming at the boundary means everything downstream — the
     * fingerprint of nothing, the unique constraint, the stored value — agrees on one
     * spelling.
     *
     * <p><strong>AN EMPTY KEY IS REFUSED, NOT TREATED AS ABSENT.</strong> A caller that
     * sends {@code Idempotency-Key:} with no value has said something — it has asked for
     * idempotency and given nothing to be idempotent with. Treating that as "no key" would
     * silently create a second session, which is the exact failure the header exists to
     * prevent.
     */
    private String normaliseKey(String key) {
        String trimmed = key.trim();

        if (trimmed.isEmpty()) {
            throw new IdempotencyExceptions.InvalidKey(
                    "The Idempotency-Key header was present but empty. Send a key, or leave the "
                            + "header out entirely.",
                    Map.of("header", HEADER));
        }

        if (trimmed.length() > properties.getMaxKeyLength()) {
            throw new IdempotencyExceptions.InvalidKey(
                    "The Idempotency-Key is longer than this platform accepts ("
                            + properties.getMaxKeyLength() + " characters maximum).",
                    Map.of("header", HEADER,
                            "maxLength", properties.getMaxKeyLength(),
                            "actualLength", trimmed.length()));
        }

        return trimmed;
    }

    /**
     * The hash of the request's meaningful fields.
     *
     * <p><strong>THE EMAIL IS NORMALISED BEFORE IT IS HASHED.</strong> Two requests that
     * differ only in the case of the email address, or in surrounding whitespace, are the
     * same request — the platform normalises the email before storing it anyway, so a
     * fingerprint over the raw form would refuse a legitimate retry.
     *
     * <p><strong>THE HASH IS OVER THE FIELDS THAT MATTER, NOT OVER THE RAW BODY.</strong> A
     * body-level hash would be sensitive to key order and whitespace in JSON, both of
     * which are meaningless. The fields are joined with a separator that cannot appear in
     * them, so two different field sets cannot produce the same string.
     */
    String fingerprint(SessionRequests.CreateSession request) {
        String email = request.customerEmail() == null
                ? ""
                : request.customerEmail().trim().toLowerCase(java.util.Locale.ROOT);

        return FieldEncryptionService.hash(
                request.customerReference() + " " + email);
    }

    /**
     * The hosted flow's base URL, without a trailing slash.
     */
    private String baseUrl() {
        String base = sessionProperties.getWebBaseUrl();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }

    /**
     * Builds the handoff URL from a base URL captured when the session was created.
     *
     * <p><strong>THE REPLAY USES THE CAPTURED BASE URL, NOT THE CURRENT ONE.</strong> A
     * replay must return the response the bank was given the FIRST time. If the
     * deployment's base URL changed between the two calls, rebuilding the URL from the
     * current setting would return a different response — and a different handoff URL
     * would point somewhere the original customer was never told about.
     */
    private String handoffUrl(UUID sessionId, String handoffCode, String baseUrl) {
        return baseUrl + "/flow/" + sessionId + "?code=" + handoffCode;
    }

    /**
     * The creation operation the idempotency rule wraps.
     *
     * <p><strong>IT IS AN INTERFACE SO THAT THE SESSION MODULE AND THE IDEMPOTENCY MODULE
     * DO NOT DEPEND ON EACH OTHER.</strong> The idempotency module needs to create a
     * session; the session module must not know that idempotency exists, or the dependency
     * would run in both directions and neither could be read on its own.
     */
    @FunctionalInterface
    public interface SessionCreator {

        /**
         * Creates a session.
         *
         * <p><strong>MUST be called INSIDE the tenant scope, and must NOT open one of its
         * own.</strong> A nested scope opens a second transaction on a second connection,
         * and the tenant setting is not in place for it.
         *
         * @param clientId the tenant
         * @param request  the creation request
         * @return the created session
         */
        SessionResponses.CreatedSession create(UUID clientId,
                SessionRequests.CreateSession request);
    }

    /**
     * The result of an idempotent creation.
     *
     * <p><strong>THE {@code replayed} FLAG IS NOT PART OF THE HTTP RESPONSE.</strong> It is
     * here for the log and for the test, which asserts that the second call did not
     * create a session. Putting it in the response body would tell the bank something
     * about the platform's internals that it has no use for.
     *
     * @param session   the session
     * @param replayed  whether this response came from a stored record rather than a fresh
     *                  creation
     */
    public record CreatedSession(
            SessionResponses.CreatedSession session,
            boolean replayed) {

        static CreatedSession fresh(SessionResponses.CreatedSession session) {
            return new CreatedSession(session, false);
        }
    }
}
