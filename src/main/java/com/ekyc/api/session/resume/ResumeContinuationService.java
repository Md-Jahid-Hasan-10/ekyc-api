package com.ekyc.api.session.resume;

import com.ekyc.api.record.RecordTenantScope;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.otp.ContactNormaliser;
import com.ekyc.api.session.step.StepEngine;
import com.ekyc.contracts.domain.StepType;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Picking a journey back up where the customer left it.
 *
 * <p><strong>THE PROBLEM THIS SOLVES, IN THE CUSTOMER'S WORDS.</strong> A customer who
 * abandons their journey half-way through — who closes the tab, whose battery dies, who
 * walks away from the counter — comes back later and finds that the platform has no way
 * to hand them their own progress back. They are asked to start again. Every answer they
 * have already given is gone, and the phone number they proved they own — the one thing
 * that says "this is the same person" — is not enough for the platform to find the
 * journey it belongs to.
 *
 * <p><strong>THE PHONE NUMBER IS THE KEY, AND IT IS A KEY THE CUSTOMER MUST PROVE.</strong>
 * The phone number alone is not a credential: anyone can type anyone else's number. So
 * the flow is two requests — "send me a code" and "here is the code" — and the code is
 * what proves the number is theirs. The number is then the key to the journey.
 *
 * <p><strong>AND THE KEY IS SCOPED TO THE TENANT.</strong> Two banks may have customers
 * with the same phone number, and the platform must not let one bank's customer pick up
 * another bank's journey. The tenant is not known when the number is typed — the number
 * resolves to the session, and the session carries the tenant — so the lookup is a
 * SECURITY DEFINER function that returns the session's tenant alongside its id, and
 * everything after that is scoped.
 *
 * <p><strong>THE FOUR OUTCOMES, AND EACH ONE SAYS SOMETHING DIFFERENT.</strong>
 *
 * <ul>
 *   <li><strong>An unfinished journey.</strong> It is picked up. A FRESH session token is
 *       issued and the old one stops working, the completed steps are returned, the saved
 *       answers are returned, and the next step is named — so the customer continues
 *       rather than starting again.</li>
 *   <li><strong>A journey that has already been SUBMITTED.</strong> It is not picked up.
 *       The application is with the bank, the bank's decision is the bank's, and reopening
 *       it would put the customer back in a journey that is not running. The customer is
 *       told the status.</li>
 *   <li><strong>An EXPIRED journey.</strong> The window has closed. The customer is told
 *       so, and told to start a new one.</li>
 *   <li><strong>Nothing at all.</strong> The number is not bound to any journey of this
 *       tenant. The customer is told to start a new one.</li>
 * </ul>
 *
 * <p><strong>THE PROGRESS IS READ FROM THE DATABASE, NOT FROM THE CLIENT.</strong> The
 * client asks the server what it has already done, and the server answers from
 * {@code session.session_steps} and {@code session.step_results}. A client that kept its
 * own copy of the progress would be a second source of truth about a fact the server
 * owns, and after a cancel the client's copy is exactly what was lost.
 */
@Service
public class ResumeContinuationService {

    private static final Logger log = LoggerFactory.getLogger(ResumeContinuationService.class);

    /**
     * The code for a journey that has already been submitted and cannot be reopened.
     *
     * <p><strong>IT IS ITS OWN CODE, AND NOT A GENERIC FAILURE.</strong> "That code is not
     * correct" is the answer to a customer who guessed wrong. This is the answer to a
     * customer whose application is with the bank — and telling them their code was
     * wrong would send them round the loop of guessing codes for a journey that is not
     * running. They need to know the application is already with the bank.
     */
    public static final String RESUME_ALREADY_SUBMITTED = "session.resume_already_submitted";

    /**
     * The code for a journey whose window has closed.
     */
    public static final String RESUME_EXPIRED = "session.resume_expired";

    /**
     * The code for a journey that has failed and cannot be picked up.
     */
    public static final String RESUME_NOT_RESUMABLE = "session.resume_not_resumable";

    /**
     * The session's status when its journey is running.
     */
    private static final String STATUS_IN_PROGRESS = "IN_PROGRESS";

    /**
     * The session's status when the customer walked away.
     *
     * <p><strong>AN ABANDONED SESSION IS STILL PICKED UP, AND THAT IS THE POINT.</strong>
     * PRD §5.5: "The customer may abandon at any point. They can return later and
     * resume." This service exists <em>precisely</em> for the customer who walked away.
     */
    private static final String STATUS_ABANDONED = "ABANDONED";

    /**
     * The status of a session whose application the bank is holding.
     */
    private static final String STATUS_PENDING_MAKER = "PENDING_MAKER";

    /**
     * The status of a session whose application the bank has decided.
     */
    private static final String STATUS_PENDING_CHECKER = "PENDING_CHECKER";

    /**
     * The status of a session whose application was approved.
     */
    private static final String STATUS_ACCEPTED = "ACCEPTED";

    /**
     * The status of a session whose application was refused.
     */
    private static final String STATUS_REJECTED = "REJECTED";

    /**
     * The status of a session that failed outright.
     */
    private static final String STATUS_FAILED = "FAILED";

    private final ResumeRepository repository;

    private final StepEngine stepEngine;

    private final SessionTenantScope tenantScope;

    /**
     * The reader of the application's current status, across the schema boundary.
     */
    private final ApplicationStatusRepository applicationStatusRepository;

    /**
     * The tenant scope for the record pool.
     *
     * <p><strong>IT IS A SEPARATE SCOPE, AND THAT IS THE POINT.</strong> The tenant setting is
     * transaction-scoped, and this scope's transaction is bound to the record pool — so a read
     * of the merged view inside the session's own scope would carry no tenant, and row-level
     * security would return zero rows without an error.
     */
    private final RecordTenantScope recordTenantScope;

    /**
     * The banks' display names, for the customer who may choose between two of them.
     *
     * <p><strong>THE NAMES COME FROM THE OTHER SIDE OF THE SCHEMA BOUNDARY, THROUGH A
     * ONE-FUNCTION-WIDE DOOR.</strong> See {@link ResumeClientNamesRepository}.
     */
    private final ResumeClientNamesRepository clientNamesRepository;

    public ResumeContinuationService(ResumeRepository repository, StepEngine stepEngine,
            SessionTenantScope tenantScope,
            ApplicationStatusRepository applicationStatusRepository,
            RecordTenantScope recordTenantScope,
            ResumeClientNamesRepository clientNamesRepository) {
        this.repository = repository;
        this.stepEngine = stepEngine;
        this.tenantScope = tenantScope;
        this.applicationStatusRepository = applicationStatusRepository;
        this.recordTenantScope = recordTenantScope;
        this.clientNamesRepository = clientNamesRepository;
    }

    /**
     * Finds the journey a verified phone number belongs to, and says what can be done
     * with it.
     *
     * <p><strong>THIS IS CALLED AFTER THE CUSTOMER HAS PROVED THE NUMBER IS THEIRS.</strong>
     * The caller has verified a code sent to that number; this method is the part that
     * acts on the fact. So it may look up the number across every status — which the
     * enumeration-guarded path may not, because there the caller has proved nothing.
     *
     * @param phone the number, as the customer typed it
     * @return the journey, and what the customer may do with it
     */
    public Continuation findByPhone(String phone) {
        return findByPhone(phone, null);
    }

    /**
     * Finds the journey a verified phone number belongs to, and says what can be done
     * with it.
     *
     * <p><strong>AND THE CUSTOMER MAY HAVE SAID WHICH BANK.</strong> A phone number can be
     * bound to an unfinished application in more than one bank — the same person may be
     * opening an account at two of them. When that is the case, the platform does not pick
     * for the customer: it offers the choice, and the customer chooses. So this method takes
     * the bank the customer chose, and when there is no choice to make the chosen bank is
     * {@code null} and the newest live journey wins.
     *
     * <p><strong>AND A CHOSEN BANK THAT THE NUMBER HAS NOTHING IN IS REFUSED, NOT HONOURED.</strong>
     * The chosen tenant is not a tenant the caller may reach into — it narrows a search over
     * the journeys THIS number is bound to, and it cannot make the search reach a journey it
     * would not otherwise have reached. So naming a bank the number has nothing in finds
     * nothing, and the customer is told the same thing they would be told if they had named
     * no bank at all.
     *
     * @param phone     the number, as the customer typed it
     * @param chosenClientId the bank the customer chose, or null when there was no choice
     * @return the journey, and what the customer may do with it
     */
    public Continuation findByPhone(String phone, UUID chosenClientId) {
        String normalised = normalisePhone(phone);
        String phoneHash = FieldEncryptionService.hash(normalised);

        List<ResumeRepository.PhoneSession> candidates =
                repository.findSessionsByPhoneHashAllStatuses(phoneHash);

        if (candidates.isEmpty()) {
            // NOTHING IS BOUND TO THIS NUMBER. The customer starts a new journey.
            //
            // The message says exactly that and nothing more. It does not say "we have no
            // record of that number" — which would confirm the number is unknown, and
            // this method is called AFTER the customer proved the number is theirs, so
            // there is no oracle left to protect, but there IS another customer whose
            // number it might have been.
            log.info("A continuation was asked for and no journey is bound to the number.");
            return Continuation.none();
        }

        // THE CANDIDATES ARE ORDERED NEWEST FIRST, AND THE FIRST ONE THAT CAN BE PICKED
        // UP WINS.
        //
        // A phone can be bound to more than one session over time — a customer who
        // finished a journey and started another. The newest is the live one, and the
        // older ones are history. So the loop takes the FIRST resumable candidate and
        // stops; it does not take the last, because the last is the oldest and the
        // oldest is not what the customer came back for.
        //
        // AND THE CHOSEN BANK NARROWS THE LOOP, IT DOES NOT WIDEN IT. A candidate in
        // another bank is skipped rather than picked, so the customer's choice is honoured
        // without the choice ever reaching a journey it could not have reached anyway.
        for (ResumeRepository.PhoneSession candidate : candidates) {
            if (chosenClientId != null && !chosenClientId.equals(candidate.clientId())) {
                continue;
            }

            Optional<Continuation> outcome = examine(candidate);

            if (outcome.isPresent()) {
                return outcome.get();
            }
        }

        // EVERY CANDIDATE EXISTS BUT NONE OF THEM CAN BE PICKED UP. The most likely
        // reason is that the journey has already been submitted, and the customer needs
        // to be told THAT rather than told "not correct".
        //
        // So the DECIDED candidates are reported, and the message names the status.
        for (ResumeRepository.PhoneSession candidate : candidates) {
            if (chosenClientId != null && !chosenClientId.equals(candidate.clientId())) {
                continue;
            }

            if (!isDecided(candidate.status())) {
                continue;
            }

            // THE APPLICATION'S CURRENT STATUS, NOT THE SESSION'S FROZEN ONE.
            //
            // The session row's status was set to PENDING_MAKER at the moment of
            // submission and NOTHING has written it since, so it cannot tell the
            // customer whether their application was accepted or rejected. The
            // application's status can, and it lives on the other side of the schema
            // boundary — so it is read through the one sanctioned cross-schema reader.
            String currentStatus = currentStatusFor(candidate);

            log.info("A continuation was refused — session {} is {}.",
                    candidate.sessionId(), currentStatus);
            return Continuation.alreadySubmitted(currentStatus);
        }

        // The candidates exist but are all expired or failed. The customer is told the
        // window has closed, because that is the more common of the two and the more
        // actionable.
        for (ResumeRepository.PhoneSession candidate : candidates) {
            if (chosenClientId != null && !chosenClientId.equals(candidate.clientId())) {
                continue;
            }

            if (isExpired(candidate, Instant.now())) {
                log.info("A continuation was refused — session {} has expired.",
                        candidate.sessionId());
                return Continuation.expired();
            }
        }

        log.info("A continuation was refused — the bound journey is not in a resumable "
                + "state.");
        return Continuation.notResumable();
    }

    /**
     * The banks where this number has an application that could be picked up.
     *
     * <p><strong>ONLY THE BANKS WHERE THE NUMBER HAS AN UNFINISHED APPLICATION ARE NAMED.</strong>
     * A bank the number has nothing in is not named, not shown, and not counted — so the
     * customer is never offered a choice between banks that are not theirs. That is
     * structural: the list is built from the journeys the number resolves to, so a bank that
     * appears in it is a bank the number is already at.
     *
     * <p><strong>AND IT IS CALLED AFTER THE CUSTOMER HAS PROVED THE NUMBER IS THEIRS.</strong>
     * The caller has verified a code sent to that number. Before that proof, this method
     * would be an oracle — it would say which banks a number is known to — so it is not
     * reachable before it.
     *
     * <p><strong>ONE ENTRY PER BANK, NOT ONE PER JOURNEY.</strong> A number may be bound to
     * several journeys in one bank over time; the customer chooses a BANK, so the bank
     * appears once. The newest live journey in it is the one that will be continued.
     *
     * @param phone the number, as the customer typed it
     * @return the banks, each with its id and its display name
     */
    public List<BankChoice> choicesFor(String phone) {
        String normalised = normalisePhone(phone);
        String phoneHash = FieldEncryptionService.hash(normalised);

        List<ResumeRepository.PhoneSession> candidates =
                repository.findSessionsByPhoneHashAllStatuses(phoneHash);

        if (candidates.isEmpty()) {
            return List.of();
        }

        // THE NEWEST LIVE JOURNEY PER BANK.
        //
        // The candidates arrive newest first, so the first live one for a bank is that
        // bank's current journey, and the older ones are its history. A bank with no live
        // journey is not a choice — there is nothing to pick up there — so it is skipped
        // rather than offered and then refused.
        java.util.Map<UUID, ResumeRepository.PhoneSession> livePerBank =
                new java.util.LinkedHashMap<>();

        for (ResumeRepository.PhoneSession candidate : candidates) {
            if (!isResumable(candidate.status())) {
                continue;
            }

            if (isExpired(candidate, Instant.now())) {
                continue;
            }

            livePerBank.putIfAbsent(candidate.clientId(), candidate);
        }

        if (livePerBank.isEmpty()) {
            return List.of();
        }

        // THE NAMES ARE READ FOR THE BANKS THE NUMBER RESOLVED TO, AND FOR NO OTHERS.
        //
        // The ids are handed to the function as they are — the function answers only for
        // the ids it is given, so a bank the customer has nothing in is never even asked
        // about.
        java.util.Map<UUID, String> names = clientNamesRepository.namesFor(
                List.copyOf(livePerBank.keySet()));

        List<BankChoice> choices = new java.util.ArrayList<>();

        for (java.util.Map.Entry<UUID, ResumeRepository.PhoneSession> entry
                : livePerBank.entrySet()) {

            String displayName = names.get(entry.getKey());

            if (displayName == null || displayName.isBlank()) {
                // A BANK WITHOUT A NAME IS NOT A CHOICE. The customer cannot choose
                // between a bank they cannot see, and a nameless entry would be a row
                // with a uuid in it. So the bank is skipped.
                log.info("A continuation choice was skipped — the bank {} has no display name.",
                        entry.getKey());
                continue;
            }

            choices.add(new BankChoice(entry.getKey(), displayName));
        }

        // THE BANKS ARE ALPHABETICAL, AND THAT IS THE CUSTOMER'S ONLY GUIDE.
        //
        // The newest-first order would be the platform's order, and it means nothing to a
        // person choosing between two banks. The display name is what they recognise, so
        // the list is sorted by it.
        choices.sort(java.util.Comparator.comparing(BankChoice::displayName));

        log.info("A continuation was asked for and {} bank(s) could be picked up.",
                choices.size());

        return List.copyOf(choices);
    }

    /**
     * A bank the customer may pick up their application in.
     *
     * <p><strong>ONLY THE DISPLAY NAME, AND THE TENANT'S ID.</strong> The id is what the
     * customer chooses BY — it comes back in the next call to narrow the search. The name is
     * what they read. Nothing else about the bank is offered: not its status, not its
     * contact address, not how many applications it holds.
     *
     * @param clientId    the tenant
     * @param displayName the bank's display name
     */
    public record BankChoice(UUID clientId, String displayName) {
    }

    /**
     * Examines one candidate session.
     *
     * <p><strong>IT RETURNS EMPTY WHEN THE CANDIDATE IS NOT PICKED UP, AND THE CALLER
     * MOVES ON TO THE NEXT ONE.</strong> The alternative — deciding here and refusing —
     * would stop at the first candidate, and a phone bound to an old, decided journey
     * and a live one would never reach the live one.
     *
     * @param candidate the session to look at
     * @return the outcome, or empty if this candidate cannot be picked up
     */
    private Optional<Continuation> examine(ResumeRepository.PhoneSession candidate) {
        if (!isResumable(candidate.status())) {
            return Optional.empty();
        }

        if (isExpired(candidate, Instant.now())) {
            return Optional.empty();
        }

        // THE PROGRESS AND THE FRESH TOKEN ARE TAKEN IN ONE SCOPE, ONE TRANSACTION AND
        // ONE CONNECTION.
        //
        // The token replacement is a write, and the progress is a read — and the read
        // must see the state the write leaves behind. Two scopes would have been two
        // connections, and the tenant setting would not be in place for the second
        // statement's transaction: the forced RLS policy would make the row invisible
        // and the UPDATE would match ZERO ROWS and write nothing, silently. The customer
        // would hold a token the database has never heard of.
        //
        // This is the same class of defect as D73, and it fails silently for exactly the
        // same reason.
        return Optional.of(tenantScope.inScope(candidate.clientId(), () -> {
            ResumeRepository.SessionIdentity session =
                    repository.findSession(candidate.clientId(), candidate.sessionId())
                            .orElse(null);

            if (session == null || !isResumable(session.status())) {
                return Continuation.notResumable();
            }

            // THE FRESH TOKEN, AND THE OLD ONE IS REPLACED.
            //
            // The row carries ONE token. The customer gets a NEW one and the old hash is
            // overwritten, so the token they had before they walked away stops working
            // and there is never a second live credential for the same session.
            //
            // THE REPLACEMENT'S OWN WHERE CLAUSE ADMITS THE SAME TWO STATUSES, and it
            // sets the session back to IN_PROGRESS — the customer came back; the journey
            // is live again.
            String sessionToken = newSessionToken();

            boolean replaced = repository.replaceSessionToken(candidate.clientId(),
                    session.sessionId(), FieldEncryptionService.hash(sessionToken),
                    Instant.now());

            if (!replaced) {
                // The session stopped being resumable between the read and the write. No
                // token was minted, and the whole scope rolls back with it.
                return Continuation.notResumable();
            }

            // THE PROGRESS, READ AFTER THE WRITE HAS LANDED.
            //
            // The next step and the completed steps are facts about the state the
            // replacement just changed, so they are read from the committed state — not
            // from a copy taken before it.
            StepEngine.SessionProgress progress =
                    stepEngine.progress(candidate.clientId(), session.sessionId());

            Map<String, Object> saved = savedData(candidate.clientId(), session.sessionId());

            log.info("Session {} picked up again — a fresh session token was issued and the "
                    + "customer continues at step {}.", session.sessionId(),
                    progress.nextStep() == null ? "(none)" : progress.nextStep().type());

            return Continuation.resumed(sessionToken, session, progress, saved);
        }));
    }

    /**
     * The saved answers a customer has already given.
     *
     * <p><strong>THE SAVED DATA COMES FROM THE STEP RESULTS, AND IT IS READ INSIDE THE
     * TENANT SCOPE.</strong> {@code session.step_results} carries FORCE ROW LEVEL
     * SECURITY, so a read outside the scope returns no rows at all — silently, which
     * would look exactly like "the customer answered nothing".
     *
     * <p><strong>EVERY STEP WITH A SAVED RESULT IS READ, NOT JUST THE TWO FORM STEPS.</strong>
     * It used to read only the branch and the questionnaire, because the other steps
     * carry evidence — an OCR reading, a liveness score — which the customer is not shown
     * as a prefilled form field. That reasoning no longer holds: a completed step can now
     * be revisited and edited until the final submit, so EVERY step's current value is
     * something the customer may be shown.
     *
     * <p><strong>THE NEWEST SUCCESSFUL RESULT WINS.</strong> The repository's read is
     * ordered by creation and limited to one, so a step corrected twice shows the value
     * the customer gave last.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the saved answers, keyed by step type
     */
    private Map<String, Object> savedData(UUID clientId, UUID sessionId) {
        Map<String, Object> saved = new java.util.LinkedHashMap<>();

        for (StepType stepType : StepType.values()) {
            putIfPresent(saved, stepType,
                    repository.findSavedResult(sessionId, stepType.name()));
        }

        return saved;
    }

    /**
     * Puts one step's saved result into the map, if there is one.
     *
     * <p><strong>A MALFORMED PAYLOAD IS NO PAYLOAD, NOT AN ERROR.</strong> The payload was
     * written by this platform, but a row that cannot be read must not take the whole
     * resume down — the customer would be shown a failure instead of their own answers.
     *
     * @param saved    the map to add to
     * @param stepType the step
     * @param result   the saved result, if there is one
     */
    private void putIfPresent(Map<String, Object> saved, StepType stepType,
            Optional<ResumeRepository.SavedResult> result) {

        if (result.isEmpty() || result.get().result() == null
                || result.get().result().isBlank()) {
            return;
        }

        try {
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper()
                            .readTree(result.get().result());

            if (node.isMissingNode() || node.isNull()) {
                return;
            }

            saved.put(stepType.name(), node);
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            log.warn("A saved step result for {} could not be read, so the customer is shown "
                    + "no saved answer for it.", stepType, malformed);
        }
    }

    /**
     * Whether a session's status still allows it to be picked up.
     *
     * <p><strong>RESUMABLE, NOT LIVE.</strong> {@code IN_PROGRESS} is resumable: the
     * journey is running. {@code ABANDONED} is resumable: the customer walked away, and
     * PRD §5.5 promises they can return later and resume.
     *
     * <p>Everything else is not. {@code FAILED} is deliberately absent — a step
     * definitively failed, so the journey must restart. And the review statuses are the
     * bank's to decide, not the customer's to reopen.
     */
    private static boolean isResumable(String status) {
        return STATUS_IN_PROGRESS.equals(status) || STATUS_ABANDONED.equals(status);
    }

    /**
     * Whether a session's status means the bank is holding the application.
     */
    private static boolean isDecided(String status) {
        return STATUS_PENDING_MAKER.equals(status)
                || STATUS_PENDING_CHECKER.equals(status)
                || STATUS_ACCEPTED.equals(status)
                || STATUS_REJECTED.equals(status);
    }

    /**
     * The status the customer should be told about their application.
     *
     * <p><strong>THE APPLICATION'S STATUS WINS, AND THE SESSION'S STATUS IS THE FALLBACK.</strong>
     * The session row's status was frozen at the moment of submission — it says "with the bank",
     * and it will keep saying it long after the bank has decided. So it is the right answer only
     * when there is no application to ask.
     *
     * <p><strong>AND AN APPLICATION THAT IS NOT IN REVIEW SAYS NOTHING ABOUT WHETHER THE BANK IS
     * HOLDING IT.</strong> An application can carry {@code IN_PROGRESS}, {@code FAILED} or
     * {@code ABANDONED} — those are the session's own vocabulary, and the session row is the
     * authority for them. So a status that is not one of the four decided states falls back to
     * the session's status, which is what this method's callers already decided on.
     *
     * <p><strong>AND A READ THAT FINDS NOTHING IS NOT AN ERROR.</strong> It may find nothing
     * because the session was never submitted, or because the read could not be made. Both fall
     * back to the session's status, which is the conservative answer: the customer is told their
     * application is with the bank, which is true. The alternative — failing the resume because a
     * status could not be read — would strand a customer who has done everything correctly.
     *
     * @param candidate the session
     * @return the status to report
     */
    private String currentStatusFor(ResumeRepository.PhoneSession candidate) {
        try {
            Optional<String> applicationStatus = recordTenantScope.inScope(
                    candidate.clientId(),
                    () -> applicationStatusRepository.findStatus(
                            candidate.clientId(), candidate.sessionId()));

            if (applicationStatus.isEmpty()) {
                return candidate.status();
            }

            String status = applicationStatus.get();

            if (!isDecided(status)) {
                return candidate.status();
            }

            return status;
        } catch (RuntimeException exception) {
            log.warn("The application's status could not be read for session {}, so the "
                    + "session's own status is reported instead.", candidate.sessionId(),
                    exception);
            return candidate.status();
        }
    }

    /**
     * Whether a candidate's window has closed.
     *
     * <p><strong>THE COMPARISON IS {@code <=}, AND THE BOUNDARY BELONGS TO THE EXPIRY.</strong>
     * A session whose expiry is exactly now has no time left — the window is closed, not
     * "about to close".
     */
    private static boolean isExpired(ResumeRepository.PhoneSession candidate, Instant now) {
        if (candidate.expiresAt() == null) {
            return false;
        }
        return !candidate.expiresAt().isAfter(now);
    }

    /**
     * Normalises a phone number, refusing a malformed one.
     */
    private String normalisePhone(String phone) {
        try {
            return ContactNormaliser.normalisePhone(phone);
        } catch (IllegalArgumentException exception) {
            throw new SessionExceptions.Unprocessable(ResumeService.RESUME_INVALID_CONTACT,
                    exception.getMessage(),
                    Map.of());
        }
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
     * What the customer may do with the journey their number is bound to.
     *
     * <p><strong>IT IS A CLOSED SET, AND THE OUTCOME IS ONE OF THREE THINGS.</strong>
     * "Pick this up", "you cannot pick this up and here is why", or "there is nothing to
     * pick up". A fourth outcome — "pick this up but with a different answer" — is not
     * offered, because it is the same as the first with more words.
     */
    public record Continuation(
            boolean resumable,
            boolean submitted,
            String status,
            String sessionToken,
            ResumeRepository.SessionIdentity session,
            StepEngine.SessionProgress progress,
            Map<String, Object> savedData) {

        /**
         * A continuation that was refused.
         *
         * @param status the session's status, when it is known
         */
        public Continuation {
            resumable = resumable && sessionToken != null;
            submitted = submitted;
            progress = progress;
            savedData = savedData == null ? Map.of() : Map.copyOf(savedData);
        }

        /**
         * Nothing is bound to this number.
         */
        static Continuation none() {
            return new Continuation(false, false, null, null, null, null, Map.of());
        }

        /**
         * The application has already been submitted and cannot be reopened.
         *
         * @param status the session's status
         */
        static Continuation alreadySubmitted(String status) {
            return new Continuation(false, true, status, null, null, null, Map.of());
        }

        /**
         * The session's window has closed.
         */
        static Continuation expired() {
            return new Continuation(false, false, null, null, null, null, Map.of());
        }

        /**
         * The journey exists but cannot be picked up.
         */
        static Continuation notResumable() {
            return new Continuation(false, false, null, null, null, null, Map.of());
        }

        /**
         * The journey was picked up.
         *
         * @param sessionToken the fresh session token
         * @param session      the session
         * @param progress     the session's progress
         * @param savedData    the answers the customer has already given
         */
        static Continuation resumed(String sessionToken,
                ResumeRepository.SessionIdentity session,
                StepEngine.SessionProgress progress,
                Map<String, Object> savedData) {
            return new Continuation(true, false, session.status(), sessionToken, session,
                    progress, savedData);
        }
    }
}
