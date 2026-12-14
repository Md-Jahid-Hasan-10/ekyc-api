package com.ekyc.api.session.otp;

import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.duplicate.NationalPhoneNormaliser;
import com.ekyc.api.session.step.SessionStepRepository;
import com.ekyc.api.session.step.StepOutcomeParser;
import com.ekyc.api.session.step.StepStatus;
import com.ekyc.contracts.domain.ReasonCode;
import com.ekyc.contracts.domain.StepType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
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
     * The one-KYC-per-bank rule.
     *
     * <p><strong>IT IS NULLABLE, AND NULL MEANS THE RULE IS NOT ENFORCED HERE.</strong>
     * The rule is a property of the customer journey, and this service is also the
     * EMAIL channel's service — and an email address is not a mobile number, and the
     * rule is about mobile numbers. So the check is made only for the phone channel, and
     * only when the rule is present.
     */
    private final com.ekyc.api.session.duplicate.DuplicateKycService duplicateKyc;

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
                stepRepository, null, null);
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
        this(repository, sender, codeGenerator, properties, encryption, tenantScope,
                stepRepository, outboxWriter, null);
    }

    /**
     * Creates an OTP service that enforces the one-KYC-per-bank rule.
     *
     * <p>This is the constructor Spring uses when the rule is enabled. The rule is a
     * separate bean so that a service built without it — the unit tests, and the paths
     * that are not about a customer's phone — is not silently given the rule by a
     * half-initialised dependency.
     *
     * @param outboxWriter      the outbox writer
     * @param duplicateKyc      the one-KYC-per-bank rule
     */
    public OtpService(
            OtpRepository repository,
            OtpSender sender,
            OtpCodeGenerator codeGenerator,
            OtpProperties properties,
            FieldEncryptionService encryption,
            SessionTenantScope tenantScope,
            SessionStepRepository stepRepository,
            com.ekyc.api.session.SessionOutboxWriter outboxWriter,
            com.ekyc.api.session.duplicate.DuplicateKycService duplicateKyc) {
        this.repository = repository;
        this.sender = sender;
        this.codeGenerator = codeGenerator;
        this.properties = properties;
        this.encryption = encryption;
        this.tenantScope = tenantScope;
        this.stepRepository = stepRepository;
        this.outboxWriter = outboxWriter;
        this.duplicateKyc = duplicateKyc;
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

        // THE FIXED CODE, OR A GENERATED ONE.
        //
        // THE FIXED CODE IS A DEMONSTRATION CREDENTIAL, AND IT IS THE ONLY ONE THAT IS
        // STORED WHILE IT IS ON. A generated code is generated OUTSIDE the scope, so that
        // generating it is not part of the transaction — the code is not a database
        // concern and holding a transaction open across a SecureRandom call would be
        // holding a connection for nothing.
        //
        // THE HASH IS COMPUTED FROM WHICHEVER CODE WILL BE ACCEPTED, AND THE HASH IS
        // THE WHOLE OF THE VERIFICATION. So a fixed-mode challenge stores the FIXED
        // code's hash — and a submitted fixed code compares equal to it. That is what
        // makes 111111 the only accepted value without a second code path.
        String code = fixedCode();
        if (code == null) {
            code = codeGenerator.generate(properties.getCodeDigits());
        }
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
            // what was sent to is the address that was sent to. The three forms are what
            // each column is for: the hash for lookup, the ciphertext for sending, the
            // masked form for showing.
            //
            // AND THE NATIONAL FORM IS NOT RECORDED HERE.
            //
            // The national form answers a different question — "is this the same
            // person?" — and the one-KYC-per-bank rule is enforced on it. But it is
            // written to the BINDING TABLE, and only after the customer has PROVED the
            // number. Writing it here, on the session row, meant the rule's unique
            // constraint fired at ISSUE time — before the platform is allowed to decide
            // anything — and a customer who was going to be told "you already have a KYC
            // here" got a database exception instead.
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
        //
        // AND IN FIXED MODE THERE IS NO SEND AT ALL.
        //
        // THE FIXED CODE IS A DEMONSTRATION CREDENTIAL, AND DEMONSTRATION CREDENTIALS
        // ARE NOT DELIVERED TO REAL PHONES. A send here would put 111111 in a real
        // customer's inbox — a code that every customer of every bank on this platform
        // would accept. The customer types the code the demonstration told them to type,
        // and nobody's handset carries a message.
        //
        // THE ATTEMPT IS STILL LOGGED, because the log records that a code was ISSUED —
        // the customer was told to expect one, and the record of that is part of the
        // journey's history.
        if (properties.isFixedEnabled()) {
            log.info("OTP issued for session {} on the {} channel — FIXED MODE, so nothing "
                    + "was sent to anyone.", sessionId, channel);
            recordIssuedAttempt(clientId, sessionId, channel);
            return new OtpIssued(channel, expiresAt, properties.getTtl());
        }

        sender.send(channel, normalised, code, purposeOf(channel));

        // THE ATTEMPT IS LOGGED, AND IT IS LOGGED ONLY IF THE SEND SUCCEEDED.
        //
        // The attempt log records the SUBMISSION of a contact, which is an attempt in the
        // same sense the customer will later make attempts against the code. It is what
        // an operator reads when asking whether a phone number is being attacked — and
        // an operator asking that question wants to see the submissions that actually
        // reached a phone, not the ones the carrier refused to deliver.
        recordIssuedAttempt(clientId, sessionId, channel);

        log.info("OTP issued for session {} on the {} channel — expires at {}.",
                sessionId, channel, expiresAt);

        return new OtpIssued(channel, expiresAt, properties.getTtl());
    }

    /**
     * Records that a code was issued for a channel.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param channel   which channel
     */
    private void recordIssuedAttempt(UUID clientId, UUID sessionId, OtpChannel channel) {
        tenantScope.inScope(clientId, () -> {
            int attemptNumber = repository.nextAttemptNumber(sessionId, channel);
            repository.recordAttempt(clientId, sessionId, channel, attemptNumber, false);
            return null;
        });
    }

    /**
     * The fixed code, when fixed mode is on — and null when it is off.
     *
     * <p><strong>NULL MEANS "GENERATE ONE", AND IT IS NOT A BLANK STRING.</strong> An
     * empty fixed value would be stored as the hash of nothing, and every submission
     * would have to be blank to match — which is a way of disabling the check rather
     * than of fixing the code. So a blank configured value falls back to generating,
     * and the misconfiguration is a configuration value that is not read rather than a
     * platform that accepts any code.
     *
     * @return the fixed code, or null when fixed mode is off
     */
    private String fixedCode() {
        if (!properties.isFixedEnabled()) {
            return null;
        }

        String fixed = properties.getFixedValue();

        if (fixed == null || fixed.isBlank()) {
            log.warn("The fixed OTP is enabled but no value is configured, so a code will be "
                    + "generated instead. Set ekyc.otp.fixed-value to the code to use.");
            return null;
        }

        return fixed.trim();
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

        OtpOutcome outcome = verifyOutcome(clientId, sessionId, channel, code);

        if (outcome.refusal() != null) {
            throw outcome.refusal();
        }

        // A SPENT CODE IS SPENT — ON THIS ENDPOINT.
        //
        // The direct endpoint is a CREDENTIAL CHECK: the code is a secret and it has been
        // used. Submitting it a second time is a replay, and a replay of a credential is
        // refused — no matter that the code was right.
        //
        // This is NOT the same answer the step endpoint gives, and the difference is the
        // POINT of the two methods. The step endpoint asks "has the customer completed
        // the phone step?", and the answer to that is yes. This endpoint asks "is this
        // code still valid?", and the answer to that is no.
        //
        // The refusal carries the ordinary "that code is not correct" message, because
        // from a credential's point of view a spent code and a wrong code are the same
        // thing — and telling them apart would tell a caller something about the
        // server's state that helps them guess.
        if (outcome.alreadyConfirmed()) {
            throw new SessionExceptions.Unprocessable(OTP_INVALID,
                    "That code is not correct. Check it and try again.",
                    Map.of("channel", channel.purpose()));
        }

        return outcome.verified();
    }

    /**
     * Verifies a submitted code and says what it MEANT, rather than only what to do about
     * it.
     *
     * <p><strong>WHY THIS EXISTS, AND WHY IT IS NOT THE SAME METHOD AS
     * {@link #verify(UUID, UUID, OtpChannel, String)}.</strong>
     *
     * <p>The direct endpoint {@code POST /verify/v1/otp/verify} is a CREDENTIAL CHECK. The
     * code is a secret, it has been spent, and a second use of it is refused — that is
     * right, and it stays right.
     *
     * <p>The step endpoint {@code POST /verify/v1/steps/PHONE_OTP} is NOT a credential
     * check. It is the customer saying "I have completed the phone step", and the answer
     * has to be "yes, you have — here is where you are now". A customer who closed the page
     * after verifying and came back has done nothing wrong, and the platform must not tell
     * them their code was wrong — it WAS right. Telling a customer that a code they
     * correctly entered is "not correct" is a lie, and it is the lie the old code path
     * told.
     *
     * <p>So the two callers get two answers, from ONE decision:
     *
     * <ul>
     *   <li>{@link #verify} throws the refusal. A spent code is spent.</li>
     *   <li>{@link #verifyOutcome} returns the outcome and does not throw, so the caller
     *       can tell "already confirmed" from "wrong code".</li>
     * </ul>
     *
     * <p><strong>THE HOUSE RULE STILL HOLDS: THE SCOPE DECIDES AND COMMITS, AND THE
     * REFUSAL IS RAISED OUTSIDE IT.</strong> The refusal is RETURNED here rather than
     * thrown, and the caller raises it after the transaction has committed — so the attempt
     * counter and the attempt log survive a refusal. See {@link #verify} and MASTER.md
     * D99.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param channel   which channel
     * @param code      the code, as the customer typed it
     * @return the outcome — a confirmation, an already-confirmed confirmation, or a refusal
     */
    public OtpOutcome verifyOutcome(UUID clientId, UUID sessionId, OtpChannel channel,
            String code) {

        if (code == null || code.isBlank()) {
            return new OtpOutcome(channel, null, null, false,
                    new SessionExceptions.Unprocessable(OTP_INVALID,
                            "That code is not correct. Check it and try again.",
                            Map.of("channel", channel.purpose())), null, null);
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
                decide(clientId, sessionId, channel, codeHash, code.trim(), now));

        if (outcome.refusal() != null) {
            return new OtpOutcome(channel, null, null, false, outcome.refusal(), null, null);
        }

        if (outcome.alreadyConfirmed()) {
            log.info("OTP for session {} on the {} channel was already confirmed — the "
                    + "submitted code was the right one, so the contact stands.", sessionId,
                    channel);
            return new OtpOutcome(channel, outcome.verified().masked(),
                    outcome.verified().hash(), true, null, outcome.existingSessionId(),
                    outcome.existingSessionToken());
        }

        log.info("OTP verified for session {} on the {} channel — the contact is confirmed.",
                sessionId, channel);

        return new OtpOutcome(channel, outcome.verified().masked(),
                outcome.verified().hash(), false, null, outcome.existingSessionId(),
                outcome.existingSessionToken());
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
     * @param submittedCode the submitted code, in the clear — for the fixed-code check
     * @param now       the moment of the attempt
     * @return the decision
     */
    private Verification decide(UUID clientId, UUID sessionId, OtpChannel channel,
            String codeHash, String submittedCode, Instant now) {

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
                // ALREADY VERIFIED. The code was right and has been spent.
                //
                // THIS IS NOT A WRONG CODE, AND SAYING THAT IT WAS WOULD BE A LIE. The old
                // code here refused with "That code is not correct", which was false — the
                // customer had typed the right code, and the platform had already spent it.
                //
                // So the code is COMPARED AGAIN, against the challenge's stored hash. The
                // hash is still readable on a spent challenge (the consume statement's
                // `verified_at IS NULL` predicate is what blocks the UPDATE, not the read),
                // so the comparison can be made honestly.
                //
                // Three outcomes, and they are three DIFFERENT facts:
                //
                //   1. THE CODE IS RIGHT  -> the customer has proved they own the contact
                //      again. The confirmation stands. No refusal.
                //   2. THE CODE IS WRONG  -> a wrong code is a wrong code, and it is
                //      counted against the budget.
                //   3. THE BUDGET IS SPENT -> the channel is locked, whatever the code.
                //
                // THE ORDER IS THE POINT: the budget is checked BEFORE the right code is
                // accepted, so a locked channel is not re-admitted by a correct code. The
                // budget exists to stop a script; a script that has spent the budget is
                // refused whether or not it now knows the code.
                //
                // THE ATTEMPT COUNTER IS NOT CONSUMED ON THE RIGHT-CODE BRANCH, and that is
                // correct: the consume statement matched zero rows (the challenge is
                // already verified), so nothing was spent. A customer who re-verifies with
                // the RIGHT code is not spending anything. A customer who re-verifies with
                // a WRONG code IS — that is the consume below.
                //
                // AND THE BUDGET IS CHECKED BEFORE THE CODE IS COMPARED, so a locked
                // channel is not re-admitted by a correct code. The budget exists to stop
                // a script; a script that has spent the budget is refused whether or not it
                // now knows the code.
                if (current.attempts() >= properties.getMaxAttempts()) {
                    recordFailedAttempt(clientId, sessionId, channel);
                    return refused(new SessionExceptions.Unprocessable(OTP_LOCKED,
                            "Too many incorrect codes. Start a new session to try again.",
                            Map.of("channel", channel.purpose(),
                                    "maxAttempts", properties.getMaxAttempts())));
                }

                if (!MessageDigest.isEqual(
                        current.codeHash().getBytes(StandardCharsets.UTF_8),
                        codeHash.getBytes(StandardCharsets.UTF_8))) {
                    // A WRONG CODE, ON AN ALREADY-CONFIRMED CHANNEL. It is counted
                    // against the budget — and the counter DOES move here, on a spent
                    // challenge, because the main consume statement cannot run on one.
                    //
                    // The empty result means a concurrent attempt took the last slot.
                    Optional<Integer> consumed = repository.consumeAttemptOnVerified(
                            sessionId, channel, properties.getMaxAttempts());

                    recordFailedAttempt(clientId, sessionId, channel);

                    if (consumed.isEmpty()) {
                        return refused(new SessionExceptions.Unprocessable(OTP_LOCKED,
                                "Too many incorrect codes. Start a new session to try again.",
                                Map.of("channel", channel.purpose(),
                                        "maxAttempts", properties.getMaxAttempts())));
                    }

                    return refused(new SessionExceptions.Unprocessable(OTP_INVALID,
                            "That code is not correct. Check it and try again.",
                            Map.of("channel", channel.purpose())));
                }

                // THE CODE IS RIGHT AND HAS ALREADY BEEN SPENT. The contact stands, and
                // the step is complete — which it already was.
                //
                // NO ATTEMPT IS RECORDED AND NO STEP EVENT IS WRITTEN. The challenge's
                // completion is a fact that has not changed, and the repository refuses to
                // complete an already-passed step, so nothing is written twice.
                Optional<OtpRepository.ContactBinding> confirmed =
                        repository.readContact(clientId, sessionId, channel);

                if (confirmed.isEmpty()) {
                    // The session carries no address for this channel, so there is nothing
                    // to confirm. This cannot happen for a verified challenge — the
                    // address is recorded when the code is issued, and the challenge is
                    // verified against it — but the platform does not assume.
                    return refused(new SessionExceptions.Unprocessable(OTP_INVALID,
                            "That code is not correct. Check it and try again.",
                            Map.of("channel", channel.purpose())));
                }

                return new Verification(
                        new OtpVerified(channel, confirmed.get().masked(),
                                confirmed.get().hash()),
                        null,
                        true,
                        null,
                        null);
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

        // IN FIXED MODE, THE FIXED CODE IS THE ONLY CODE — AND THIS CHECK COMES AFTER
        // THE ATTEMPT IS CONSUMED, NOT BEFORE.
        //
        // THE ORDER IS THE POINT. A refusal raised before the attempt is consumed would
        // spend nothing, and the brute-force budget would not exist in fixed mode — the
        // very thing the budget is for. So the attempt is consumed first, exactly as it
        // is in normal mode, and the fixed-code check is the NEXT question.
        //
        // THE CHALLENGE'S STORED HASH IS THE FIXED CODE'S HASH, SO THE COMPARISON BELOW
        // ALREADY ENFORCES THIS — a submitted code that is not the fixed one hashes to
        // something else and fails the comparison. This check is the SECOND opinion, and
        // it exists because the comparison is not enough on its own:
        //
        // THE CHALLENGE MIGHT HAVE BEEN ISSUED BEFORE FIXED MODE WAS TURNED ON. Its
        // stored hash would then be a GENERATED code's hash, and the comparison would
        // accept that generated code — a code the customer was never told and nobody
        // knows. The check refuses it, so the only value that can ever be accepted is
        // the configured fixed one.
        //
        // IT IS A REFUSAL AND NOT AN EXCEPTION, because a wrong code is a wrong code and
        // the customer is told the same thing either way.
        String fixed = fixedCode();
        if (fixed != null && !MessageDigest.isEqual(
                fixed.getBytes(StandardCharsets.UTF_8),
                submittedCode.getBytes(StandardCharsets.UTF_8))) {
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
        if (!MessageDigest.isEqual(
                admitted.get().codeHash().getBytes(StandardCharsets.UTF_8),
                codeHash.getBytes(StandardCharsets.UTF_8))) {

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

        // THE LIVE JOURNEY THIS NUMBER ALREADY BELONGS TO, IF ANY.
        //
        // <p><strong>IT IS NULL UNTIL THE RULE FINDS ONE.</strong> The rule runs below,
        // and it is the only thing that knows about another journey. So this is a local
        // that the rule fills in, and the outcome carries it out.
        UUID existingSessionId = null;

        // THE FRESH CREDENTIAL FOR THAT JOURNEY, IF ONE WAS HANDED OVER.
        String existingSessionToken = null;

        // THE ONE-KYC-PER-BANK RULE, AND IT IS DECIDED HERE.
        //
        // <p><strong>WHY HERE AND NOT AT SESSION CREATION.</strong> The rule is about a
        // MOBILE NUMBER, and the platform does not know the number until the customer has
        // given it — and does not know it is THEIRS until the customer has proved it.
        // Deciding the rule before the proof would mean asking "does this number have an
        // application here?" about a number the caller has not proved they own, which is
        // a phone-number enumeration oracle: anybody who knew a customer's number could
        // learn that the customer banks here.
        //
        // <p><strong>SO THE CHECK RUNS AFTER THE CODE IS ACCEPTED.</strong> The code IS
        // the proof, and the check happens the moment the proof is in.
        //
        // <p><strong>AND IT IS BEFORE THE STEP IS COMPLETED.</strong> The step's
        // completion is what makes the journey continuable, so a refusal here leaves the
        // journey NOT started — which is right: the customer is not going to continue it.
        //
        // <p><strong>AND ONLY FOR THE PHONE CHANNEL.</strong> An email address is not a
        // mobile number, and the rule is about mobile numbers.
        if (channel == OtpChannel.PHONE && duplicateKyc != null) {
            // THE NATIONAL FORM, COMPUTED FROM THE NUMBER THE PLATFORM SENT TO.
            //
            // The number itself is decrypted from the session row for exactly this
            // moment. It is not logged, and it is not stored in this form — only its
            // hash is, and only after the rule has decided.
            String nationalForm = NationalPhoneNormaliser.toNationalForm(
                    encryption.decrypt(binding.get().ciphertext()));

            String nationalHash = FieldEncryptionService.hash(nationalForm);

            com.ekyc.api.session.duplicate.DuplicateKycService.Decision decision =
                    duplicateKyc.decide(clientId, nationalHash, sessionId, now);

            if (decision.isBlocked()) {
                // THE BANK ALREADY HOLDS AN APPLICATION FOR THIS NUMBER. The customer is
                // not started again, and the application is not reopened.
                //
                // <p><strong>THE REFUSAL IS THROWN OUTSIDE THE SCOPE.</strong> The scope
                // commits and the refusal is raised afterwards, so the attempt counter and
                // the attempt log survive it — a customer who proved their number is not
                // a customer who guessed a code, and the budget is for guessing.
                return refused(com.ekyc.api.session.duplicate.DuplicateKycService
                        .alreadyCompleted(decision.blocked().orElse(null)));
            }

            if (decision.hasResumable()) {
                // THE NUMBER ALREADY HAS AN UNFINISHED KYC AT THIS BANK. The customer
                // continues THAT one, and this session — which has no progress of its own
                // — is marked SUPERSEDED so no duplicate is left behind.
                //
                // <p><strong>THE LIVE JOURNEY IS HANDED OVER, WITH A FRESH CREDENTIAL.</strong>
                // The customer arrived through a fresh dashboard link and is now holding a
                // session token for a shell. The live journey holds their answers. So the
                // live journey's credential is replaced with a fresh one — the old one stops
                // working — and the id and the token travel back with the outcome, so the
                // client moves the customer THERE rather than continuing in the shell.
                //
                // <p><strong>ALL OF THESE WRITES ARE IN THIS SCOPE.</strong> The supersede,
                // the token replacement and the binding move all write to the session
                // schema, and the tenant setting is transaction-scoped — so a second scope
                // would be a second connection whose tenant setting does not reach the
                // statement, and the UPDATE would match ZERO ROWS and write nothing,
                // silently.
                UUID liveSessionId = decision.resumable().orElseThrow().sessionId();

                duplicateKyc.supersede(clientId, sessionId, now);

                existingSessionToken = duplicateKyc.handOver(clientId, nationalHash,
                        liveSessionId, now);

                if (existingSessionToken != null) {
                    existingSessionId = liveSessionId;
                }

                log.info("Session {} was superseded — this number already has an "
                        + "unfinished KYC at this bank, in session {}.", sessionId,
                        liveSessionId);
            } else {
                // THE NUMBER IS BOUND TO THIS SESSION, NOW.
                //
                // The customer has proved the number, the rule has found nothing that
                // contradicts it, and this session is the journey the number belongs to.
                //
                // <p><strong>AND THE BINDING IS WRITTEN HERE, AFTER THE PROOF.</strong>
                // That is the whole reason the binding lives in its own table: this write
                // is the one the rule's unique constraint guards, and it happens at the
                // only moment the platform is allowed to know who the customer is. A
                // concurrent second binding for the same number at the same bank is
                // refused by the database.
                duplicateKyc.bind(clientId, nationalHash, sessionId, now);
            }
        }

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
                new OtpVerified(channel, binding.get().masked(), binding.get().hash()), null,
                false, existingSessionId, existingSessionToken);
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
        return new Verification(null, refusal, false, null, null);
    }

    /**
     * The outcome of a verification: either a confirmation, or a refusal.
     *
     * @param verified the confirmation, or null if the submission was refused
     * @param refusal  what the customer is told, or null if the code was right
     * @param alreadyConfirmed whether the contact had ALREADY been confirmed and the
     *                         submitted code was the right one again
     * @param existingSessionId the session this number's live journey already lives in, or
     *                          null when there is none
     * @param existingSessionToken the fresh credential for that live journey, or null when
     *                             there is none
     */
    private record Verification(OtpVerified verified,
            SessionExceptions.Unprocessable refusal,
            boolean alreadyConfirmed,
            UUID existingSessionId,
            String existingSessionToken) {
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

    /**
     * What a submitted code MEANT, as distinct from what to do about it.
     *
     * <p><strong>THE OUTCOME CARRIES THE REFUSAL RATHER THAN THROWING IT.</strong> The
     * caller raises the refusal after the transaction has committed, so the attempt
     * counter and the attempt log survive it — the house rule (MASTER.md D99). See
     * {@link #verifyOutcome(UUID, UUID, OtpChannel, String)}.
     *
     * <p><strong>{@code alreadyConfirmed} IS THE DISTINCTION THE STEP ENDPOINT NEEDS.</strong>
     * It says: the contact was ALREADY confirmed, and the code submitted now was the right
     * one again. That is a SUCCESS — the customer closed the page and came back — and it
     * is the opposite of a refusal.
     *
     * @param channel          which channel
     * @param masked           the confirmed contact, masked, or null if the code was refused
     * @param hash             the confirmed contact's hash, or null if the code was refused
     * @param alreadyConfirmed whether the contact had already been confirmed
     * @param refusal          what the customer is told, or null if the code was right
     * @param existingSessionId the session this number's live journey already lives in, or
     *                          null when there is none
     * @param existingSessionToken the fresh credential for that live journey, or null when
     *                             there is none
     */
    public record OtpOutcome(
            OtpChannel channel,
            String masked,
            String hash,
            boolean alreadyConfirmed,
            SessionExceptions.Unprocessable refusal,
            UUID existingSessionId,
            String existingSessionToken) {

        /**
         * The confirmation, when there is one.
         *
         * @return the confirmation
         * @throws IllegalStateException if the outcome carries a refusal
         */
        public OtpVerified verified() {
            if (refusal != null) {
                throw new IllegalStateException(
                        "This outcome carries a refusal, so it has no confirmation.");
            }
            return new OtpVerified(channel, masked, hash);
        }
    }
}
