package com.ekyc.api.session.otp;

import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.step.SessionStepRepository;
import com.ekyc.api.session.step.StepOutcomeParser;
import com.ekyc.api.session.step.StepStatus;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.StepType;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The OTP step: proving that a customer owns a phone number or an email address.
 *
 * <p><strong>THE ENUMERATION GUARD, AND WHY IT IS THE HARDEST THING IN THIS TASK.</strong>
 *
 * <p>Scenario #22 asks for a response that is <em>byte-identical</em> whether the phone
 * is new, already known, or a duplicate of another customer's. Everything else in this
 * class follows from that.
 *
 * <p>The guard has THREE surfaces, and satisfying one of them is easy:
 *
 * <ol>
 *   <li><strong>The STATUS CODE.</strong> Trivial — always 202.</li>
 *   <li><strong>The BODY.</strong> Easy to get right by accident, and easy to get wrong by
 *       a field that is present in one case and absent in the other. This is why the test
 *       asserts on the SERIALISED BYTES: two objects that look identical can serialise
 *       differently, because one has a null field and the other does not have the field
 *       at all.</li>
 *   <li><strong>THE TIMING.</strong> The one people forget. A response that takes 400ms
 *       for a known number and 40ms for an unknown one leaks the answer just as surely as
 *       a different message — and it leaks it to anybody who measures, with no
 *       sophistication required. So the guard work is done in a fixed order and the
 *       known-address path does the SAME database work as the unknown-address path.</li>
 * </ol>
 *
 * <p><strong>THE KEY DESIGN DECISION: THE GUARD NEVER LOOKS UP WHETHER THE CONTACT IS
 * KNOWN.</strong> There is no query of the form "does this phone belong to an existing
 * customer". The service cannot leak what it never asked. The contact's uniqueness is not
 * this task's business — it is task 8.6's, and it is checked at SESSION CREATION, which
 * is a different request entirely.
 *
 * <p>What the service DOES do is the same amount of work regardless: normalise the
 * address, look for a live challenge, issue one if there is not one, send the code, and
 * record the attempt. The only branch is "is there already a live challenge for this
 * channel", and that branch is about the SESSION's own state — not about the customer's
 * identity in the bank.
 *
 * <p><strong>THE ADDRESS IS WRITTEN TO THE SESSION ROW WHEN THE CODE IS ISSUED, AND
 * CONFIRMED WHEN THE CODE IS VERIFIED.</strong> Two writes, two meanings:
 *
 * <ul>
 *   <li><strong>AT ISSUE</strong> the address is written HASHED, ENCRYPTED and MASKED. It
 *       has to be written then, because the platform needs to be able to SEND to it, and
 *       the only record of what was sent to is the address that was sent to.</li>
 *   <li><strong>AT VERIFY</strong> the contact is CONFIRMED — which is the fact task 9.6
 *       reads to decide whether a decision notification may be delivered to this address.
 *       And the confirmation is the EMAIL_OTP step's own step result, NOT a flag on the
 *       session row. A second copy of "is this email verified" could disagree with the
 *       step that verified it, and then a decision could be delivered to an address nobody
 *       proved the customer owns.</li>
 * </ul>
 *
 * <p><strong>WHY THE CODE IS STORED HASHED AND THE ADDRESS IS STORED THREE WAYS.</strong>
 * The code is a credential for as long as it is valid, so it is hashed like every other
 * credential in this platform. The address is stored HASHED (for lookup), ENCRYPTED (so
 * the platform can send to it) and MASKED (so it can be shown without being disclosed) —
 * the same three-way treatment the session row already gives the email.
 */
@Service
public class OtpService {

    private static final Logger log = LoggerFactory.getLogger(OtpService.class);

    /**
     * The code for a submission that did not match.
     *
     * <p><strong>ONE CODE FOR EVERY WRONG-CODE CASE.</strong> Wrong code and already-spent
     * code are both "that code did not work". A caller who can tell them apart learns
     * something about the server's state that helps them guess.
     */
    public static final String OTP_INVALID = "session.otp_invalid";

    /**
     * The code for a channel whose attempt budget is spent.
     *
     * <p><strong>THIS ONE IS DELIBERATELY DISTINCT.</strong> It is not an oracle about
     * WHO the customer is — it says "this channel is locked", which the customer could
     * discover by submitting wrong codes anyway. And it has to be distinct: telling a
     * customer "your code is wrong" when the real reason is "you are locked out and must
     * start a new session" would send them round a loop of futile retries.
     */
    public static final String OTP_LOCKED = "session.otp_locked";

    /**
     * The code for a resend budget that is spent.
     */
    public static final String OTP_RESEND_LIMIT = "session.otp_resend_limit";

    /**
     * The code for a contact detail that is not a usable address.
     */
    public static final String OTP_INVALID_CONTACT = "session.otp_invalid_contact";

    /**
     * The code for an expired code.
     *
     * <p>Distinct from {@link #OTP_INVALID} because the customer's ACTION differs: an
     * expired code needs a RESEND, a wrong code needs a retyping. The customer can
     * already tell the two apart — the resend endpoint behaves differently — so the
     * platform telling them costs nothing.
     */
    public static final String OTP_EXPIRED = "session.otp_expired";

    private final OtpRepository repository;

    private final OtpSender sender;

    private final OtpCodeGenerator codeGenerator;

    private final OtpProperties properties;

    private final FieldEncryptionService encryption;

    private final SessionTenantScope tenantScope;

    private final SessionStepRepository stepRepository;

    /**
     * The session's events, written to the outbox.
     *
     * <p><strong>THE OTP STEP COMPLETES A STEP, SO IT PUBLISHES A STEP EVENT.</strong>
     * The OTP steps are completed by THIS module rather than by the generic step
     * endpoint, because proving ownership of a contact is a two-request conversation
     * (send, then verify) rather than one submission. So the OTP path never goes
     * through {@code StepEngine} — and if the event were written there, an OTP step
     * would never produce one.
     *
     * <p>That is not hypothetical: it was MEASURED. A journey that verified its phone
     * number and then passed {@code ID_VERIFICATION} produced a {@code session.created}
     * and no step event at all, so the bank was told the journey had started and never
     * heard that it had advanced.
     *
     * <p>Optional, and a missing one is not an error — the customer's verification is
     * still taken. The step's completion is the platform's fact; the event is the
     * bank's copy of it.
     */
    private final com.ekyc.api.session.SessionOutboxWriter outboxWriter;

    /**
     * Creates an OTP service that does not publish events.
     *
     * <p><strong>THIS CONSTRUCTOR IS FOR TESTS ONLY, AND IT IS NOT THE ONE SPRING
     * USES.</strong> There is no {@code @Autowired} annotation on it, and there IS one on
     * the eight-argument constructor below — so Spring can only pick that one.
     *
     * <p>That asymmetry is deliberate, and it is the same asymmetry {@code StepEngine}
     * got wrong: when the annotated constructor was the one WITHOUT the writer, the
     * writer was silently null in production and every step event was lost. The rule
     * here is that the writer goes on the constructor Spring can pick, and the
     * convenience constructor for tests is the one WITHOUT the annotation.
     *
     * @param stepRepository the step rows
     */
    public OtpService(
            OtpRepository repository,
            OtpSender sender,
            OtpCodeGenerator codeGenerator,
            OtpProperties properties,
            FieldEncryptionService encryption,
            SessionTenantScope tenantScope,
            SessionStepRepository stepRepository) {
        this(repository, sender, codeGenerator, properties, encryption, tenantScope,
                stepRepository, null);
    }

    /**
     * Creates an OTP service that publishes the session's events.
     *
     * <p>This is the constructor Spring uses — the only one it can satisfy, because the
     * annotation is on it.
     *
     * @param outboxWriter the outbox writer
     */
    @org.springframework.beans.factory.annotation.Autowired
    public OtpService(
            OtpRepository repository,
            OtpSender sender,
            OtpCodeGenerator codeGenerator,
            OtpProperties properties,
            FieldEncryptionService encryption,
            SessionTenantScope tenantScope,
            SessionStepRepository stepRepository,
            com.ekyc.api.session.SessionOutboxWriter outboxWriter) {
        this.repository = repository;
        this.sender = sender;
        this.codeGenerator = codeGenerator;
        this.properties = properties;
        this.encryption = encryption;
        this.tenantScope = tenantScope;
        this.stepRepository = stepRepository;
        this.outboxWriter = outboxWriter;
    }

    /**
     * Issues a code for a phone number.
     *
     * <p><strong>THE RETURN VALUE IS DELIBERATELY UNIFORM.</strong> It does not say
     * whether the phone was new. It does not say whether a code was already outstanding.
     * It says the same thing in the same shape for every phone number, and the test
     * asserts on the serialised bytes of it.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param phone     the number, as the customer typed it
     * @return what the customer is told
     */
    public OtpIssued issueForPhone(UUID clientId, UUID sessionId, String phone) {
        String normalised = normalisePhone(phone);
        return issue(clientId, sessionId, OtpChannel.PHONE, normalised);
    }

    /**
     * Issues a code for an email address.
     *
     * <p><strong>THE ADDRESS IS VALIDATED BEFORE THE CODE IS GENERATED, NOT AFTER.</strong>
     * A malformed address is a 422 with a clear message — not an OTP to nowhere. The
     * customer is told their address is wrong, which is a fact about the address they
     * typed and not about any other customer.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param email     the address, as the customer typed it
     * @return what the customer is told
     */
    public OtpIssued issueForEmail(UUID clientId, UUID sessionId, String email) {
        String normalised = normaliseEmail(email);
        return issue(clientId, sessionId, OtpChannel.EMAIL, normalised);
    }

    /**
     * Issues a code, records the address, and sends it.
     *
     * <p><strong>THE ORDER IS FIXED, AND IT IS THE SAME ORDER FOR EVERY ADDRESS.</strong>
     * Normalise, look for a live challenge, consume a resend if one is outstanding,
     * generate the code, store it, record the address, send it, record the attempt. The
     * branch on "is there already a live challenge" is about the SESSION — not about the
     * customer.
     *
     * @param clientId   the tenant
     * @param sessionId  the session
     * @param channel    which channel
     * @param normalised the normalised address
     * @return what the customer is told
     */
    private OtpIssued issue(UUID clientId, UUID sessionId, OtpChannel channel,
            String normalised) {

        Instant now = Instant.now();

        // THE CODE IS GENERATED AND STORED HASHED.
        //
        // The code is generated OUTSIDE the scope, so that generating it is not part of
        // the transaction — the code is not a database concern and holding a transaction
        // open across a SecureRandom call would be holding a connection for nothing.
        String code = codeGenerator.generate(properties.getCodeDigits());
        String codeHash = FieldEncryptionService.hash(code);
        Instant expiresAt = now.plus(properties.getTtl());

        // EVERY DATABASE STATEMENT IS INSIDE THE TENANT SCOPE.
        //
        // This is the same rule the step engine follows (decision D95), and it is not
        // optional. The `otp_challenges` table has a FORCED row-level security policy
        // whose `WITH CHECK` — defaulted from its `USING` clause — compares the row's
        // `client_id` against `current_setting('app.client_id', true)`. Outside the scope
        // that setting is absent, the comparison is NULL, and the INSERT is REFUSED:
        //
        //   ERROR: new row violates row-level security policy for table "otp_challenges"
        //
        // A read outside the scope would have been SILENT — zero rows, looking like "no
        // such challenge" — so the write is the loud one. It was found by RUNNING the
        // integration test, not by reading the code.
        //
        // The scope, the transaction and the statements all share ONE connection, so the
        // challenge, the address and the attempt are written together or not at all.
        tenantScope.inScope(clientId, () -> {

            // THE RESEND BUDGET IS CHECKED AND CONSUMED IN ONE STATEMENT.
            //
            // The budget is a property of the OUTSTANDING code, so it is only consumed
            // when there IS an outstanding code — the first issue is not a resend. A
            // customer who asks for three resends gets three more when the fourth code is
            // issued, because the budget resets with the code.
            Optional<OtpRepository.OtpChallenge> live =
                    repository.findChallenge(sessionId, channel);

            int resends = 0;
            Instant windowStarted = now;

            if (live.isPresent()) {
                OtpRepository.OtpChallenge challenge = live.get();

                // THE WINDOW HAS EXPIRED, SO THE BUDGET IS WHOLE AGAIN.
                //
                // The budget is a BURST budget — it stops a script sending a hundred
                // codes in a minute. A customer who mistyped their code an hour ago and
                // asks for another is not a burst.
                if (challenge.resendWindowStartedAt().plus(properties.getResendWindow())
                        .isAfter(now)) {
                    Optional<Integer> consumed = repository.consumeResend(sessionId, channel,
                            now.minus(properties.getResendWindow()), now);

                    if (consumed.isEmpty()) {
                        throw new SessionExceptions.Unprocessable(OTP_RESEND_LIMIT,
                                "Too many codes have been sent to this contact. Wait an "
                                        + "hour and try again.",
                                Map.of("channel", channel.purpose()));
                    }
                    resends = consumed.get();
                } else {
                    resends = 1;
                    windowStarted = now;
                }
            }

            repository.upsertChallenge(clientId, sessionId, channel, codeHash, expiresAt,
                    resends, windowStarted);

            // THE ADDRESS IS RECORDED ON THE SESSION.
            //
            // The platform has to be able to SEND to this address, and the only record of
            // what was sent to is the address that was sent to. The three columns say
            // what each one is for: the hash for lookup, the ciphertext for sending, the
            // masked form for showing.
            // THE ADDRESS IS RECORDED ON THE SESSION.
            //
            // The platform has to be able to SEND to this address, and the only record of
            // what was sent to is the address that was sent to. The three forms are what
            // each column is for: the hash for lookup, the ciphertext for sending, the
            // masked form for showing.
            repository.recordAddress(clientId, sessionId, channel, normalised,
                    FieldEncryptionService.hash(normalised),
                    encryption.encrypt(normalised),
                    channel == OtpChannel.PHONE
                            ? ContactNormaliser.maskPhone(normalised)
                            : FieldEncryptionService.maskEmail(normalised));

            return null;
        });

        // THE SEND IS OUTSIDE THE SCOPE.
        //
        // Two reasons. The first is that the transport is a network call and must not hold
        // a database transaction open while it runs — a transaction that spans a slow
        // carrier holds a pooled connection for the length of the carrier's latency.
        //
        // The second is that the attempt log is written AFTER the send, so a transport
        // failure is not counted against a customer who never received a code. The
        // challenge row survives a failed send, which is right: the platform did intend
        // to send, and asking again replaces the code rather than leaving two live ones.
        sender.send(channel, normalised, code, purposeOf(channel));

        // THE ATTEMPT IS LOGGED, AND IT IS LOGGED ONLY IF THE SEND SUCCEEDED.
        //
        // The attempt log records the SUBMISSION of a contact, which is an attempt in the
        // same sense the customer will later make attempts against the code. It is what
        // an operator reads when asking whether a phone number is being attacked — and
        // an operator asking that question wants to see the submissions that actually
        // reached a phone, not the ones the carrier refused to deliver.
        tenantScope.inScope(clientId, () -> {
            int attemptNumber = repository.nextAttemptNumber(sessionId, channel);
            repository.recordAttempt(clientId, sessionId, channel, attemptNumber, false);
            return null;
        });

        log.info("OTP issued for session {} on the {} channel — expires at {}.",
                sessionId, channel, expiresAt);

        return new OtpIssued(channel, expiresAt, properties.getTtl());
    }

    /**
     * Verifies a submitted code and confirms the contact.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param channel   which channel
     * @param code      the code, as the customer typed it
     * @return the confirmation
     */
    public OtpVerified verify(UUID clientId, UUID sessionId, OtpChannel channel, String code) {

        if (code == null || code.isBlank()) {
            throw new SessionExceptions.Unprocessable(OTP_INVALID,
                    "That code is not correct. Check it and try again.",
                    Map.of("channel", channel.purpose()));
        }

        Instant now = Instant.now();
        String codeHash = FieldEncryptionService.hash(code.trim());

        // THE OUTCOME IS DECIDED INSIDE THE SCOPE AND THROWN OUTSIDE IT.
        //
        // This split is load-bearing, and it was a measured defect. The scope runs its
        // work in a transaction, and a transaction ROLLS BACK when the work throws — so a
        // refusal raised inside the scope rolled back the attempt counter and the attempt
        // log with it. The counter never moved, the budget was never spent, and the
        // brute-force lockout that MASTER.md requires ("5 verification attempts") did
        // not exist. Five wrong codes were all admitted, and so was the sixth.
        //
        // So the scope DECIDES and COMMITS, and the refusal is raised afterwards, outside
        // the transaction. The counter and the log survive the refusal, because the
        // refusal is not an error in the transaction — it is the transaction's result.
        Verification outcome = tenantScope.inScope(clientId, () ->
                decide(clientId, sessionId, channel, codeHash, now));

        if (outcome.refusal() != null) {
            throw outcome.refusal();
        }

        log.info("OTP verified for session {} on the {} channel — the contact is confirmed.",
                sessionId, channel);

        return outcome.verified();
    }

    /**
     * Decides what a submitted code means.
     *
     * <p><strong>EVERY STATEMENT IS INSIDE THE TENANT SCOPE.</strong> The reason is the
     * same one that broke the issue path (decision D95): the challenge table's forced
     * policy refuses a write from outside the scope, and a read from outside it returns
     * nothing at all.
     *
     * <p><strong>AND NOTHING IN HERE THROWS.</strong> The method returns the decision
     * rather than raising it, so that the transaction commits and the attempt counter
     * survives a refusal. See {@link #verify(UUID, UUID, OtpChannel, String)}.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param channel   which channel
     * @param codeHash  the submitted code's hash
     * @param now       the moment of the attempt
     * @return the decision
     */
    private Verification decide(UUID clientId, UUID sessionId, OtpChannel channel,
            String codeHash, Instant now) {

        // THE ATTEMPT IS CONSUMED FIRST, AND IT IS ONE STATEMENT.
        //
        // The counter moves and the budget is checked together, so two concurrent
        // submissions cannot both be admitted as the fifth attempt. The counter moves for
        // EVERY submission — right code or wrong — because the budget exists to limit
        // wrong guesses.
        Optional<OtpRepository.AttemptState> admitted = repository.consumeAttempt(
                sessionId, channel, now, properties.getMaxAttempts());

        if (admitted.isEmpty()) {
            // The attempt was not admitted. WHY is a question for the log; WHAT the
            // customer is told is decided below.
            Optional<OtpRepository.ChallengeState> state =
                    repository.readState(sessionId, channel);

            if (state.isEmpty()) {
                // There is no live challenge at all. The customer has not asked for a
                // code, or the channel is not part of their journey.
                return refused(new SessionExceptions.Unprocessable(OTP_INVALID,
                        "That code is not correct. Check it and try again.",
                        Map.of("channel", channel.purpose())));
            }

            OtpRepository.ChallengeState current = state.get();

            if (current.verifiedAt() != null) {
                // ALREADY VERIFIED. The code was right and has been spent. This is not a
                // wrong code, and telling the customer it was would be a lie — but
                // repeating the confirmation is also wrong, because the step's replay
                // guard will refuse a second attempt anyway.
                return refused(new SessionExceptions.Unprocessable(OTP_INVALID,
                        "That code is not correct. Check it and try again.",
                        Map.of("channel", channel.purpose())));
            }

            if (!current.expiresAt().isAfter(now)) {
                // EXPIRED. The customer's action differs — they need a RESEND — so this
                // gets its own code. It reveals nothing about the customer: the caller
                // submitted a code for a channel, and the code they hold has expired.
                recordFailedAttempt(clientId, sessionId, channel);
                return refused(new SessionExceptions.Unprocessable(OTP_EXPIRED,
                        "That code has expired. Ask for a new one.",
                        Map.of("channel", channel.purpose(),
                                "reasonCode", ReasonCode.OTP_EXPIRED.code())));
            }

            if (current.attempts() >= properties.getMaxAttempts()) {
                // LOCKED. The budget is spent.
                recordFailedAttempt(clientId, sessionId, channel);
                return refused(new SessionExceptions.Unprocessable(OTP_LOCKED,
                        "Too many incorrect codes. Start a new session to try again.",
                        Map.of("channel", channel.purpose(),
                                "maxAttempts", properties.getMaxAttempts())));
            }

            // A plain wrong code.
            recordFailedAttempt(clientId, sessionId, channel);
            return refused(new SessionExceptions.Unprocessable(OTP_INVALID,
                    "That code is not correct. Check it and try again.",
                    Map.of("channel", channel.purpose())));
        }

        // THE ATTEMPT WAS ADMITTED — THE BUDGET IS NOT SPENT — BUT WAS THE CODE RIGHT?
        //
        // The counter moves for every submission, so an admitted attempt is NOT the same
        // as a correct one. The statement returns the live code's hash; this compares it
        // with the submitted code's hash.
        //
        // THE COMPARISON IS NOT A TIMING ORACLE. Two SHA-256 hashes are compared in
        // constant time by the JDK's {@code MessageDigest.isEqual}, and both operands are
        // hashes — the comparison reveals nothing about the code itself, only whether the
        // caller already knew it.
        if (!java.security.MessageDigest.isEqual(
                admitted.get().codeHash().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                codeHash.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {

            // A WRONG CODE, AND THE ATTEMPT IS SPENT. The customer may try again, until
            // the budget runs out.
            recordFailedAttempt(clientId, sessionId, channel);
            return refused(new SessionExceptions.Unprocessable(OTP_INVALID,
                    "That code is not correct. Check it and try again.",
                    Map.of("channel", channel.purpose())));
        }

        // THE CODE WAS RIGHT. The challenge is marked verified and the contact is
        // confirmed.
        Optional<UUID> marked = repository.verify(sessionId, channel, codeHash, now);

        if (marked.isEmpty()) {
            // The challenge was verified by a concurrent request between the attempt and
            // the mark. The contact is not confirmed, because the code has already been
            // spent.
            return refused(new SessionExceptions.Unprocessable(OTP_INVALID,
                    "That code is not correct. Check it and try again.",
                    Map.of("channel", channel.purpose())));
        }

        Optional<OtpRepository.ContactBinding> binding =
                repository.readContact(clientId, sessionId, channel);

        if (binding.isEmpty()) {
            // The session carries no address for this channel. The code was right, but
            // there is nothing to confirm — which means the address was never recorded,
            // and a confirmation without an address is meaningless.
            return refused(new SessionExceptions.Unprocessable(OTP_INVALID,
                    "That code is not correct. Check it and try again.",
                    Map.of("channel", channel.purpose())));
        }

        // THE SUCCESSFUL ATTEMPT IS LOGGED.
        int attemptNumber = repository.nextAttemptNumber(sessionId, channel);
        repository.recordAttempt(clientId, sessionId, channel, attemptNumber, true);

        // THE STEP IS COMPLETED. THIS IS WHAT MAKES THE JOURNEY CONTINUABLE.
        //
        // The step engine's prerequisite gate reads `session_steps.status = 'SUCCESS'`.
        // The OTP steps are completed by THIS module and not by the generic step
        // endpoint, because proving ownership of a contact is a two-request conversation
        // (send, then verify) rather than one submission.
        //
        // Without this line the customer would verify their phone number perfectly and
        // then be told "the PHONE_OTP step must be completed first" when they attempted
        // the next step. The journey would verify the contact and then refuse to
        // continue — and every unit test would be green, because nothing asserted that
        // the step advanced.
        //
        // The completion is inside the scope and inside the transaction, so the step's
        // status and its result row are written together or not at all.
        StepType completedStep = stepTypeOf(channel);

        Optional<Integer> completedAttempts = stepRepository.completeExternalVerification(
                clientId, sessionId,
                completedStep,
                resultJsonFor(channel, binding.get().masked(), binding.get().hash()),
                StepOutcomeParser.PLATFORM_PROVIDER,
                StepOutcomeParser.PLATFORM_MODEL_VERSION, now);

        // THE STEP'S COMPLETION IS AN EVENT, AND IT IS WRITTEN HERE.
        //
        // It cannot be written by `StepEngine`, because this module completes the OTP
        // steps itself — the step engine never sees them. A journey that verified its
        // phone number and passed ID_VERIFICATION produced a `session.created` and no
        // step event at all.
        //
        // The event is written ONLY when the completion actually happened — the
        // repository returns empty when the step was already passed, disabled, or not
        // part of this session, and in that case nothing completed and nothing is
        // published. A replay must not produce a second event.
        //
        // Inside the scope, on the session pool, so it commits with the step's own
        // status — the step and the bank's copy of it are one fact.
        if (completedAttempts.isPresent()) {
            writeStepCompleted(clientId, sessionId, completedStep,
                    completedAttempts.get(), now);
        }

        return new Verification(
                new OtpVerified(channel, binding.get().masked(), binding.get().hash()), null);
    }

    /**
     * Writes the OTP step's completion to the outbox.
     *
     * <p><strong>IT IS CALLED FROM INSIDE THE VERIFICATION'S SCOPE, AND IT OPENS NONE OF
     * ITS OWN.</strong> The event must commit with the step completion that caused it.
     *
     * <p><strong>THE EVENT ID IS DERIVED FROM THE SESSION, THE EVENT TYPE AND THE STEP,
     * SO A REPLAY CANNOT PRODUCE A SECOND EVENT.</strong> The repository already refuses
     * to complete an already-passed step, so this is belt and braces — but the id is
     * derived rather than minted, so even a path that reached this twice would collide
     * on the outbox's {@code (event_id, topic)} uniqueness and be rejected.
     *
     * <p><strong>A MISSING WRITER IS NOT AN ERROR.</strong> When there is no writer the
     * event is simply not published; the customer's verification is still taken.
     *
     * @param clientId the tenant
     * @param sessionId the session
     * @param stepType the step the OTP completed
     * @param attempts how many attempts it took
     * @param now      when it completed
     */
    private void writeStepCompleted(UUID clientId,
            UUID sessionId,
            StepType stepType,
            int attempts,
            Instant now) {

        if (outboxWriter == null) {
            return;
        }

        UUID eventId = com.ekyc.api.session.SessionOutboxWriter.eventIdFor(sessionId,
                com.ekyc.api.session.SessionOutboxWriter.EVENT_SESSION_STEP_COMPLETED,
                stepType.name());

        UUID correlationId = com.ekyc.api.session.SessionOutboxWriter.correlationIdFor(
                com.ekyc.api.common.CorrelationIdHolder.get(), eventId);

        outboxWriter.write(
                eventId,
                sessionId,
                com.ekyc.api.session.SessionOutboxWriter.TOPIC_SESSION_STEP_COMPLETED,
                outboxWriter.envelope(
                        eventId,
                        com.ekyc.api.session.SessionOutboxWriter.EVENT_SESSION_STEP_COMPLETED,
                        now,
                        clientId,
                        correlationId,
                        null,
                        com.ekyc.api.session.SessionOutboxWriter.stepPayload(
                                sessionId,
                                stepType.name(),
                                StepStatus.SUCCESS.name(),
                                attempts,
                                null)),
                correlationId,
                clientId);
    }

    /**
     * The step a channel completes.
     *
     * <p><strong>THE MAPPING IS EXPLICIT AND IT IS THE ONLY PLACE THE MAPPING EXISTS.</strong>
     * A channel names the CONTACT and a step names the STAGE of the journey, and today
     * each channel happens to have exactly one step. That correspondence is a fact of
     * this platform's configuration, not a coincidence to be discovered at runtime — and
     * putting it in one method means there is one place to change when a second step
     * ever needs the same channel.
     *
     * @param channel which channel
     * @return the step that channel completes
     */
    private StepType stepTypeOf(OtpChannel channel) {
        return channel == OtpChannel.PHONE ? StepType.PHONE_OTP : StepType.EMAIL_OTP;
    }

    /**
     * The result payload the step's result row carries.
     *
     * <p><strong>THE FIELD NAMES COME FROM THE STEP REGISTRY, NOT FROM HERE.</strong> The
     * registry declares the success field for {@code PHONE_OTP} as {@code phoneBound} and
     * for {@code EMAIL_OTP} as {@code emailBound}, and task 9.6 — the notification module
     * — reads that field to decide whether an address may be delivered to. If this method
     * invented its own field names, the two would disagree and an address the customer
     * never proved they own would be treated as deliverable.
     *
     * <p><strong>IT RECORDS THAT THE CONTACT WAS VERIFIED, AND NEVER THE CONTACT
     * ITSELF.</strong> The masked form is in the row because a masked form is safe to
     * read in a support screen and a support screen is exactly where an operator looks
     * when a customer says "I never got the code". The hash is in the row because a
     * lookup needs it. The plaintext is in NO row, and never will be.
     *
     * @param channel which channel
     * @param masked  the confirmed contact, masked
     * @param hash    the confirmed contact's hash
     * @return the result payload, as JSON
     */
    private String resultJsonFor(OtpChannel channel, String masked, String hash) {
        String boundField = channel == OtpChannel.PHONE ? "phoneBound" : "emailBound";

        return "{\"" + boundField + "\":true,"
                + "\"channel\":\"" + channel.purpose() + "\","
                + "\"masked\":\"" + masked + "\","
                + "\"hash\":\"" + hash + "\"}";
    }

    /**
     * A decision to refuse, with nothing confirmed.
     *
     * @param refusal what the customer is told
     * @return the decision
     */
    private Verification refused(SessionExceptions.Unprocessable refusal) {
        return new Verification(null, refusal);
    }

    /**
     * The outcome of a verification: either a confirmation, or a refusal.
     *
     * @param verified the confirmation, or null if the submission was refused
     * @param refusal  what the customer is told, or null if the code was right
     */
    private record Verification(OtpVerified verified,
            SessionExceptions.Unprocessable refusal) {
    }

    /**
     * Records a failed attempt in the log.
     */
    private void recordFailedAttempt(UUID clientId, UUID sessionId, OtpChannel channel) {
        int attemptNumber = repository.nextAttemptNumber(sessionId, channel);
        repository.recordAttempt(clientId, sessionId, channel, attemptNumber, false);
    }

    /**
     * Normalises a phone number, refusing a malformed one.
     */
    private String normalisePhone(String phone) {
        try {
            return ContactNormaliser.normalisePhone(phone);
        } catch (IllegalArgumentException exception) {
            throw new SessionExceptions.Unprocessable(OTP_INVALID_CONTACT,
                    exception.getMessage(),
                    Map.of("channel", OtpChannel.PHONE.purpose()));
        }
    }

    /**
     * Normalises an email address, refusing a malformed one.
     */
    private String normaliseEmail(String email) {
        try {
            return ContactNormaliser.normaliseEmail(email);
        } catch (IllegalArgumentException exception) {
            throw new SessionExceptions.Unprocessable(OTP_INVALID_CONTACT,
                    exception.getMessage(),
                    Map.of("channel", OtpChannel.EMAIL.purpose()));
        }
    }

    /**
     * What the code is for, in words a template can use.
     */
    private String purposeOf(OtpChannel channel) {
        return channel == OtpChannel.PHONE ? "PHONE_VERIFICATION" : "EMAIL_VERIFICATION";
    }

    /**
     * What the customer is told after a code is issued.
     *
     * <p><strong>THE SAME SHAPE FOR EVERY ADDRESS, AND IT SAYS NOTHING ABOUT THE
     * ADDRESS.</strong> No masked number, no masked email, no "we have sent a code to
     * ***4517". The response says a code was sent — which is true, and is the only thing
     * the customer needs to know.
     *
     * @param channel   which channel
     * @param expiresAt when the code stops working
     * @param ttl       how long it is valid for
     */
    public record OtpIssued(OtpChannel channel, Instant expiresAt, Duration ttl) {
    }

    /**
     * What the customer is told after a code is verified.
     *
     * @param channel which channel
     * @param masked  the confirmed contact, masked
     * @param hash    the confirmed contact's hash
     */
    public record OtpVerified(OtpChannel channel, String masked, String hash) {
    }
}
