package com.ekyc.api.session.duplicate;

import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionExceptions;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The one-KYC-per-bank rule: one mobile number, one KYC at a given bank.
 *
 * <p><strong>THE RULE, IN THE CUSTOMER'S WORDS.</strong> A customer who has an
 * application at a bank may not start a second one at the SAME bank with the same
 * number. They may start one at a DIFFERENT bank, because the two banks are two
 * different relationships and one person may want both — and the rule is scoped to the
 * bank for exactly that reason.
 *
 * <p><strong>AND THE RULE IS DECIDED WHEN THE NUMBER IS PROVED, NOT BEFORE.</strong> The
 * number is the key, and a number is only a key once the customer has proved they own
 * it. Before that, asking "does this number have an application here?" would be a
 * phone-number enumeration oracle — anybody who knew a customer's number could learn that
 * the customer is a customer of that bank. So the check happens after the code is
 * accepted, which is the same place the resume path proves the number.
 *
 * <p><strong>THE THREE OUTCOMES, AND EACH ONE SAYS SOMETHING DIFFERENT.</strong>
 *
 * <ul>
 *   <li><strong>An UNFINISHED application at this bank.</strong> It is reused. The
 *       customer is taken to the first step they have not completed, their saved answers
 *       are prefilled, and the new empty session is marked SUPERSEDED so no duplicate is
 *       left behind.</li>
 *   <li><strong>An application the bank is HOLDING.</strong> It is not reopened and not
 *       duplicated. The customer is told the application exists and what state it is in,
 *       and they are not started again.</li>
 *   <li><strong>Nothing.</strong> The customer continues as a new KYC.</li>
 * </ul>
 *
 * <p><strong>THE BLOCKING STATUSES ARE CONFIGURATION.</strong> See
 * {@link KycDuplicateProperties}.
 */
@Service
public class DuplicateKycService {

    private static final Logger log = LoggerFactory.getLogger(DuplicateKycService.class);

    /**
     * The code for a customer who already has an application at this bank.
     *
     * <p><strong>IT IS ITS OWN CODE, AND NOT A GENERIC FAILURE.</strong> A customer who
     * has already applied is not doing anything wrong — they simply cannot apply twice
     * at the same bank — and telling them "something went wrong" would send them back
     * through the form to fail again.
     */
    public static final String KYC_ALREADY_COMPLETED = "session.kyc_already_completed";

    /**
     * The status of a journey that is running.
     */
    public static final String STATUS_IN_PROGRESS = "IN_PROGRESS";

    /**
     * The status of a journey the customer walked away from.
     */
    public static final String STATUS_ABANDONED = "ABANDONED";

    /**
     * The status of a journey that failed outright.
     */
    public static final String STATUS_FAILED = "FAILED";

    /**
     * The status of a journey that was replaced by another.
     */
    public static final String STATUS_SUPERSEDED = "SUPERSEDED";

    private final DuplicateKycRepository repository;

    private final KycDuplicateProperties properties;

    public DuplicateKycService(DuplicateKycRepository repository,
            KycDuplicateProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    /**
     * What the platform may do with this number at this bank.
     *
     * @param resumable the existing session to reuse, if there is one
     * @param blocked   the status of the application that blocks a new KYC, if there is one
     */
    public record Decision(Optional<DuplicateKycRepository.ExistingKyc> resumable,
            Optional<String> blocked) {

        /**
         * A decision that lets the customer continue as a new KYC.
         */
        static Decision permitted() {
            return new Decision(Optional.empty(), Optional.empty());
        }

        /**
         * Whether an existing application is reused.
         */
        public boolean hasResumable() {
            return resumable.isPresent();
        }

        /**
         * Whether an application the bank holds blocks a new KYC.
         */
        public boolean isBlocked() {
            return blocked.isPresent();
        }
    }

    /**
     * Decides what this number may do at this bank.
     *
     * <p><strong>MUST run inside the tenant scope.</strong> The read is a scoped read of
     * a table with forced row-level security, and a read outside the scope returns no
     * rows at all — silently, which would look exactly like "this number has nothing
     * here".
     *
     * <p><strong>AND IT IS DECIDED ON THE HASH, NOT ON THE NUMBER.</strong> The caller
     * has the hash — the number itself is never needed again, and never held in memory
     * here. So nothing that could be logged by accident exists in this class.
     *
     * <p><strong>AND THE SESSION MAKING THE REQUEST IS EXCLUDED.</strong> The rule is
     * about a number, and the session asking is asking about ITSELF as much as about
     * anybody else. A session that already holds the binding would otherwise find
     * itself, decide it was its own live journey, and hand itself to itself — which is
     * what happened the first time this was written, and it superseded the customer's
     * real journey in favour of the empty shell they arrived through.
     *
     * @param clientId     the tenant
     * @param nationalHash the national form's hash
     * @param sessionId    the session making the request
     * @param now          the moment of the decision
     * @return the decision
     */
    public Decision decide(UUID clientId, String nationalHash, UUID sessionId, Instant now) {
        if (nationalHash == null || nationalHash.isBlank()) {
            // THE NUMBER HAS NO NATIONAL FORM. It has never had a phone proved, or it
            // was proved before the rule existed. There is nothing to compare.
            return Decision.permitted();
        }

        List<DuplicateKycRepository.ExistingKyc> existing =
                repository.findByNationalHash(clientId, nationalHash);

        // THE REQUESTING SESSION IS NOT AN EXISTING KYC.
        //
        // The customer re-verifying a number they already proved in THIS journey is not
        // a duplicate — it is the same customer in the same journey, and the answer must
        // be "yes, of course it is yours". So the session asking is filtered out.
        existing = existing.stream()
                .filter(candidate -> !candidate.sessionId().equals(sessionId))
                .toList();

        if (existing.isEmpty()) {
            // NOTHING IS BOUND TO THIS NUMBER AT THIS BANK. The customer continues as a
            // new KYC.
            return Decision.permitted();
        }

        // THE BLOCKING APPLICATION IS LOOKED FOR FIRST.
        //
        // <p><strong>WHY IT IS FIRST, AND NOT THE LIVE ONE.</strong> A number that has
        // both an unfinished journey and an application the bank is holding is a customer
        // who cannot be given either: the unfinished one is a journey they have not
        // finished, and the held one is the bank's business. The bank holding an
        // application is the stronger fact — it is the one that ends the customer's
        // ability to apply — so it is found first.
        for (DuplicateKycRepository.ExistingKyc candidate : existing) {
            if (properties.blocks(candidate.status())) {
                log.info("A KYC for this number already exists at this bank and is {} — a new "
                        + "one is not started.", candidate.status());
                return new Decision(Optional.empty(), Optional.of(candidate.status()));
            }
        }

        // THEN THE LIVE JOURNEY.
        //
        // <p><strong>AND THE NEWEST LIVE ONE IS THE ONE THAT IS REUSED.</strong> A number
        // may have several sessions over time; the newest live one is the customer's
        // current journey, and it is the one the customer would be taken to.
        for (DuplicateKycRepository.ExistingKyc candidate : existing) {
            if (!isLive(candidate, now)) {
                continue;
            }

            log.info("An unfinished KYC for this number already exists at this bank — it is "
                    + "reused rather than duplicated.");
            return new Decision(Optional.of(candidate), Optional.empty());
        }

        // EVERY EXISTING APPLICATION IS DEAD — expired, failed or abandoned-and-expired.
        // The customer may start a new one.
        return Decision.permitted();
    }

    /**
     * Binds a number to a session, so the rule can see it next time.
     *
     * <p><strong>THIS IS WRITTEN AFTER THE PROOF, AND NEVER BEFORE.</strong> The binding
     * is the fact "this number is this customer's at this bank", and the platform only
     * knows it after the customer has proved the number is theirs. So this is called from
     * the verification path and from nowhere else.
     *
     * <p><strong>AND IT IS THE WRITE THE UNIQUE CONSTRAINT GUARDS.</strong> The
     * constraint is the database's half of the rule, and this is the statement it guards.
     * A concurrent second binding for the same number at the same bank is refused by the
     * database — which is what makes the rule IMPOSSIBLE to break rather than merely
     * unlikely.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId     the tenant
     * @param nationalHash the national form's hash
     * @param sessionId    the session that owns the number
     * @param now          the moment of the binding
     */
    public void bind(UUID clientId, String nationalHash, UUID sessionId, Instant now) {
        repository.bind(clientId, nationalHash, sessionId, now);
    }

    /**
     * Releases a number's binding, so a shell does not hold it against the journey that
     * is.
     *
     * <p><strong>IT IS GUARDED BY THE OWNER.</strong> Only the session that owns the
     * binding can release it — so a shell that never owned the number cannot take it away
     * from the live journey.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId     the tenant
     * @param nationalHash the national form's hash
     * @param sessionId    the session that owns the binding
     * @param now          the moment of the release
     */
    public void release(UUID clientId, String nationalHash, UUID sessionId, Instant now) {
        repository.release(clientId, nationalHash, sessionId, now);
    }

    /**
     * Hands the customer the live journey instead of the shell they arrived through.
     *
     * <p><strong>THE FRESH TOKEN IS MINTED HERE, BECAUSE THE CUSTOMER HAS PROVED THE
     * NUMBER IS THEIRS.</strong> The proof is the OTP code they just submitted — the
     * platform checked it, and it was right. So the customer is already authenticated for
     * the purpose of "this number is mine", and the journey that number is bound to is
     * theirs to continue.
     *
     * <p><strong>AND THE OLD CREDENTIAL STOPS WORKING.</strong> The live journey carries
     * ONE token, and the fresh one replaces it. So there is never a second live
     * credential for the same journey — which is the same rule the resume path follows.
     *
     * <p><strong>AND THE BINDING FOLLOWS THE CUSTOMER.</strong> The binding names the
     * session that owns the number at this bank. The customer is being handed the live
     * journey, so the binding moves to it — and the shell they arrived through is left
     * owning nothing.
     *
     * <p><strong>AND A JOURNEY THAT CLOSED IN THE MEANTIME IS REFUSED, NOT HANDED OVER.</strong>
     * The statement admits only the live statuses, and a journey that has moved on matches
     * no rows. The customer is then left with the shell, which is the honest outcome:
     * there was nothing to continue.
     *
     * @param clientId     the tenant
     * @param nationalHash the national form's hash
     * @param sessionId    the live journey
     * @param now          the moment of the handover
     * @return the fresh token, or null when the journey could not be handed over
     */
    public String handOver(UUID clientId, String nationalHash, UUID sessionId, Instant now) {
        String token = newSessionToken();

        boolean moved = repository.replaceToken(clientId, sessionId,
                FieldEncryptionService.hash(token), now);

        if (!moved) {
            return null;
        }

        // THE BINDING MOVES TO THE JOURNEY THE CUSTOMER IS BEING HANDED.
        //
        // One row, one owner — so the shell cannot hold the number against the live
        // journey, and the next arrival for this number finds the live journey.
        repository.moveBinding(clientId, nationalHash, sessionId, now);

        log.info("The live journey {} was handed to the customer — a fresh session token "
                + "was issued for it.", sessionId);

        return token;
    }

    /**
     * Generates a fresh session token.
     *
     * <p><strong>THE SAME SHAPE AS EVERY OTHER TOKEN IN THE PLATFORM.</strong> Thirty-two
     * random bytes, URL-safe Base64 without padding. It is a bearer credential, so its
     * security is entirely the entropy of its generation.
     */
    private String newSessionToken() {
        byte[] material = new byte[32];
        new java.security.SecureRandom().nextBytes(material);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(material);
    }

    /**
     * Marks a session superseded, because its number turned out to have a live
     * application elsewhere.
     *
     * <p><strong>IT IS THE NEW, EMPTY SESSION THAT IS MARKED, AND NEVER THE LIVE ONE.</strong>
     * The live one is the customer's journey and carries their progress; the new one is
     * a shell the customer arrived through and is about to leave. Marking the wrong one
     * would throw away the customer's answers.
     *
     * <p><strong>AND THE STATUS IS GUARDED BY THE STATUS IT IS MOVING FROM.</strong> A
     * session that has already moved on — submitted, failed, or superseded by somebody
     * else — is not moved again. The guard is in the statement, so two callers racing
     * here cannot both win.
     *
     * @param clientId  the tenant
     * @param sessionId the session to mark
     * @param now       the moment of the change
     * @return whether the session was marked
     */
    public boolean supersede(UUID clientId, UUID sessionId, Instant now) {
        return repository.supersede(clientId, sessionId, now);
    }

    /**
     * Whether a session can still be picked up.
     *
     * <p><strong>AN ABANDONED SESSION IS STILL PICKED UP.</strong> The customer walked
     * away, and the platform promises they can come back. A FAILED one is not: a step
     * definitively failed, and the customer must start again.
     *
     * <p><strong>AND AN EXPIRED SESSION IS NOT.</strong> The window has closed.
     */
    private static boolean isLive(DuplicateKycRepository.ExistingKyc candidate,
            Instant now) {

        if (STATUS_FAILED.equals(candidate.status())) {
            return false;
        }

        if (!STATUS_IN_PROGRESS.equals(candidate.status())
                && !STATUS_ABANDONED.equals(candidate.status())) {
            return false;
        }

        if (candidate.expiresAt() == null) {
            return true;
        }

        return candidate.expiresAt().isAfter(now);
    }

    /**
     * The refusal for a customer who already has an application at this bank.
     *
     * <p><strong>THE STATUS IS IN THE MESSAGE AND IN THE DETAILS.</strong> The customer
     * asked "what happens to my application?", and "it exists" is half an answer. The
     * status is the other half — but it is the bank's own vocabulary, so the client
     * chooses whether to show it.
     *
     * @param status the application's status
     * @return the refusal
     */
    public static SessionExceptions.Unprocessable alreadyCompleted(String status) {
        return new SessionExceptions.Unprocessable(KYC_ALREADY_COMPLETED,
                "A KYC has already been completed for this mobile number in this bank. "
                        + "Its status is " + status + ".",
                java.util.Map.of("status", String.valueOf(status)));
    }
}
